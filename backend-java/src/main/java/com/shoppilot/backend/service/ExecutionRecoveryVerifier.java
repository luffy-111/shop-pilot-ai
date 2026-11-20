package com.shoppilot.backend.service;

import com.shoppilot.backend.common.exception.BusinessException;
import com.shoppilot.backend.common.exception.ErrorCode;
import com.shoppilot.backend.entity.AgentExecution;
import com.shoppilot.backend.entity.Conversation;
import com.shoppilot.backend.mapper.AgentExecutionMapper;
import com.shoppilot.backend.mapper.ConversationMapper;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.TransactionDefinition;
import org.springframework.transaction.support.TransactionTemplate;

import java.time.Clock;
import java.util.Objects;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.regex.Pattern;

/** 仅证明当前数据库恢复资格，不推断重启前事务的提交或回滚结果。 */
final class ExecutionRecoveryVerifier {
    enum Outcome { ELIGIBLE, NOT_APPLICABLE, UNKNOWN }
    record Verification(Outcome outcome, Eligibility eligibility) {
        Verification {
            if (outcome == null || (outcome == Outcome.ELIGIBLE) != (eligibility != null)) {
                throw new IllegalArgumentException("Invalid recovery verification");
            }
        }
    }

    /** 只能由成功完成的锁定核实产生，不保留执行结果、登录态或原事务证据。 */
    static final class Eligibility {
        private final AgentExecutionMapper.Candidate candidate;
        private final String requestId;
        private final AtomicBoolean claimed = new AtomicBoolean();
        private Eligibility(AgentExecutionMapper.Candidate candidate, String requestId) {
            this.candidate = candidate; this.requestId = requestId;
        }
        AgentExecutionMapper.Candidate candidate() { return candidate; }
        boolean claim() { return claimed.compareAndSet(false, true); }
        boolean matches(Conversation conversation, AgentExecution row) {
            return candidate.conversationId().equals(conversation.getId()) && sameIdentity(candidate, row)
                    && requestId.equals(row.getRequestId()) && candidate.deadlineAt().equals(row.getDeadlineAt());
        }
    }

    static final class QualificationUncertainException extends BusinessException {
        private static final long serialVersionUID = 1L;
        QualificationUncertainException() { super(ErrorCode.DATA_SERVICE_UNAVAILABLE); }
        Outcome getOutcome() { return Outcome.UNKNOWN; }
    }

    private static final Pattern REQUEST_ID = Pattern.compile("[0-9a-fA-F]{8}-[0-9a-fA-F]{4}-[0-9a-fA-F]{4}-[0-9a-fA-F]{4}-[0-9a-fA-F]{12}");
    private final ConversationMapper conversations;
    private final AgentExecutionMapper executions;
    private final Clock clock;
    private final TransactionTemplate checks;

    ExecutionRecoveryVerifier(ConversationMapper conversations, AgentExecutionMapper executions, Clock clock,
                              PlatformTransactionManager manager) {
        this.conversations = conversations; this.executions = executions; this.clock = clock;
        checks = new TransactionTemplate(manager);
        checks.setPropagationBehavior(TransactionDefinition.PROPAGATION_REQUIRES_NEW);
        checks.setIsolationLevel(TransactionDefinition.ISOLATION_REPEATABLE_READ);
        checks.setTimeout(5);
    }

    Verification verify(AgentExecutionMapper.Candidate candidate) {
        if (candidate == null || !positive(candidate.id()) || !positive(candidate.merchantId()) || !positive(candidate.userId())
                || !positive(candidate.conversationId()) || candidate.deadlineAt() == null) return unknown();
        try {
            // 仅执行锁定 SELECT；不用数据库只读事务标志限制 FOR UPDATE。
            return checks.execute(transaction -> {
                var conversation = conversations.lockOwned(candidate.merchantId(), candidate.userId(), candidate.conversationId());
                if (conversation == null) return notApplicable();
                if (!candidate.conversationId().equals(conversation.getId())) return unknown();
                var row = executions.lockOwned(candidate.merchantId(), candidate.userId(), candidate.conversationId(), candidate.id());
                if (row == null) return notApplicable();
                if (!sameIdentity(candidate, row)) return unknown();
                if (!"CHAT_API".equals(row.getExecutionSource()) || !"RUNNING".equals(row.getStatus())) return notApplicable();
                if (!candidate.deadlineAt().equals(row.getDeadlineAt()) || row.getRequestId() == null
                        || !REQUEST_ID.matcher(row.getRequestId()).matches()) return unknown();
                if (row.getDeadlineAt().isAfter(clock.instant())) return notApplicable();
                return new Verification(Outcome.ELIGIBLE, new Eligibility(candidate, row.getRequestId()));
            });
        } catch (RuntimeException exception) {
            // 核实事务的连接、锁等待和提交清理失败均不交付资格凭据。
            return unknown();
        }
    }

    private static boolean positive(Long value) { return value != null && value > 0; }
    private static boolean sameIdentity(AgentExecutionMapper.Candidate candidate, AgentExecution row) {
        return Objects.equals(candidate.id(), row.getId()) && Objects.equals(candidate.merchantId(), row.getMerchantId())
                && Objects.equals(candidate.userId(), row.getUserId()) && Objects.equals(candidate.conversationId(), row.getConversationId());
    }
    private static Verification unknown() { return new Verification(Outcome.UNKNOWN, null); }
    private static Verification notApplicable() { return new Verification(Outcome.NOT_APPLICABLE, null); }
}
