package com.shoppilot.backend.service;

import com.shoppilot.backend.common.exception.BusinessException;
import com.shoppilot.backend.common.exception.ErrorCode;
import com.shoppilot.backend.config.ExecutionConfig;
import com.shoppilot.backend.mapper.AgentExecutionMapper;
import com.shoppilot.backend.mapper.AgentToolReceiptMapper;
import com.shoppilot.backend.mapper.AgentToolReceiptMapper.Receipt;
import com.shoppilot.backend.mapper.ConversationMapper;
import com.shoppilot.backend.service.ExecutionGrantService.AuthorizedExecution;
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
import java.util.Objects;
import java.util.Set;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.Supplier;

/**
 * 公共只读业务工具执行器：统一复用 V003 agent_tool_receipt 幂等认领、Grant 双重校验、
 * 会话与执行行锁、提交不确定核实及已提交结果反序列化，避免为每个工具重复建设安全基础设施。
 */
@Service
public class InternalToolReceiptExecutor {
    public static final Set<String> SUPPORTED_P02_TOOLS = Set.of(
            "get_sales_summary",
            "list_products",
            "get_product_detail",
            "list_orders",
            "get_order_detail"
    );

    private final ConversationMapper conversations;
    private final AgentExecutionMapper executions;
    private final AgentToolReceiptMapper receipts;
    private final DemoPolicy demo;
    private final ExecutionGrantService grants;
    private final Clock clock;
    private final JsonMapper json;
    private final TransactionTemplate transactions;

    public InternalToolReceiptExecutor(
            ConversationMapper conversations,
            AgentExecutionMapper executions,
            AgentToolReceiptMapper receipts,
            ExecutionGrantService grants,
            Clock clock,
            JsonMapper json,
            PlatformTransactionManager manager,
            DemoPolicy demo
    ) {
        this.conversations = conversations;
        this.executions = executions;
        this.receipts = receipts;
        this.demo = demo;
        this.grants = grants;
        this.clock = clock;
        this.json = json;
        this.transactions = new TransactionTemplate(manager);
        this.transactions.setPropagationBehavior(TransactionDefinition.PROPAGATION_REQUIRES_NEW);
        this.transactions.setIsolationLevel(TransactionDefinition.ISOLATION_REPEATABLE_READ);
        this.transactions.setTimeout(5);
    }

    /**
     * 以 V003 幂等回执保护执行单个只读工具；任何失败均不会留下伪造成功结果。
     */
    public <R> R execute(
            AuthorizedExecution scope,
            String rawGrant,
            String toolName,
            String requiredAction,
            String toolCallId,
            String canonicalArgumentsJson,
            Runnable validatePermit,
            Supplier<R> businessQuery,
            Class<R> resultType
    ) {
        if (toolName == null || !SUPPORTED_P02_TOOLS.contains(toolName)) {
            throw new BusinessException(ErrorCode.EXECUTION_SCOPE_DENIED);
        }
        if (toolCallId == null || toolCallId.isEmpty() || toolCallId.length() > 64
                || !StandardCharsets.UTF_8.newEncoder().canEncode(toolCallId)) {
            throw new BusinessException(ErrorCode.PARAM_INVALID);
        }
        byte[] callId = toolCallId.getBytes(StandardCharsets.UTF_8);
        Runnable permitCheck = validatePermit == null ? () -> { } : validatePermit;
        var claim = commit(scope, callId, permitCheck, () -> claim(scope, callId, toolName, canonicalArgumentsJson));
        if (!claim.ownsQuery()) {
            return reply(scope, rawGrant, requiredAction, claim.receipt(), resultType);
        }

        // 授权检查不占持久化锁，认领期间撤销授权时禁止启动业务查询。
        recheckGrant(scope, rawGrant, requiredAction);
        long began = System.nanoTime();
        var outcome = query(businessQuery);
        long elapsed = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - began);
        recheckGrant(scope, rawGrant, requiredAction);
        var completed = commit(scope, callId, permitCheck, () -> complete(scope, callId, claim.receipt(), outcome, elapsed));
        return reply(scope, rawGrant, requiredAction, completed.receipt(), resultType);
    }

    private Change claim(AuthorizedExecution scope, byte[] callId, String toolName, String arguments) {
        // 执行行锁已串行化同一执行的认领；查找未命中时不能锁住其他执行也可能插入的索引间隙。
        var existingId = receipts.findCallId(scope.executionId(), callId);
        if (existingId != null) {
            var existing = receipts.lockCall(scope.executionId(), callId);
            if (existing == null || !existingId.equals(existing.id())) throw unavailable();
            if (!toolName.equals(existing.name()) || !sameJson(existing.arguments(), arguments)) {
                throw new BusinessException(ErrorCode.PARAM_INVALID);
            }
            return new Change(existing, false);
        }
        int previous = receipts.lastSequence(scope.executionId());
        // 持有执行行锁，只为新调用核对该执行的预留。失败和未决回执同样占用序号。
        var limits = demo.limits(scope.identity().merchantId(), scope.identity().userId(), scope.executionId());
        if (previous >= ExecutionConfig.MAX_TOOL_CALLS || (limits != null && previous >= limits.tools())) {
            throw new BusinessException(ErrorCode.PARAM_INVALID);
        }
        var now = acceptanceTime(scope).truncatedTo(ChronoUnit.MILLIS);
        int inserted = "get_sales_summary".equals(toolName)
                ? receipts.insertPending(scope.executionId(), callId, previous + 1, arguments, now)
                : receipts.insertPendingTool(scope.executionId(), callId, previous + 1, toolName, arguments, now);
        if (inserted != 1) throw unavailable();
        var stored = receipts.lockCall(scope.executionId(), callId);
        if (stored == null || stored.id() == null || !"PENDING".equals(stored.status())) throw unavailable();
        return new Change(stored, true);
    }

    private <R> Outcome query(Supplier<R> businessQuery) {
        try {
            var result = businessQuery.get();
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

    private <R> R reply(AuthorizedExecution scope, String rawGrant, String requiredAction, Receipt row, Class<R> resultType) {
        if ("PENDING".equals(row.status())) throw unavailable();
        // 提交与独立核实可能耗时，返回前重新校验原 Grant 与同一授权快照。
        recheckGrant(scope, rawGrant, requiredAction);
        if ("SUCCEEDED".equals(row.status()) && row.result() != null && row.errorCode() == null) {
            try {
                var result = json.readValue(row.result(), resultType);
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

    private void recheckGrant(AuthorizedExecution scope, String rawGrant, String requiredAction) {
        var verified = "sales.read".equals(requiredAction)
                ? grants.verifySalesSummary(rawGrant, scope.requestId())
                : grants.verifyTool(rawGrant, scope.requestId(), requiredAction);
        if (!scope.equals(verified)) {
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
