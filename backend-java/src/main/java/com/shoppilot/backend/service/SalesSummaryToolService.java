package com.shoppilot.backend.service;

import com.shoppilot.backend.common.exception.BusinessException;
import com.shoppilot.backend.common.exception.ErrorCode;
import com.shoppilot.backend.config.ExecutionConfig;
import com.shoppilot.backend.context.ContextSalesPermit;
import com.shoppilot.backend.dto.StatisticsQuery;
import com.shoppilot.backend.mapper.AgentExecutionMapper;
import com.shoppilot.backend.mapper.AgentToolReceiptMapper;
import com.shoppilot.backend.mapper.AgentToolReceiptMapper.Receipt;
import com.shoppilot.backend.mapper.ConversationMapper;
import com.shoppilot.backend.service.ExecutionGrantService.AuthorizedExecution;
import com.shoppilot.backend.vo.SalesSummaryView;
import com.shoppilot.backend.vo.StatisticsIntervalView;
import org.springframework.dao.DataAccessException;
import org.springframework.stereotype.Service;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.TransactionDefinition;
import org.springframework.transaction.TransactionException;
import org.springframework.transaction.support.TransactionTemplate;
import tools.jackson.core.JacksonException;
import tools.jackson.databind.json.JsonMapper;

import java.nio.charset.StandardCharsets;
import java.time.Clock;
import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.Map;
import java.util.Objects;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.Supplier;

/** 只有原始认领事务的调用者可以执行统计，返回值来自 Java 已提交的工具回执。 */
@Service
public class SalesSummaryToolService {
    private static final String TOOL = "get_sales_summary";

    private final ConversationMapper conversations;
    private final AgentExecutionMapper executions;
    private final AgentToolReceiptMapper receipts;
    private final ExecutionGrantService grants;
    private final AnalyticsService analytics;
    private final Clock clock;
    private final JsonMapper json;
    private final TransactionTemplate transactions;
    private ContextSalesPermit contextPermit;

    @org.springframework.beans.factory.annotation.Autowired
    void contextPermit(ContextSalesPermit permit) {
        this.contextPermit = permit;
    }

    public SalesSummaryToolService(ConversationMapper conversations, AgentExecutionMapper executions,
            AgentToolReceiptMapper receipts, ExecutionGrantService grants, AnalyticsService analytics, Clock clock,
            JsonMapper json, PlatformTransactionManager manager) {
        this.conversations = conversations;
        this.executions = executions;
        this.receipts = receipts;
        this.grants = grants;
        this.analytics = analytics;
        this.clock = clock;
        this.json = json;
        transactions = new TransactionTemplate(manager);
        transactions.setPropagationBehavior(TransactionDefinition.PROPAGATION_REQUIRES_NEW);
        transactions.setIsolationLevel(TransactionDefinition.ISOLATION_REPEATABLE_READ);
        transactions.setTimeout(5);
    }

    public SalesSummaryView execute(AuthorizedExecution scope, String rawGrant, String toolCallId, StatisticsQuery query) {
        return execute(scope, rawGrant, toolCallId, query, null);
    }

    public SalesSummaryView execute(AuthorizedExecution scope, String rawGrant, String toolCallId, StatisticsQuery query,
                                    String attempt) {
        if (!StandardCharsets.UTF_8.newEncoder().canEncode(toolCallId)) {
            throw new BusinessException(ErrorCode.PARAM_INVALID);
        }
        byte[] callId = toolCallId.getBytes(StandardCharsets.UTF_8);
        var interval = StatisticsIntervalView.from(query);
        String arguments = json.writeValueAsString(Map.of("start_time", interval.startTime(),
                "end_time", interval.endTime(), "time_zone", interval.timeZone()));
        Runnable validatePermit = () -> {
            if (scope.contextBound() || attempt != null) {
                if (contextPermit == null) throw new BusinessException(ErrorCode.EXECUTION_SCOPE_DENIED);
                contextPermit.verifyLocked(scope, attempt, toolCallId, query);
            }
        };
        var claim = commit(scope, callId, validatePermit, () -> claim(scope, callId, arguments));
        if (!claim.ownsQuery()) return reply(scope, rawGrant, claim.receipt());

        // 授权检查不占持久化锁，认领期间撤销授权时禁止启动查询。
        recheckGrant(scope, rawGrant);
        long began = System.nanoTime();
        var outcome = query(scope, query);
        long elapsed = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - began);
        recheckGrant(scope, rawGrant);
        var completed = commit(scope, callId, validatePermit, () -> complete(scope, callId, claim.receipt(), outcome, elapsed));
        return reply(scope, rawGrant, completed.receipt());
    }

    private Change claim(AuthorizedExecution scope, byte[] callId, String arguments) {
        // 执行行锁已串行化同一执行的认领；查找未命中时不能锁住其他执行也可能插入的索引间隙。
        var existingId = receipts.findCallId(scope.executionId(), callId);
        if (existingId != null) {
            var existing = receipts.lockCall(scope.executionId(), callId);
            if (existing == null || !existingId.equals(existing.id())) throw unavailable();
            if (!TOOL.equals(existing.name()) || !sameJson(existing.arguments(), arguments)) {
                throw new BusinessException(ErrorCode.PARAM_INVALID);
            }
            return new Change(existing, false);
        }
        int previous = receipts.lastSequence(scope.executionId());
        if (previous >= ExecutionConfig.MAX_TOOL_CALLS) throw new BusinessException(ErrorCode.PARAM_INVALID);
        var now = acceptanceTime(scope).truncatedTo(ChronoUnit.MILLIS);
        if (receipts.insertPending(scope.executionId(), callId, previous + 1, arguments, now) != 1) throw unavailable();
        var stored = receipts.lockCall(scope.executionId(), callId);
        if (stored == null || stored.id() == null || !"PENDING".equals(stored.status())) throw unavailable();
        return new Change(stored, true);
    }

    private Outcome query(AuthorizedExecution scope, StatisticsQuery query) {
        try {
            var result = analytics.salesSummary(scope.identity().merchantId(), query);
            if (result == null) return new Outcome("UNKNOWN", null, ErrorCode.DATA_SERVICE_UNAVAILABLE);
            return new Outcome("SUCCEEDED", json.writeValueAsString(result), null);
        } catch (BusinessException failure) {
            return switch (failure.getErrorCode()) {
                case TOOL_TIMEOUT, DATA_SERVICE_UNAVAILABLE -> new Outcome("UNKNOWN", null, failure.getErrorCode());
                case PARAM_INVALID, STATISTICS_POLICY_UNCONFIRMED, INTERNAL_ERROR ->
                        new Outcome("FAILED", null, failure.getErrorCode());
                default -> new Outcome("UNKNOWN", null, ErrorCode.DATA_SERVICE_UNAVAILABLE);
            };
        } catch (DataAccessException | TransactionException | JacksonException failure) {
            return new Outcome("UNKNOWN", null, ErrorCode.DATA_SERVICE_UNAVAILABLE);
        }
    }

    private Change complete(AuthorizedExecution scope, byte[] callId, Receipt pending, Outcome outcome, long elapsed) {
        var current = receipts.lockCall(scope.executionId(), callId);
        if (!matches(pending, current)) throw unavailable();
        var now = acceptanceTime(scope).truncatedTo(ChronoUnit.MILLIS);
        String error = outcome.error() == null ? null : outcome.error().name();
        if (receipts.complete(scope.executionId(), callId, pending.id(), outcome.status(),
                outcome.result(), error, now, elapsed) != 1) throw unavailable();
        return new Change(new Receipt(pending.id(), pending.sequence(), pending.name(), pending.arguments(),
                outcome.result(), outcome.status(), error, pending.createdAt(), now, elapsed), false);
    }

    private SalesSummaryView reply(AuthorizedExecution scope, String rawGrant, Receipt row) {
        if ("PENDING".equals(row.status())) throw unavailable();
        // 提交与独立核实可能耗时，返回前重新使用原 Grant 并核对同一授权快照。
        recheckGrant(scope, rawGrant);
        if ("SUCCEEDED".equals(row.status()) && row.result() != null && row.errorCode() == null) {
            try {
                var result = json.readValue(row.result(), SalesSummaryView.class);
                if (result == null) throw unavailable();
                acceptanceTime(scope);
                return result;
            } catch (JacksonException invalid) {
                throw unavailable();
            }
        }
        if ("FAILED".equals(row.status())) {
            for (var code : new ErrorCode[]{ErrorCode.PARAM_INVALID, ErrorCode.STATISTICS_POLICY_UNCONFIRMED, ErrorCode.INTERNAL_ERROR}) {
                if (code.name().equals(row.errorCode())) throw new BusinessException(code);
            }
        }
        if ("UNKNOWN".equals(row.status()) && ErrorCode.TOOL_TIMEOUT.name().equals(row.errorCode())) {
            throw new BusinessException(ErrorCode.TOOL_TIMEOUT);
        }
        throw unavailable();
    }

    private Change commit(AuthorizedExecution scope, byte[] callId, Runnable validatePermit, Supplier<Change> action) {
        var expected = new AtomicReference<Change>();
        try {
            return transactions.execute(transaction -> {
                lockActive(scope);
                validatePermit.run();
                var candidate = action.get();
                expected.set(candidate);
                return candidate;
            });
        } catch (RuntimeException failure) {
            var candidate = expected.get();
            if (candidate != null) {
                // 原回调已退出。使用独立短事务核实同一主键、状态及内容，绝不重放查询或原写入。
                return verifyCommit(scope, callId, validatePermit, candidate);
            }
            if (failure instanceof DataAccessException || failure instanceof TransactionException) throw unavailable();
            throw failure;
        }
    }

    private Change verifyCommit(AuthorizedExecution scope, byte[] callId, Runnable validatePermit, Change candidate) {
        try {
            return transactions.execute(transaction -> {
                lockActive(scope);
                validatePermit.run();
                var stored = receipts.lockCall(scope.executionId(), callId);
                if (!matches(candidate.receipt(), stored)) throw unavailable();
                return new Change(stored, candidate.ownsQuery());
            });
        } catch (RuntimeException unconfirmed) {
            throw unavailable();
        }
    }

    private boolean matches(Receipt expected, Receipt current) {
        return current != null && Objects.equals(expected.id(), current.id())
                && Objects.equals(expected.sequence(), current.sequence()) && Objects.equals(expected.name(), current.name())
                && sameJson(expected.arguments(), current.arguments()) && sameJson(expected.result(), current.result())
                && Objects.equals(expected.status(), current.status()) && Objects.equals(expected.errorCode(), current.errorCode())
                && Objects.equals(expected.createdAt(), current.createdAt()) && Objects.equals(expected.completedAt(), current.completedAt())
                && Objects.equals(expected.durationMs(), current.durationMs());
    }

    private boolean sameJson(String first, String second) {
        return first == null || second == null ? first == second : json.readTree(first).equals(json.readTree(second));
    }

    private void lockActive(AuthorizedExecution scope) {
        var identity = scope.identity();
        var conversation = conversations.lockOwned(identity.merchantId(), identity.userId(), scope.conversationId());
        if (conversation == null || !scope.conversationId().equals(conversation.getId())) {
            throw new BusinessException(ErrorCode.EXECUTION_GRANT_INVALID);
        }
        var execution = executions.lockOwned(identity.merchantId(), identity.userId(), scope.conversationId(), scope.executionId());
        if (execution == null || !scope.executionId().equals(execution.getId())
                || !scope.conversationId().equals(execution.getConversationId())
                || !identity.merchantId().equals(execution.getMerchantId()) || !identity.userId().equals(execution.getUserId())
                || !scope.requestId().equals(execution.getRequestId()) || !scope.deadlineAt().equals(execution.getDeadlineAt())
                || !"CHAT_API".equals(execution.getExecutionSource()) || !"RUNNING".equals(execution.getStatus())) {
            throw new BusinessException(ErrorCode.EXECUTION_GRANT_INVALID);
        }
        acceptanceTime(scope);
    }

    private Instant acceptanceTime(AuthorizedExecution scope) {
        var now = clock.instant();
        if (!now.isBefore(scope.deadlineAt())) throw new BusinessException(ErrorCode.EXECUTION_GRANT_INVALID);
        return now;
    }

    private void recheckGrant(AuthorizedExecution scope, String rawGrant) {
        if (!scope.equals(grants.verifySalesSummary(rawGrant, scope.requestId()))) {
            throw new BusinessException(ErrorCode.EXECUTION_SCOPE_DENIED);
        }
        acceptanceTime(scope);
    }

    private static BusinessException unavailable() {
        return new BusinessException(ErrorCode.DATA_SERVICE_UNAVAILABLE);
    }

    private record Change(Receipt receipt, boolean ownsQuery) { }
    private record Outcome(String status, String result, ErrorCode error) { }
}
