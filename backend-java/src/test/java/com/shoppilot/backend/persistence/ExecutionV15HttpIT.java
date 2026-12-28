package com.shoppilot.backend.persistence;

import com.shoppilot.backend.config.CoordinatedApplicationContextFactory;
import com.shoppilot.backend.service.AgentExecutionRuntime;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.context.SpringBootContextLoader;
import org.springframework.boot.ApplicationContextFactory;
import org.springframework.boot.test.web.server.LocalServerPort;
import org.springframework.test.annotation.DirtiesContext;
import org.springframework.test.context.ContextConfiguration;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.test.context.MergedContextConfiguration;
import tools.jackson.databind.JsonNode;

import java.io.BufferedReader;
import java.io.InputStreamReader;
import java.io.OutputStreamWriter;
import java.io.PrintWriter;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Map;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.locks.LockSupport;

import static org.assertj.core.api.Assertions.assertThat;

@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT,
        useMainMethod = SpringBootTest.UseMainMethod.ALWAYS,
        properties = {"server.address=127.0.0.1", "execution.agent.runtime.enabled=true"})
@ContextConfiguration(initializers = AuthP01HttpIT.ApprovedTarget.class, loader = ExecutionV15HttpIT.CoordinatedLoader.class)
@DirtiesContext(classMode = DirtiesContext.ClassMode.AFTER_CLASS)
class ExecutionV15HttpIT extends ExecutionFixture {
    public static final class CoordinatedLoader extends SpringBootContextLoader {
        @Override
        protected ApplicationContextFactory getApplicationContextFactory(MergedContextConfiguration config) {
            return new CoordinatedApplicationContextFactory();
        }
    }
    private static final String RUNNER = """
            import asyncio, os, socket, sys, uvicorn
            sock = socket.socket()
            sock.bind(('127.0.0.1', 0))
            print(sock.getsockname()[1], flush=True)
            os.environ['JAVA_INTERNAL_BASE_URL'] = sys.stdin.readline().strip()
            from app.main import app
            from app.transport.sse_transport import _StreamSession, DoneEvent
            emit = _StreamSession.emit
            async def gated(self, event_type, **fields):
                if event_type is DoneEvent and fields['status'] == 'SUCCEEDED':
                    if (await asyncio.to_thread(sys.stdin.readline)).strip() != 'release':
                        raise RuntimeError('V15 test stream was not released')
                return await emit(self, event_type, **fields)
            _StreamSession.emit = gated
            class Ready(uvicorn.Server):
                async def startup(self, sockets=None):
                    await super().startup(sockets)
                    if self.started:
                        print('ready', flush=True)
            uvicorn_server = Ready(uvicorn.Config(app, access_log=False, log_level='error'))
            asyncio.run(uvicorn_server.serve(sockets=[sock]))
            """;
    private static Process python;
    private static BufferedReader output;
    private static PrintWriter input;
    private static boolean ready;
    @LocalServerPort int port;
    @Autowired AgentExecutionRuntime runtime;

    @Override @BeforeEach void fixtures() {
        super.fixtures();
        System.out.println("V15 preflight: shop_pilot_rc_integration_test UTC " + baseline + ", Redis DB 15 keys=" + baselineKeys);
    }

    @Override @AfterEach void cleanup() {
        super.cleanup();
        verifyTarget(dataSource, jdbc, redis);
        if (baseline != null) {
            var after = counts();
            var keys = redisSize();
            assertThat(after).isEqualTo(baseline);
            assertThat(keys).isEqualTo(baselineKeys);
            System.out.println("V15 postflight: shop_pilot_rc_integration_test UTC " + after + ", Redis DB 15 keys=" + keys);
        }
    }

    @DynamicPropertySource
    static void pythonOrigin(DynamicPropertyRegistry registry) throws Exception {
        var root = Path.of("../agent-python").toRealPath();
        var process = new ProcessBuilder(root.resolve(".venv/Scripts/python.exe").toString(), "-B", "-c", RUNNER)
                .directory(root.toFile()).redirectError(ProcessBuilder.Redirect.INHERIT);
        python = process.start();
        output = new BufferedReader(new InputStreamReader(python.getInputStream(), StandardCharsets.UTF_8));
        input = new PrintWriter(new OutputStreamWriter(python.getOutputStream(), StandardCharsets.UTF_8), true);
        String port = output.readLine();
        if (port == null) throw new IllegalStateException("Python test process did not open a loopback socket");
        String address = "http://127.0.0.1:" + Integer.parseInt(port);
        registry.add("execution.agent.base-url", () -> address);
    }

    @BeforeEach void startPython() throws Exception {
        if (!ready) {
            input.println("http://127.0.0.1:" + port);
            assertThat(output.readLine()).isEqualTo("ready");
            ready = true;
        }
    }

    @AfterAll static void stopPython() throws Exception {
        if (input != null) input.close();
        if (python != null) {
            python.destroy();
            if (!python.waitFor(5, TimeUnit.SECONDS)) {
                python.destroyForcibly();
                assertThat(python.waitFor(5, TimeUnit.SECONDS)).isTrue();
            }
        }
        if (output != null) output.close();
    }

    @Test @Timeout(value = 45, threadMode = Timeout.ThreadMode.SEPARATE_THREAD)
    void streamsBeforePythonDoneAndPublishesExactlyOneCommittedJavaDone() throws Exception {
        var http = send(conversation, "http-v15");
        boolean released = false;
        try (var response = new BufferedReader(new InputStreamReader(http.body(), StandardCharsets.UTF_8))) {
            assertThat(http.statusCode()).isEqualTo(200);
            assertThat(http.headers().firstValue("Content-Type")).hasValueSatisfying(type -> assertThat(type).startsWith("text/event-stream"));
            long id;
            JsonNode accepted = frame(response, "status");
            assertThat(accepted.get("stage").asString()).isEqualTo("accepted");
            assertThat(http.headers().firstValue("X-Request-ID")).contains(accepted.get("requestId").asString());
            assertThat(accepted.get("seq").asLong()).isEqualTo(1);
            id = Long.parseLong(accepted.get("execution_id").asString());
            ownedExecutions.put(id, conversation);
            assertThat(frame(response, "status").get("stage").asString()).isEqualTo("planning");
            assertThat(frame(response, "status").get("stage").asString()).isEqualTo("generating");
            var delta = frame(response, "delta");
            assertThat(delta.get("text").asString()).isNotBlank();
            assertThat(delta.get("seq").asLong()).isEqualTo(4);

            var row = executionMapper.findOwned(merchant, user, conversation, id);
            assertThat(row.getStatus()).isEqualTo("RUNNING");
            assertThat(messageMapper.findRole(merchant, conversation, id, "ASSISTANT")).isNull();
            assertThat(redis.hasKey(PREFIX + "reverse:" + id)).isTrue();
            assertThat(runtime.counts().active()).isEqualTo(1);
            input.println("release");
            released = true;

            var remaining = new ArrayList<JsonNode>();
            String event;
            while ((event = response.readLine()) != null) {
                String data = response.readLine();
                assertThat(data).startsWith("data: ");
                assertThat(response.readLine()).isEmpty();
                if (event.equals("event: done")) remaining.add(json.readTree(data.substring(6)));
                else assertThat(event).isEqualTo("event: delta");
            }
            assertThat(remaining).hasSize(1);
            var done = remaining.get(0);
            assertThat(done.propertyNames()).hasSize(11);
            assertThat(done.get("persisted").asBoolean()).isTrue();
            assertThat(done.get("status").asString()).isEqualTo("SUCCEEDED");
            assertThat(done.get("requestId").asString()).isEqualTo(row.getRequestId());
            assertThat(done.get("duration_ms").asString()).isEqualTo(
                    executionMapper.findOwned(merchant, user, conversation, id).getDurationMs().toString());
            assertThat(done.get("assistant_message_id").asString()).isEqualTo(
                    messageMapper.findRole(merchant, conversation, id, "ASSISTANT").id().toString());
            assertThat(redis.hasKey(PREFIX + "reverse:" + id)).isFalse();
            assertThat(jdbc.queryForList("SELECT seq_no FROM chat_message WHERE merchant_id=? AND conversation_id=? ORDER BY seq_no",
                    Long.class, merchant, conversation)).containsExactly(1L, 2L);
            assertThat(jdbc.queryForObject("SELECT next_message_seq FROM conversation WHERE id=?", Long.class, conversation)).isEqualTo(3L);
            awaitRelease(5);
            assertThat(executionMapper.findOwned(merchant, user, conversation, id).getStatus()).isEqualTo("SUCCEEDED");
        } finally {
            if (!released) input.println("release");
        }
    }

    @Test @Timeout(value = 55, threadMode = Timeout.ThreadMode.SEPARATE_THREAD)
    void closingTheHttpClientDuringDeltaConvergesWithoutReplacingTheTerminalDecision() throws Exception {
        var http = send(conversation, "http-v15-disconnected");
        long id;
        try {
            try (var response = new BufferedReader(new InputStreamReader(http.body(), StandardCharsets.UTF_8))) {
                assertThat(http.statusCode()).isEqualTo(200);
                id = Long.parseLong(frame(response, "status").get("execution_id").asString());
                ownedExecutions.put(id, conversation);
                frame(response, "status");
                frame(response, "status");
                frame(response, "delta");
                assertThat(executionMapper.findOwned(merchant, user, conversation, id).getStatus()).isEqualTo("RUNNING");
            }
            // 不放行 Python done；公开写端会在下一次写入时发现真实断连。
            awaitRelease(40);
            var row = executionMapper.findOwned(merchant, user, conversation, id);
            assertThat(row.getStatus()).isEqualTo("INTERRUPTED");
            assertThat(row.getErrorCode()).isEqualTo("AGENT_EXECUTION_FAILED");
            assertThat(redis.hasKey(PREFIX + "reverse:" + id)).isFalse();
            var assistant = messageMapper.findRole(merchant, conversation, id, "ASSISTANT");
            assertThat(assistant.status()).isEqualTo("PARTIAL");
            assertThat(assistant.seqNo()).isEqualTo(2L);
        } finally {
            input.println("release");
        }
    }

    private void awaitRelease(long seconds) {
        long end = System.nanoTime() + TimeUnit.SECONDS.toNanos(seconds);
        while (runtime.counts().active() != 0 && System.nanoTime() < end && !Thread.currentThread().isInterrupted()) {
            LockSupport.parkNanos(TimeUnit.MILLISECONDS.toNanos(20));
        }
        assertThat(runtime.counts().active()).isZero();
    }

    @Test @Timeout(20)
    void rejectsForeignConversationBeforePythonOrPublicStream() throws Exception {
        var actor = createActor(true);
        var http = send(actor.conversationId, "http-foreign");
        try (var response = http.body()) {
            assertThat(http.statusCode()).isEqualTo(404);
            var parsed = json.readTree(response);
            assertThat(parsed.propertyNames()).containsExactlyInAnyOrder("code", "message", "data", "timestamp", "requestId");
            assertThat(parsed.get("code").asString()).isEqualTo("RESOURCE_NOT_FOUND");
            assertThat(parsed.get("data").isNull()).isTrue();
        }
        assertThat(counts().get("agent_execution")).isEqualTo(baseline.get("agent_execution"));
    }

    private HttpResponse<java.io.InputStream> send(long chat, String key) throws Exception {
        return HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(3)).build().send(
                HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + port + "/api/v1/chat/stream"))
                        .timeout(Duration.ofSeconds(20)).header("Authorization", "Bearer " + session.token())
                        .header("Content-Type", "application/json").header("Accept", "text/event-stream")
                        .POST(HttpRequest.BodyPublishers.ofString(json.writeValueAsString(
                                Map.of("conversation_id", Long.toString(chat), "client_request_id", key, "content", "真实链路😀"))))
                        .build(), HttpResponse.BodyHandlers.ofInputStream());
    }

    private JsonNode frame(BufferedReader response, String event) throws Exception {
        assertThat(response.readLine()).isEqualTo("event: " + event);
        var data = response.readLine();
        assertThat(data).startsWith("data: ");
        assertThat(response.readLine()).isEmpty();
        return json.readTree(data.substring(6));
    }
}
