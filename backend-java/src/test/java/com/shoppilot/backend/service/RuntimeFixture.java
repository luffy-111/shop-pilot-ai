package com.shoppilot.backend.service;

import com.shoppilot.backend.agent.client.AgentStreamClient;
import com.shoppilot.backend.common.auth.ExecutionIdentity;
import com.shoppilot.backend.dto.StartExecutionCommand;
import com.shoppilot.backend.entity.AgentExecution;
import com.shoppilot.backend.entity.ChatMessage;
import com.shoppilot.backend.mapper.AgentExecutionMapper;
import com.shoppilot.backend.mapper.ChatMessageMapper;
import tools.jackson.databind.json.JsonMapper;

import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.time.Clock;
import java.time.Instant;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.BooleanSupplier;

import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

final class RuntimeFixture {
    static final String ID = "11111111-1111-4111-8111-111111111111";
    final Instant now = Instant.parse("2026-11-15T00:00:00.123Z");
    final AtomicReference<Instant> time = new AtomicReference<>(now);
    final Clock clock = mock(Clock.class);
    final ExecutionIdentity identity = new ExecutionIdentity(1L, 101L, new LoginSessionService.SessionIdentity("login:" + "a".repeat(64), "test-snapshot", 101L, 1L, "MERCHANT_ADMIN"));
    final AgentExecutionService executions = mock(AgentExecutionService.class);
    final AgentFinishService finishes = mock(AgentFinishService.class);
    final AgentExecutionMapper mapper = mock(AgentExecutionMapper.class);
    final ChatMessageMapper messages = mock(ChatMessageMapper.class);
    final AgentStreamClient client = mock(AgentStreamClient.class);
    AgentStreamClient.Result openingFailure;
    final Map<Long, AgentExecution> rows = new ConcurrentHashMap<>();
    final Map<Long, Input> inputs = new ConcurrentHashMap<>();
    final AgentStreamRequestFactory factory = new AgentStreamRequestFactory(mapper, messages, JsonMapper.builder().build());
    final AgentExecutionRuntime.JvmOwnership ownership = new AgentExecutionRuntime.JvmOwnership();
    RuntimeFixture() throws Exception {
        when(clock.instant()).thenAnswer(c -> time.get());
        when(executions.start(any(), any())).thenAnswer(c -> started(c.getArgument(1)));
        when(executions.startForRuntime(any(), any())).thenAnswer(c -> {
            try { return new AgentExecutionService.StartAttempt(executions.start(c.getArgument(0), c.getArgument(1)), null, null); }
            catch (RuntimeException failure) { return new AgentExecutionService.StartAttempt(null, AgentExecutionService.StartDisposition.START_OUTCOME_UNKNOWN, failure); }
        });
        when(mapper.findOwned(any(), any(), any(), any())).thenAnswer(c -> rows.get((Long)c.getArgument(3)));
        when(messages.findRole(any(), any(), any(), eq("USER"))).thenAnswer(c -> new ChatMessage(1L, 1L, c.getArgument(1), c.getArgument(2), 1L, "USER", "可信问题", "COMPLETE", null, now, now));
        when(messages.findHistoryRounds(any(), any(), any(), any(), any(), anyInt(), anyInt())).thenReturn(List.of());
        when(client.newCall(any(), any())).thenAnswer(c -> {
            var grant = (ExecutionGrantService.IssuedGrant)c.getArgument(1); long id = grant.executionId();
            var input = inputs.computeIfAbsent(id, key -> new Input(stream(key)));
            var response = mock(AgentStreamClient.StreamResponse.class); when(response.body()).thenReturn(input);
            var call = mock(AgentStreamClient.Call.class);
            var closeAttempted = new AtomicBoolean();
            doAnswer(x -> { if (closeAttempted.compareAndSet(false, true)) input.close(); return null; }).when(response).close();
            when(response.cleanup()).thenAnswer(x -> input.closed.get() ? AgentStreamClient.CleanupState.CONFIRMED : AgentStreamClient.CleanupState.UNCONFIRMED);
            when(call.open()).thenReturn(openingFailure == null ? response : openingFailure);
            when(call.cleanup()).thenAnswer(x -> openingFailure == null ? response.cleanup() : AgentStreamClient.CleanupState.CONFIRMED); return call;
        });
        when(finishes.finishCollected(any(), any(), any())).thenAnswer(c -> new AgentExecutionService.FinishResult(rows.get(((AgentFinishService.ExecutionScope)c.getArgument(1)).executionId()), false));
        when(finishes.convergeFailure(any(), any(), any())).thenAnswer(c -> new AgentExecutionService.FinishResult(rows.get(((AgentFinishService.ExecutionScope)c.getArgument(0)).executionId()), false));
    }
    AgentExecutionRuntime runtime() { return new AgentExecutionRuntime(executions, factory, client, finishes, clock, ownership, System::nanoTime, java.util.concurrent.locks.LockSupport::parkNanos); }
    StartExecutionCommand command(int id) { return new StartExecutionCommand(700L + id, "request-" + id, "问题"); }
    AgentExecutionService.StartResult started(StartExecutionCommand command) {
        long id = Long.parseLong(command.clientRequestId().substring(8)); var row = new AgentExecution();
        row.setId(id); row.setConversationId(command.conversationId()); row.setMerchantId(1L); row.setUserId(101L); row.setRequestId(ID);
        row.setStatus("RUNNING"); row.setExecutionSource("CHAT_API"); row.setStartedAt(now); row.setDeadlineAt(now.plusSeconds(180)); rows.put(id, row);
        return new AgentExecutionService.StartResult(row, new ExecutionGrantService.IssuedGrant("g".repeat(43), id));
    }
    String stream(long id) {
        var result = new LinkedHashMap<String, Object>();
        for (var key : List.of("model_provider", "model_name", "prompt_tokens", "completion_tokens", "resolved_context", "error_code", "error_message")) result.put(key, null);
        result.put("model_usage", List.of()); result.put("tool_calls", List.of());
        return wire(id, "status", 1, Map.of("stage", "planning", "message", "规划")) + wire(id, "delta", 2, Map.of("text", "可信中文😀"))
                + wire(id, "done", 3, Map.of("status", "SUCCEEDED", "execution_result", result));
    }
    private String wire(long id, String event, int seq, Map<String, ?> extras) {
        var data = new LinkedHashMap<String, Object>(); data.put("requestId", ID); data.put("execution_id", Long.toString(id)); data.put("conversation_id", Long.toString(700L + id));
        data.put("seq", seq); data.put("timestamp", now.toString()); data.putAll(extras);
        return "event: " + event + "\ndata: " + JsonMapper.builder().build().writeValueAsString(data) + "\n\n";
    }
    static class Input extends InputStream {
        final CountDownLatch reading = new CountDownLatch(1), release = new CountDownLatch(1), closing = new CountDownLatch(1), releaseClose = new CountDownLatch(1);
        final AtomicBoolean closed = new AtomicBoolean(); final ByteArrayInputStream bytes;
        final java.util.concurrent.atomic.AtomicInteger closeCalls = new java.util.concurrent.atomic.AtomicInteger();
        boolean blockRead, blockClose, failClose, wakeOnClose = true;
        Input(String body) { bytes = new ByteArrayInputStream(body.getBytes(StandardCharsets.UTF_8)); }
        @Override public int read() throws IOException { throw new IOException("Bounded read required"); }
        @Override public int read(byte[] b, int o, int n) { if (blockRead) { reading.countDown(); await(release); return -1; } return bytes.read(b, o, n); }
        @Override public void close() throws IOException { closeCalls.incrementAndGet(); closing.countDown(); if (wakeOnClose) release.countDown(); if (blockClose) await(releaseClose); if (failClose) throw new IOException("private-cleanup"); closed.set(true); }
    }
    static void await(CountDownLatch latch) { try { if (!latch.await(10, TimeUnit.SECONDS)) throw new AssertionError("Test coordination timed out"); } catch (InterruptedException e) { Thread.currentThread().interrupt(); throw new AssertionError(e); } }
    static void until(BooleanSupplier condition) throws Exception { long end = System.nanoTime() + TimeUnit.SECONDS.toNanos(8); while (!condition.getAsBoolean()) { if (System.nanoTime() >= end) throw new AssertionError("State was not reached"); Thread.yield(); } }
    static AgentExecutionService.CommitVerificationException commitError(String value) {
        try { var ctor = AgentExecutionService.CommitVerificationException.class.getDeclaredConstructor(AgentExecutionService.CommitOutcome.class); ctor.setAccessible(true); return ctor.newInstance(AgentExecutionService.CommitOutcome.valueOf(value)); }
        catch (ReflectiveOperationException e) { throw new AssertionError(e); }
    }
}
