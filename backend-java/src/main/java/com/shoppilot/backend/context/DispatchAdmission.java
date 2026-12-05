package com.shoppilot.backend.context;

import com.shoppilot.backend.common.exception.BusinessException;
import com.shoppilot.backend.common.exception.ErrorCode;
import com.shoppilot.backend.mapper.AgentExecutionMapper;
import com.shoppilot.backend.mapper.ConversationMapper;
import com.shoppilot.backend.mapper.TurnContextMapper;
import com.shoppilot.backend.mapper.TurnContextMapper.BindingRow;
import com.shoppilot.backend.mapper.TurnContextMapper.Scope;
import java.security.MessageDigest;
import java.time.Clock;
import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicReference;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.TransactionDefinition;
import org.springframework.transaction.support.TransactionTemplate;

/** 仅持久化起送许可，不启动网络请求。调用方负责本轮 Grant 和当时的接地、参数及来源校验。 */
public final class DispatchAdmission {
    public enum Capability { SALES_SUMMARY, KNOWLEDGE }

    public record Permit(UUID attemptId, Capability capability, Instant authorizedAt) { }

    /** 锁内重新核对当前原文、时间锚及可信来源。回调只做有界本地或数据库操作。 */
    @FunctionalInterface
    public interface VerifyCurrentPlan {
        void verify(BindingRow binding);
    }

    private final ConversationMapper conversations;
    private final AgentExecutionMapper executions;
    private final TurnContextMapper context;
    private final Clock clock;
    private final TransactionTemplate transactions;

    public DispatchAdmission(ConversationMapper conversations, AgentExecutionMapper executions, TurnContextMapper context,
                             Clock clock, PlatformTransactionManager manager) {
        this.conversations = conversations;
        this.executions = executions;
        this.context = context;
        this.clock = clock;
        transactions = new TransactionTemplate(manager);
        transactions.setPropagationBehavior(TransactionDefinition.PROPAGATION_REQUIRES_NEW);
        transactions.setIsolationLevel(TransactionDefinition.ISOLATION_REPEATABLE_READ);
        transactions.setTimeout(5);
    }

    public Permit authorize(Scope scope, long executionId, String requestId, Capability capability, byte[] digest,
                            VerifyCurrentPlan plan) {
        if (digest == null || digest.length != 32 || plan == null) throw denied();
        var expectedDigest = digest.clone();
        return authorize(scope, executionId, requestId, capability, binding -> {
            plan.verify(binding);
            return expectedDigest;
        });
    }

    public Permit authorize(Scope scope, long executionId, String requestId, Capability capability,
                            java.util.function.Function<BindingRow, byte[]> plan) {
        if (capability == null || plan == null || requestId == null) throw denied();
        record Committed(Permit permit, byte[] digest) { }
        var completed = new AtomicReference<Committed>();
        try {
            return transactions.execute(status -> {
                var binding = lockActive(scope, executionId, requestId, capability);
                if (binding.dispatchAttemptId() != null) throw denied();
                byte[] digest = plan.apply(binding);
                if (digest == null || digest.length != 32) throw denied();
                Instant now = clock.instant().truncatedTo(ChronoUnit.MILLIS);
                var permit = new Permit(UUID.randomUUID(), capability, now);
                // 接受时刻复核在来源检查之后。一个执行至多认可一个起送尝试。
                requireLive(scope, executionId, requestId);
                if (context.markDispatch(scope, executionId, capability.name(), permit.attemptId().toString(),
                        digest, now) != 1) throw denied();
                completed.set(new Committed(permit, digest.clone()));
                return permit;
            });
        } catch (RuntimeException failure) {
            var write = completed.get();
            if (write == null) throw failure;
            var expected = write.permit();
            try {
                return transactions.execute(status -> {
                    var row = lockActive(scope, executionId, requestId, capability);
                    if (!expected.attemptId().toString().equals(row.dispatchAttemptId())
                            || !expected.capability().name().equals(row.dispatchCapability())
                            || !expected.authorizedAt().equals(row.dispatchAuthorizedAt())
                            || row.dispatchDigest() == null || !MessageDigest.isEqual(write.digest(), row.dispatchDigest())
                            || !MessageDigest.isEqual(write.digest(), plan.apply(row))) {
                        throw denied();
                    }
                    requireLive(scope, executionId, requestId);
                    return expected;
                });
            } catch (RuntimeException unconfirmed) {
                // 无论原事务是否提交，当前调用均没有可交付的许可。
                throw new BusinessException(ErrorCode.DATA_SERVICE_UNAVAILABLE);
            }
        }
    }

    private BindingRow lockActive(Scope scope, long executionId, String requestId, Capability capability) {
        if (conversations.lockOwned(scope.merchantId(), scope.userId(), scope.conversationId()) == null) throw denied();
        requireLive(scope, executionId, requestId);
        var binding = context.lockBinding(scope, executionId);
        if (binding == null || "ABANDON".equals(binding.action())) throw denied();
        if ("ANSWER".equals(binding.action())) {
            if (capability != Capability.SALES_SUMMARY || binding.clarificationId() == null || binding.claimVersion() == null) {
                throw denied();
            }
            var clarification = context.lockClarification(scope, binding.clarificationId());
            if (clarification == null || !"CLAIMED".equals(clarification.status())
                    || clarification.version() != binding.claimVersion()
                    || !Long.valueOf(executionId).equals(clarification.claimedByExecutionId())) throw denied();
        }
        return binding;
    }

    private void requireLive(Scope scope, long executionId, String requestId) {
        var row = executions.lockOwned(scope.merchantId(), scope.userId(), scope.conversationId(), executionId);
        if (row == null || !"CHAT_API".equals(row.getExecutionSource()) || !"RUNNING".equals(row.getStatus())
                || !requestId.equals(row.getRequestId()) || row.getDeadlineAt() == null
                || !clock.instant().isBefore(row.getDeadlineAt())) throw denied();
    }

    private static BusinessException denied() {
        return new BusinessException(ErrorCode.EXECUTION_SCOPE_DENIED);
    }
}
