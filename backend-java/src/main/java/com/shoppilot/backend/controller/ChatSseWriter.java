package com.shoppilot.backend.controller;

import com.shoppilot.backend.agent.sse.AgentEvent;
import com.shoppilot.backend.common.exception.ErrorCode;
import com.shoppilot.backend.common.web.RequestIdFilter;
import com.shoppilot.backend.service.AgentExecutionCoordinator;
import com.shoppilot.backend.service.AgentFinishService;
import com.shoppilot.backend.service.AgentHttpDelivery;
import jakarta.servlet.http.HttpServletResponse;
import tools.jackson.databind.json.JsonMapper;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.time.Clock;
import java.time.Instant;
import java.time.format.DateTimeFormatter;
import java.time.format.DateTimeFormatterBuilder;
import java.util.LinkedHashMap;
import java.util.Map;

/** 公开事件由下游独立编号，内部 done 和执行结果不进入该编码器。 */
final class ChatSseWriter {
    private static final DateTimeFormatter TIME = new DateTimeFormatterBuilder().appendInstant(3).toFormatter();
    private final AgentFinishService.ExecutionScope scope;
    private final FrameOutput out;
    private final JsonMapper json;
    private final Clock clock;
    private long seq;

    @FunctionalInterface
    interface FrameOutput {
        void send(byte[] frame) throws IOException, InterruptedException;
    }

    ChatSseWriter(HttpServletResponse response, JsonMapper json, Clock clock,
                  AgentFinishService.ExecutionScope scope, FrameOutput out) {
        response.setStatus(HttpServletResponse.SC_OK);
        response.setCharacterEncoding(StandardCharsets.UTF_8.name());
        response.setContentType("text/event-stream");
        response.setHeader("Cache-Control", "no-cache");
        response.setHeader(RequestIdFilter.HEADER_NAME, scope.requestId());
        this.out = out;
        this.scope = scope;
        this.json = json;
        this.clock = clock;
    }

    void accepted() throws IOException, InterruptedException {
        write("status", clock.instant(), Map.of("stage", "accepted", "message", "执行已登记，上游流已建立"));
    }

    void event(AgentEvent event) throws IOException, InterruptedException {
        Instant time = event.header().timestamp();
        if (event instanceof AgentEvent.Status status) {
            write("status", time, Map.of("stage", status.stage(), "message", status.message()));
        } else if (event instanceof AgentEvent.Sources sources) {
            write("sources", time, Map.of("items", sources.items()));
        } else if (event instanceof AgentEvent.Delta delta) {
            write("delta", time, Map.of("text", delta.text()));
        } else {
            throw new IllegalArgumentException("Unexpected public event");
        }
    }

    void done(AgentHttpDelivery.Terminal result, Long assistant) throws IOException, InterruptedException {
        done(result, assistant, null);
    }

    void done(AgentHttpDelivery.Terminal result, Long assistant,
              com.shoppilot.backend.context.TurnContextService.PublicResult turn) throws IOException, InterruptedException {
        boolean persisted = result.outcome() == AgentExecutionCoordinator.PersistenceOutcome.COMMITTED;
        if (result.committedAnswer() != null) {
            if (assistant == null) throw new IOException("Missing committed assistant message");
            if (!result.committedSources().isEmpty()) write("sources", clock.instant(), Map.of("items", result.committedSources()));
            write("delta", clock.instant(), Map.of("text", result.committedAnswer()));
        }
        if (!java.util.Set.of("SUCCEEDED", "CLARIFY_REQUIRED", "CLARIFY_CLOSED").contains(result.status()) || !persisted) {
            var code = result.code() == null ? ErrorCode.INTERNAL_ERROR : result.code();
            String message = com.shoppilot.backend.service.SimpleDialogFastPath.safeErrorMessage(code, result.errorMessage());
            write("error", clock.instant(), Map.of("code", code.name(), "message", message,
                    "retryable", result.retryable()));
        }
        var data = new LinkedHashMap<String, Object>();
        data.put("status", persisted ? result.status() : "FAILED");
        data.put("duration_ms", decimal(result.durationMs()));
        data.put("prompt_tokens", decimal(result.promptTokens()));
        data.put("completion_tokens", decimal(result.completionTokens()));
        data.put("assistant_message_id", persisted ? decimal(assistant) : null);
        data.put("persisted", persisted);
        if (turn != null) {
            data.put("result_kind", persisted ? turn.kind() : "FAILURE");
            data.put("clarification", persisted ? turn.clarification() : null);
        }
        write("done", clock.instant(), data);
    }

    void heartbeat() throws IOException, InterruptedException {
        out.send(": heartbeat\n\n".getBytes(StandardCharsets.UTF_8));
    }

    private void write(String event, Instant time, Map<String, ?> fields) throws IOException, InterruptedException {
        var data = new LinkedHashMap<String, Object>();
        data.put("requestId", scope.requestId());
        data.put("execution_id", scope.executionId().toString());
        data.put("conversation_id", scope.conversationId().toString());
        data.put("seq", ++seq);
        data.put("timestamp", TIME.format(time));
        data.putAll(fields);
        out.send(("event: " + event + "\ndata: " + json.writeValueAsString(data) + "\n\n").getBytes(StandardCharsets.UTF_8));
    }

    private static String decimal(Long value) { return value == null ? null : value.toString(); }
}
