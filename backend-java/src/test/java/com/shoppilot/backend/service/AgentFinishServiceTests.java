package com.shoppilot.backend.service;

import com.shoppilot.backend.agent.sse.AgentEvent;
import com.shoppilot.backend.agent.sse.EventValidator;
import com.shoppilot.backend.agent.sse.ResultCollector;
import com.shoppilot.backend.agent.sse.SseDecoder;
import com.shoppilot.backend.common.auth.ExecutionIdentity;
import com.shoppilot.backend.common.auth.LoginPrincipal;
import com.shoppilot.backend.common.exception.BusinessException;
import com.shoppilot.backend.common.exception.ErrorCode;
import com.shoppilot.backend.dto.FinishExecutionCommand;
import com.shoppilot.backend.entity.AgentExecution;
import com.shoppilot.backend.entity.ChatMessage;
import com.shoppilot.backend.entity.Conversation;
import com.shoppilot.backend.entity.SysUser;
import com.shoppilot.backend.mapper.AgentExecutionMapper;
import com.shoppilot.backend.mapper.AgentToolReceiptMapper;
import com.shoppilot.backend.mapper.ChatMessageMapper;
import com.shoppilot.backend.mapper.ConversationMapper;
import com.shoppilot.backend.mapper.KnowledgeDocumentMapper;
import com.shoppilot.backend.vo.MessageView;
import com.shoppilot.backend.vo.UserView;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.NullSource;
import org.junit.jupiter.params.provider.ValueSource;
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
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicReference;

import static org.assertj.core.api.Assertions.*;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

class AgentFinishServiceTests {
    private static final JsonMapper JSON = JsonMapper.builder().build();
    private static final Instant NOW = Instant.parse("2026-11-13T02:00:05.123Z");
    private static final String REQUEST_ID = "abcdefab-abcd-abcd-abcd-abcdefabcdef";
    private static final String OTHER_REQUEST_ID = "11111111-1111-1111-1111-111111111111";
    private final ConversationMapper conversations = mock(ConversationMapper.class);
    private final AgentExecutionMapper executions = mock(AgentExecutionMapper.class);
    private final ChatMessageMapper messages = mock(ChatMessageMapper.class);
    private final LoginAuthenticationService authentication = mock(LoginAuthenticationService.class);
    private final ExecutionGrantService grants = mock(ExecutionGrantService.class);
    private final PlatformTransactionManager manager = mock(PlatformTransactionManager.class);
    private final AtomicBoolean inTransaction = new AtomicBoolean();
    private final ExecutionIdentity identity = identity();
    private final AgentFinishService.ExecutionScope scope = new AgentFinishService.ExecutionScope(701L, 801L, REQUEST_ID);
    private final Clock clock = Clock.fixed(NOW, ZoneOffset.UTC);
    private AgentExecution row;
    private AgentExecutionService executionService;
    private AgentFinishService service;

    @ParameterizedTest
    @ValueSource(strings = {"ok", "empty", "disabled", "query", "revoked", "processing", "old", "other-tenant", "config",
                            "tampered", "archived", "transaction-failed", "commit-unknown", "unified-ok", "unified-query",
                            "unified-revoked", "unified-tampered", "unified-other-tenant", "unified-commit-unknown"})
    void signedPythonKnowledgeTerminalRequiresLiveAuthorityAndCommittedSnapshot(String fixtureCase) throws Exception {
        boolean unified = fixtureCase.startsWith("unified-");
        String scenario = unified ? fixtureCase.substring("unified-".length()) : fixtureCase;
        var validator = new EventValidator(new EventValidator.TrustedContext(REQUEST_ID, "801", "701"), true, true, unified);
        var collector = new ResultCollector(validator);
        var decoder = new SseDecoder(frame -> collector.accept(validator.validate((SseDecoder.BusinessFrame) frame)));
        String resource = unified ? "/batch05/knowledge-unified.sse"
                : scenario.equals("empty") ? "/batch05/knowledge-empty.sse" : "/batch05/knowledge.sse";
        try (var fixture = getClass().getResourceAsStream(resource)) {
            assertThat(fixture).isNotNull();
            decoder.accept(fixture.readAllBytes());
        }
        decoder.endOfInput();
        var done = collector.endOfInput().done();
        var report = ((AgentEvent.RealExecutionResult) done.executionResult()).knowledge();
        assertThat(collector.partialAnswer()).isEmpty();
        var receipts = mock(AgentToolReceiptMapper.class);
        var documents = mock(KnowledgeDocumentMapper.class);
        var authority = new KnowledgeCandidateEvidence(grants, documents, "test_collection", "knowledge-dense-v1",
                scenario.equals("archived") ? "1:25" : "2:25");
        var verifier = new AgentResultEvidenceVerifier(receipts, manager, clock, JSON);
        var knowledge = new KnowledgeFinishEvidence(grants, messages, documents, authority, "offline-knowledge-cross-language-key");
        assertThat(knowledge.validProof(identity, scope, report)).isTrue();
        assertThat(knowledge.validProof(identity, new AgentFinishService.ExecutionScope(701L, 999L, REQUEST_ID), report)).isFalse();
        if (unified) {
            var other = new ExecutionIdentity(2L, 102L, new LoginSessionService.SessionIdentity(
                    identity.session().key(), identity.session().value(), 102L, 2L, "MERCHANT_ADMIN"));
            assertThat(knowledge.validProof(other, scope, report)).isFalse();
            assertThat(knowledge.validProof(identity, scope, new AgentEvent.KnowledgeReport(
                    report.toolCallId(), "更改查询", report.quotes(), report.proof(), report.proofVersion()))).isFalse();
        }
        if (!scenario.equals("disabled")) verifier.configureKnowledge(knowledge);
        if (scenario.equals("tampered")) {
            var copied = (AgentEvent.RealExecutionResult) done.executionResult();
            var source = report.quotes().get(0);
            var forged = new AgentEvent.KnowledgeQuote(source.documentId(), source.chunkId(), source.indexAttempt(),
                    source.indexConfigId(), null, null, "伪造销售额");
            done = new AgentEvent.Done(done.header(), done.status(), new AgentEvent.RealExecutionResult(copied.modelProvider(),
                    copied.modelName(), copied.promptTokens(), copied.completionTokens(), copied.modelUsage(), copied.toolCalls(),
                    null, null, null, true, new AgentEvent.KnowledgeReport(
                            report.toolCallId(), report.query(), List.of(forged), report.proof(), report.proofVersion())));
        }
        when(receipts.readEvidence(eq(1L), eq(101L), eq(701L), eq(801L), eq(REQUEST_ID), any(), anyLong()))
                .thenReturn(List.of(new AgentToolReceiptMapper.EvidenceRow(801L, null, null, null, null, null, null, null)));
        when(messages.lockRole(1L, 701L, 801L, "USER")).thenReturn(new ChatMessage(1L, 1L, 701L, 801L, 1L,
                "USER", scenario.equals("query") ? "你好" : unified ? "退货规则是什么？" : "知识库：退货规则",
                "COMPLETE", null, NOW, NOW));
        when(documents.lockReadyEvidence(1L, List.of(25L))).thenAnswer(call -> {
            assertThat(inTransaction).isTrue();
            if (scenario.equals("processing")) return List.of();
            return List.of(new KnowledgeDocumentMapper.ReadyEvidence(25L, scenario.equals("other-tenant") ? 2L : 1L,
                    "policy.md", scenario.equals("old") ? 1 : 2, 1, "qwen", "text-embedding-v4", 1024, "test_collection",
                    scenario.equals("config") ? "different" : "knowledge-dense-v1"));
        });
        when(messages.readyDocuments(1L, List.of(25L))).thenReturn(List.of(new ChatMessageMapper.ReadyDocument(25L, "policy.md")));
        if (scenario.equals("revoked")) doThrow(new BusinessException(ErrorCode.EXECUTION_GRANT_INVALID)).when(grants)
                .verifyKnowledgeFinish(identity, scope);
        if (scenario.equals("transaction-failed")) when(messages.insert(any())).thenReturn(0);
        if (scenario.equals("commit-unknown")) {
            doAnswer(call -> { inTransaction.set(false); throw new TransactionSystemException("uncertain"); }).when(manager).commit(any());
        }
        final var validated = done;
        if (scenario.equals("ok")) {
            var result = executionService.finishReal(identity, scope, row.getDeadlineAt(), validated, verifier);
            assertThat(result.committedAnswer()).contains("[1] 退货规则：七天内退款。");
            assertThat(result.committedSources()).hasSize(1);
            assertThat(result.committedSources().get(0).originalFilename()).isEqualTo("policy.md");
            var inserted = org.mockito.ArgumentCaptor.forClass(ChatMessage.class);
            verify(messages).insert(inserted.capture());
            var stored = inserted.getValue();
            var history = MessageView.from(new ChatMessage(9L, stored.merchantId(), stored.conversationId(), stored.executionId(),
                    stored.seqNo(), stored.role(), stored.content(), stored.status(), stored.sourcesJson(), NOW, NOW), JSON);
            assertThat(history.sources()).isEqualTo(result.committedSources());
            assertThat(row.getToolCalls()).contains("search_store_knowledge", "hit_count", "policy.md")
                    .doesNotContain(report.proof(), "七天内退款", "index_attempt");
            var order = inOrder(conversations, executions, documents, messages, manager, grants);
            order.verify(conversations).lockOwned(1L, 101L, 701L);
            order.verify(executions).lockOwned(1L, 101L, 701L, 801L);
            order.verify(documents).lockReadyEvidence(1L, List.of(25L));
            order.verify(messages).insert(any());
            order.verify(conversations).advanceSequence(1L, 101L, 701L, 3L, NOW);
            order.verify(manager).commit(any());
            order.verify(grants).revokeBestEffort(row);
        } else if (scenario.equals("empty")) {
            var result = executionService.finishReal(identity, scope, row.getDeadlineAt(), validated, verifier);
            assertThat(result.committedAnswer()).isEqualTo(KnowledgeFinishEvidence.NO_EVIDENCE);
            assertThat(result.committedSources()).isEmpty();
            assertThat(JSON.readTree(row.getToolCalls()).get(0).get("result").get("hit_count").asInt()).isZero();
            verifyNoInteractions(documents);
        } else {
            var action = (Runnable) () -> executionService.finishReal(identity, scope, row.getDeadlineAt(), validated, verifier);
            if (scenario.equals("commit-unknown")) {
                assertThatThrownBy(action::run).isInstanceOfSatisfying(AgentExecutionService.CommitVerificationException.class,
                        failure -> assertThat(failure.getOutcome()).isEqualTo(AgentExecutionService.CommitOutcome.UNKNOWN));
            } else {
                expect(action, scenario.equals("revoked") ? ErrorCode.EXECUTION_GRANT_INVALID
                        : scenario.equals("transaction-failed") ? ErrorCode.INTERNAL_ERROR : ErrorCode.UPSTREAM_PROTOCOL_ERROR);
                verify(conversations, never()).advanceSequence(any(), any(), any(), any(), any());
                if (!scenario.equals("transaction-failed")) verify(messages, never()).insert(any());
                verify(manager).rollback(any());
            }
            verify(grants, never()).revokeBestEffort(any());
        }
    }

    @ParameterizedTest
    @ValueSource(strings = {"legacy", "version", "stage", "no-proof-version"})
    void unifiedTerminalRejectsVersionConfusionAndMissingSemanticApproval(String scenario) throws Exception {
        var validator = new EventValidator(new EventValidator.TrustedContext(REQUEST_ID, "801", "701"), true, true,
                !scenario.equals("legacy"));
        var decoder = new SseDecoder(frame -> validator.validate((SseDecoder.BusinessFrame) frame));
        try (var fixture = getClass().getResourceAsStream("/batch05/knowledge-unified.sse")) {
            assertThat(fixture).isNotNull();
            String stream = new String(fixture.readAllBytes(), StandardCharsets.UTF_8);
            stream = switch (scenario) {
                case "version" -> stream.replace("\"proof_version\":2", "\"proof_version\":3");
                case "stage" -> stream.replace("\"stage\":\"REVIEW\"", "\"stage\":\"AGENT\"");
                case "no-proof-version" -> stream.replace(",\"proof_version\":2", "");
                default -> stream;
            };
            var wire = stream.getBytes(StandardCharsets.UTF_8);
            assertThatThrownBy(() -> decoder.accept(wire)).isInstanceOf(EventValidator.ProtocolException.class);
        }
    }

    @BeforeEach
    void setup() {
        row = new AgentExecution();
        row.setId(801L); row.setMerchantId(1L); row.setUserId(101L); row.setConversationId(701L);
        row.setRequestId(REQUEST_ID); row.setExecutionSource("CHAT_API"); row.setStatus("RUNNING");
        row.setStartedAt(NOW.minusSeconds(5)); row.setDeadlineAt(NOW.plusSeconds(175));
        var conversation = new Conversation();
        conversation.setId(701L); conversation.setNextMessageSeq(2L);
        when(authentication.authenticateSession(identity.session())).thenReturn(new LoginPrincipal(UserView.from(
                new SysUser(101L, 1L, "test-user", "redacted", "测试", "MERCHANT_ADMIN", "ACTIVE", "ACTIVE"))));
        when(manager.getTransaction(any())).thenAnswer(call -> {
            TransactionDefinition definition = call.getArgument(0);
            assertThat(definition.getPropagationBehavior()).isEqualTo(TransactionDefinition.PROPAGATION_REQUIRES_NEW);
            assertThat(definition.getIsolationLevel()).isEqualTo(TransactionDefinition.ISOLATION_REPEATABLE_READ);
            assertThat(definition.getTimeout()).isEqualTo(5);
            assertThat(definition.isReadOnly()).isFalse();
            assertThat(inTransaction.getAndSet(true)).isFalse();
            return new SimpleTransactionStatus();
        });
        doAnswer(call -> { assertThat(inTransaction.getAndSet(false)).isTrue(); return null; }).when(manager).commit(any());
        doAnswer(call -> { assertThat(inTransaction.getAndSet(false)).isTrue(); return null; }).when(manager).rollback(any());
        when(conversations.lockOwned(1L, 101L, 701L)).thenReturn(conversation);
        when(executions.lockOwned(1L, 101L, 701L, 801L)).thenAnswer(call -> {
            assertThat(inTransaction.get()).isTrue();
            return row;
        });
        when(messages.insert(any())).thenReturn(1);
        when(conversations.advanceSequence(any(), any(), any(), any(), any())).thenReturn(1);
        when(conversations.touchOwned(any(), any(), any(), any())).thenReturn(1);
        when(executions.finish(any())).thenReturn(1);
        when(executions.interrupt(any(), any(), any(), any(), any())).thenReturn(1);
        when(grants.revokeBestEffort(any())).thenAnswer(call -> {
            assertThat(inTransaction.get()).isFalse();
            return true;
        });
        executionService = executionService(clock);
        service = new AgentFinishService(executionService);
    }

    @ParameterizedTest
    @ValueSource(strings = {"SUCCEEDED", "PARTIAL", "FAILED", "INTERRUPTED"})
    void allLegalDoneStatusesUseNormalFinishWithOriginalTextAndMockMetadata(String status) {
        var flow = completed(status, "  中文😀\n", "第二段 e\u0301\r\n");
        var result = service.finishCollected(identity, scope, flow.collector);
        String expectedMessageStatus = Map.of("SUCCEEDED", "COMPLETE", "PARTIAL", "COMPLETE",
                "FAILED", "PARTIAL", "INTERRUPTED", "PARTIAL").get(status);
        assertThat(result.execution()).isSameAs(row);
        assertThat(row.getStatus()).isEqualTo(status);
        assertThat(row.getFinishedAt()).isEqualTo(NOW);
        assertThat(row.getDurationMs()).isEqualTo(5000L);
        assertThat(row.getModelProvider()).isNull(); assertThat(row.getModelName()).isNull();
        assertThat(row.getPromptTokens()).isNull(); assertThat(row.getCompletionTokens()).isNull();
        assertThat(row.getModelUsage()).isEqualTo("[]"); assertThat(row.getToolCalls()).isEqualTo("[]");
        assertThat(row.getResolvedContext()).isNull();
        assertThat(row.getErrorCode()).isEqualTo(status.equals("SUCCEEDED") ? null : "TOOL_CALL_FAILED");
        assertThat(row.getErrorMessage()).isEqualTo(status.equals("SUCCEEDED") ? null : ErrorCode.TOOL_CALL_FAILED.getMessage());
        assertThat(result.grantRevoked()).isTrue();
        var order = inOrder(authentication, manager, conversations, executions, messages, grants);
        order.verify(authentication).authenticateSession(identity.session());
        order.verify(manager).getTransaction(any());
        order.verify(conversations).lockOwned(1L, 101L, 701L);
        order.verify(executions).lockOwned(1L, 101L, 701L, 801L);
        order.verify(messages).insert(argThat(message -> message.merchantId() == 1L && message.conversationId() == 701L
                && message.executionId() == 801L && message.seqNo() == 2L && message.role().equals("ASSISTANT")
                && message.status().equals(expectedMessageStatus) && message.content().equals("  中文😀\n第二段 e\u0301\r\n")
                && message.sourcesJson() == null));
        order.verify(conversations).advanceSequence(1L, 101L, 701L, 3L, NOW);
        order.verify(executions).finish(row);
        order.verify(manager).commit(any());
        order.verify(grants).revokeBestEffort(row);
        verify(manager, never()).rollback(any());
        verify(executions, never()).interrupt(any(), any(), any(), any(), any());
        verify(executions, never()).failGrant(any());
    }

    @ParameterizedTest
    @ValueSource(booleans = {true, false})
    void optionalSourcesKeepNullAndEmptyArrayDistinct(boolean includeSources) {
        var flow = new Flow();
        flow.status();
        if (includeSources) flow.send("sources", Map.of("items", List.of()));
        flow.delta("回答"); flow.done("SUCCEEDED"); flow.complete();
        service.finishCollected(identity, scope, flow.collector);
        verify(messages).insert(argThat(message -> includeSources ? "[]".equals(message.sourcesJson()) : message.sourcesJson() == null));
    }

    @ParameterizedTest
    @ValueSource(strings = {"FAILED", "INTERRUPTED"})
    void absentAnswerDoesNotCreateAssistantOrAdvanceSequence(String status) {
        var flow = completed(status);
        assertThat(service.finishCollected(identity, scope, flow.collector).execution().getStatus()).isEqualTo(status);
        verify(messages, never()).insert(any());
        verify(conversations, never()).advanceSequence(any(), any(), any(), any(), any());
        verify(conversations).touchOwned(1L, 101L, 701L, NOW);
        verify(executions).finish(row); verify(manager).commit(any());
    }

    @ParameterizedTest
    @ValueSource(strings = {" \n\t", "\u00a0\u0085\u202f\u3000", "\u001c\u001f"})
    void whitespaceOnlyCollectorAnswerNeverBecomesAnAssistant(String whitespace) {
        var flow = completed("INTERRUPTED", whitespace);
        service.finishCollected(identity, scope, flow.collector);
        verify(messages, never()).insert(any());
        verify(conversations, never()).advanceSequence(any(), any(), any(), any(), any());
        assertThat(row.getStatus()).isEqualTo("INTERRUPTED");
    }

    @Test
    void doesNotTruncateTheFullValidatedUnicodeTextBudget() {
        var flow = new Flow(); flow.status();
        for (int i = 0; i < 16; i++) flow.delta("😀".repeat(1024));
        flow.done("SUCCEEDED"); flow.complete();
        service.finishCollected(identity, scope, flow.collector);
        verify(messages).insert(argThat(message -> message.content().equals("😀".repeat(16384))
                && message.content().getBytes(StandardCharsets.UTF_8).length == 65536));
    }

    @ParameterizedTest
    @ValueSource(strings = {"EMPTY", "STATUS", "DELTA", "ERROR", "DONE_NOT_COMPLETED"})
    void incompleteCollectorCannotEnterFinishOrBeAutomaticallyCompleted(String stage) {
        var flow = new Flow();
        if (!stage.equals("EMPTY")) flow.status();
        if (stage.equals("DELTA") || stage.equals("DONE_NOT_COMPLETED")) flow.delta("只有片段");
        if (stage.equals("ERROR")) flow.error();
        if (stage.equals("DONE_NOT_COMPLETED")) flow.done("SUCCEEDED");
        expect(() -> service.finishCollected(identity, scope, flow.collector), ErrorCode.UPSTREAM_PROTOCOL_ERROR);
        assertThat(flow.collector.result()).isEmpty();
        assertNoFinishWork();
    }

    @Test
    void nullCollectorIsRejectedWithoutSideEffects() {
        expect(() -> service.finishCollected(identity, scope, null), ErrorCode.UPSTREAM_PROTOCOL_ERROR);
        assertNoFinishWork();
    }

    @ParameterizedTest
    @ValueSource(strings = {"COLLECTOR", "VALIDATOR"})
    void cachedResultCannotBypassLaterCollectorOrValidatorFailure(String layer) {
        var flow = completed("SUCCEEDED", "原回答");
        if (layer.equals("COLLECTOR")) {
            assertThatThrownBy(() -> flow.collector.accept(flow.lastDone)).isInstanceOf(IllegalStateException.class);
        } else {
            assertThatThrownBy(() -> flow.validator.validate(new SseDecoder.BusinessFrame("delta", "{}")))
                    .isInstanceOf(EventValidator.ProtocolException.class);
        }
        assertThat(flow.collector.result()).isPresent();
        expect(() -> service.finishCollected(identity, scope, flow.collector), ErrorCode.UPSTREAM_PROTOCOL_ERROR);
        assertNoFinishWork();
    }

    @Test
    void invalidSuffixLeavesOnlyCandidateTextAndCannotTriggerNormalFinish() {
        var flow = new Flow(); flow.status(); flow.delta("可信前缀");
        assertThatThrownBy(() -> flow.send("sources", Map.of("items", List.of())))
                .isInstanceOf(EventValidator.ProtocolException.class);
        assertThat(flow.collector.partialAnswer().orElseThrow().text()).isEqualTo("可信前缀");
        expect(() -> service.finishCollected(identity, scope, flow.collector), ErrorCode.UPSTREAM_PROTOCOL_ERROR);
        assertNoFinishWork();
    }

    @ParameterizedTest
    @ValueSource(strings = {"requestId", "execution_id", "conversation_id"})
    void collectorIdentityCannotReplaceTheJavaExecutionScope(String field) {
        var flow = new Flow(field.equals("requestId") ? OTHER_REQUEST_ID : REQUEST_ID,
                field.equals("execution_id") ? "802" : "801", field.equals("conversation_id") ? "702" : "701");
        flow.status(); flow.delta("另一执行"); flow.done("SUCCEEDED"); flow.complete();
        expect(() -> service.finishCollected(identity, scope, flow.collector), ErrorCode.UPSTREAM_PROTOCOL_ERROR);
        assertNoFinishWork();
    }

    @ParameterizedTest
    @ValueSource(longs = {0, -1})
    void javaScopeRequiresPositiveIds(long id) {
        assertThatThrownBy(() -> new AgentFinishService.ExecutionScope(id, 801L, REQUEST_ID)).isInstanceOf(IllegalArgumentException.class).hasNoCause();
        assertThatThrownBy(() -> new AgentFinishService.ExecutionScope(701L, id, REQUEST_ID)).isInstanceOf(IllegalArgumentException.class).hasNoCause();
    }

    @ParameterizedTest
    @NullSource
    @ValueSource(strings = {"", "not-a-uuid", "ABCDEFAB-ABCD-ABCD-ABCD-ABCDEFABCDEF", "1-1-1-1-1", "abcdefab-abcd-abcd-abcd-abcdefabcdef "})
    void javaScopeDoesNotNormalizeOrEchoInvalidRequestId(String requestId) {
        assertThatThrownBy(() -> new AgentFinishService.ExecutionScope(701L, 801L, requestId))
                .isInstanceOf(IllegalArgumentException.class).hasMessage("Invalid Java finish scope").hasNoCause();
    }

    @Test
    void missingJavaContextIsRejectedBeforeAnyFinishWork() {
        var flow = completed("SUCCEEDED", "回答");
        assertThatThrownBy(() -> service.finishCollected(null, scope, flow.collector)).isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> service.finishCollected(identity, null, flow.collector)).isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> new AgentFinishService.ExecutionScope(null, 801L, REQUEST_ID)).isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> new AgentFinishService.ExecutionScope(701L, null, REQUEST_ID)).isInstanceOf(IllegalArgumentException.class);
        assertNoFinishWork();
    }

    @ParameterizedTest
    @NullSource
    @ValueSource(strings = {"11111111-1111-1111-1111-111111111111", "ABCDEFAB-ABCD-ABCD-ABCD-ABCDEFABCDEF", "corrupt"})
    void originalRequestIdMustMatchTheLockedDatabaseRowExactly(String storedRequestId) {
        row.setRequestId(storedRequestId);
        expect(() -> service.finishCollected(identity, scope, completed("SUCCEEDED", "不应保存").collector), ErrorCode.EXECUTION_SCOPE_DENIED);
        var order = inOrder(authentication, manager, conversations, executions);
        order.verify(authentication).authenticateSession(identity.session());
        order.verify(manager).getTransaction(any());
        order.verify(conversations).lockOwned(1L, 101L, 701L);
        order.verify(executions).lockOwned(1L, 101L, 701L, 801L);
        order.verify(manager).rollback(any());
        assertNoPersistentChange();
        assertThat(row.getStatus()).isEqualTo("RUNNING");
    }

    @Test
    void requestIdIsCheckedAfterLockRatherThanUsingAnEarlierQuery() {
        doAnswer(call -> {
            assertThat(inTransaction.get()).isTrue();
            row.setRequestId(OTHER_REQUEST_ID);
            return row;
        }).when(executions).lockOwned(1L, 101L, 701L, 801L);
        expect(() -> service.finishCollected(identity, scope, completed("SUCCEEDED", "不应保存").collector), ErrorCode.EXECUTION_SCOPE_DENIED);
        verify(executions, never()).findOwned(any(), any(), any(), any());
        verify(manager).rollback(any()); assertNoPersistentChange();
    }

    @ParameterizedTest
    @ValueSource(strings = {"SUCCEEDED", "PARTIAL", "FAILED", "INTERRUPTED"})
    void requestBindingIsRequiredEvenWhenDatabaseAlreadyHasATerminal(String status) {
        row.setStatus(status); row.setRequestId(OTHER_REQUEST_ID);
        expect(() -> service.finishCollected(identity, scope, completed("SUCCEEDED", "另一身份").collector), ErrorCode.EXECUTION_SCOPE_DENIED);
        assertThat(row.getStatus()).isEqualTo(status);
        assertNoPersistentChange(); verify(manager).rollback(any());
    }

    @Test
    void sameAndDifferentRepeatedResultsKeepTheOriginalCommittedTerminal() {
        var first = completed("SUCCEEDED", "先提交的内容");
        assertThat(service.finishCollected(identity, scope, first.collector).execution().getStatus()).isEqualTo("SUCCEEDED");
        assertThat(service.finishCollected(identity, scope, first.collector).execution().getStatus()).isEqualTo("SUCCEEDED");
        assertThat(service.finishCollected(identity, scope, completed("FAILED", "不能覆盖").collector).execution().getStatus()).isEqualTo("SUCCEEDED");
        verify(authentication, times(3)).authenticateSession(identity.session());
        verify(messages, times(1)).insert(argThat(message -> message.content().equals("先提交的内容")));
        verify(conversations, times(1)).advanceSequence(1L, 101L, 701L, 3L, NOW);
        verify(executions, times(1)).finish(row);
        verify(manager, times(3)).commit(any());
    }

    @ParameterizedTest
    @ValueSource(strings = {"AUTH_REQUIRED", "ACCOUNT_DISABLED", "AUTH_STATE_UNAVAILABLE", "EXECUTION_SCOPE_DENIED", "DATA_SERVICE_UNAVAILABLE"})
    void normalReauthenticationFailureKeepsItsOriginalErrorAndDoesNotFallBack(String code) {
        ErrorCode expected = ErrorCode.valueOf(code);
        when(authentication.authenticateSession(identity.session())).thenThrow(new BusinessException(expected));
        expect(() -> service.finishCollected(identity, scope, completed("FAILED").collector), expected);
        verify(authentication, times(1)).authenticateSession(identity.session());
        verifyNoInteractions(manager, conversations, executions, messages, grants);
    }

    @ParameterizedTest
    @NullSource
    @ValueSource(strings = {"OTHER", "chat_api", "CHAT_API "})
    void existingSourceAuthorizationRemainsInEffect(String source) {
        row.setExecutionSource(source);
        expect(() -> service.finishCollected(identity, scope, completed("SUCCEEDED", "回答").collector), ErrorCode.EXECUTION_SCOPE_DENIED);
        verify(manager).rollback(any()); assertNoPersistentChange();
    }

    @ParameterizedTest
    @ValueSource(strings = {"conversation", "execution"})
    void missingOwnedDatabaseRecordStillFailsClosed(String missing) {
        if (missing.equals("conversation")) when(conversations.lockOwned(1L, 101L, 701L)).thenReturn(null);
        else doReturn(null).when(executions).lockOwned(1L, 101L, 701L, 801L);
        expect(() -> service.finishCollected(identity, scope, completed("SUCCEEDED", "回答").collector), ErrorCode.RESOURCE_NOT_FOUND);
        verify(manager).rollback(any()); assertNoPersistentChange();
    }

    @ParameterizedTest
    @ValueSource(longs = {0, 1})
    void validDoneDoesNotBypassExistingExpiredExecutionHandling(long afterDeadline) {
        row.setDeadlineAt(NOW.minusMillis(afterDeadline));
        var result = service.finishCollected(identity, scope, completed("SUCCEEDED", "迟到回答").collector);
        assertThat(result.execution().getStatus()).isEqualTo("INTERRUPTED");
        assertThat(row.getErrorCode()).isEqualTo("AGENT_TIMEOUT");
        assertThat(row.getDurationMs()).isNull();
        verify(messages, never()).insert(any());
        verify(executions, never()).finish(any());
        verify(executions).interrupt(1L, 101L, 701L, 801L, NOW);
        verify(manager).commit(any()); verify(grants).revokeBestEffort(row);
    }

    @ParameterizedTest
    @ValueSource(longs = {-1, 0, 1})
    void finalJavaAcceptanceStillOccursAfterAssistantAndSequenceWrites(long offset) {
        var time = new AtomicReference<>(NOW);
        Clock controlled = mock(Clock.class);
        when(controlled.instant()).thenAnswer(call -> time.get());
        row.setDeadlineAt(NOW.plusMillis(10));
        when(conversations.advanceSequence(1L, 101L, 701L, 3L, NOW)).thenAnswer(call -> {
            time.set(row.getDeadlineAt().plusMillis(offset));
            return 1;
        });
        var finishing = new AgentFinishService(executionService(controlled));
        var flow = completed("SUCCEEDED", "回答");
        if (offset < 0) {
            assertThat(finishing.finishCollected(identity, scope, flow.collector).execution().getStatus()).isEqualTo("SUCCEEDED");
            assertThat(row.getFinishedAt()).isEqualTo(row.getDeadlineAt().minusMillis(1));
            verify(manager).commit(any());
        } else {
            expect(() -> finishing.finishCollected(identity, scope, flow.collector), ErrorCode.AGENT_TIMEOUT);
            verify(manager).rollback(any()); verify(manager, never()).commit(any());
            verify(executions, never()).finish(any()); verifyNoInteractions(grants);
            assertThat(row.getStatus()).isEqualTo("RUNNING");
        }
        verify(messages, times(1)).insert(any());
        verify(conversations, times(1)).advanceSequence(1L, 101L, 701L, 3L, NOW);
    }

    @ParameterizedTest
    @ValueSource(strings = {"message", "sequence", "execution"})
    void existingTransactionFailuresDoNotBecomeProtocolErrorsOrTriggerAnotherWrite(String fault) {
        ErrorCode expected = ErrorCode.INTERNAL_ERROR;
        if (fault.equals("message")) {
            when(messages.insert(any())).thenThrow(new DataAccessResourceFailureException("模拟写入故障"));
            expected = ErrorCode.DATA_SERVICE_UNAVAILABLE;
        } else if (fault.equals("sequence")) when(conversations.advanceSequence(any(), any(), any(), any(), any())).thenReturn(0);
        else when(executions.finish(any())).thenReturn(0);
        var flow = completed("SUCCEEDED", "回答");
        expect(() -> service.finishCollected(identity, scope, flow.collector), expected);
        verify(messages, times(1)).insert(any()); verify(manager).rollback(any());
        verify(manager, never()).commit(any()); verifyNoInteractions(grants);
        verify(executions, never()).failGrant(any());
        verify(executions, never()).interrupt(any(), any(), any(), any(), any());
    }

    @Test
    void unknownCommitDoesNotRetryInsertOrClaimSuccess() {
        doAnswer(call -> { inTransaction.set(false); throw new TransactionSystemException("模拟提交确认丢失"); }).when(manager).commit(any());
        expect(() -> service.finishCollected(identity, scope, completed("SUCCEEDED", "回答").collector), ErrorCode.DATA_SERVICE_UNAVAILABLE);
        verify(manager, times(2)).getTransaction(any()); verify(manager, times(2)).commit(any());
        verify(messages).lockRole(1L, 701L, 801L, "ASSISTANT");
        verify(messages, times(1)).insert(any()); verify(executions, times(1)).finish(any());
        verify(executions, never()).failGrant(any());
        verify(executions, never()).interrupt(any(), any(), any(), any(), any());
        verifyNoInteractions(grants);
    }

    @Test
    void grantRevocationFailureDoesNotDowngradeTheCommittedNormalResult() {
        doReturn(false).when(grants).revokeBestEffort(any());
        var result = service.finishCollected(identity, scope, completed("SUCCEEDED", "回答").collector);
        assertThat(result.execution().getStatus()).isEqualTo("SUCCEEDED");
        assertThat(result.grantRevoked()).isFalse();
        verify(messages, times(1)).insert(any()); verify(manager).commit(any());
        verify(executions, times(1)).finish(row); verify(executions, never()).failGrant(any());
    }

    @Test
    void legacyNormalFinishRemainsCompatibleButBoundEntryCannotOmitRequestId() {
        var command = new FinishExecutionCommand(701L, 801L, "SUCCEEDED", "原入口", "COMPLETE", null,
                null, null, "[]", "[]", null, null, null);
        expect(() -> executionService.finishBound(identity, command, null), ErrorCode.UPSTREAM_PROTOCOL_ERROR);
        assertNoFinishWork();
        assertThat(executionService.finish(identity, command).execution().getStatus()).isEqualTo("SUCCEEDED");
        verify(authentication).authenticateSession(identity.session()); verify(manager).commit(any());
    }

    @Test
    void returnedMetadataAndBindingFailuresDoNotExposeAnswerOrSession() {
        String sensitive = "private-question-answer-grant-service-key";
        var result = service.finishCollected(identity, scope, completed("PARTIAL", sensitive).collector);
        assertThat(result.toString()).doesNotContain(sensitive, identity.session().value(), identity.session().key());
        assertThat(scope.toString()).doesNotContain(sensitive, identity.session().value(), identity.session().key());
        row.setRequestId(OTHER_REQUEST_ID);
        assertThatThrownBy(() -> service.finishCollected(identity, scope, completed("FAILED", sensitive).collector))
                .isInstanceOfSatisfying(BusinessException.class, error -> {
                    assertThat(error.getErrorCode()).isEqualTo(ErrorCode.EXECUTION_SCOPE_DENIED);
                    assertThat(error.getMessage()).doesNotContain(sensitive, identity.session().value(), identity.session().key());
                    assertThat(error.getCause()).isNull();
                });
    }

    private AgentExecutionService executionService(Clock source) {
        return new AgentExecutionService(conversations, executions, messages, authentication, grants, source, JSON, manager);
    }

    private void assertNoFinishWork() {
        verifyNoInteractions(authentication, manager, conversations, executions, messages, grants);
    }

    private void assertNoPersistentChange() {
        verify(messages, never()).insert(any());
        verify(conversations, never()).advanceSequence(any(), any(), any(), any(), any());
        verify(conversations, never()).touchOwned(any(), any(), any(), any());
        verify(executions, never()).finish(any()); verify(executions, never()).failGrant(any());
        verify(executions, never()).interrupt(any(), any(), any(), any(), any());
        verify(manager, never()).commit(any()); verifyNoInteractions(grants);
    }

    private static void expect(Runnable action, ErrorCode code) {
        assertThatThrownBy(action::run).isInstanceOfSatisfying(BusinessException.class,
                exception -> assertThat(exception.getErrorCode()).isEqualTo(code));
    }

    private static Flow completed(String status, String... deltas) {
        var flow = new Flow(); flow.status();
        for (String text : deltas) flow.delta(text);
        flow.done(status); flow.complete();
        return flow;
    }

    private static ExecutionIdentity identity() {
        String value = "{\"session_id\":\"11111111-1111-1111-1111-111111111111\",\"user_id\":\"101\",\"merchant_id\":\"1\","
                + "\"role\":\"MERCHANT_ADMIN\",\"issued_at\":\"2026-11-13T02:00:00.000Z\"}";
        return new ExecutionIdentity(1L, 101L, new LoginSessionService.SessionIdentity("login:" + "a".repeat(64), value, 101L, 1L, "MERCHANT_ADMIN"));
    }

    // 所有输入经过真实 Decoder、Validator 和 Collector；存储、认证和事务使用隔离替身。
    private static final class Flow {
        final String requestId;
        final String executionId;
        final String conversationId;
        final EventValidator validator;
        final ResultCollector collector;
        final SseDecoder decoder;
        long nextSeq = 1;
        AgentEvent lastDone;

        Flow() { this(REQUEST_ID, "801", "701"); }
        Flow(String requestId, String executionId, String conversationId) {
            this.requestId = requestId; this.executionId = executionId; this.conversationId = conversationId;
            validator = new EventValidator(new EventValidator.TrustedContext(requestId, executionId, conversationId));
            collector = new ResultCollector(validator);
            decoder = new SseDecoder(frame -> {
                if (frame instanceof SseDecoder.BusinessFrame business) {
                    AgentEvent accepted = validator.validate(business);
                    collector.accept(accepted);
                    if (accepted instanceof AgentEvent.Done) lastDone = accepted;
                }
            });
        }

        void send(String event, Map<String, Object> fields) {
            var payload = new LinkedHashMap<String, Object>();
            payload.put("requestId", requestId); payload.put("execution_id", executionId); payload.put("conversation_id", conversationId);
            payload.put("seq", nextSeq); payload.put("timestamp", "2026-11-13T02:00:04.123Z");
            payload.putAll(fields);
            decoder.accept(("event: " + event + "\ndata: " + JSON.writeValueAsString(payload) + "\n\n").getBytes(StandardCharsets.UTF_8));
            nextSeq++;
        }
        void status() { send("status", Map.of("stage", "planning", "message", "状态不能拼入回答")); }
        void delta(String text) { send("delta", Map.of("text", text)); }
        void error() { send("error", Map.of("code", "TOOL_CALL_FAILED", "message", "错误不能拼入回答", "retryable", false)); }
        void done(String status) {
            if (!status.equals("SUCCEEDED")) error();
            var metadata = new LinkedHashMap<String, Object>();
            metadata.put("model_provider", null); metadata.put("model_name", null);
            metadata.put("prompt_tokens", null); metadata.put("completion_tokens", null);
            metadata.put("model_usage", List.of()); metadata.put("tool_calls", List.of()); metadata.put("resolved_context", null);
            metadata.put("error_code", status.equals("SUCCEEDED") ? null : "TOOL_CALL_FAILED");
            metadata.put("error_message", status.equals("SUCCEEDED") ? null : "终帧提示不直接落库");
            send("done", Map.of("status", status, "execution_result", metadata));
        }
        void complete() { decoder.endOfInput(); collector.endOfInput(); }
    }
}
