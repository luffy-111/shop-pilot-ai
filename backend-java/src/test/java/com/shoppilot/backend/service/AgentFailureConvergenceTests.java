package com.shoppilot.backend.service;

import com.shoppilot.backend.agent.sse.AgentEvent;
import com.shoppilot.backend.agent.sse.EventValidator;
import com.shoppilot.backend.agent.sse.ResultCollector;
import com.shoppilot.backend.agent.sse.SseDecoder;
import com.shoppilot.backend.common.exception.BusinessException;
import com.shoppilot.backend.common.exception.ErrorCode;
import com.shoppilot.backend.entity.AgentExecution;
import com.shoppilot.backend.entity.ChatMessage;
import com.shoppilot.backend.entity.Conversation;
import com.shoppilot.backend.mapper.AgentExecutionMapper;
import com.shoppilot.backend.mapper.ChatMessageMapper;
import com.shoppilot.backend.mapper.ConversationMapper;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.EnumSource;
import org.junit.jupiter.params.provider.NullSource;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.beans.BeanUtils;
import org.springframework.dao.DataAccessResourceFailureException;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.TransactionDefinition;
import org.springframework.transaction.TransactionSystemException;
import org.springframework.transaction.support.SimpleTransactionStatus;
import tools.jackson.databind.json.JsonMapper;

import java.nio.charset.StandardCharsets;
import java.time.Clock;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.locks.ReentrantLock;

import static com.shoppilot.backend.service.AgentFinishService.FailureReason.*;
import static org.assertj.core.api.Assertions.*;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

class AgentFailureConvergenceTests {
    private static final String REQUEST_ID = "abcdefab-abcd-abcd-abcd-abcdefabcdef";
    private static final Instant NOW = Instant.parse("2026-11-13T02:03:01.123Z");
    private static final JsonMapper JSON = JsonMapper.builder().build();
    private final AgentFinishService.ExecutionScope scope = new AgentFinishService.ExecutionScope(701L, 801L, REQUEST_ID);
    private final ConversationMapper conversations = mock(ConversationMapper.class);
    private final AgentExecutionMapper executions = mock(AgentExecutionMapper.class);
    private final ChatMessageMapper messages = mock(ChatMessageMapper.class);
    private final LoginAuthenticationService authentication = mock(LoginAuthenticationService.class);
    private final ExecutionGrantService grants = mock(ExecutionGrantService.class);
    private final PlatformTransactionManager manager = mock(PlatformTransactionManager.class);
    private final Store store = new Store();
    private final ThreadLocal<Tx> current = new ThreadLocal<>();
    private final AtomicInteger updates = new AtomicInteger();
    private AgentFinishService service;

    @BeforeEach
    void setup() {
        store.row.setId(801L); store.row.setMerchantId(1L); store.row.setUserId(101L); store.row.setConversationId(701L);
        store.row.setRequestId(REQUEST_ID); store.row.setExecutionSource("CHAT_API"); store.row.setStatus("RUNNING");
        store.row.setStartedAt(NOW.minusSeconds(181)); store.row.setDeadlineAt(NOW.minusSeconds(1));
        when(manager.getTransaction(any())).thenAnswer(call -> {
            TransactionDefinition definition = call.getArgument(0);
            assertThat(definition.getPropagationBehavior()).isEqualTo(TransactionDefinition.PROPAGATION_REQUIRES_NEW);
            assertThat(definition.getIsolationLevel()).isEqualTo(TransactionDefinition.ISOLATION_REPEATABLE_READ);
            assertThat(definition.getTimeout()).isEqualTo(5);
            assertThat(definition.isReadOnly()).isFalse();
            assertThat(current.get()).isNull();
            current.set(new Tx()); return new SimpleTransactionStatus();
        });
        doAnswer(call -> { finishTransaction(true); return null; }).when(manager).commit(any());
        doAnswer(call -> { finishTransaction(false); return null; }).when(manager).rollback(any());
        when(executions.findFailureOwner(801L)).thenAnswer(call -> {
            assertThat(current.get()).isNotNull();
            return new AgentExecutionMapper.FailureOwner(store.row.getMerchantId(), store.row.getUserId(), store.row.getConversationId());
        });
        when(conversations.lockOwned(1L, 101L, 701L)).thenAnswer(call -> {
            store.lock.lock();
            Tx tx = current.get(); tx.locked = true;
            tx.row = copy(store.row); tx.seq = store.seq; tx.messages = new ArrayList<>(store.messages);
            var conversation = new Conversation(); conversation.setId(701L); conversation.setNextMessageSeq(tx.seq);
            return conversation;
        });
        when(executions.lockOwned(1L, 101L, 701L, 801L)).thenAnswer(call -> {
            assertThat(current.get().locked).isTrue(); return current.get().row;
        });
        when(messages.insert(any())).thenAnswer(call -> {
            current.get().messages.add(call.getArgument(0)); return 1;
        });
        when(conversations.advanceSequence(eq(1L), eq(101L), eq(701L), any(), any())).thenAnswer(call -> {
            current.get().seq = call.getArgument(3); return 1;
        });
        when(conversations.touchOwned(eq(1L), eq(101L), eq(701L), any())).thenReturn(1);
        when(executions.convergeFailure(any())).thenAnswer(call -> { updates.incrementAndGet(); return 1; });
        when(grants.revokeBestEffort(any())).thenAnswer(call -> {
            assertThat(current.get()).isNull();
            assertThat(store.row.getStatus()).isNotEqualTo("RUNNING"); return true;
        });
        service = instance();
    }

    @ParameterizedTest
    @EnumSource(AgentFinishService.FailureReason.class)
    void frozenReasonsConvergeWithoutLoginAndCommitBeforeGrantRevocation(AgentFinishService.FailureReason reason) {
        String code = reason == TIMEOUT ? "AGENT_TIMEOUT" : "AGENT_EXECUTION_FAILED";
        String message = reason == TIMEOUT ? "Agent 执行超时" : "Agent 执行失败";
        var result = service.convergeFailure(scope, reason, null);
        assertThat(result.execution().getStatus()).isEqualTo("INTERRUPTED");
        assertThat(store.row.getStatus()).isEqualTo("INTERRUPTED");
        assertThat(store.row.getErrorCode()).isEqualTo(code); assertThat(store.row.getErrorMessage()).isEqualTo(message);
        assertThat(store.row.getFinishedAt()).isEqualTo(NOW); assertThat(store.row.getDurationMs()).isNull();
        assertThat(store.seq).isEqualTo(2); assertThat(store.messages).isEmpty();
        assertThat(result.grantRevoked()).isTrue();
        var order = inOrder(manager, executions, conversations, grants);
        order.verify(manager).getTransaction(any()); order.verify(executions).findFailureOwner(801L);
        order.verify(conversations).lockOwned(1L, 101L, 701L); order.verify(executions).lockOwned(1L, 101L, 701L, 801L);
        order.verify(conversations).touchOwned(1L, 101L, 701L, NOW);
        order.verify(executions).convergeFailure(any()); order.verify(manager).commit(any());
        order.verify(grants).revokeBestEffort(any());
        verifyNoInteractions(authentication);
        verify(executions, never()).finish(any()); verify(executions, never()).interrupt(any(), any(), any(), any(), any());
        verify(executions, never()).failGrant(any());
    }

    @Test
    void realValidatedDeltasRemainExactAndDoNotIncludeRejectedSuffixOrErrorText() {
        var flow = new Flow(); flow.delta("  中文😀\n"); flow.delta("第二段 e\u0301\r\n");
        assertThatThrownBy(() -> flow.send("delta", Map.of("text", "不得保存", "extra", true)))
                .isInstanceOf(EventValidator.ProtocolException.class);
        var answer = flow.collector.partialAnswer().orElseThrow();
        service.convergeFailure(scope, STREAM_FAILURE, answer);
        assertThat(store.messages).hasSize(1);
        var message = store.messages.get(0);
        assertThat(message.content()).isEqualTo("  中文😀\n第二段 e\u0301\r\n");
        assertThat(message.role()).isEqualTo("ASSISTANT"); assertThat(message.status()).isEqualTo("PARTIAL");
        assertThat(message.sourcesJson()).isNull(); assertThat(message.seqNo()).isEqualTo(2);
        assertThat(message.merchantId()).isEqualTo(1); assertThat(message.conversationId()).isEqualTo(701);
        assertThat(message.executionId()).isEqualTo(801); assertThat(store.seq).isEqualTo(3);
        assertThat(store.row.getModelProvider()).isNull(); assertThat(store.row.getModelName()).isNull();
        assertThat(store.row.getPromptTokens()).isNull(); assertThat(store.row.getCompletionTokens()).isNull();
        assertThat(store.row.getModelUsage()).isNull(); assertThat(store.row.getToolCalls()).isNull();
        assertThat(store.row.getResolvedContext()).isNull();
    }

    @Test
    void fullMockTextIsNotTruncated() {
        var flow = new Flow(); for (int i = 0; i < 16; i++) flow.delta("😀".repeat(1024));
        service.convergeFailure(scope, MISSING_DONE, flow.collector.partialAnswer().orElseThrow());
        assertThat(store.messages.get(0).content()).isEqualTo("😀".repeat(16384));
    }

    @ParameterizedTest
    @ValueSource(strings = {"", " ", "\t\n", "\u0085\u00a0\u3000"})
    void emptyOrWhitespaceAnswerDoesNotInsertOrAdvance(String text) {
        var header = header(2);
        service.convergeFailure(scope, MISSING_DONE, new ResultCollector.Answer(text, header, header, 1));
        assertThat(store.messages).isEmpty(); assertThat(store.seq).isEqualTo(2);
        verify(messages, never()).insert(any()); verify(conversations, never()).advanceSequence(any(), any(), any(), any(), any());
        assertThat(store.row.getStatus()).isEqualTo("INTERRUPTED");
    }

    @ParameterizedTest
    @NullSource
    @ValueSource(strings = {"OTHER", "chat_api", "CHAT_API "})
    void nullAndOtherSourcesNeverChange(String source) {
        store.row.setExecutionSource(source);
        expect(() -> service.convergeFailure(scope, STREAM_DISCONNECTED, answer()), ErrorCode.EXECUTION_SCOPE_DENIED);
        assertUnchanged(); verifyNoInteractions(grants);
    }

    @ParameterizedTest
    @ValueSource(strings = {"SUCCEEDED", "PARTIAL", "FAILED", "INTERRUPTED"})
    void existingTerminalIsNotOverwrittenOrGivenAnotherMessage(String terminal) {
        store.row.setStatus(terminal); store.row.setFinishedAt(NOW.minusSeconds(1)); store.row.setErrorCode("MODEL_CALL_FAILED");
        store.messages.add(new ChatMessage(9L, 1L, 701L, 801L, 2L, "ASSISTANT", "已有正文", "COMPLETE", null, null, null));
        store.seq = 3;
        var result = service.convergeFailure(scope, STREAM_FAILURE, answer());
        assertThat(result.execution().getStatus()).isEqualTo(terminal);
        assertThat(store.row.getErrorCode()).isEqualTo("MODEL_CALL_FAILED");
        assertThat(store.row.getFinishedAt()).isEqualTo(NOW.minusSeconds(1));
        assertThat(store.seq).isEqualTo(3); assertThat(store.messages).hasSize(1);
        verify(executions, never()).convergeFailure(any()); verifyNoInteractions(messages);
    }

    @ParameterizedTest
    @ValueSource(strings = {"merchant", "user", "conversation", "execution", "request", "null-request", "missing"})
    void lockedExecutionOwnershipAndOriginalRequestMustMatch(String mismatch) {
        doAnswer(call -> {
            var row = current.get().row;
            switch (mismatch) {
                case "merchant" -> row.setMerchantId(2L);
                case "user" -> row.setUserId(102L);
                case "conversation" -> row.setConversationId(702L);
                case "execution" -> row.setId(802L);
                case "request" -> row.setRequestId("11111111-1111-1111-1111-111111111111");
                case "null-request" -> row.setRequestId(null);
                default -> { return null; }
            }
            return row;
        }).when(executions).lockOwned(1L, 101L, 701L, 801L);
        expect(() -> service.convergeFailure(scope, STREAM_FAILURE, answer()),
                mismatch.equals("missing") ? ErrorCode.RESOURCE_NOT_FOUND : ErrorCode.EXECUTION_SCOPE_DENIED);
        assertUnchanged(); verifyNoInteractions(grants);
    }

    @Test
    void discoveryDoesNotAuthorizeDifferentConversationOrMissingExecution() {
        doReturn(null).when(executions).findFailureOwner(801L);
        expect(() -> service.convergeFailure(scope, STREAM_FAILURE, null), ErrorCode.RESOURCE_NOT_FOUND);
        verifyNoInteractions(conversations, messages, grants); assertUnchanged();
    }

    @Test
    void conversationOwnershipMustAlsoBeProvedByTheLockedDatabaseQuery() {
        doReturn(null).when(conversations).lockOwned(1L, 101L, 701L);
        expect(() -> service.convergeFailure(scope, STREAM_FAILURE, null), ErrorCode.RESOURCE_NOT_FOUND);
        verify(executions, never()).lockOwned(any(), any(), any(), any()); assertUnchanged();
    }

    @Test
    void latestLockedSourceIsUsedInsteadOfDiscoverySnapshot() {
        doAnswer(call -> { current.get().row.setExecutionSource(null); return current.get().row; })
                .when(executions).lockOwned(1L, 101L, 701L, 801L);
        expect(() -> service.convergeFailure(scope, TIMEOUT, null), ErrorCode.EXECUTION_SCOPE_DENIED);
        assertUnchanged();
    }

    @Test
    void mismatchedDiscoveredConversationCannotBeUsedAsOwnershipProof() {
        doReturn(new AgentExecutionMapper.FailureOwner(1L, 101L, 702L)).when(executions).findFailureOwner(801L);
        expect(() -> service.convergeFailure(scope, STREAM_FAILURE, null), ErrorCode.EXECUTION_SCOPE_DENIED);
        assertUnchanged(); verifyNoInteractions(grants);
    }

    @ParameterizedTest
    @ValueSource(longs = {0, -1, Long.MAX_VALUE})
    void invalidSequenceNeverInsertsOrCommits(long sequence) {
        store.seq = sequence;
        expect(() -> service.convergeFailure(scope, STREAM_FAILURE, answer()), ErrorCode.INTERNAL_ERROR);
        assertThat(store.row.getStatus()).isEqualTo("RUNNING"); assertThat(store.seq).isEqualTo(sequence);
        assertThat(store.messages).isEmpty(); verify(messages, never()).insert(any()); verifyNoInteractions(grants);
    }

    @Test
    void noDeltaAndOnlyWhitespaceInTheActualCollectorDoNotCreateMessageCandidates() {
        var flow = new Flow(); flow.delta("\u0085\u00a0\u3000\t\n");
        assertThat(flow.collector.partialAnswer()).isEmpty();
        service.convergeFailure(scope, MISSING_DONE, flow.collector.partialAnswer().orElse(null));
        assertThat(store.messages).isEmpty(); assertThat(store.seq).isEqualTo(2);
    }

    @ParameterizedTest
    @ValueSource(longs = {-1000, 1000})
    void nonTimeoutConvergenceDoesNotUseTheNormalFinishDeadlineGate(long offset) {
        store.row.setDeadlineAt(NOW.plusMillis(offset));
        service.convergeFailure(scope, STREAM_FAILURE, answer());
        assertThat(store.row.getStatus()).isEqualTo("INTERRUPTED");
        assertThat(store.row.getErrorCode()).isEqualTo("AGENT_EXECUTION_FAILED"); assertThat(store.messages).hasSize(1);
    }

    @ParameterizedTest
    @ValueSource(strings = {"message", "sequence", "execution", "touch"})
    void failureAtAnyWriteRollsBackAllStagedChanges(String step) {
        if (step.equals("message")) doReturn(0).when(messages).insert(any());
        if (step.equals("sequence")) doReturn(0).when(conversations).advanceSequence(any(), any(), any(), any(), any());
        if (step.equals("execution")) doReturn(0).when(executions).convergeFailure(any());
        if (step.equals("touch")) doReturn(0).when(conversations).touchOwned(any(), any(), any(), any());
        expect(() -> service.convergeFailure(scope, STREAM_FAILURE, step.equals("touch") ? null : answer()), ErrorCode.INTERNAL_ERROR);
        assertUnchanged(); verify(manager).rollback(any()); verify(manager, never()).commit(any()); verifyNoInteractions(grants);
    }

    @Test
    void databaseExceptionIsSanitizedAndNeverRetried() {
        doThrow(new DataAccessResourceFailureException("secret-grant-password" )).when(executions).convergeFailure(any());
        expect(() -> service.convergeFailure(scope, STREAM_FAILURE, answer()), ErrorCode.DATA_SERVICE_UNAVAILABLE);
        assertUnchanged(); verify(executions, times(1)).convergeFailure(any()); verifyNoInteractions(grants);
    }

    @Test
    void sequentialCallsPreserveFirstTerminalAndOnlyInsertOnce() {
        service.convergeFailure(scope, STREAM_FAILURE, answer());
        service.convergeFailure(scope, TIMEOUT, null);
        assertThat(store.messages).hasSize(1); assertThat(store.seq).isEqualTo(3);
        assertThat(store.row.getErrorCode()).isEqualTo("AGENT_EXECUTION_FAILED");
        assertThat(updates.get()).isEqualTo(1); verify(messages, times(1)).insert(any());
    }

    @Test
    void independentServicesRaceThroughSharedTransactionLocksOnlyOneWrites() throws Exception {
        var other = instance(); var gate = new CountDownLatch(1); var pool = Executors.newFixedThreadPool(2);
        try {
            var first = pool.submit(() -> { gate.await(); return service.convergeFailure(scope, STREAM_FAILURE, answer()); });
            var second = pool.submit(() -> { gate.await(); return other.convergeFailure(scope, TIMEOUT, answer()); });
            gate.countDown();
            assertThat(first.get(5, TimeUnit.SECONDS).execution().getStatus()).isEqualTo("INTERRUPTED");
            assertThat(second.get(5, TimeUnit.SECONDS).execution().getStatus()).isEqualTo("INTERRUPTED");
            assertThat(updates.get()).isEqualTo(1); assertThat(store.messages).hasSize(1); assertThat(store.seq).isEqualTo(3);
        } finally { pool.shutdownNow(); assertThat(pool.awaitTermination(5, TimeUnit.SECONDS)).isTrue(); }
    }

    @Test
    void revocationFailureDoesNotRollBackCommittedPartialAnswer() {
        doReturn(false).when(grants).revokeBestEffort(any());
        var result = service.convergeFailure(scope, MISSING_DONE, answer());
        assertThat(result.grantRevoked()).isFalse(); assertThat(store.row.getStatus()).isEqualTo("INTERRUPTED");
        assertThat(store.messages).hasSize(1); verify(manager).commit(any()); verify(manager, never()).rollback(any());
    }

    @Test
    void unknownCommitDoesNotReinsertRevokeOrClaimSuccess() {
        doAnswer(call -> { finishTransaction(true); throw new TransactionSystemException("unknown commit secret"); })
                .when(manager).commit(any());
        expect(() -> service.convergeFailure(scope, MISSING_DONE, answer()), ErrorCode.DATA_SERVICE_UNAVAILABLE);
        assertThat(store.row.getStatus()).isEqualTo("INTERRUPTED"); assertThat(store.messages).hasSize(1);
        verify(messages, times(1)).insert(any()); verify(executions, times(1)).convergeFailure(any());
        verifyNoInteractions(grants); verify(executions, times(1)).findFailureOwner(801L);
    }

    @ParameterizedTest
    @ValueSource(longs = {-1, 0, 1})
    void timeoutRequiresJavaDeadlineToHaveElapsed(long offset) {
        store.row.setDeadlineAt(NOW.plusMillis(offset));
        if (offset <= 0) assertThat(service.convergeFailure(scope, TIMEOUT, null).execution().getStatus()).isEqualTo("INTERRUPTED");
        else { assertThatThrownBy(() -> service.convergeFailure(scope, TIMEOUT, null)).isInstanceOf(IllegalArgumentException.class); assertUnchanged(); }
    }

    @Test
    void invalidClockOrDatabaseStateCannotCreateATerminal() {
        store.row.setStartedAt(NOW.plusSeconds(1));
        expect(() -> service.convergeFailure(scope, STREAM_FAILURE, null), ErrorCode.INTERNAL_ERROR); assertUnchanged();
        store.row.setStartedAt(NOW.minusSeconds(181)); store.row.setStatus("UNKNOWN");
        expect(() -> service.convergeFailure(scope, STREAM_FAILURE, null), ErrorCode.INTERNAL_ERROR);
        assertThat(updates.get()).isZero(); verifyNoInteractions(grants);
    }

    @ParameterizedTest
    @ValueSource(strings = {"null-text", "null-first", "null-last", "request", "execution", "conversation", "zero-seq", "reverse", "zero-count", "large-count", "over-limit", "bad-utf8"})
    void invalidAnswerIsRejectedBeforeAnyDatabaseWork(String kind) {
        var first = header(2); var last = header(3); String text = "有效正文"; long count = 2;
        switch (kind) {
            case "null-text" -> text = null;
            case "null-first" -> first = null;
            case "null-last" -> last = null;
            case "request" -> first = new AgentEvent.Header("11111111-1111-1111-1111-111111111111", "801", "701", 2, NOW);
            case "execution" -> last = new AgentEvent.Header(REQUEST_ID, "802", "701", 3, NOW);
            case "conversation" -> last = new AgentEvent.Header(REQUEST_ID, "801", "702", 3, NOW);
            case "zero-seq" -> first = header(0);
            case "reverse" -> first = header(4);
            case "zero-count" -> count = 0;
            case "large-count" -> count = 3;
            case "over-limit" -> text = "😀".repeat(16385);
            default -> text = "\ud800";
        }
        var invalid = new ResultCollector.Answer(text, first, last, count);
        assertThatThrownBy(() -> service.convergeFailure(scope, STREAM_FAILURE, invalid)).isInstanceOf(IllegalArgumentException.class)
                .hasMessage("Invalid Java partial answer").hasNoCause();
        verifyNoInteractions(manager, executions, conversations, messages, grants, authentication);
    }

    @Test
    void invalidScopeOrReasonCannotEnterTransaction() {
        assertThatThrownBy(() -> service.convergeFailure(null, STREAM_FAILURE, null)).isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> service.convergeFailure(scope, null, null)).isInstanceOf(IllegalArgumentException.class);
        assertThat(AgentFinishService.FailureReason.values()).extracting(Enum::name)
                .containsExactly("TIMEOUT", "TRUSTED_USER_CANCEL", "STREAM_DISCONNECTED", "MISSING_DONE", "STREAM_FAILURE");
        verifyNoInteractions(manager, executions, conversations, messages, grants, authentication);
    }

    private AgentFinishService instance() {
        return new AgentFinishService(new AgentExecutionService(conversations, executions, messages, authentication, grants,
                Clock.fixed(NOW, ZoneOffset.UTC), JSON, manager));
    }

    private void finishTransaction(boolean commit) {
        Tx tx = current.get();
        try {
            if (commit && tx.locked) { store.row = copy(tx.row); store.seq = tx.seq; store.messages = tx.messages; }
        } finally { current.remove(); if (tx.locked) store.lock.unlock(); }
    }

    private void assertUnchanged() {
        assertThat(store.row.getStatus()).isEqualTo("RUNNING"); assertThat(store.row.getFinishedAt()).isNull();
        assertThat(store.messages).isEmpty(); assertThat(store.seq).isEqualTo(2);
    }

    private static AgentExecution copy(AgentExecution source) {
        var target = new AgentExecution(); BeanUtils.copyProperties(source, target); return target;
    }

    private static AgentEvent.Header header(long seq) { return new AgentEvent.Header(REQUEST_ID, "801", "701", seq, NOW); }
    private static ResultCollector.Answer answer() {
        var flow = new Flow(); flow.delta("已验证的部分回答😀"); return flow.collector.partialAnswer().orElseThrow();
    }
    private static void expect(Runnable action, ErrorCode code) {
        assertThatThrownBy(action::run).isInstanceOfSatisfying(BusinessException.class, error -> {
            assertThat(error.getErrorCode()).isEqualTo(code); assertThat(error.getCause()).isNull();
            assertThat(error.getMessage()).doesNotContain("secret");
        });
    }

    // 仅用于隔离测试的事务模型；不能代替真实 MySQL SQL、行锁及回滚验收。
    private static final class Store {
        final ReentrantLock lock = new ReentrantLock();
        AgentExecution row = new AgentExecution(); long seq = 2; List<ChatMessage> messages = new ArrayList<>();
    }
    private static final class Tx {
        boolean locked; AgentExecution row; long seq; List<ChatMessage> messages;
    }

    private static final class Flow {
        final EventValidator validator = new EventValidator(new EventValidator.TrustedContext(REQUEST_ID, "801", "701"));
        final ResultCollector collector = new ResultCollector(validator);
        final SseDecoder decoder = new SseDecoder(frame -> {
            if (frame instanceof SseDecoder.BusinessFrame business) collector.accept(validator.validate(business));
        });
        long seq = 1;
        Flow() { send("status", Map.of("stage", "planning", "message", "状态不能作为回答")); }
        void delta(String text) { send("delta", Map.of("text", text)); }
        void send(String event, Map<String, Object> fields) {
            var data = new LinkedHashMap<String, Object>();
            data.put("requestId", REQUEST_ID); data.put("execution_id", "801"); data.put("conversation_id", "701");
            data.put("seq", seq); data.put("timestamp", "2026-11-13T02:00:01.000Z"); data.putAll(fields);
            decoder.accept(("event: " + event + "\ndata: " + JSON.writeValueAsString(data) + "\n\n").getBytes(StandardCharsets.UTF_8)); seq++;
        }
    }
}
