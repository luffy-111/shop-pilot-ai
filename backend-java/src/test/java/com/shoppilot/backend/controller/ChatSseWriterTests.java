package com.shoppilot.backend.controller;

import com.shoppilot.backend.agent.sse.AgentEvent;
import com.shoppilot.backend.common.exception.ErrorCode;
import com.shoppilot.backend.service.AgentExecutionCoordinator.PersistenceOutcome;
import com.shoppilot.backend.service.AgentFinishService;
import com.shoppilot.backend.service.AgentHttpDelivery;
import com.shoppilot.backend.vo.SourceView;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.EnumSource;
import org.springframework.mock.web.MockHttpServletResponse;
import tools.jackson.databind.json.JsonMapper;

import java.time.Clock;
import java.time.Instant;
import java.time.ZoneOffset;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class ChatSseWriterTests {
    @Test
    void onlyCommittedSnapshotEmitsSourcesBeforeDeltaAndDone() throws Exception {
        var scope = new AgentFinishService.ExecutionScope(701L, 801L, "8cae45b8-c652-49bb-bcb7-e7ee23ecba04");
        var source = new SourceView("25", "trusted-point", "policy.md", null, null);
        var frames = new ArrayList<String>();
        var json = JsonMapper.builder().build();
        var writer = new ChatSseWriter(new MockHttpServletResponse(), json, Clock.systemUTC(), scope,
                frame -> frames.add(new String(frame, StandardCharsets.UTF_8)));
        var result = new AgentHttpDelivery.Terminal(PersistenceOutcome.COMMITTED, "SUCCEEDED", 32L, 7L, 5L,
                null, false, "[1] 权威来源", List.of(source));
        writer.done(result, 902L);
        assertThat(frames.stream().map(frame -> frame.split("\n")[0])).containsExactly("event: sources", "event: delta", "event: done");
        var projected = json.readTree(frames.get(0).split("data: ")[1]).get("items").get(0);
        assertThat(projected.propertyNames()).containsExactlyInAnyOrder("document_id", "chunk_id", "original_filename", "page", "heading");
        assertThat(projected.get("original_filename").asString()).isEqualTo("policy.md");
        assertThatThrownBy(() -> new AgentHttpDelivery.Terminal(PersistenceOutcome.UNKNOWN, "SUCCEEDED", null, null,
                null, null, false, null, List.of(source))).isInstanceOf(IllegalArgumentException.class);
    }
    @ParameterizedTest @EnumSource(value = PersistenceOutcome.class, names = {"UNKNOWN", "ROLLED_BACK", "IN_PROGRESS"})
    void unconfirmedTerminalCannotCarryAnAnswer(PersistenceOutcome outcome) {
        assertThatThrownBy(() -> new AgentHttpDelivery.Terminal(outcome, "SUCCEEDED", null, null, null,
                null, false, "正文")).isInstanceOf(IllegalArgumentException.class);
    }

    @Test
    void committedAnswerPrecedesDoneAndWriterDoesNotContinueAfterTransportFailure() throws Exception {
        var scope = new AgentFinishService.ExecutionScope(701L, 801L, "8cae45b8-c652-49bb-bcb7-e7ee23ecba04");
        var terminal = new AgentHttpDelivery.Terminal(PersistenceOutcome.COMMITTED, "SUCCEEDED", 32L,
                7L, 5L, null, false, "可信正文");
        var frames = new ArrayList<String>();
        var json = JsonMapper.builder().build();
        var writer = new ChatSseWriter(new MockHttpServletResponse(), json, Clock.systemUTC(), scope,
                frame -> frames.add(new String(frame, StandardCharsets.UTF_8)));
        writer.accepted();
        writer.done(terminal, 902L);
        assertThat(frames).hasSize(3);
        assertThat(frames.get(1)).startsWith("event: delta\n").contains("可信正文");
        assertThat(frames.get(2)).startsWith("event: done\n").contains("\"assistant_message_id\":\"902\"");
        frames.clear();
        var disconnected = new ChatSseWriter(new MockHttpServletResponse(), json, Clock.systemUTC(), scope, frame -> {
            frames.add(new String(frame, StandardCharsets.UTF_8));
            throw new IOException("Client disconnected");
        });
        assertThatThrownBy(() -> disconnected.done(terminal, 902L)).isInstanceOf(IOException.class);
        assertThat(frames).hasSize(1);
        assertThat(frames.get(0)).startsWith("event: delta\n");
        frames.clear();
        assertThatThrownBy(() -> writer.done(terminal, null)).isInstanceOf(IOException.class);
        assertThat(frames).isEmpty();
    }

    @ParameterizedTest @EnumSource(value = PersistenceOutcome.class, names = {"COMMITTED", "UNKNOWN", "ROLLED_BACK"})
    void emitsAcceptedBeforePublicFramesAndRequiresCommitForPersisted(PersistenceOutcome outcome) throws Exception {
        var json = JsonMapper.builder().build();
        var response = new MockHttpServletResponse();
        var id = "8cae45b8-c652-49bb-bcb7-e7ee23ecba04";
        var time = Instant.parse("2026-11-05T02:01:00.123Z");
        var writer = new ChatSseWriter(response, json, Clock.fixed(time, ZoneOffset.UTC),
                new AgentFinishService.ExecutionScope(701L, 801L, id), frame -> {
                    var out = response.getOutputStream();
                    out.write(frame);
                    out.flush();
                });
        writer.accepted();
        writer.event(new AgentEvent.Delta(new AgentEvent.Header(id, "801", "701", 9, time), "增量😀"));
        writer.done(new AgentHttpDelivery.Terminal(outcome, "SUCCEEDED", 32L, null, null,
                ErrorCode.PERSISTENCE_FAILED, false), 902L);
        boolean persisted = outcome == PersistenceOutcome.COMMITTED;
        var frames = response.getContentAsString().split("\n\n");
        assertThat(response.getHeader("X-Request-ID")).isEqualTo(id);
        assertThat(response.isCommitted()).isTrue();
        assertThat(frames[0]).startsWith("event: status\n").contains("\"stage\":\"accepted\"");
        assertThat(frames[1]).startsWith("event: delta\n").contains("\"text\":\"增量😀\"");
        assertThat(Arrays.stream(frames).filter(frame -> frame.startsWith("event: done\n"))).hasSize(1);
        if (!persisted) assertThat(frames[2]).startsWith("event: error\n").contains("PERSISTENCE_FAILED");
        var done = json.readTree(frames[frames.length - 1].split("data: ")[1]);
        assertThat(done.propertyNames()).hasSize(11);
        assertThat(done.get("seq").asLong()).isEqualTo(frames.length);
        assertThat(done.get("persisted").asBoolean()).isEqualTo(persisted);
        assertThat(done.get("status").asString()).isEqualTo(persisted ? "SUCCEEDED" : "FAILED");
        assertThat(done.get("assistant_message_id").isNull()).isEqualTo(!persisted);
        assertThat(done.get("requestId").asString()).isEqualTo(id);
    }
}
