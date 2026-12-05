package com.shoppilot.backend.service;

import com.shoppilot.backend.common.auth.ExecutionIdentity;
import com.shoppilot.backend.common.auth.LoginPrincipal;
import com.shoppilot.backend.common.exception.ErrorCode;
import com.shoppilot.backend.dto.FinishExecutionCommand;
import com.shoppilot.backend.context.TurnContextService;
import com.shoppilot.backend.entity.AgentExecution;
import com.shoppilot.backend.entity.ChatMessage;
import com.shoppilot.backend.entity.Conversation;
import com.shoppilot.backend.entity.SysUser;
import com.shoppilot.backend.mapper.AgentExecutionMapper;
import com.shoppilot.backend.mapper.ChatMessageMapper;
import com.shoppilot.backend.mapper.ConversationMapper;
import com.shoppilot.backend.mapper.TurnContextMapper.BindingRow;
import com.shoppilot.backend.mapper.TurnContextMapper.Scope;
import com.shoppilot.backend.mapper.TurnContextMapper.Snapshot;
import com.shoppilot.backend.vo.UserView;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.beans.BeanUtils;
import org.springframework.dao.CannotAcquireLockException;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.TransactionDefinition;
import org.springframework.transaction.TransactionSystemException;
import org.springframework.transaction.support.SimpleTransactionStatus;
import tools.jackson.databind.json.JsonMapper;

import java.time.Clock;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.concurrent.atomic.AtomicInteger;

import static com.shoppilot.backend.service.AgentExecutionService.CommitOutcome.*;
import static org.assertj.core.api.Assertions.*;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

class FinishCommitVerifierTests {
    private static final Instant NOW = Instant.parse("2026-11-13T02:00:05.123Z");
    private static final String REQUEST_ID = "abcdefab-abcd-abcd-abcd-abcdefabcdef";
    private static final JsonMapper JSON = JsonMapper.builder().build();
    private final ConversationMapper conversations = mock(ConversationMapper.class);
    private final AgentExecutionMapper executions = mock(AgentExecutionMapper.class);
    private final ChatMessageMapper messages = mock(ChatMessageMapper.class);
    private final LoginAuthenticationService authentication = mock(LoginAuthenticationService.class);
    private final ExecutionGrantService grants = mock(ExecutionGrantService.class);
    private final PlatformTransactionManager manager = mock(PlatformTransactionManager.class);
    private final AgentExecution before = row();
    private final AgentExecution after = row();
    private final Conversation conversation = conversation(3);
    private final ChatMessage expectedMessage = message("已验证😀\n", 2L, "PARTIAL");
    private FinishCommitVerifier verifier;
    private FinishCommitVerifier.Evidence evidence;

    @BeforeEach
    void setup() {
        after.setStatus("INTERRUPTED"); after.setFinishedAt(NOW); after.setErrorCode("AGENT_EXECUTION_FAILED");
        after.setErrorMessage("Agent 执行失败");
        var pending = new FinishCommitVerifier.Pending(); pending.begin(before, 2L); pending.message(expectedMessage);
        evidence = pending.complete(after);
        when(manager.getTransaction(any())).thenAnswer(call -> {
            TransactionDefinition definition = call.getArgument(0);
            assertThat(definition.getPropagationBehavior()).isEqualTo(TransactionDefinition.PROPAGATION_REQUIRES_NEW);
            assertThat(definition.getIsolationLevel()).isEqualTo(TransactionDefinition.ISOLATION_REPEATABLE_READ);
            assertThat(definition.isReadOnly()).isFalse(); assertThat(definition.getTimeout()).isEqualTo(5);
            return new SimpleTransactionStatus();
        });
        when(conversations.lockOwned(1L, 101L, 701L)).thenReturn(conversation);
        when(executions.lockOwned(1L, 101L, 701L, 801L)).thenReturn(after);
        when(messages.lockRole(1L, 701L, 801L, "ASSISTANT")).thenReturn(expectedMessage);
        verifier = new FinishCommitVerifier(conversations, executions, messages, JSON, manager);
    }

    @Test
    void committedResultRequiresFreshOrderedLocksAndExactMessageWithoutAnyProbeWrites() {
        var result = verifier.verify(evidence);
        assertThat(result.outcome()).isEqualTo(COMMITTED); assertThat(result.execution()).isSameAs(after);
        var order = inOrder(manager, conversations, executions, messages);
        order.verify(manager).getTransaction(any()); order.verify(conversations).lockOwned(1L, 101L, 701L);
        order.verify(executions).lockOwned(1L, 101L, 701L, 801L); order.verify(messages).lockRole(1L, 701L, 801L, "ASSISTANT");
        order.verify(manager).commit(any()); assertNoProbeWrites();
    }

    @ParameterizedTest
    @ValueSource(strings = {"committed", "rolled-back", "snapshot-missing", "source-invalidated", "unexpected-snapshot"})
    void trustedTurnCommitRequiresCompleteSnapshotAndCurrentSource(String scenario) {
        var scope = new Scope(1L, 101L, 701L);
        var contexts = mock(TurnContextService.class);
        var user = new ChatMessage(8L, 1L, 701L, 801L, 1L, "USER", "昨天的销售额是多少？", "COMPLETE", null, NOW, NOW);
        var assistant = message("已提交正文", 2L, "COMPLETE");
        var binding = new BindingRow(801, "TURN", 8, 1, before.getStartedAt(), new byte[32], "{}",
                new byte[32], null, null, null, "SALES_SUMMARY", "attempt", new byte[32], before.getStartedAt(), null);
        var snapshot = new Snapshot(801, 801, 8, 9, 1, null, null, 1, "p11-context-v1", "paid-at-gross-v1",
                "{}", new byte[32], new byte[32], new byte[32], NOW);
        after.setStatus("SUCCEEDED"); after.setErrorCode(null); after.setErrorMessage(null);
        var pending = new FinishCommitVerifier.Pending(); pending.begin(before, 2L); pending.message(assistant);
        var proof = new FinishCommitVerifier.TurnEvidence(pending.complete(after), binding, user, snapshot);
        when(contexts.lockBinding(scope, 801)).thenReturn(binding);
        when(messages.lockRole(1L, 701L, 801L, "USER")).thenReturn(user);
        when(messages.lockRole(1L, 701L, 801L, "ASSISTANT")).thenReturn(assistant);
        when(contexts.provesSnapshot(scope, after, user, assistant, snapshot, NOW)).thenReturn(!"snapshot-missing".equals(scenario));
        if ("source-invalidated".equals(scenario)) {
            when(contexts.projection(scope, 801, REQUEST_ID, user.content())).thenThrow(new IllegalStateException("source changed"));
        }
        if ("rolled-back".equals(scenario) || "unexpected-snapshot".equals(scenario)) {
            when(executions.lockOwned(1L, 101L, 701L, 801L)).thenReturn(before);
            when(messages.lockRole(1L, 701L, 801L, "ASSISTANT")).thenReturn(null);
            conversation.setNextMessageSeq(2L);
            when(contexts.lacksSnapshot(scope, 801)).thenReturn("rolled-back".equals(scenario));
        }
        var expected = switch (scenario) {
            case "committed" -> COMMITTED;
            case "rolled-back" -> ROLLED_BACK;
            default -> UNKNOWN;
        };
        assertThat(verifier.verifyTurn(proof, contexts, NOW).outcome()).isEqualTo(expected);
        assertNoProbeWrites();
    }

    @ParameterizedTest @ValueSource(booleans = {true, false})
    void referencedKnowledgeSourcesArePartOfCommitConfirmation(boolean same) {
        after.setStatus("SUCCEEDED"); after.setErrorCode(null); after.setErrorMessage(null);
        var sources = "[{\"document_id\":\"25\",\"chunk_id\":\"one\",\"original_filename\":\"policy.md\"}]";
        var planned = new ChatMessage(9L, 1L, 701L, 801L, 2L, "ASSISTANT", "摘录", "COMPLETE", sources, NOW, NOW);
        var observed = same ? planned : new ChatMessage(9L, 1L, 701L, 801L, 2L, "ASSISTANT", "摘录", "COMPLETE",
                sources.replace("policy.md", "other.md"), NOW, NOW);
        var pending = new FinishCommitVerifier.Pending(); pending.begin(before, 2L); pending.message(planned);
        when(messages.lockRole(1L, 701L, 801L, "ASSISTANT")).thenReturn(observed);
        assertThat(verifier.verify(pending.complete(after)).outcome()).isEqualTo(same ? COMMITTED : UNKNOWN);
        assertNoProbeWrites();
    }

    @Test
    void runningOriginalStateWithoutMessageAndWithOriginalSequenceConfirmsRollbackOnlyAfterLocks() {
        when(executions.lockOwned(1L, 101L, 701L, 801L)).thenReturn(before);
        when(messages.lockRole(1L, 701L, 801L, "ASSISTANT")).thenReturn(null); conversation.setNextMessageSeq(2L);
        var result = verifier.verify(evidence);
        assertThat(result.outcome()).isEqualTo(ROLLED_BACK); assertThat(result.execution()).isNull();
        verify(conversations).lockOwned(1L, 101L, 701L); verify(executions).lockOwned(1L, 101L, 701L, 801L);
        assertNoProbeWrites();
    }

    @Test
    void stillHeldOriginalConversationLockMeansUnknownNotRollback() {
        when(conversations.lockOwned(1L, 101L, 701L)).thenThrow(new CannotAcquireLockException("secret-driver-details"));
        assertThat(verifier.verify(evidence).outcome()).isEqualTo(UNKNOWN);
        verifyNoInteractions(executions, messages); verify(manager).rollback(any()); assertNoProbeWrites();
    }

    @ParameterizedTest
    @ValueSource(strings = {"missing-conversation", "missing-execution", "source", "merchant", "user", "conversation", "execution", "request", "status", "error", "error-message", "finished", "deadline", "duration", "model", "tokens", "model-usage", "tools", "context"})
    void unrelatedOrMismatchedStateCanNeverBeDeclaredCommittedOrRolledBack(String field) {
        switch (field) {
            case "missing-conversation" -> when(conversations.lockOwned(1L, 101L, 701L)).thenReturn(null);
            case "missing-execution" -> when(executions.lockOwned(1L, 101L, 701L, 801L)).thenReturn(null);
            case "source" -> after.setExecutionSource(null);
            case "merchant" -> after.setMerchantId(2L);
            case "user" -> after.setUserId(102L);
            case "conversation" -> after.setConversationId(702L);
            case "execution" -> after.setId(802L);
            case "request" -> after.setRequestId("11111111-1111-1111-1111-111111111111");
            case "status" -> after.setStatus("FAILED");
            case "error" -> after.setErrorCode("AGENT_TIMEOUT");
            case "error-message" -> after.setErrorMessage("不同提交");
            case "finished" -> after.setFinishedAt(NOW.plusMillis(1));
            case "deadline" -> after.setDeadlineAt(NOW.plusSeconds(1));
            case "duration" -> after.setDurationMs(0L);
            case "model" -> after.setModelName("different");
            case "tokens" -> after.setPromptTokens(0L);
            case "model-usage" -> after.setModelUsage("[]");
            case "tools" -> after.setToolCalls("[]");
            default -> after.setResolvedContext("{}");
        }
        assertThat(verifier.verify(evidence).outcome()).isEqualTo(UNKNOWN); assertNoProbeWrites();
    }

    @ParameterizedTest
    @ValueSource(strings = {"missing", "content", "sequence", "role", "status", "merchant", "conversation", "execution", "sources", "next-sequence"})
    void messageContentIdentityAndSequenceArePartOfTheCommitProof(String field) {
        ChatMessage actual = switch (field) {
            case "missing" -> null;
            case "content" -> message("已验证😀\r\n", 2L, "PARTIAL");
            case "sequence" -> message(expectedMessage.content(), 1L, "PARTIAL");
            case "role" -> new ChatMessage(9L, 1L, 701L, 801L, 2L, "USER", expectedMessage.content(), "COMPLETE", null, NOW, NOW);
            case "status" -> message(expectedMessage.content(), 2L, "COMPLETE");
            case "merchant" -> new ChatMessage(9L, 2L, 701L, 801L, 2L, "ASSISTANT", expectedMessage.content(), "PARTIAL", null, NOW, NOW);
            case "conversation" -> new ChatMessage(9L, 1L, 702L, 801L, 2L, "ASSISTANT", expectedMessage.content(), "PARTIAL", null, NOW, NOW);
            case "execution" -> new ChatMessage(9L, 1L, 701L, 802L, 2L, "ASSISTANT", expectedMessage.content(), "PARTIAL", null, NOW, NOW);
            case "sources" -> new ChatMessage(9L, 1L, 701L, 801L, 2L, "ASSISTANT", expectedMessage.content(), "PARTIAL", "[]", NOW, NOW);
            default -> { conversation.setNextMessageSeq(2L); yield expectedMessage; }
        };
        when(messages.lockRole(1L, 701L, 801L, "ASSISTANT")).thenReturn(actual);
        assertThat(verifier.verify(evidence).outcome()).isEqualTo(UNKNOWN); assertNoProbeWrites();
    }

    @Test
    void laterConversationMessagesDoNotInvalidateTheExactCommittedAssistantSequence() {
        conversation.setNextMessageSeq(8L);
        assertThat(verifier.verify(evidence).outcome()).isEqualTo(COMMITTED); assertNoProbeWrites();
    }

    @Test
    void runningButChangedSequenceOrUnexpectedMessageIsStillUnknown() {
        when(executions.lockOwned(1L, 101L, 701L, 801L)).thenReturn(before);
        assertThat(verifier.verify(evidence).outcome()).isEqualTo(UNKNOWN);
        when(messages.lockRole(1L, 701L, 801L, "ASSISTANT")).thenReturn(null);
        assertThat(verifier.verify(evidence).outcome()).isEqualTo(UNKNOWN); assertNoProbeWrites();
    }

    @Test
    void committedWithoutTextStillRequiresAnAbsentAssistant() {
        var pending = new FinishCommitVerifier.Pending(); pending.begin(before, 2L); var noMessage = pending.complete(after);
        when(messages.lockRole(1L, 701L, 801L, "ASSISTANT")).thenReturn(null); conversation.setNextMessageSeq(2L);
        assertThat(verifier.verify(noMessage).outcome()).isEqualTo(COMMITTED);
        when(messages.lockRole(1L, 701L, 801L, "ASSISTANT")).thenReturn(expectedMessage);
        assertThat(verifier.verify(noMessage).outcome()).isEqualTo(UNKNOWN); assertNoProbeWrites();
    }

    @Test
    void jsonComparisonUsesStoredMeaningRatherThanMysqlFormatting() {
        after.setModelUsage("[{\"b\":null,\"a\":1}]"); after.setToolCalls("[]"); after.setResolvedContext("{\"a\":1,\"b\":2}");
        var pending = new FinishCommitVerifier.Pending(); pending.begin(before, 2L); pending.message(expectedMessage);
        var jsonEvidence = pending.complete(after);
        after.setModelUsage("[ { \"a\": 1, \"b\": null } ]"); after.setResolvedContext("{\"b\":2,\"a\":1}");
        assertThat(verifier.verify(jsonEvidence).outcome()).isEqualTo(COMMITTED); assertNoProbeWrites();
    }

    @Test
    void verificationTransactionFailureRemainsUnknownAndCanBeReadAgainWithoutWrites() {
        doThrow(new TransactionSystemException("verification commit lost")).doNothing().when(manager).commit(any());
        assertThat(verifier.verify(evidence).outcome()).isEqualTo(UNKNOWN);
        assertThat(verifier.verify(evidence).outcome()).isEqualTo(COMMITTED); assertNoProbeWrites();
    }

    @ParameterizedTest
    @ValueSource(strings = {"COMMITTED", "ROLLED_BACK", "UNKNOWN"})
    void failureCoordinatorDistinguishesAllThreeCommitOutcomesAndNeverReplaysWrites(String outcome) {
        var original = copy(before);
        when(executions.findFailureOwner(801L)).thenReturn(new AgentExecutionMapper.FailureOwner(1L, 101L, 701L));
        when(conversations.lockOwned(1L, 101L, 701L)).thenReturn(conversation(2), conversation);
        when(executions.lockOwned(1L, 101L, 701L, 801L)).thenReturn(original, outcome.equals("ROLLED_BACK") ? before : after);
        if (!outcome.equals("COMMITTED")) when(messages.lockRole(1L, 701L, 801L, "ASSISTANT")).thenReturn(null);
        if (outcome.equals("ROLLED_BACK")) conversation.setNextMessageSeq(2L);
        if (outcome.equals("UNKNOWN")) after.setErrorCode("AGENT_TIMEOUT");
        when(conversations.touchOwned(any(), any(), any(), any())).thenReturn(1);
        when(executions.convergeFailure(any())).thenReturn(1);
        var commits = lostFirstCommit();
        var service = service();
        if (outcome.equals("COMMITTED")) {
            // 无回答的失败收敛不应该匹配一个带有助手消息的数据库结果。
            when(messages.lockRole(1L, 701L, 801L, "ASSISTANT")).thenReturn(null);
            when(grants.revokeBestEffort(any())).thenAnswer(call -> { assertThat(commits.get()).isEqualTo(2); return false; });
            var result = service.convergeFailure(new AgentFinishService.ExecutionScope(701L, 801L, REQUEST_ID), AgentFinishService.FailureReason.STREAM_FAILURE, null);
            assertThat(result.execution()).isSameAs(after); assertThat(result.grantRevoked()).isFalse(); verify(grants).revokeBestEffort(after);
        } else {
            assertThatThrownBy(() -> service.convergeFailure(new AgentFinishService.ExecutionScope(701L, 801L, REQUEST_ID), AgentFinishService.FailureReason.STREAM_FAILURE, null))
                    .isInstanceOfSatisfying(AgentExecutionService.CommitVerificationException.class, error -> {
                        assertThat(error.getOutcome().name()).isEqualTo(outcome); assertThat(error.getErrorCode()).isEqualTo(ErrorCode.DATA_SERVICE_UNAVAILABLE);
                        assertThat(error.getCause()).isNull(); assertThat(error.getMessage()).doesNotContain("secret");
                    });
            verifyNoInteractions(grants);
        }
        verify(executions, times(1)).convergeFailure(any()); verifyNoInteractions(authentication);
        verify(messages, never()).insert(any()); verify(manager, times(2)).getTransaction(any());
    }

    @ParameterizedTest
    @ValueSource(strings = {"SUCCEEDED", "PARTIAL", "FAILED", "INTERRUPTED"})
    void normalFinishKeepsAuthenticationAndAllFourStatusesWhenCommitAcknowledgementIsLost(String status) {
        var original = copy(before); var identity = identity();
        when(authentication.authenticateSession(identity.session())).thenReturn(new LoginPrincipal(UserView.from(
                new SysUser(101L, 1L, "test-user", "redacted", "测试", "MERCHANT_ADMIN", "ACTIVE", "ACTIVE"))));
        when(conversations.lockOwned(1L, 101L, 701L)).thenReturn(conversation(2), conversation);
        when(executions.lockOwned(1L, 101L, 701L, 801L)).thenReturn(original, after);
        when(messages.insert(any())).thenReturn(1); when(conversations.advanceSequence(any(), any(), any(), any(), any())).thenReturn(1);
        when(executions.finish(any())).thenReturn(1);
        String messageStatus = status.equals("SUCCEEDED") || status.equals("PARTIAL") ? "COMPLETE" : "PARTIAL";
        after.setStatus(status); after.setDurationMs(5000L); after.setModelUsage("[]"); after.setToolCalls("[]");
        if (status.equals("SUCCEEDED")) { after.setErrorCode(null); after.setErrorMessage(null); }
        when(messages.lockRole(1L, 701L, 801L, "ASSISTANT")).thenReturn(message("完整回答😀", 2L, messageStatus));
        var commits = lostFirstCommit();
        when(grants.revokeBestEffort(any())).thenAnswer(call -> { assertThat(commits.get()).isEqualTo(2); return true; });
        var command = new FinishExecutionCommand(701L, 801L, status, "完整回答😀", messageStatus, null, null, null, "[]", "[]", null,
                status.equals("SUCCEEDED") ? null : "AGENT_EXECUTION_FAILED", null);
        var result = executionService().finish(identity, command);
        assertThat(result.execution()).isSameAs(after); assertThat(result.execution().getStatus()).isEqualTo(status);
        verify(authentication, times(1)).authenticateSession(identity.session()); verify(executions, times(1)).finish(any());
        verify(messages, times(1)).insert(any()); verify(executions, never()).convergeFailure(any());
    }

    private AtomicInteger lostFirstCommit() {
        var count = new AtomicInteger();
        doAnswer(call -> { if (count.incrementAndGet() == 1) throw new TransactionSystemException("commit acknowledgement secret"); return null; })
                .when(manager).commit(any());
        return count;
    }
    private AgentFinishService service() { return new AgentFinishService(executionService()); }
    private AgentExecutionService executionService() {
        return new AgentExecutionService(conversations, executions, messages, authentication, grants, Clock.fixed(NOW, ZoneOffset.UTC), JSON, manager);
    }
    private void assertNoProbeWrites() {
        verify(messages, never()).insert(any()); verify(executions, never()).finish(any()); verify(executions, never()).convergeFailure(any());
        verify(conversations, never()).advanceSequence(any(), any(), any(), any(), any());
        verify(conversations, never()).touchOwned(any(), any(), any(), any()); verifyNoInteractions(grants, authentication);
    }
    private static AgentExecution row() {
        var row = new AgentExecution(); row.setId(801L); row.setMerchantId(1L); row.setUserId(101L); row.setConversationId(701L);
        row.setRequestId(REQUEST_ID); row.setExecutionSource("CHAT_API"); row.setStatus("RUNNING");
        row.setStartedAt(NOW.minusSeconds(5)); row.setDeadlineAt(NOW.plusSeconds(175)); return row;
    }
    private static AgentExecution copy(AgentExecution row) { var copy = new AgentExecution(); BeanUtils.copyProperties(row, copy); return copy; }
    private static Conversation conversation(long seq) { var c = new Conversation(); c.setId(701L); c.setNextMessageSeq(seq); return c; }
    private static ChatMessage message(String text, Long seq, String status) { return new ChatMessage(9L, 1L, 701L, 801L, seq, "ASSISTANT", text, status, null, NOW, NOW); }
    private static ExecutionIdentity identity() {
        return new ExecutionIdentity(1L, 101L, new LoginSessionService.SessionIdentity("login:" + "a".repeat(64), "test-session-snapshot", 101L, 1L, "MERCHANT_ADMIN"));
    }
}
