package com.shoppilot.backend.service;

import com.shoppilot.backend.common.exception.BusinessException;
import com.shoppilot.backend.common.exception.ErrorCode;
import com.shoppilot.backend.config.ExecutionConfig;
import com.shoppilot.backend.mapper.AgentExecutionMapper;
import com.shoppilot.backend.mapper.AgentModelDispatchMapper;
import com.shoppilot.backend.mapper.ConversationMapper;
import com.shoppilot.backend.service.ExecutionGrantService.AuthorizedExecution;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.dao.DataAccessException;
import org.springframework.dao.DuplicateKeyException;
import org.springframework.stereotype.Service;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.TransactionDefinition;
import org.springframework.transaction.TransactionException;
import org.springframework.transaction.support.TransactionTemplate;

import java.security.SecureRandom;
import java.time.Clock;
import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.HexFormat;
import java.util.Optional;
import java.util.Set;
import java.util.function.Supplier;

/**
 * 跨 Worker 模型调用防重与持久化派发门禁。
 * 复用 agent_execution 行锁与 ExecutionGrant 校验，确保多进程共享同一执行的模型额度上限、
 * 拒绝重复逻辑序号认领、不因崩溃/超时/取消返还额度，并在 DISPATCHED/BILLING_UNKNOWN 状态下封锁二次派发。
 */
@Service
public class ModelDispatchGuardService {
    public static final Set<String> VALID_STAGES = Set.of("INTERPRET", "REVIEW", "AGENT", "EMBEDDING");
    public static final Set<String> VALID_COMPLETE_STATUSES = Set.of("NOT_DISPATCHED", "USAGE_VERIFIED", "BILLING_UNKNOWN");

    private final ConversationMapper conversations;
    private final AgentExecutionMapper executions;
    private final AgentModelDispatchMapper dispatches;
    private final DemoPolicy demo;
    private final ExecutionGrantService grants;
    private final Clock clock;
    private final SecureRandom random;
    private final TransactionTemplate transactions;

    public ModelDispatchGuardService(
            ConversationMapper conversations,
            AgentExecutionMapper executions,
            AgentModelDispatchMapper dispatches,
            DemoPolicy demo,
            ExecutionGrantService grants,
            Clock clock,
            SecureRandom random,
            PlatformTransactionManager manager
    ) {
        this(conversations, executions, dispatches, demo, grants, clock, random, manager, 5);
    }

    @Autowired
    public ModelDispatchGuardService(
            ConversationMapper conversations,
            AgentExecutionMapper executions,
            AgentModelDispatchMapper dispatches,
            DemoPolicy demo,
            ExecutionGrantService grants,
            Clock clock,
            SecureRandom random,
            PlatformTransactionManager manager,
            @Value("${execution.model-dispatch.tx-timeout-seconds:5}") int txTimeoutSeconds
    ) {
        this.conversations = conversations;
        this.executions = executions;
        this.dispatches = dispatches;
        this.demo = demo;
        this.grants = grants;
        this.clock = clock;
        this.random = random;
        this.transactions = new TransactionTemplate(manager);
        this.transactions.setPropagationBehavior(TransactionDefinition.PROPAGATION_REQUIRES_NEW);
        this.transactions.setIsolationLevel(TransactionDefinition.ISOLATION_REPEATABLE_READ);
        this.transactions.setTimeout(Math.max(1, txTimeoutSeconds));
    }

    /**
     * 认领一次逻辑模型调用额度（初始状态 NOT_DISPATCHED，未进入 HTTP 传输层）。
     */
    public ClaimView claim(AuthorizedExecution scope, String rawGrant, String stage, Integer requestedCallSeq) {
        if (stage == null || !VALID_STAGES.contains(stage)) {
            throw new BusinessException(ErrorCode.PARAM_INVALID);
        }
        boolean embedding = "EMBEDDING".equals(stage);
        if (requestedCallSeq != null && (embedding ? requestedCallSeq != 0
                : requestedCallSeq < 1 || requestedCallSeq > ExecutionConfig.MAX_MODEL_CALLS)) {
            throw new BusinessException(ErrorCode.PARAM_INVALID);
        }
        ClaimView result = inTx(scope, () -> {
            // 持有 agent_execution 行锁后单次读取该执行全部派发记录（最多 6 条 Chat 和 1 条 Embedding），减少锁持有时间与往返开销。
            var rows = dispatches.findByExecution(scope.executionId());
            // 只要该执行已有在途 HTTP 派发（DISPATCHED）或费用未知（BILLING_UNKNOWN），禁止继续认领新额度。
            boolean blocked = rows.stream().anyMatch(r ->
                    "DISPATCHED".equals(r.dispatchStatus()) || "BILLING_UNKNOWN".equals(r.dispatchStatus()));
            if (blocked) {
                throw new BusinessException(ErrorCode.EXECUTION_SCOPE_DENIED);
            }
            int limit = resolveLimit(scope, embedding);
            int count = (int) rows.stream().filter(r -> "EMBEDDING".equals(r.stage()) == embedding).count();
            int targetSeq;
            if (embedding) {
                if (count != 0) throw new BusinessException(ErrorCode.EXECUTION_ALREADY_EXISTS);
                targetSeq = 0;
            } else if (requestedCallSeq != null) {
                if (requestedCallSeq > limit) {
                    throw new BusinessException(ErrorCode.EXECUTION_SCOPE_DENIED);
                }
                if (rows.stream().anyMatch(r -> requestedCallSeq.equals(r.callSeq()))) {
                    throw new BusinessException(ErrorCode.EXECUTION_ALREADY_EXISTS);
                }
                if (count >= limit) {
                    throw new BusinessException(ErrorCode.EXECUTION_SCOPE_DENIED);
                }
                targetSeq = requestedCallSeq;
            } else {
                int last = rows.stream().mapToInt(r -> r.callSeq() == null ? 0 : r.callSeq()).max().orElse(0);
                targetSeq = Math.max(last, count) + 1;
                if (targetSeq > limit) {
                    throw new BusinessException(ErrorCode.EXECUTION_SCOPE_DENIED);
                }
            }
            String claimToken = nextClaimToken();
            Instant now = acceptanceTime(scope).truncatedTo(ChronoUnit.MILLIS);
            if (dispatches.insertClaim(scope.executionId(), targetSeq, stage, claimToken, now) != 1) {
                throw unavailable();
            }
            int remaining = Math.max(0, limit - (count + 1));
            return new ClaimView(
                    scope.executionId().toString(), targetSeq, claimToken, stage,
                    "NOT_DISPATCHED", false, null, false, false, limit, remaining
            );
        });
        recheckGrant(scope, rawGrant);
        return result;
    }

    /**
     * 预检通过后、进入 HTTP 传输层前将已认领记录推进为 DISPATCHED。
     * 注意：进入 HTTP 传输层不代表供应商已接收请求，更不代表已扣款。
     */
    public DispatchView markDispatched(AuthorizedExecution scope, String rawGrant, int callSeq, String claimToken) {
        validateCallKey(callSeq, claimToken);
        Optional<DispatchView> result = inTx(scope, () -> {
            recheckGrant(scope, rawGrant);
            var rows = dispatches.findByExecution(scope.executionId());
            var row = rows.stream().filter(r -> Integer.valueOf(callSeq).equals(r.callSeq())).findFirst().orElse(null);
            if (row == null || !claimToken.equals(row.claimToken())) {
                throw new BusinessException(ErrorCode.EXECUTION_SCOPE_DENIED);
            }
            if ("SUPPRESSED".equals(row.dispatchStatus())) {
                return Optional.empty();
            }
            if (!"NOT_DISPATCHED".equals(row.dispatchStatus())) {
                throw new BusinessException(ErrorCode.EXECUTION_ALREADY_EXISTS);
            }
            boolean blocked = rows.stream().anyMatch(r ->
                    "DISPATCHED".equals(r.dispatchStatus()) || "BILLING_UNKNOWN".equals(r.dispatchStatus()));
            int limit = resolveLimit(scope, callSeq == 0);
            if (blocked) {
                // 兼容迁移前已并存的在途记录和待派发认领，正常返回才能提交抑制状态。
                suppress(row, acceptanceTime(scope).truncatedTo(ChronoUnit.MILLIS));
                return Optional.empty();
            }
            int lastTransport = rows.stream()
                    .map(AgentModelDispatchMapper.DispatchRow::transportDispatchSeq)
                    .filter(v -> v != null)
                    .mapToInt(Integer::intValue)
                    .max()
                    .orElse(0);
            int nextTransportSeq = callSeq == 0 ? 0 : lastTransport + 1;
            if (nextTransportSeq > limit) {
                throw new BusinessException(ErrorCode.EXECUTION_SCOPE_DENIED);
            }
            Instant now = acceptanceTime(scope).truncatedTo(ChronoUnit.MILLIS);
            // 同一执行锁和事务内先封存其他认领，任意一行更新失败均回滚。
            for (var other : rows) {
                if (other.callSeq() != callSeq && "NOT_DISPATCHED".equals(other.dispatchStatus())) {
                    suppress(other, now);
                }
            }
            if (dispatches.markDispatched(scope.executionId(), callSeq, claimToken, nextTransportSeq, now) != 1) {
                throw unavailable();
            }
            return Optional.of(new DispatchView(
                    scope.executionId().toString(), callSeq, nextTransportSeq,
                    "DISPATCHED", true, false, false
            ));
        });
        // TransactionTemplate 已提交。通过现有 MVC 异常映射返回竞争拒绝。
        var lease = result.orElseThrow(() -> new BusinessException(ErrorCode.EXECUTION_SCOPE_DENIED));
        recheckGrant(scope, rawGrant);
        return lease;
    }

    private void suppress(AgentModelDispatchMapper.DispatchRow row, Instant now) {
        if (dispatches.suppress(row.executionId(), row.callSeq(), row.claimToken(), now) != 1) {
            throw unavailable();
        }
    }

    /**
     * 记录本次逻辑调用终态：USAGE_VERIFIED、BILLING_UNKNOWN 或 NOT_DISPATCHED（预检失败备注）。
     */
    public CompleteView complete(
            AuthorizedExecution scope,
            String rawGrant,
            int callSeq,
            String claimToken,
            String dispatchStatus,
            Integer promptTokens,
            Integer completionTokens,
            String errorCode
    ) {
        validateCallKey(callSeq, claimToken);
        if (dispatchStatus == null || !VALID_COMPLETE_STATUSES.contains(dispatchStatus)) {
            throw new BusinessException(ErrorCode.PARAM_INVALID);
        }
        if (promptTokens != null && promptTokens < 0 || completionTokens != null && completionTokens < 0) {
            throw new BusinessException(ErrorCode.PARAM_INVALID);
        }
        if (errorCode != null && (errorCode.isEmpty() || errorCode.length() > 64 || !errorCode.matches("[A-Za-z0-9_.:-]+"))) {
            throw new BusinessException(ErrorCode.PARAM_INVALID);
        }
        if ("USAGE_VERIFIED".equals(dispatchStatus) && (promptTokens == null || completionTokens == null)) {
            throw new BusinessException(ErrorCode.PARAM_INVALID);
        }
        // Embedding 的 total_tokens 映射到 prompt_tokens，不新增计费字段。
        if (callSeq == 0 && ((promptTokens != null && promptTokens > 8192)
                || (completionTokens != null && completionTokens != 0))) {
            throw new BusinessException(ErrorCode.PARAM_INVALID);
        }
        CompleteView result = inTx(scope, () -> {
            if (callSeq == 0) resolveLimit(scope, true);
            var row = dispatches.lockBySeq(scope.executionId(), callSeq);
            if (row == null || !claimToken.equals(row.claimToken())) {
                throw new BusinessException(ErrorCode.EXECUTION_SCOPE_DENIED);
            }
            Instant now = acceptanceTime(scope).truncatedTo(ChronoUnit.MILLIS);
            if ("USAGE_VERIFIED".equals(dispatchStatus)) {
                if (!"DISPATCHED".equals(row.dispatchStatus())) {
                    throw new BusinessException(ErrorCode.EXECUTION_ALREADY_EXISTS);
                }
                if (dispatches.markUsageVerified(scope.executionId(), callSeq, claimToken, promptTokens, completionTokens, now) != 1) {
                    throw unavailable();
                }
                return new CompleteView(scope.executionId().toString(), callSeq, "USAGE_VERIFIED", true, row.transportDispatchSeq(), true, false);
            }
            if ("BILLING_UNKNOWN".equals(dispatchStatus)) {
                if (!"DISPATCHED".equals(row.dispatchStatus())) {
                    throw new BusinessException(ErrorCode.EXECUTION_ALREADY_EXISTS);
                }
                if (dispatches.markBillingUnknown(scope.executionId(), callSeq, claimToken, promptTokens, completionTokens, errorCode, now) != 1) {
                    throw unavailable();
                }
                return new CompleteView(scope.executionId().toString(), callSeq, "BILLING_UNKNOWN", true, row.transportDispatchSeq(), false, true);
            }
            if (!"NOT_DISPATCHED".equals(row.dispatchStatus())) {
                throw new BusinessException(ErrorCode.EXECUTION_ALREADY_EXISTS);
            }
            if (dispatches.markNotDispatchedError(scope.executionId(), callSeq, claimToken, errorCode, now) != 1) {
                throw unavailable();
            }
            return new CompleteView(scope.executionId().toString(), callSeq, "NOT_DISPATCHED", false, null, false, false);
        });
        recheckGrant(scope, rawGrant);
        return result;
    }

    private int resolveLimit(AuthorizedExecution scope, boolean embedding) {
        var limits = demo.limits(scope.identity().merchantId(), scope.identity().userId(), scope.executionId());
        if (embedding) {
            if (limits == null) throw new BusinessException(ErrorCode.EXECUTION_SCOPE_DENIED);
            return 1;
        }
        if (limits != null) {
            return Math.min(ExecutionConfig.MAX_MODEL_CALLS, limits.chats());
        }
        return ExecutionConfig.MAX_MODEL_CALLS;
    }

    private <T> T inTx(AuthorizedExecution scope, Supplier<T> action) {
        try {
            return transactions.execute(status -> {
                lockActive(scope);
                return action.get();
            });
        } catch (DuplicateKeyException duplicate) {
            throw new BusinessException(ErrorCode.EXECUTION_ALREADY_EXISTS);
        } catch (BusinessException business) {
            throw business;
        } catch (DataAccessException | TransactionException failure) {
            throw unavailable();
        }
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
        if (!now.isBefore(scope.deadlineAt())) {
            throw new BusinessException(ErrorCode.EXECUTION_GRANT_INVALID);
        }
        return now;
    }

    private void recheckGrant(AuthorizedExecution scope, String rawGrant) {
        var verified = grants.verifyModelDispatch(rawGrant, scope.requestId());
        if (!scope.equals(verified)) {
            throw new BusinessException(ErrorCode.EXECUTION_SCOPE_DENIED);
        }
        acceptanceTime(scope);
    }

    private String nextClaimToken() {
        byte[] bytes = new byte[16];
        random.nextBytes(bytes);
        return HexFormat.of().formatHex(bytes);
    }

    private static void validateCallKey(int callSeq, String claimToken) {
        if (callSeq < 0 || callSeq > ExecutionConfig.MAX_MODEL_CALLS
                || claimToken == null || !claimToken.matches("[0-9a-f]{32}")) {
            throw new BusinessException(ErrorCode.PARAM_INVALID);
        }
    }

    private static BusinessException unavailable() {
        return new BusinessException(ErrorCode.DATA_SERVICE_UNAVAILABLE);
    }

    public record ClaimView(
            String execution_id,
            int call_seq,
            String claim_token,
            String stage,
            String dispatch_status,
            boolean transport_dispatched,
            Integer transport_dispatch_seq,
            boolean usage_verified,
            boolean billing_unknown,
            int limit,
            int remaining_calls
    ) { }

    public record DispatchView(
            String execution_id,
            int call_seq,
            int transport_dispatch_seq,
            String dispatch_status,
            boolean transport_dispatched,
            boolean usage_verified,
            boolean billing_unknown
    ) { }

    public record CompleteView(
            String execution_id,
            int call_seq,
            String dispatch_status,
            boolean transport_dispatched,
            Integer transport_dispatch_seq,
            boolean usage_verified,
            boolean billing_unknown
    ) { }
}
