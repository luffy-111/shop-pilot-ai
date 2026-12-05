package com.shoppilot.backend.service;

import com.shoppilot.backend.entity.AgentExecution;
import com.shoppilot.backend.entity.ChatMessage;
import com.shoppilot.backend.common.exception.ErrorCode;
import com.shoppilot.backend.mapper.AgentExecutionMapper;
import com.shoppilot.backend.mapper.ChatMessageMapper;
import com.shoppilot.backend.mapper.ConversationMapper;
import com.shoppilot.backend.mapper.TurnContextMapper.BindingRow;
import com.shoppilot.backend.mapper.TurnContextMapper.Scope;
import com.shoppilot.backend.mapper.TurnContextMapper.Snapshot;
import com.shoppilot.backend.context.TurnContextService;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.TransactionDefinition;
import org.springframework.transaction.support.TransactionTemplate;
import tools.jackson.databind.json.JsonMapper;

import java.time.Instant;
import java.util.Arrays;
import java.util.Objects;

import static com.shoppilot.backend.service.AgentExecutionService.CommitOutcome.*;

/** 仅核实已经完成写入准备的 Finish；不探测写入、不重试，也不操作 Grant。 */
final class FinishCommitVerifier {
    private final ConversationMapper conversations;
    private final AgentExecutionMapper executions;
    private final ChatMessageMapper messages;
    private final JsonMapper json;
    private final TransactionTemplate checks;

    FinishCommitVerifier(ConversationMapper conversations, AgentExecutionMapper executions, ChatMessageMapper messages,
            JsonMapper json, PlatformTransactionManager manager) {
        this.conversations = conversations; this.executions = executions; this.messages = messages; this.json = json;
        checks = new TransactionTemplate(manager);
        checks.setPropagationBehavior(TransactionDefinition.PROPAGATION_REQUIRES_NEW);
        checks.setIsolationLevel(TransactionDefinition.ISOLATION_REPEATABLE_READ);
        checks.setTimeout(5);
    }

    /** 只在原回调正常返回后使用；取得锁之前，RUNNING 或缺消息都不能证明原事务回滚。 */
    Verification verify(Evidence evidence) {
        return verify(evidence, false, null, null, null);
    }

    /** Recovery 只核实真实捕获的超时转换；序号必须在同一锁定事务内保持原值。 */
    Verification verifyRecovery(Evidence evidence) {
        if (!validRecoveryEvidence(evidence)) return unknown();
        return verify(evidence, true, null, null, null);
    }

    record TurnEvidence(Evidence execution, BindingRow binding, ChatMessage user, Snapshot snapshot) {
        @Override public String toString() { return "TurnCommitEvidence[内容已脱敏]"; }
    }

    Verification verifyTurn(TurnEvidence proof, TurnContextService turns, Instant now) {
        if (proof == null || proof.snapshot() == null || proof.binding() == null || proof.user() == null) return unknown();
        return verify(proof.execution(), false, proof, turns, now);
    }

    private Verification verify(Evidence evidence, boolean recovery, TurnEvidence proof, TurnContextService turns, Instant now) {
        if (evidence == null || evidence.before().requestId() == null || !"CHAT_API".equals(evidence.before().source())
                || evidence.sequence() == null || evidence.sequence() <= 0) return unknown();
        try {
            return checks.execute(transaction -> {
                var key = evidence.before();
                var conversation = conversations.lockOwned(key.merchantId(), key.userId(), key.conversationId());
                if (conversation == null || !Objects.equals(conversation.getId(), key.conversationId())) return unknown();
                var row = executions.lockOwned(key.merchantId(), key.userId(), key.conversationId(), key.executionId());
                if (row == null || !key.sameIdentity(row)) return unknown();
                var scope = proof == null ? null : new Scope(key.merchantId(), key.userId(), key.conversationId());
                var binding = proof == null ? null : turns.lockBinding(scope, key.executionId());
                var user = proof == null ? null : messages.lockRole(key.merchantId(), key.conversationId(), key.executionId(), "USER");
                if (proof != null && (!sameBinding(proof.binding(), binding) || !sameMessage(proof.user(), user)
                        || !Objects.equals(proof.user().id(), user.id()))) return unknown();
                // 三次均为锁定的当前读；不使用原事务的快照或普通 SELECT 判定回滚。
                var assistant = messages.lockRole(key.merchantId(), key.conversationId(), key.executionId(), "ASSISTANT");
                Long next = conversation.getNextMessageSeq();
                if (next == null || next <= 0 || !validMessage(key, assistant, next)
                        || (recovery && !next.equals(evidence.sequence()))) return unknown();
                boolean changed = "RUNNING".equals(key.status());
                boolean messageMatches = !changed || (evidence.message() == null ? assistant == null : sameMessage(evidence.message(), assistant));
                long requiredNext = evidence.sequence() + (evidence.message() == null ? 0 : 1);
                if (evidence.after().matches(row, json) && messageMatches && next >= requiredNext) {
                    if (proof != null) {
                        if (!Objects.equals(evidence.message().id(), assistant.id())
                                || !turns.provesSnapshot(scope, row, user, assistant, proof.snapshot(), now)) return unknown();
                        turns.projection(scope, key.executionId(), key.requestId(), user.content());
                    }
                    return new Verification(COMMITTED, row);
                }
                if (changed && key.matches(row, json) && assistant == null && next.equals(evidence.sequence())) {
                    if (proof != null && (binding.resultKind() != null || !turns.lacksSnapshot(scope, key.executionId()))) return unknown();
                    return new Verification(ROLLED_BACK, null);
                }
                return unknown();
            });
        } catch (RuntimeException exception) {
            // 连接、锁等待或核实事务本身的提交/清理仍有疑问时，不把异常链当作回滚证明。
            return unknown();
        }
    }

    private boolean sameBinding(BindingRow expected, BindingRow actual) {
        return actual != null && expected.executionId() == actual.executionId()
                && expected.userMessageId() == actual.userMessageId() && expected.userSeq() == actual.userSeq()
                && "TURN".equals(expected.action()) && expected.action().equals(actual.action())
                && actual.clarificationId() == null && actual.submittedVersion() == null && actual.claimVersion() == null
                && Objects.equals(expected.turnTimeAnchor(), actual.turnTimeAnchor())
                && Arrays.equals(expected.requestFingerprint(), actual.requestFingerprint())
                && sameJson(expected.historyProjection(), actual.historyProjection(), json)
                && Arrays.equals(expected.projectionDigest(), actual.projectionDigest())
                && Objects.equals(expected.dispatchCapability(), actual.dispatchCapability())
                && Objects.equals(expected.dispatchAttemptId(), actual.dispatchAttemptId())
                && Arrays.equals(expected.dispatchDigest(), actual.dispatchDigest())
                && Objects.equals(expected.dispatchAuthorizedAt(), actual.dispatchAuthorizedAt());
    }

    private static boolean validRecoveryEvidence(Evidence evidence) {
        if (evidence == null || evidence.before() == null || evidence.after() == null || evidence.message() != null
                || evidence.sequence() == null || evidence.sequence() <= 0) return false;
        var before = evidence.before(); var after = evidence.after();
        if (!"RUNNING".equals(before.status()) || !"CHAT_API".equals(before.source()) || before.requestId() == null
                || before.finishedAt() != null || before.startedAt() == null || before.deadlineAt() == null
                || after.finishedAt() == null || after.finishedAt().isBefore(before.deadlineAt())) return false;
        // 仅允许 Recovery 定义的终态字段变化，其余必须保持原事务写入前快照。
        var expected = new State(before.merchantId(), before.userId(), before.conversationId(), before.executionId(),
                before.requestId(), before.source(), "INTERRUPTED", before.startedAt(), before.deadlineAt(), after.finishedAt(), null,
                before.modelProvider(), before.modelName(), before.promptTokens(), before.completionTokens(), before.modelUsage(),
                before.toolCalls(), before.resolvedContext(), "AGENT_TIMEOUT", ErrorCode.AGENT_TIMEOUT.getMessage());
        return expected.equals(after);
    }

    private boolean sameMessage(ChatMessage expected, ChatMessage actual) {
        return actual != null && Objects.equals(expected.merchantId(), actual.merchantId())
                && Objects.equals(expected.conversationId(), actual.conversationId()) && Objects.equals(expected.executionId(), actual.executionId())
                && Objects.equals(expected.seqNo(), actual.seqNo()) && Objects.equals(expected.role(), actual.role())
                && Objects.equals(expected.status(), actual.status()) && Objects.equals(expected.content(), actual.content())
                && sameJson(expected.sourcesJson(), actual.sourcesJson(), json);
    }

    private static boolean validMessage(State key, ChatMessage message, long next) {
        return message == null || (Objects.equals(key.merchantId(), message.merchantId())
                && Objects.equals(key.conversationId(), message.conversationId()) && Objects.equals(key.executionId(), message.executionId())
                && "ASSISTANT".equals(message.role()) && message.seqNo() != null && message.seqNo() > 0 && message.seqNo() < next);
    }

    private static boolean sameJson(String expected, String actual, JsonMapper json) {
        if (expected == null || actual == null) return expected == null && actual == null;
        return json.readTree(expected).equals(json.readTree(actual));
    }
    private static Verification unknown() { return new Verification(UNKNOWN, null); }
    record Verification(AgentExecutionService.CommitOutcome outcome, AgentExecution execution) { }

    /** 每次调用独占，不建立全局注册表，不向异常或日志附加正文及数据库原始异常。 */
    static final class Pending {
        private State before;
        private Long sequence;
        private ChatMessage message;
        void begin(AgentExecution row, Long sequence) { this.before = State.capture(row); this.sequence = sequence; }
        void message(ChatMessage message) { this.message = message; }
        ChatMessage writtenMessage() { return message; }
        Evidence complete(AgentExecution row) { return new Evidence(before, State.capture(row), sequence, message); }
    }
    record Evidence(State before, State after, Long sequence, ChatMessage message) {
        @Override public String toString() { return "FinishCommitEvidence[内容已脱敏]"; }
    }

    /** 私有不可变值快照，避免同一持久化对象更新后丢失写入前状态。 */
    record State(Long merchantId, Long userId, Long conversationId, Long executionId, String requestId, String source,
                 String status, Instant startedAt, Instant deadlineAt, Instant finishedAt, Long durationMs,
                 String modelProvider, String modelName, Long promptTokens, Long completionTokens, String modelUsage,
                 String toolCalls, String resolvedContext, String errorCode, String errorMessage) {
        static State capture(AgentExecution row) {
            return new State(row.getMerchantId(), row.getUserId(), row.getConversationId(), row.getId(), row.getRequestId(), row.getExecutionSource(),
                    row.getStatus(), row.getStartedAt(), row.getDeadlineAt(), row.getFinishedAt(), row.getDurationMs(),
                    row.getModelProvider(), row.getModelName(), row.getPromptTokens(), row.getCompletionTokens(), row.getModelUsage(),
                    row.getToolCalls(), row.getResolvedContext(), row.getErrorCode(), row.getErrorMessage());
        }
        boolean sameIdentity(AgentExecution row) {
            return Objects.equals(merchantId, row.getMerchantId()) && Objects.equals(userId, row.getUserId())
                    && Objects.equals(conversationId, row.getConversationId()) && Objects.equals(executionId, row.getId())
                    && Objects.equals(requestId, row.getRequestId()) && "CHAT_API".equals(row.getExecutionSource());
        }
        boolean matches(AgentExecution row, JsonMapper json) {
            return sameIdentity(row) && Objects.equals(source, row.getExecutionSource()) && Objects.equals(status, row.getStatus())
                    && Objects.equals(startedAt, row.getStartedAt()) && Objects.equals(deadlineAt, row.getDeadlineAt())
                    && Objects.equals(finishedAt, row.getFinishedAt()) && Objects.equals(durationMs, row.getDurationMs())
                    && Objects.equals(modelProvider, row.getModelProvider()) && Objects.equals(modelName, row.getModelName())
                    && Objects.equals(promptTokens, row.getPromptTokens()) && Objects.equals(completionTokens, row.getCompletionTokens())
                    && sameJson(modelUsage, row.getModelUsage(), json) && sameJson(toolCalls, row.getToolCalls(), json)
                    && sameJson(resolvedContext, row.getResolvedContext(), json) && Objects.equals(errorCode, row.getErrorCode())
                    && Objects.equals(errorMessage, row.getErrorMessage());
        }
        @Override public String toString() { return "FinishCommitState[executionId=" + executionId + ", status=" + status + "]"; }
    }
}
