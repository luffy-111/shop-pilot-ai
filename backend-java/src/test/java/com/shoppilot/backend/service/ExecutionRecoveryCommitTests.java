package com.shoppilot.backend.service;

import com.shoppilot.backend.common.exception.BusinessException;
import com.shoppilot.backend.common.exception.ErrorCode;
import com.shoppilot.backend.entity.AgentExecution;
import com.shoppilot.backend.entity.ChatMessage;
import com.shoppilot.backend.entity.Conversation;
import com.shoppilot.backend.mapper.AgentExecutionMapper;
import com.shoppilot.backend.mapper.ChatMessageMapper;
import com.shoppilot.backend.mapper.ConversationMapper;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.beans.BeanUtils;
import org.springframework.dao.CannotAcquireLockException;
import org.springframework.dao.DataAccessResourceFailureException;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.TransactionDefinition;
import org.springframework.transaction.TransactionSystemException;
import org.springframework.transaction.support.SimpleTransactionStatus;
import tools.jackson.databind.json.JsonMapper;

import java.time.Clock;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.atomic.AtomicInteger;

import static com.shoppilot.backend.service.AgentExecutionService.CommitOutcome.*;
import static org.assertj.core.api.Assertions.*;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

/** 隔离验证事务调用和证据分类，不冒充真实 MySQL 提交或行锁故障验收。 */
class ExecutionRecoveryCommitTests {
    private static final Instant NOW = Instant.parse("2026-11-16T02:00:00.123Z");
    private static final String REQUEST_ID = "abcdefab-abcd-abcd-abcd-abcdefabcdef";
    private static final JsonMapper JSON = JsonMapper.builder().build();
    private final ConversationMapper conversations = mock(ConversationMapper.class);
    private final AgentExecutionMapper executions = mock(AgentExecutionMapper.class);
    private final ChatMessageMapper messages = mock(ChatMessageMapper.class);
    private final LoginAuthenticationService authentication = mock(LoginAuthenticationService.class);
    private final ExecutionGrantService grants = mock(ExecutionGrantService.class);
    private final PlatformTransactionManager manager = mock(PlatformTransactionManager.class);
    private final AgentExecution before = row();
    private final AgentExecution working = row();
    private final Conversation conversation = conversation();
    private final List<SimpleTransactionStatus> transactions = new ArrayList<>();
    private final AtomicInteger commits = new AtomicInteger();
    private AgentExecutionService service;
    private FinishCommitVerifier verifier;

    @BeforeEach
    void setup() {
        when(manager.getTransaction(any())).thenAnswer(call -> {
            TransactionDefinition definition = call.getArgument(0);
            assertThat(definition.getPropagationBehavior()).isEqualTo(TransactionDefinition.PROPAGATION_REQUIRES_NEW);
            assertThat(definition.getIsolationLevel()).isEqualTo(TransactionDefinition.ISOLATION_REPEATABLE_READ);
            assertThat(definition.getTimeout()).isEqualTo(5);
            // 锁定读取不发送 DML，但不将 FOR UPDATE 放入数据库只读事务。
            assertThat(definition.isReadOnly()).isFalse();
            var status = new SimpleTransactionStatus(); transactions.add(status); return status;
        });
        doAnswer(call -> { commits.incrementAndGet(); return null; }).when(manager).commit(any());
        when(conversations.lockOwned(1L, 101L, 701L)).thenReturn(conversation);
        when(executions.lockOwned(1L, 101L, 701L, 801L)).thenReturn(working);
        when(executions.interrupt(1L, 101L, 701L, 801L, NOW)).thenReturn(1);
        when(conversations.touchOwned(1L, 101L, 701L, NOW)).thenReturn(1);
        when(grants.revokeBestEffort(any())).thenReturn(true);
        service = new AgentExecutionService(conversations, executions, messages, authentication, grants,
                Clock.fixed(NOW, ZoneOffset.UTC), JSON, manager);
        verifier = new FinishCommitVerifier(conversations, executions, messages, JSON, manager);
    }

    @AfterEach
    void neverCreatesMessagesReplaysFinishOrChangesAuthorization() {
        verify(messages, never()).insert(any());
        verify(conversations, never()).advanceSequence(any(), any(), any(), any(), any());
        verify(executions, never()).insert(any());
        verify(executions, never()).finish(any());
        verify(executions, never()).convergeFailure(any());
        verify(executions, never()).failGrant(any());
        verify(executions, never()).expired(anyInt(), any(), any(), any());
        verify(grants, never()).issue(any(), any());
        verifyNoInteractions(authentication);
    }

    @Test
    void normalCommitReturnsTrueOnlyAfterCommitAndThenRevokes() {
        assertThat(service.recoverOne(candidate())).isTrue();
        assertThat(working.getStatus()).isEqualTo("INTERRUPTED");
        assertThat(working.getErrorCode()).isEqualTo("AGENT_TIMEOUT");
        assertThat(working.getFinishedAt()).isEqualTo(NOW); assertThat(working.getDurationMs()).isNull();
        assertThat(conversation.getNextMessageSeq()).isEqualTo(2L);
        var order = inOrder(manager, conversations, executions, grants);
        order.verify(manager).getTransaction(any()); order.verify(conversations).lockOwned(1L, 101L, 701L);
        order.verify(executions).lockOwned(1L, 101L, 701L, 801L);
        order.verify(executions).interrupt(1L, 101L, 701L, 801L, NOW);
        order.verify(conversations).touchOwned(1L, 101L, 701L, NOW);
        order.verify(manager).commit(transactions.get(0)); order.verify(grants).revokeBestEffort(working);
        assertOneRecoveryWrite(); verifyNoInteractions(messages);
    }

    @Test
    void grantRevocationFailureDoesNotUndoOrRepeatTheCommittedRecovery() {
        when(grants.revokeBestEffort(any())).thenReturn(false);
        assertThat(service.recoverOne(candidate())).isTrue();
        assertThat(working.getStatus()).isEqualTo("INTERRUPTED"); assertThat(commits.get()).isEqualTo(1);
        verify(grants, times(1)).revokeBestEffort(working); verify(manager, never()).rollback(any());
        assertOneRecoveryWrite();
    }

    @ParameterizedTest
    @ValueSource(strings = {"COMMITTED", "ROLLED_BACK", "UNKNOWN"})
    void lostCommitUsesFreshOrderedVerificationAndNeverReplaysTheWrite(String outcome) {
        var stored = outcome.equals("ROLLED_BACK") ? copy(before) : committed();
        if (outcome.equals("UNKNOWN")) stored.setErrorCode("AGENT_EXECUTION_FAILED");
        loseCommit(stored);
        when(grants.revokeBestEffort(any())).thenAnswer(call -> {
            assertThat(commits.get()).isEqualTo(2); assertThat(transactions).hasSize(2); return true;
        });
        if (outcome.equals("COMMITTED")) {
            assertThat(service.recoverOne(candidate())).isTrue(); verify(grants).revokeBestEffort(stored);
        } else {
            expectOutcome(outcome); verifyNoInteractions(grants);
        }
        assertThat(transactions).hasSize(2);
        assertThat(transactions.get(0)).isNotSameAs(transactions.get(1));
        var order = inOrder(manager, conversations, executions, messages);
        order.verify(manager).getTransaction(any()); order.verify(conversations).lockOwned(1L, 101L, 701L);
        order.verify(executions).lockOwned(1L, 101L, 701L, 801L);
        order.verify(executions).interrupt(1L, 101L, 701L, 801L, NOW);
        order.verify(conversations).touchOwned(1L, 101L, 701L, NOW); order.verify(manager).commit(transactions.get(0));
        order.verify(manager).getTransaction(any()); order.verify(conversations).lockOwned(1L, 101L, 701L);
        order.verify(executions).lockOwned(1L, 101L, 701L, 801L);
        order.verify(messages).lockRole(1L, 701L, 801L, "ASSISTANT"); order.verify(manager).commit(transactions.get(1));
        assertOneRecoveryWrite();
    }

    @ParameterizedTest
    @ValueSource(strings = {"request", "merchant", "user", "conversation", "execution", "source", "status",
            "deadline", "started", "finished", "duration", "error", "error-message", "model", "tokens", "usage", "tools", "context"})
    void differentStoredEvidenceNeverConfirmsCommitOrRollback(String field) {
        var stored = committed();
        switch (field) {
            case "request" -> stored.setRequestId("11111111-1111-1111-1111-111111111111");
            case "merchant" -> stored.setMerchantId(2L);
            case "user" -> stored.setUserId(102L);
            case "conversation" -> stored.setConversationId(702L);
            case "execution" -> stored.setId(802L);
            case "source" -> stored.setExecutionSource("OTHER");
            case "status" -> stored.setStatus("FAILED");
            case "deadline" -> stored.setDeadlineAt(NOW.minusMillis(1));
            case "started" -> stored.setStartedAt(NOW.minusSeconds(181));
            case "finished" -> stored.setFinishedAt(NOW.plusMillis(1));
            case "duration" -> stored.setDurationMs(0L);
            case "error" -> stored.setErrorCode("AGENT_EXECUTION_FAILED");
            case "error-message" -> stored.setErrorMessage("不同提交");
            case "model" -> stored.setModelName("unrelated");
            case "tokens" -> stored.setPromptTokens(0L);
            case "usage" -> stored.setModelUsage("[]");
            case "tools" -> stored.setToolCalls("[]");
            default -> stored.setResolvedContext("{}");
        }
        loseCommit(stored); expectOutcome("UNKNOWN"); verifyNoInteractions(grants); assertOneRecoveryWrite();
    }

    @ParameterizedTest
    @ValueSource(longs = {1, 5})
    void increasedConversationSequenceCannotConfirmRecoveryCommit(long increase) {
        loseCommit(committed());
        when(conversations.lockOwned(1L, 101L, 701L)).thenReturn(conversation, conversation(2 + increase));
        expectOutcome("UNKNOWN"); verifyNoInteractions(grants); assertOneRecoveryWrite();
    }

    @ParameterizedTest
    @ValueSource(longs = {-1, 1, 5})
    void sequenceChangeCannotBeMistakenForRollbackEither(long change) {
        loseCommit(copy(before));
        // 原写回调捕获序号后，核实锁定读取才观察到变化。
        when(conversations.lockOwned(1L, 101L, 701L)).thenReturn(conversation, conversation(2 + change));
        expectOutcome("UNKNOWN"); verifyNoInteractions(grants); assertOneRecoveryWrite();
    }

    @Test
    void unexpectedAssistantPreventsRecoveryCommitProof() {
        loseCommit(committed());
        when(messages.lockRole(1L, 701L, 801L, "ASSISTANT")).thenReturn(assistant());
        expectOutcome("UNKNOWN"); verifyNoInteractions(grants); assertOneRecoveryWrite();
    }

    @ParameterizedTest
    @ValueSource(strings = {"held-lock", "database", "missing-conversation", "wrong-conversation", "missing-execution", "verification-commit"})
    void unavailableOrIncompleteVerificationRemainsUnknown(String fault) {
        loseCommit(committed());
        switch (fault) {
            case "held-lock" -> when(conversations.lockOwned(1L, 101L, 701L)).thenReturn(conversation)
                    .thenThrow(new CannotAcquireLockException("private lock details"));
            case "database" -> doReturn(new SimpleTransactionStatus())
                    .doThrow(new DataAccessResourceFailureException("private connection details")).when(manager).getTransaction(any());
            case "missing-conversation" -> when(conversations.lockOwned(1L, 101L, 701L)).thenReturn(conversation).thenReturn(null);
            case "wrong-conversation" -> {
                var wrong = conversation(); wrong.setId(702L);
                when(conversations.lockOwned(1L, 101L, 701L)).thenReturn(conversation, wrong);
            }
            case "missing-execution" -> when(executions.lockOwned(1L, 101L, 701L, 801L)).thenReturn(working).thenReturn(null);
            default -> doThrow(new TransactionSystemException("private commit details")).when(manager).commit(any());
        }
        expectOutcome("UNKNOWN"); verifyNoInteractions(grants); assertOneRecoveryWrite();
    }

    @ParameterizedTest
    @ValueSource(strings = {"conversation", "execution", "source", "status", "deadline"})
    void notApplicableStillReturnsFalseWithoutVerificationOrGrantChanges(String reason) {
        switch (reason) {
            case "conversation" -> when(conversations.lockOwned(1L, 101L, 701L)).thenReturn(null);
            case "execution" -> when(executions.lockOwned(1L, 101L, 701L, 801L)).thenReturn(null);
            case "source" -> working.setExecutionSource(null);
            case "status" -> working.setStatus("SUCCEEDED");
            default -> working.setDeadlineAt(NOW.plusMillis(1));
        }
        assertThat(service.recoverOne(candidate())).isFalse();
        assertThat(commits.get()).isEqualTo(1); verifyNoInteractions(grants, messages);
        verify(executions, never()).interrupt(any(), any(), any(), any(), any());
        verify(conversations, never()).touchOwned(any(), any(), any(), any());
    }

    @Test
    void noOpCommitExceptionIsUnknownRatherThanFalse() {
        when(conversations.lockOwned(1L, 101L, 701L)).thenReturn(null);
        doThrow(new TransactionSystemException("private no-op acknowledgement loss")).when(manager).commit(any());
        expectOutcome("UNKNOWN"); verifyNoInteractions(executions, messages, grants);
        verify(manager, times(1)).getTransaction(any());
    }

    @Test
    void sqlConnectionFailureDoesNotProveRollback() {
        when(executions.interrupt(any(), any(), any(), any(), any()))
                .thenThrow(new DataAccessResourceFailureException("private SQL connection loss"));
        expectOutcome("UNKNOWN"); verifyNoInteractions(grants, messages);
        verify(manager).rollback(any()); verify(manager, never()).commit(any());
        verify(manager, times(1)).getTransaction(any());
    }

    @Test
    void existingBusinessFailureIsPreservedWithoutPretendingToHaveCommitProof() {
        var original = new BusinessException(ErrorCode.INTERNAL_ERROR);
        when(conversations.touchOwned(any(), any(), any(), any())).thenThrow(original);
        assertThatThrownBy(() -> service.recoverOne(candidate())).isSameAs(original);
        verify(manager).rollback(any()); verify(manager, never()).commit(any()); verifyNoInteractions(grants);
    }

    @Test
    void recoveryEvidenceAllowsOnlyExactTimeoutTransitionWithNoAssistant() {
        var stored = committed(); when(executions.lockOwned(1L, 101L, 701L, 801L)).thenReturn(stored);
        var result = verifier.verifyRecovery(evidence(before, stored));
        assertThat(result.outcome()).isEqualTo(COMMITTED); assertThat(result.execution()).isSameAs(stored);
        verify(messages).lockRole(1L, 701L, 801L, "ASSISTANT");
        verify(executions, never()).interrupt(any(), any(), any(), any(), any()); verifyNoInteractions(grants);
    }

    @ParameterizedTest
    @ValueSource(strings = {"null", "before", "after", "message", "sequence", "zero-sequence", "request",
            "source", "before-status", "before-finished", "before-deadline", "after-status", "after-error", "after-duration",
            "after-deadline", "after-finished", "before-expiry", "changed-input"})
    void malformedOrNonRecoveryEvidenceIsUnknownWithoutReadingDatabase(String invalid) {
        var old = copy(before); var after = committed(); Long sequence = 2L; ChatMessage message = null;
        switch (invalid) {
            case "before" -> old = null;
            case "after" -> after = null;
            case "message" -> message = assistant();
            case "sequence" -> sequence = null;
            case "zero-sequence" -> sequence = 0L;
            case "request" -> old.setRequestId(null);
            case "source" -> old.setExecutionSource("OTHER");
            case "before-status" -> old.setStatus("INTERRUPTED");
            case "before-finished" -> old.setFinishedAt(NOW);
            case "before-deadline" -> old.setDeadlineAt(null);
            case "after-status" -> after.setStatus("FAILED");
            case "after-error" -> after.setErrorCode("AGENT_EXECUTION_FAILED");
            case "after-duration" -> after.setDurationMs(0L);
            case "after-deadline" -> after.setDeadlineAt(NOW.minusMillis(1));
            case "after-finished" -> after.setFinishedAt(null);
            case "before-expiry" -> after.setFinishedAt(NOW.minusMillis(1));
            case "changed-input" -> after.setModelName("not-part-of-recovery");
            default -> { }
        }
        var evidence = invalid.equals("null") ? null : new FinishCommitVerifier.Evidence(
                old == null ? null : FinishCommitVerifier.State.capture(old),
                after == null ? null : FinishCommitVerifier.State.capture(after), sequence, message);
        assertThat(verifier.verifyRecovery(evidence).outcome()).isEqualTo(UNKNOWN);
        verifyNoInteractions(manager, conversations, executions, messages, grants);
    }

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void normalFinishVerificationStillAllowsLaterConversationSequence(boolean withMessage) {
        var stored = committed(); var pending = new FinishCommitVerifier.Pending(); pending.begin(before, 2L);
        if (withMessage) pending.message(assistant());
        when(executions.lockOwned(1L, 101L, 701L, 801L)).thenReturn(stored);
        when(messages.lockRole(1L, 701L, 801L, "ASSISTANT")).thenReturn(withMessage ? assistant() : null);
        conversation.setNextMessageSeq(8L);
        assertThat(verifier.verify(pending.complete(stored)).outcome()).isEqualTo(COMMITTED);
        verifyNoInteractions(grants); verify(executions, never()).interrupt(any(), any(), any(), any(), any());
    }

    private void loseCommit(AgentExecution stored) {
        when(executions.lockOwned(1L, 101L, 701L, 801L)).thenReturn(working, stored);
        doAnswer(call -> {
            if (commits.incrementAndGet() == 1) throw new TransactionSystemException("private commit acknowledgement loss");
            return null;
        }).when(manager).commit(any());
    }

    private void expectOutcome(String outcome) {
        assertThatThrownBy(() -> service.recoverOne(candidate()))
                .isInstanceOfSatisfying(AgentExecutionService.CommitVerificationException.class, error -> {
                    assertThat(error.getOutcome().name()).isEqualTo(outcome);
                    assertThat(error.getErrorCode()).isEqualTo(ErrorCode.DATA_SERVICE_UNAVAILABLE);
                    assertThat(error.getCause()).isNull(); assertThat(error.getMessage()).doesNotContain("private");
                });
    }

    private void assertOneRecoveryWrite() {
        verify(executions, times(1)).interrupt(1L, 101L, 701L, 801L, NOW);
        verify(conversations, times(1)).touchOwned(1L, 101L, 701L, NOW);
    }

    private static FinishCommitVerifier.Evidence evidence(AgentExecution old, AgentExecution after) {
        var pending = new FinishCommitVerifier.Pending(); pending.begin(old, 2L); return pending.complete(after);
    }
    private static AgentExecutionMapper.Candidate candidate() { return new AgentExecutionMapper.Candidate(801L, 1L, 101L, 701L, NOW); }
    private static Conversation conversation() { return conversation(2); }
    private static Conversation conversation(long sequence) { var row = new Conversation(); row.setId(701L); row.setNextMessageSeq(sequence); return row; }
    private static AgentExecution row() {
        var row = new AgentExecution(); row.setId(801L); row.setMerchantId(1L); row.setUserId(101L); row.setConversationId(701L);
        row.setRequestId(REQUEST_ID); row.setExecutionSource("CHAT_API"); row.setStatus("RUNNING");
        row.setStartedAt(NOW.minusSeconds(180)); row.setDeadlineAt(NOW); return row;
    }
    private static AgentExecution committed() {
        var row = row(); row.setStatus("INTERRUPTED"); row.setFinishedAt(NOW); row.setDurationMs(null);
        row.setErrorCode("AGENT_TIMEOUT"); row.setErrorMessage("Agent 执行超时"); return row;
    }
    private static AgentExecution copy(AgentExecution row) { var copy = new AgentExecution(); BeanUtils.copyProperties(row, copy); return copy; }
    private static ChatMessage assistant() { return new ChatMessage(9L, 1L, 701L, 801L, 2L, "ASSISTANT", "未由 Recovery 创建", "PARTIAL", null, NOW, NOW); }
}
