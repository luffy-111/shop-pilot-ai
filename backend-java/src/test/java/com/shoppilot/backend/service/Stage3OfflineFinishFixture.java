package com.shoppilot.backend.service;

import com.shoppilot.backend.agent.sse.AgentEvent;
import com.shoppilot.backend.agent.sse.EventValidator;
import com.shoppilot.backend.agent.sse.SseDecoder;
import com.shoppilot.backend.common.auth.ExecutionIdentity;
import com.shoppilot.backend.mapper.AgentToolReceiptMapper;
import org.springframework.transaction.PlatformTransactionManager;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

import java.nio.charset.StandardCharsets;
import java.time.Clock;
import java.time.ZoneOffset;
import java.util.List;

import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

/** 对 Worker 的 J01 终帧执行正式 Finish 证据校验，MyBatis 回执来自离线夹具。 */
public final class Stage3OfflineFinishFixture {
    private Stage3OfflineFinishFixture() { }

    public static String answer(JsonMapper json, JsonNode row) {
        var expected = row.path("internal_done");
        var trusted = new EventValidator.TrustedContext(expected.path("requestId").asString(),
                expected.path("execution_id").asString(), expected.path("conversation_id").asString());
        var validator = new EventValidator(trusted, true, true, false, true);
        validator.validate(new SseDecoder.BusinessFrame("status", row.path("internal_status").toString()));
        var done = (AgentEvent.Done) validator.validate(new SseDecoder.BusinessFrame("done", expected.toString()));
        var reference = ((AgentEvent.RealExecutionResult) done.executionResult()).toolCalls().get(0);
        var scope = new AgentFinishService.ExecutionScope(Long.valueOf(trusted.conversationId()),
                Long.valueOf(trusted.executionId()), trusted.requestId());
        var receipt = row.path("receipts").get(0);
        var call = reference.toolCallId().getBytes(StandardCharsets.UTF_8);
        var evidence = new AgentToolReceiptMapper.EvidenceRow(scope.executionId(), receipt.path("id").asLong(), call,
                1, reference.toolName(), receipt.path("arguments").toString(),
                receipt.path("status").asString(), receipt.path("result").toString());
        var mapper = mock(AgentToolReceiptMapper.class);
        var deadline = done.header().timestamp().plusSeconds(180);
        when(mapper.readEvidence(eq(1L), eq(101L), eq(scope.conversationId()), eq(scope.executionId()),
                eq(scope.requestId()), eq(deadline), anyLong())).thenReturn(List.of(evidence));
        when(mapper.lockCall(scope.executionId(), call)).thenReturn(new AgentToolReceiptMapper.Receipt(
                evidence.receiptId(), evidence.toolSeq(), evidence.toolName(), evidence.arguments(), evidence.salesFact(),
                evidence.status(), null, done.header().timestamp(), done.header().timestamp(), 1L));
        var identity = new ExecutionIdentity(1L, 101L, new LoginSessionService.SessionIdentity(
                "offline:" + "0".repeat(64), "offline", 101L, 1L, "MERCHANT_ADMIN"));
        var verifier = new AgentResultEvidenceVerifier(mapper, mock(PlatformTransactionManager.class),
                Clock.fixed(done.header().timestamp(), ZoneOffset.UTC), json);
        String metric = row.path("binding").path("approved_context").path("metrics").get(0).asString();
        return verifier.prepareFinish(identity, scope, deadline, done, metric).validated().content();
    }
}
