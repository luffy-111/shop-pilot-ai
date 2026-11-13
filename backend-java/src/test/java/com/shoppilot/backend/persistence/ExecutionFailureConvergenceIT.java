package com.shoppilot.backend.persistence;

import com.shoppilot.backend.agent.sse.EventValidator;
import com.shoppilot.backend.agent.sse.ResultCollector;
import com.shoppilot.backend.agent.sse.SseDecoder;
import com.shoppilot.backend.common.exception.ErrorCode;
import com.shoppilot.backend.dto.FinishExecutionCommand;
import com.shoppilot.backend.entity.AgentExecution;
import com.shoppilot.backend.mapper.AgentExecutionMapper;
import com.shoppilot.backend.mapper.ChatMessageMapper;
import com.shoppilot.backend.mapper.ConversationMapper;
import com.shoppilot.backend.service.AgentExecutionService;
import com.shoppilot.backend.service.AgentFinishService;
import com.shoppilot.backend.service.ExecutionGrantService;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.EnumSource;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.dao.DataAccessResourceFailureException;
import org.springframework.beans.BeanUtils;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.TransactionDefinition;
import org.springframework.transaction.TransactionStatus;
import org.springframework.transaction.TransactionSystemException;
import org.springframework.transaction.support.TransactionSynchronizationManager;
import org.springframework.transaction.support.TransactionTemplate;

import java.nio.charset.StandardCharsets;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;

import static com.shoppilot.backend.service.AgentFinishService.FailureReason.*;
import static org.assertj.core.api.Assertions.*;
import static org.mockito.AdditionalAnswers.delegatesTo;
import static org.mockito.Mockito.*;

/** 真实集成测试：沿用测试库、Redis DB 15、V002 前置核验和精确夹具清理；普通 test 不执行。 */
class ExecutionFailureConvergenceIT extends ExecutionFixture {
    @ParameterizedTest
    @EnumSource(AgentFinishService.FailureReason.class)
    void frozenReasonsPersistOnlyVerifiedPartialTextWithoutReauthenticating(AgentFinishService.FailureReason reason) {
        var run = start("failure", "原问题不写入回答"); long id = run.execution().getId();
        var scope = scope(run.execution()); var answer = partial(scope);
        long sequence = sequence();
        if (reason == TIMEOUT) expire(id, "CHAT_API");
        sessions.logout(session.token());
        var result = instance(conversations, executionMapper, messageMapper, grants).convergeFailure(scope, reason, answer);
        var row = executionMapper.findOwned(merchant, user, conversation, id);
        assertThat(result.execution().getStatus()).isEqualTo("INTERRUPTED");
        assertThat(row.getStatus()).isEqualTo("INTERRUPTED");
        assertThat(row.getErrorCode()).isEqualTo(reason == TIMEOUT ? "AGENT_TIMEOUT" : "AGENT_EXECUTION_FAILED");
        assertThat(row.getFinishedAt()).isNotNull().isAfterOrEqualTo(row.getStartedAt());
        assertThat(row.getDurationMs()).isNull(); assertThat(row.getPromptTokens()).isNull(); assertThat(row.getCompletionTokens()).isNull();
        var message = messageMapper.findRole(merchant, conversation, id, "ASSISTANT");
        assertThat(message.content()).isEqualTo("  中文😀\n第二段 e\u0301\r\n");
        assertThat(message.status()).isEqualTo("PARTIAL"); assertThat(message.sourcesJson()).isNull();
        assertThat(message.seqNo()).isEqualTo(sequence); assertThat(sequence()).isEqualTo(sequence + 1);
        assertThat(messageMapper.findRole(merchant, conversation, id, "USER")).isNotNull();
    }

    @Test
    void noEffectiveTextOnlyUpdatesExecutionAndConversationTime() {
        var run = start("no-answer", "原问题"); long id = run.execution().getId(); long before = sequence();
        instance(conversations, executionMapper, messageMapper, grants).convergeFailure(scope(run.execution()), MISSING_DONE, null);
        assertThat(executionMapper.findOwned(merchant, user, conversation, id).getStatus()).isEqualTo("INTERRUPTED");
        assertThat(messageMapper.findRole(merchant, conversation, id, "ASSISTANT")).isNull(); assertThat(sequence()).isEqualTo(before);
    }

    @ParameterizedTest
    @ValueSource(strings = {"NULL", "OTHER", "chat_api", "CHAT_API "})
    void otherSourcesAreUnchangedInTheActualDatabase(String source) {
        var run = start("source", "原问题"); long id = run.execution().getId();
        expire(id, source.equals("NULL") ? null : source); var before = row(id); long sequence = sequence();
        expect(() -> instance(conversations, executionMapper, messageMapper, grants)
                .convergeFailure(scope(run.execution()), TIMEOUT, partial(scope(run.execution()))), ErrorCode.EXECUTION_SCOPE_DENIED);
        assertThat(row(id)).isEqualTo(before); assertThat(sequence()).isEqualTo(sequence);
        assertThat(messageMapper.findRole(merchant, conversation, id, "ASSISTANT")).isNull();
    }

    @ParameterizedTest
    @ValueSource(strings = {"SUCCEEDED", "PARTIAL", "FAILED", "INTERRUPTED"})
    void allExistingTerminalsRemainUnchanged(String status) {
        var run = start("terminal", "原问题"); long id = run.execution().getId();
        jdbc.update("UPDATE agent_execution SET status=?,finished_at=? WHERE id=? AND merchant_id=? AND user_id=?",
                status, utc(clock.instant()), id, merchant, user);
        var before = row(id); long sequence = sequence();
        var result = instance(conversations, executionMapper, messageMapper, grants)
                .convergeFailure(scope(run.execution()), STREAM_FAILURE, partial(scope(run.execution())));
        assertThat(result.execution().getStatus()).isEqualTo(status); assertThat(row(id)).isEqualTo(before);
        assertThat(sequence()).isEqualTo(sequence); assertThat(messageMapper.findRole(merchant, conversation, id, "ASSISTANT")).isNull();
    }

    @ParameterizedTest
    @ValueSource(strings = {"request", "user", "merchant"})
    void wrongOriginalRequestOrConversationOwnershipCannotWrite(String mismatch) {
        var run = start("owner", "原问题"); long id = run.execution().getId();
        var original = scope(run.execution()); var before = row(id); long sequence = sequence();
        AgentFinishService.ExecutionScope wrong;
        if (mismatch.equals("request")) wrong = new AgentFinishService.ExecutionScope(conversation, id, "11111111-1111-1111-1111-111111111111");
        else {
            var actor = createActor(mismatch.equals("merchant"));
            wrong = new AgentFinishService.ExecutionScope(actor.conversationId, id, original.requestId());
        }
        expect(() -> instance(conversations, executionMapper, messageMapper, grants).convergeFailure(wrong, STREAM_FAILURE, null),
                mismatch.equals("request") ? ErrorCode.EXECUTION_SCOPE_DENIED : ErrorCode.RESOURCE_NOT_FOUND);
        assertThat(row(id)).isEqualTo(before); assertThat(sequence()).isEqualTo(sequence);
    }

    @ParameterizedTest
    @ValueSource(strings = {"message", "sequence", "execution", "touch"})
    void failuresAfterActualSqlWritesRollBackMessageSequenceAndExecution(String step) {
        var run = start("rollback", "原问题"); long id = run.execution().getId();
        var original = scope(run.execution()); var before = row(id); long sequence = sequence();
        var conversationMapper = mock(ConversationMapper.class, delegatesTo(conversations));
        var executions = mock(AgentExecutionMapper.class, delegatesTo(executionMapper));
        var messages = mock(ChatMessageMapper.class, delegatesTo(messageMapper));
        var noRevocation = mock(ExecutionGrantService.class);
        if (step.equals("message")) doAnswer(call -> {
            messageMapper.insert(call.getArgument(0)); throw new DataAccessResourceFailureException("controlled rollback");
        }).when(messages).insert(any());
        if (step.equals("sequence")) doAnswer(call -> {
            conversations.advanceSequence(call.getArgument(0), call.getArgument(1), call.getArgument(2), call.getArgument(3), call.getArgument(4));
            throw new DataAccessResourceFailureException("controlled rollback");
        }).when(conversationMapper).advanceSequence(any(), any(), any(), any(), any());
        if (step.equals("execution")) doAnswer(call -> {
            executionMapper.convergeFailure(call.getArgument(0)); throw new DataAccessResourceFailureException("controlled rollback");
        }).when(executions).convergeFailure(any());
        if (step.equals("touch")) doAnswer(call -> {
            conversations.touchOwned(call.getArgument(0), call.getArgument(1), call.getArgument(2), call.getArgument(3));
            throw new DataAccessResourceFailureException("controlled rollback");
        }).when(conversationMapper).touchOwned(any(), any(), any(), any());
        expect(() -> instance(conversationMapper, executions, messages, noRevocation)
                .convergeFailure(original, STREAM_FAILURE, step.equals("touch") ? null : partial(original)), ErrorCode.DATA_SERVICE_UNAVAILABLE);
        assertThat(row(id)).isEqualTo(before); assertThat(sequence()).isEqualTo(sequence);
        assertThat(messageMapper.findRole(merchant, conversation, id, "ASSISTANT")).isNull(); verifyNoInteractions(noRevocation);
    }

    @Test
    void sequentialAndIndependentConcurrentServicesOnlyInsertOneAssistant() throws Exception {
        var run = start("concurrent", "原问题"); long id = run.execution().getId();
        var scope = scope(run.execution()); var answer = partial(scope); long sequence = sequence();
        var calls = new AtomicInteger(); var tracked = mock(AgentExecutionMapper.class, delegatesTo(executionMapper));
        doAnswer(call -> { calls.incrementAndGet(); return executionMapper.convergeFailure(call.getArgument(0)); })
                .when(tracked).convergeFailure(any());
        var first = instance(conversations, tracked, messageMapper, grants);
        var second = instance(conversations, tracked, messageMapper, grants);
        var gate = new CountDownLatch(1); var pool = resources.pool(2);
        try {
            var a = pool.submit(() -> { gate.await(); return first.convergeFailure(scope, STREAM_FAILURE, answer); });
            var b = pool.submit(() -> { gate.await(); return second.convergeFailure(scope, STREAM_DISCONNECTED, answer); });
            gate.countDown();
            assertThat(a.get(10, TimeUnit.SECONDS).execution().getStatus()).isEqualTo("INTERRUPTED");
            assertThat(b.get(10, TimeUnit.SECONDS).execution().getStatus()).isEqualTo("INTERRUPTED");
        } finally { resources.stopWorkers(); }
        var before = row(id); first.convergeFailure(scope, MISSING_DONE, answer);
        assertThat(row(id)).isEqualTo(before); assertThat(calls.get()).isEqualTo(1);
        assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM chat_message WHERE merchant_id=? AND conversation_id=? AND execution_id=? AND role='ASSISTANT'",
                Long.class, merchant, conversation, id)).isEqualTo(1); assertThat(sequence()).isEqualTo(sequence + 1);
    }

    @Test
    void failedRevocationRunsAfterActualCommitAndCannotRollItBack() {
        var run = start("revoke", "原问题"); long id = run.execution().getId();
        var failedGrant = mock(ExecutionGrantService.class);
        when(failedGrant.revokeBestEffort(any())).thenAnswer(call -> {
            assertThat(TransactionSynchronizationManager.isActualTransactionActive()).isFalse();
            assertThat(executionMapper.findOwned(merchant, user, conversation, id).getStatus()).isEqualTo("INTERRUPTED");
            assertThat(messageMapper.findRole(merchant, conversation, id, "ASSISTANT")).isNotNull(); return false;
        });
        var scope = scope(run.execution());
        var result = instance(conversations, executionMapper, messageMapper, failedGrant).convergeFailure(scope, MISSING_DONE, partial(scope));
        assertThat(result.grantRevoked()).isFalse(); assertThat(row(id).get("status")).isEqualTo("INTERRUPTED");
        verify(failedGrant).revokeBestEffort(any());
    }

    @Test
    void lockWaitRechecksTheLatestTerminalInsteadOfOverwritingIt() throws Exception {
        var run = start("wait", "原问题"); long id = run.execution().getId(); var scope = scope(run.execution());
        var entering = new CountDownLatch(1); var tracked = mock(ConversationMapper.class, delegatesTo(conversations));
        doAnswer(call -> { entering.countDown(); return conversations.lockOwned(merchant, user, conversation); })
                .when(tracked).lockOwned(merchant, user, conversation);
        var failing = instance(tracked, executionMapper, messageMapper, grants); var pool = resources.pool(1);
        try {
            Future<AgentExecutionService.FinishResult> waiting = new TransactionTemplate(manager).execute(tx -> {
                conversations.lockOwned(merchant, user, conversation);
                var future = pool.submit(() -> failing.convergeFailure(scope, STREAM_FAILURE, partial(scope)));
                try { assertThat(entering.await(2, TimeUnit.SECONDS)).isTrue(); }
                catch (InterruptedException exception) { Thread.currentThread().interrupt(); throw new AssertionError(exception); }
                jdbc.update("UPDATE agent_execution SET status='SUCCEEDED',finished_at=? WHERE id=? AND merchant_id=? AND user_id=?",
                        utc(clock.instant()), id, merchant, user);
                return future;
            });
            assertThat(waiting.get(10, TimeUnit.SECONDS).execution().getStatus()).isEqualTo("SUCCEEDED");
            assertThat(row(id).get("status")).isEqualTo("SUCCEEDED");
            assertThat(messageMapper.findRole(merchant, conversation, id, "ASSISTANT")).isNull();
        } finally { resources.stopWorkers(); }
    }

    @ParameterizedTest
    @ValueSource(strings = {"COMMITTED", "ROLLED_BACK", "UNKNOWN"})
    void realCommitLossIsVerifiedWithoutReplayingWritesOrRevokingEarly(String mode) {
        var run = start("commit-loss", "原问题"); long id = run.execution().getId();
        var scope = scope(run.execution()); var answer = partial(scope); long sequence = sequence(); var before = row(id);
        var fault = new CommitFault(mode);
        var trackedConversations = mock(ConversationMapper.class, delegatesTo(conversations));
        var locks = new AtomicInteger();
        doAnswer(call -> {
            if (locks.incrementAndGet() == 2) fault.verificationConnection = jdbc.queryForObject("SELECT CONNECTION_ID()", Long.class);
            return conversations.lockOwned(merchant, user, conversation);
        }).when(trackedConversations).lockOwned(merchant, user, conversation);
        var trackedExecutions = mock(AgentExecutionMapper.class, delegatesTo(executionMapper));
        var trackedMessages = mock(ChatMessageMapper.class, delegatesTo(messageMapper));
        var trackedGrants = mock(ExecutionGrantService.class, delegatesTo(grants));
        doAnswer(call -> {
            assertThat(fault.commits.get()).isEqualTo(2);
            assertThat(TransactionSynchronizationManager.isActualTransactionActive()).isFalse();
            assertThat(row(id).get("status")).isEqualTo("INTERRUPTED");
            assertThat(messageMapper.findRole(merchant, conversation, id, "ASSISTANT")).isNotNull();
            return grants.revokeBestEffort(call.getArgument(0));
        }).when(trackedGrants).revokeBestEffort(any());
        var completing = instance(trackedConversations, trackedExecutions, trackedMessages, trackedGrants, fault);
        try {
            if (mode.equals("COMMITTED")) {
                var result = completing.convergeFailure(scope, MISSING_DONE, answer);
                assertThat(result.execution().getStatus()).isEqualTo("INTERRUPTED"); assertThat(result.grantRevoked()).isTrue();
                assertThat(sequence()).isEqualTo(sequence + 1);
                assertThat(messageMapper.findRole(merchant, conversation, id, "ASSISTANT").content()).isEqualTo(answer.text());
                verify(trackedGrants).revokeBestEffort(any());
            } else {
                assertThatThrownBy(() -> completing.convergeFailure(scope, MISSING_DONE, answer))
                        .isInstanceOfSatisfying(AgentExecutionService.CommitVerificationException.class,
                                error -> assertThat(error.getOutcome().name()).isEqualTo(mode));
                verify(trackedGrants, never()).revokeBestEffort(any());
                if (mode.equals("UNKNOWN")) {
                    assertThat(fault.first.isCompleted()).isFalse();
                    assertThat(fault.verificationConnection).isNotNull().isNotEqualTo(fault.originalConnection);
                }
            }
        } finally { fault.endOriginal(); }
        verify(trackedExecutions, times(1)).convergeFailure(any()); verify(trackedMessages, times(1)).insert(any());
        verify(trackedConversations, times(1)).advanceSequence(any(), any(), any(), any(), any());
        if (!mode.equals("COMMITTED")) {
            assertThat(row(id)).isEqualTo(before); assertThat(sequence()).isEqualTo(sequence);
            assertThat(messageMapper.findRole(merchant, conversation, id, "ASSISTANT")).isNull();
        } else {
            var stored = row(id);
            instance(conversations, executionMapper, messageMapper, grants).convergeFailure(scope, STREAM_FAILURE, answer);
            assertThat(row(id)).isEqualTo(stored); assertThat(sequence()).isEqualTo(sequence + 1);
            assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM chat_message WHERE merchant_id=? AND conversation_id=? AND execution_id=? AND role='ASSISTANT'",
                    Long.class, merchant, conversation, id)).isEqualTo(1);
        }
    }

    @ParameterizedTest
    @ValueSource(strings = {"SUCCEEDED", "PARTIAL", "FAILED", "INTERRUPTED"})
    void normalFinishCommitAcknowledgementLossKeepsAllFourLegalStatuses(String status) {
        var run = start("normal-commit-loss", "原问题"); long id = run.execution().getId(); long sequence = sequence();
        var fault = new CommitFault("COMMITTED");
        var completing = new AgentExecutionService(conversations, executionMapper, messageMapper, authentication, grants, clock, json, fault);
        var result = completing.finish(identity, normalCommand(id, status));
        assertThat(fault.commits.get()).isEqualTo(2); assertThat(result.execution().getStatus()).isEqualTo(status);
        assertThat(row(id).get("status")).isEqualTo(status); assertThat(sequence()).isEqualTo(sequence + 1);
        var message = messageMapper.findRole(merchant, conversation, id, "ASSISTANT");
        assertThat(message.content()).isEqualTo("正常 Finish 回答😀");
        assertThat(message.status()).isEqualTo(status.equals("SUCCEEDED") || status.equals("PARTIAL") ? "COMPLETE" : "PARTIAL");
        assertThat(message.seqNo()).isEqualTo(sequence);
    }

    @ParameterizedTest
    @ValueSource(strings = {"request", "merchant", "source", "message", "connection"})
    void unverifiedCommitEvidenceCannotAuthorizeRevocationEvenWhenActualCommitSucceeded(String faultType) {
        var run = start("unverifiable", "原问题"); long id = run.execution().getId(); var scope = scope(run.execution());
        var fault = new CommitFault("COMMITTED");
        var tracked = mock(AgentExecutionMapper.class, delegatesTo(executionMapper)); var reads = new AtomicInteger();
        doAnswer(call -> {
            var actual = executionMapper.lockOwned(merchant, user, conversation, id);
            if (reads.incrementAndGet() == 1) return actual;
            if (faultType.equals("connection")) throw new DataAccessResourceFailureException("controlled verification outage");
            var copy = new AgentExecution(); BeanUtils.copyProperties(actual, copy);
            if (faultType.equals("request")) copy.setRequestId("11111111-1111-1111-1111-111111111111");
            if (faultType.equals("merchant")) copy.setMerchantId(merchant + 1);
            if (faultType.equals("source")) copy.setExecutionSource(null);
            return copy;
        }).when(tracked).lockOwned(merchant, user, conversation, id);
        var trackedMessages = mock(ChatMessageMapper.class, delegatesTo(messageMapper));
        if (faultType.equals("message")) doReturn(null).when(trackedMessages).lockRole(merchant, conversation, id, "ASSISTANT");
        var noGrant = mock(ExecutionGrantService.class);
        var completing = instance(conversations, tracked, trackedMessages, noGrant, fault);
        assertThatThrownBy(() -> completing.convergeFailure(scope, MISSING_DONE, partial(scope)))
                .isInstanceOfSatisfying(AgentExecutionService.CommitVerificationException.class,
                        error -> assertThat(error.getOutcome()).isEqualTo(AgentExecutionService.CommitOutcome.UNKNOWN));
        verifyNoInteractions(noGrant); verify(tracked, times(1)).convergeFailure(any()); verify(trackedMessages, times(1)).insert(any());
        assertThat(row(id).get("status")).isEqualTo("INTERRUPTED");
        assertThat(messageMapper.findRole(merchant, conversation, id, "ASSISTANT").content()).isEqualTo(partial(scope).text());
    }

    @Test
    void independentNormalFinishAndFailureConvergenceCannotOverwriteEachOtherOrDuplicateSequence() throws Exception {
        var run = start("finish-vs-failure", "原问题"); long id = run.execution().getId();
        var scope = scope(run.execution()); var answer = partial(scope); long sequence = sequence();
        var tracked = mock(AgentExecutionMapper.class, delegatesTo(executionMapper)); var updates = new AtomicInteger();
        doAnswer(call -> { updates.incrementAndGet(); return executionMapper.finish(call.getArgument(0)); }).when(tracked).finish(any());
        doAnswer(call -> { updates.incrementAndGet(); return executionMapper.convergeFailure(call.getArgument(0)); }).when(tracked).convergeFailure(any());
        var normal = new AgentExecutionService(conversations, tracked, messageMapper, authentication, grants, clock, json, manager);
        var failure = instance(conversations, tracked, messageMapper, grants);
        var gate = new CountDownLatch(1); var pool = resources.pool(2);
        try {
            var first = pool.submit(() -> { gate.await(); return normal.finish(identity, normalCommand(id, "SUCCEEDED")); });
            var second = pool.submit(() -> { gate.await(); return failure.convergeFailure(scope, STREAM_FAILURE, answer); });
            gate.countDown();
            String a = first.get(10, TimeUnit.SECONDS).execution().getStatus();
            String b = second.get(10, TimeUnit.SECONDS).execution().getStatus(); assertThat(a).isEqualTo(b);
            var message = messageMapper.findRole(merchant, conversation, id, "ASSISTANT");
            assertThat(message.content()).isEqualTo(a.equals("SUCCEEDED") ? "正常 Finish 回答😀" : answer.text());
            assertThat(message.status()).isEqualTo(a.equals("SUCCEEDED") ? "COMPLETE" : "PARTIAL");
        } finally { resources.stopWorkers(); }
        assertThat(updates.get()).isEqualTo(1); assertThat(sequence()).isEqualTo(sequence + 1);
        assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM chat_message WHERE merchant_id=? AND conversation_id=? AND execution_id=? AND role='ASSISTANT'",
                Long.class, merchant, conversation, id)).isEqualTo(1);
    }

    /** 真实事务执行原 SQL，仅在 COMMIT 边界注入确认丢失；UNKNOWN 故意保留原连接行锁。 */
    private final class CommitFault implements PlatformTransactionManager {
        final String mode;
        final AtomicInteger commits = new AtomicInteger();
        TransactionStatus first;
        Long originalConnection;
        Long verificationConnection;
        CommitFault(String mode) { this.mode = mode; }
        @Override public TransactionStatus getTransaction(TransactionDefinition definition) { return manager.getTransaction(definition); }
        @Override public void commit(TransactionStatus status) {
            if (commits.incrementAndGet() == 1) {
                first = status; originalConnection = jdbc.queryForObject("SELECT CONNECTION_ID()", Long.class);
                if (mode.equals("COMMITTED")) manager.commit(status);
                if (mode.equals("ROLLED_BACK")) manager.rollback(status);
                throw new TransactionSystemException("controlled commit acknowledgement loss");
            }
            manager.commit(status);
        }
        @Override public void rollback(TransactionStatus status) { manager.rollback(status); }
        void endOriginal() { if (first != null && !first.isCompleted()) manager.rollback(first); }
    }

    private FinishExecutionCommand normalCommand(long id, String status) {
        String messageStatus = status.equals("SUCCEEDED") || status.equals("PARTIAL") ? "COMPLETE" : "PARTIAL";
        return new FinishExecutionCommand(conversation, id, status, "正常 Finish 回答😀", messageStatus, null,
                null, null, "[]", "[]", null, status.equals("SUCCEEDED") ? null : "AGENT_EXECUTION_FAILED", null);
    }

    private AgentFinishService instance(ConversationMapper c, AgentExecutionMapper e, ChatMessageMapper m, ExecutionGrantService g) {
        return instance(c, e, m, g, manager);
    }
    private AgentFinishService instance(ConversationMapper c, AgentExecutionMapper e, ChatMessageMapper m, ExecutionGrantService g, PlatformTransactionManager transactions) {
        return new AgentFinishService(new AgentExecutionService(c, e, m, authentication, g, clock, json, transactions));
    }
    private static AgentFinishService.ExecutionScope scope(com.shoppilot.backend.entity.AgentExecution row) {
        return new AgentFinishService.ExecutionScope(row.getConversationId(), row.getId(), row.getRequestId());
    }
    private Map<String, Object> row(long id) {
        return jdbc.queryForMap("SELECT * FROM agent_execution WHERE id=? AND merchant_id=? AND user_id=?", id, merchant, user);
    }
    private long sequence() {
        return jdbc.queryForObject("SELECT next_message_seq FROM conversation WHERE id=? AND merchant_id=? AND user_id=?",
                Long.class, conversation, merchant, user);
    }
    private ResultCollector.Answer partial(AgentFinishService.ExecutionScope scope) {
        var validator = new EventValidator(new EventValidator.TrustedContext(scope.requestId(), scope.executionId().toString(), scope.conversationId().toString()));
        var collector = new ResultCollector(validator);
        var decoder = new SseDecoder(frame -> {
            if (frame instanceof SseDecoder.BusinessFrame business) collector.accept(validator.validate(business));
        });
        String[] events = {"status", "delta", "delta"};
        for (int i = 0; i < events.length; i++) {
            var data = new LinkedHashMap<String, Object>();
            data.put("requestId", scope.requestId()); data.put("execution_id", scope.executionId().toString());
            data.put("conversation_id", scope.conversationId().toString()); data.put("seq", i + 1);
            data.put("timestamp", "2026-11-13T02:00:01.000Z");
            if (i == 0) { data.put("stage", "planning"); data.put("message", "状态不进入正文"); }
            else data.put("text", i == 1 ? "  中文😀\n" : "第二段 e\u0301\r\n");
            decoder.accept(("event: " + events[i] + "\ndata: " + json.writeValueAsString(data) + "\n\n").getBytes(StandardCharsets.UTF_8));
        }
        return collector.partialAnswer().orElseThrow();
    }
}
