package com.shoppilot.backend.context;

import com.shoppilot.backend.common.exception.BusinessException;
import com.shoppilot.backend.common.exception.ErrorCode;
import com.shoppilot.backend.dto.StartExecutionCommand;
import com.shoppilot.backend.dto.TurnRequest;
import com.shoppilot.backend.entity.AgentExecution;
import com.shoppilot.backend.entity.ChatMessage;
import com.shoppilot.backend.mapper.AgentToolReceiptMapper;
import com.shoppilot.backend.mapper.TurnContextMapper;
import com.shoppilot.backend.mapper.TurnContextMapper.BindingRow;
import com.shoppilot.backend.mapper.TurnContextMapper.ClarificationRow;
import com.shoppilot.backend.mapper.TurnContextMapper.Scope;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.mockito.ArgumentCaptor;
import tools.jackson.databind.json.JsonMapper;

import java.time.Instant;
import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.inOrder;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

class TurnContextServiceTests {
    private static final String ID = "ca4cc4eb-b040-4ffc-939e-afe41f23ad91";
    private static final String REQUEST = "2a608bb5-53df-4f34-b06a-507095045030";
    private static final Instant NOW = Instant.parse("2026-11-02T15:59:59Z");
    private static final Scope OWNER = new Scope(4, 3, 2);
    private static final String CONFIRMED = "{\"basis\":\"PAID_AT_GROSS\",\"interval\":null,\"metrics\":[\"GROSS_SALES_AMOUNT\"]}";
    private final JsonMapper json = JsonMapper.builder().build();
    private final TurnContextMapper mapper = mock(TurnContextMapper.class);
    private final AgentToolReceiptMapper receipts = mock(AgentToolReceiptMapper.class);
    private final TurnContextService service = new TurnContextService(mapper,
            new ClarificationPolicy(true, null, null, null, null, null, null), json, receipts);

    @ParameterizedTest
    @CsvSource(value = {"TURN|帮我查一下销售额。", "TURN|销售额是多少？", "NEW_TOPIC|销售额是多少？"}, delimiter = '|')
    void initialProposalUsesCommittedBindingAndPersistsOpenAndAudit(TurnRequest.Action action, String question) {
        var request = new StartExecutionCommand(2L, REQUEST, question, new TurnRequest(action, null));
        var binding = captureBinding(request, message(5L, 8L, "USER", question), null);
        var plan = service.projection(OWNER, 10, REQUEST, question);
        var proposal = json.createObjectNode().put("projection_digest", plan.digest())
                .put("relation_proposal", "INDEPENDENT").putNull("source_ref").put("reason", "MISSING_TIME");
        proposal.set("binding", json.valueToTree(plan.binding()));
        proposal.set("confirmed_context", json.readTree(CONFIRMED));
        proposal.set("missing_slots", json.valueToTree(List.of("TIME_RANGE")));
        var finalization = service.prepareClarification(OWNER, 10, REQUEST, question, proposal, NOW);
        assertThat(finalization.kind()).isEqualTo("CLARIFICATION");
        assertThat(finalization.message()).contains("时间范围", "销售额");
        when(mapper.insertOpen(eq(OWNER), any(), eq(NOW))).thenReturn(1);
        when(mapper.appendTransition(eq(OWNER), any())).thenReturn(1);
        when(mapper.sealTopic(eq(OWNER), eq(binding.executionId()), any())).thenReturn(1);
        service.saveClarification(OWNER, finalization, 6, NOW);
        var open = ArgumentCaptor.forClass(TurnContextMapper.OpenRecord.class);
        var audit = ArgumentCaptor.forClass(TurnContextMapper.Audit.class);
        var ordered = inOrder(mapper);
        ordered.verify(mapper).insertOpen(eq(OWNER), open.capture(), eq(NOW));
        ordered.verify(mapper).appendTransition(eq(OWNER), audit.capture());
        ordered.verify(mapper).sealTopic(eq(OWNER), eq(10L), any());
        assertThat(open.getValue().expiresAt()).isEqualTo(NOW.plusSeconds(900));
        assertThat(audit.getValue().id()).isEqualTo(open.getValue().id());
        assertThat(audit.getValue().toStatus()).isEqualTo("OPEN");
        proposal.put("projection_digest", "0".repeat(64));
        assertCode(ErrorCode.EXECUTION_SCOPE_DENIED,
                () -> service.prepareClarification(OWNER, 10, REQUEST, question, proposal, NOW));
    }

    @Test
    void explicitAbandonCancelsTheCurrentClarificationWithoutDispatch() {
        var open = goal("OPEN", 1, 0, null, NOW.plusSeconds(90));
        var request = new StartExecutionCommand(2L, REQUEST, "结束这次澄清。",
                new TurnRequest(TurnRequest.Action.ABANDON, new TurnRequest.Ref(ID, 1)));
        when(mapper.lockClarification(OWNER, ID)).thenReturn(open);
        assertThat(service.prepareStart(OWNER, request.turn(), NOW)).isSameAs(open);
        var binding = captureBinding(request, message(5L, 8L, "USER", request.content()), open);
        assertThat(binding.claimVersion()).isNull();
        when(mapper.transition(eq(OWNER), any(), eq(NOW))).thenReturn(1);
        when(mapper.appendTransition(eq(OWNER), any())).thenReturn(1);
        when(mapper.sealTopic(eq(OWNER), eq(10L), any())).thenReturn(1);
        service.abandon(OWNER, open, 10L, 6L, NOW);
        var audit = ArgumentCaptor.forClass(TurnContextMapper.Audit.class);
        verify(mapper).appendTransition(eq(OWNER), audit.capture());
        assertThat(audit.getValue().toStatus()).isEqualTo("CANCELLED");
        verifyNoInteractions(receipts);
    }

    @Test
    void verifiedAnswerClaimsExactlyOneVersionThenConsumesAndSavesSnapshot() {
        var open = goal("OPEN", 1, 0, null, NOW.plusSeconds(90));
        when(mapper.lockClarification(OWNER, ID)).thenReturn(open);
        var request = answer(1);
        assertThat(service.prepareStart(OWNER, request.turn(), NOW)).isSameAs(open);
        when(mapper.transition(eq(OWNER), any(), eq(NOW))).thenReturn(1);
        when(mapper.appendTransition(eq(OWNER), any())).thenReturn(1);
        var user = message(5L, 8L, "USER", "昨天");
        var binding = captureBinding(request, user, open);
        var claimed = goal("CLAIMED", 2, 0, 10L, open.expiresAt());
        when(mapper.lockClarification(OWNER, ID)).thenReturn(claimed);
        when(mapper.readClarification(OWNER, ID)).thenReturn(claimed);
        assertThat(service.projection(OWNER, 10, REQUEST, "昨天").clarification()).containsEntry("version", "2");
        assertCode(ErrorCode.CLARIFICATION_CONFLICT, () -> service.prepareStart(OWNER, request.turn(), NOW));
        assertThat(service.sameRequest(OWNER, 10, request)).isTrue();
        assertThat(service.sameRequest(OWNER, 10, answer(2))).isFalse();
        when(mapper.appendSnapshot(eq(OWNER), any())).thenReturn(1);
        when(mapper.sealTopic(eq(OWNER), eq(10L), any())).thenReturn(1);
        service.saveSale(OWNER, binding, claimed, user, message(6L, 9L, "ASSISTANT", "fixture"),
                ContextSalesPermit.intervalForAnswer("昨天", NOW), "[{\"status\":\"SUCCEEDED\"}]", NOW);
        var audit = ArgumentCaptor.forClass(TurnContextMapper.Audit.class);
        var transitions = inOrder(mapper);
        transitions.verify(mapper).appendTransition(eq(OWNER), audit.capture());
        transitions.verify(mapper).appendTransition(eq(OWNER), audit.capture());
        transitions.verify(mapper).appendSnapshot(eq(OWNER), any());
        transitions.verify(mapper).sealTopic(eq(OWNER), eq(10L), any());
        assertThat(audit.getAllValues()).extracting(TurnContextMapper.Audit::toStatus).containsExactly("CLAIMED", "CONSUMED");
    }

    @Test
    void missingCrossOwnerExpiredAndStaleReferencesAreRejectedBeforeBinding() {
        var request = answer(1);
        assertCode(ErrorCode.RESOURCE_NOT_FOUND, () -> service.prepareStart(OWNER, request.turn(), NOW));
        when(mapper.lockClarification(OWNER, ID)).thenReturn(goal("OPEN", 2, 0, null, NOW.plusSeconds(90)));
        for (var wrong : List.of(new Scope(9, 3, 2), new Scope(4, 9, 2), new Scope(4, 3, 9))) {
            assertCode(ErrorCode.RESOURCE_NOT_FOUND, () -> service.prepareStart(wrong, request.turn(), NOW));
        }
        assertCode(ErrorCode.CLARIFICATION_CONFLICT, () -> service.prepareStart(OWNER, request.turn(), NOW));
        when(mapper.lockClarification(OWNER, ID)).thenReturn(goal("OPEN", 1, 0, null, NOW));
        assertCode(ErrorCode.CLARIFICATION_EXPIRED, () -> service.prepareStart(OWNER, request.turn(), NOW));
        verifyNoInteractions(receipts);
    }

    @Test
    void validVersionIsStringAndCannotBeInferredFromContent() {
        var jsonBody = """
                {"conversation_id":"2","client_request_id":"%s","content":"昨天","action":"ANSWER",
                "clarification_ref":{"id":"%s","version":%s}}
                """;
        assertThat(TurnRequest.parse(json.readTree(jsonBody.formatted(REQUEST, ID, "\"1\""))).turn()).isEqualTo(answer(1).turn());
        assertCode(ErrorCode.PARAM_INVALID, () -> TurnRequest.parse(json.readTree(jsonBody.formatted(REQUEST, ID, "1"))));
        var missing = json.valueToTree(Map.of("conversation_id", "2", "client_request_id", REQUEST, "content", "昨天", "action", "ANSWER"));
        assertCode(ErrorCode.PARAM_INVALID, () -> TurnRequest.parse(missing));
    }

    private BindingRow captureBinding(StartExecutionCommand command, ChatMessage user, ClarificationRow goal) {
        var execution = new AgentExecution();
        execution.setId(10L);
        execution.setStartedAt(NOW);
        execution.setRequestId(REQUEST);
        when(mapper.insertBinding(eq(OWNER), any())).thenReturn(1);
        service.bind(OWNER, execution, command, user, goal);
        var captured = ArgumentCaptor.forClass(TurnContextMapper.BindingRecord.class);
        verify(mapper).insertBinding(eq(OWNER), captured.capture());
        var row = captured.getValue();
        var saved = new BindingRow(10, row.action(), row.userMessageId(), row.userSeq(), row.turnTimeAnchor(),
                row.requestFingerprint(), row.historyProjection(), row.projectionDigest(), row.clarificationId(),
                row.submittedVersion(), row.claimVersion(), null, null,
                command.turn().action() == TurnRequest.Action.ANSWER ? new byte[32] : null, null, null);
        when(mapper.lockBinding(OWNER, 10)).thenReturn(saved);
        when(mapper.readBinding(OWNER, 10)).thenReturn(saved);
        return saved;
    }

    private static StartExecutionCommand answer(long version) {
        return new StartExecutionCommand(2L, REQUEST, "昨天", new TurnRequest(TurnRequest.Action.ANSWER, new TurnRequest.Ref(ID, version)));
    }

    private static ChatMessage message(Long id, Long sequence, String role, String content) {
        return new ChatMessage(id, 4L, 2L, 10L, sequence, role, content, "COMPLETE", null, NOW, NOW);
    }

    private static ClarificationRow goal(String status, long version, int invalid, Long claimant, Instant expires) {
        return new ClarificationRow(ID, status, version, 7, 1, invalid, expires, claimant,
                "[\"TIME_RANGE\"]", CONFIRMED, 3, 7, 4);
    }

    private static void assertCode(ErrorCode code, Runnable action) {
        assertThatThrownBy(action::run).isInstanceOfSatisfying(BusinessException.class,
                failure -> assertThat(failure.getErrorCode()).isSameAs(code));
    }
}
