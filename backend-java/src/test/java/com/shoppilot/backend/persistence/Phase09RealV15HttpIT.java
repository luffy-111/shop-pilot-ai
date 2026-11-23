package com.shoppilot.backend.persistence;

import com.shoppilot.backend.mapper.AgentExecutionMapper;
import com.shoppilot.backend.service.AgentExecutionRuntime;
import org.apache.ibatis.executor.Executor;
import org.apache.ibatis.mapping.MappedStatement;
import org.apache.ibatis.plugin.Interceptor;
import org.apache.ibatis.plugin.Intercepts;
import org.apache.ibatis.plugin.Invocation;
import org.apache.ibatis.plugin.Signature;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.context.TestConfiguration;
import org.springframework.boot.test.web.server.LocalServerPort;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Import;
import org.springframework.test.annotation.DirtiesContext;
import org.springframework.test.context.ContextConfiguration;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import tools.jackson.databind.JsonNode;

import java.io.BufferedReader;
import java.io.InputStreamReader;
import java.io.OutputStreamWriter;
import java.io.PrintWriter;
import java.math.BigDecimal;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.time.Duration;
import java.time.Instant;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.locks.LockSupport;

import static org.assertj.core.api.Assertions.assertThat;

@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT,
        useMainMethod = SpringBootTest.UseMainMethod.ALWAYS,
        properties = {"server.address=127.0.0.1", "execution.agent.runtime.enabled=true", "execution.agent.worker-mode=real"})
@ContextConfiguration(initializers = AuthP01HttpIT.ApprovedTarget.class, loader = ExecutionV15HttpIT.CoordinatedLoader.class)
@DirtiesContext(classMode = DirtiesContext.ClassMode.AFTER_CLASS)
@Import(Phase09RealV15HttpIT.ProbeConfig.class)
class Phase09RealV15HttpIT extends ExecutionFixture {
    private static final String START = "2026-11-01T16:00:00.000Z";
    private static final String END = "2026-11-03T16:00:00.000Z";
    private static final String QUESTION = "请统计 2026 年 11 月 2 日至 3 日的销售额。";
    private static Process peer;
    private static BufferedReader output;
    private static PrintWriter input;
    @LocalServerPort int port;
    @Autowired AgentExecutionRuntime runtime;
    @Autowired CommitProbe commit;
    private final Map<Long, Long> orders = new LinkedHashMap<>();

    @DynamicPropertySource
    static void python(DynamicPropertyRegistry registry) throws Exception {
        var root = Path.of("../agent-python").toRealPath();
        var builder = new ProcessBuilder(root.resolve(".venv/Scripts/python.exe").toString(),
                "-B", "tests/phase09_j01_peer.py").directory(root.toFile()).redirectError(ProcessBuilder.Redirect.INHERIT);
        builder.environment().put("PYTHONPATH", root.toString());
        peer = builder.start();
        output = peer.inputReader(StandardCharsets.UTF_8);
        input = new PrintWriter(new OutputStreamWriter(peer.getOutputStream(), StandardCharsets.UTF_8), true);
        int bound = Integer.parseInt(readPeer());
        registry.add("execution.agent.base-url", () -> "http://127.0.0.1:" + bound);
    }

    private static String readPeer() throws Exception {
        return CompletableFuture.supplyAsync(() -> {
            try {
                return output.readLine();
            } catch (java.io.IOException error) {
                throw new java.io.UncheckedIOException(error);
            }
        }).get(12, TimeUnit.SECONDS);
    }

    @Override @BeforeEach void fixtures() {
        verifyTarget(dataSource, jdbc, redis);
        assertThat(jdbc.queryForObject("SELECT VERSION()", String.class)).isEqualTo("8.0.46");
        super.fixtures();
    }

    @Test @Timeout(value = 55, threadMode = Timeout.ThreadMode.SEPARATE_THREAD)
    void realPublicV15CommitsReceiptsAndAssistantBeforePublishing() throws Exception {
        input.println("http://127.0.0.1:" + port);
        assertThat(readPeer()).isEqualTo("ready");
        order(merchant, START, "12.50");
        order(merchant, END, "80.00");
        order(createActor(true).merchantId, START, "100.00");
        var http = new Client();
        {
            var response = http.client.send(http.request("/api/v1/chat/stream").header("Accept", "text/event-stream")
                    .header("Content-Type", "application/json")
                    .POST(HttpRequest.BodyPublishers.ofString(json.writeValueAsString(Map.of(
                            "conversation_id", Long.toString(conversation), "client_request_id", "p09-real", "content", QUESTION))))
                    .build(), HttpResponse.BodyHandlers.ofInputStream());
            CompletableFuture<String> rest;
            long execution;
            try (var wire = new BufferedReader(new InputStreamReader(response.body(), StandardCharsets.UTF_8))) {
                assertThat(response.statusCode()).isEqualTo(200);
                assertThat(wire.readLine()).isEqualTo("event: status");
                var accepted = json.readTree(wire.readLine().substring(6));
                assertThat(accepted.path("stage").asString()).isEqualTo("accepted");
                assertThat(wire.readLine()).isEmpty();
                execution = Long.parseLong(accepted.path("execution_id").asString());
                ownedExecutions.put(execution, conversation);
                var finalFrames = new LinkedBlockingQueue<String>();
                rest = CompletableFuture.supplyAsync(() -> String.join("\n", wire.lines().peek(line -> {
                    if (line.equals("event: delta") || line.equals("event: done")) finalFrames.add(line);
                }).toList()));
                assertThat(commit.reached.await(15, TimeUnit.SECONDS)).isTrue();
                assertThat(executionMapper.findOwned(merchant, user, conversation, execution).getStatus()).isEqualTo("RUNNING");
                assertThat(messageMapper.findRole(merchant, conversation, execution, "ASSISTANT")).isNull();
                assertThat(finalFrames.poll(250, TimeUnit.MILLISECONDS)).isNull();
                commit.release.countDown();
                String tail = rest.get(12, TimeUnit.SECONDS);
                assertThat(tail).contains("event: delta", "12.50 CNY", "支付订单 1 笔", "PAID_AT_GROSS", START, END, "event: done")
                        .doesNotContain("999.99", "80.00", "100.00", "tool_references", "model_usage");
                var lines = tail.lines().toList();
                int doneAt = lines.indexOf("event: done");
                assertThat(lines.stream().filter("event: done"::equals)).hasSize(1);
                assertThat(lines.indexOf("event: delta")).isLessThan(doneAt);
                var done = json.readTree(lines.get(doneAt + 1).substring(6));
                assertThat(done.path("status").asString()).isEqualTo("SUCCEEDED");
                assertThat(done.path("persisted").asBoolean()).isTrue();
                var assistant = messageMapper.findRole(merchant, conversation, execution, "ASSISTANT");
                assertThat(done.path("assistant_message_id").asString()).isEqualTo(assistant.id().toString());
                assertThat(assistant.seqNo()).isEqualTo(2L);
                assertThat(http.get("/api/v1/agent-executions/" + execution).path("data").path("status").asString())
                        .isEqualTo("SUCCEEDED");
                assertThat(http.get("/api/v1/conversations/" + conversation + "/messages").path("data").path("items"))
                        .anySatisfy(item -> {
                            assertThat(item.path("id").asString()).isEqualTo(assistant.id().toString());
                            assertThat(item.path("content").asString()).isEqualTo(assistant.content());
                        });
            } finally {
                commit.release.countDown();
            }
            var row = executionMapper.findOwned(merchant, user, conversation, execution);
            assertThat(row.getModelName()).isEqualTo("phase09-actual");
            assertThat(row.getPromptTokens()).isEqualTo(12L);
            assertThat(row.getCompletionTokens()).isEqualTo(4L);
            assertThat(jdbc.queryForList("""
                    SELECT tool_seq, tool_status, CAST(tool_result AS CHAR) AS result
                    FROM agent_tool_receipt WHERE execution_id=?
                    """, execution)).singleElement().satisfies(receipt -> {
                assertThat(receipt.get("tool_seq")).isEqualTo(1);
                assertThat(receipt.get("tool_status")).isEqualTo("SUCCEEDED");
                assertThat(json.readTree((String) receipt.get("result")).path("sales_amount").asString()).isEqualTo("12.50");
            });
        }
        verifyNoToolResponse(http, "normal", true, false);
        verifyNoToolResponse(http, "unknown-usage", true, true);
        for (var scenario : List.of("length", "content-filter", "missing-terminator")) {
            verifyNoToolResponse(http, scenario, false, false);
        }
        assertThat(awaitRuntime()).isTrue();
        input.println("stop");
        assertThat(readPeer()).isEqualTo("closed 7 0 0 0");
        assertThat(peer.waitFor(5, TimeUnit.SECONDS)).isTrue();
        assertThat(peer.exitValue()).isZero();
        System.out.println("Phase09 public V15 confirmed commit before publication, V14/V16 readback, Python exit=0, slots/tasks/resources=0");
    }

    private void verifyNoToolResponse(Client http, String scenario, boolean success, boolean unknownUsage) throws Exception {
        long target = createConversation();
        var response = http.client.send(http.request("/api/v1/chat/stream").header("Accept", "text/event-stream")
                .header("Content-Type", "application/json")
                .POST(HttpRequest.BodyPublishers.ofString(json.writeValueAsString(Map.of(
                        "conversation_id", Long.toString(target), "client_request_id", "p09-" + scenario, "content", scenario))))
                .build(), HttpResponse.BodyHandlers.ofString(StandardCharsets.UTF_8));
        assertThat(response.statusCode()).isEqualTo(200);
        var lines = response.body().lines().toList();
        assertThat(lines.get(0)).isEqualTo("event: status");
        var accepted = json.readTree(lines.get(1).substring(6));
        long execution = Long.parseLong(accepted.path("execution_id").asString());
        ownedExecutions.put(execution, target);
        assertThat(lines.stream().filter("event: done"::equals)).hasSize(1);
        var done = json.readTree(lines.get(lines.indexOf("event: done") + 1).substring(6));
        int errorAt = lines.indexOf("event: error");
        String error = errorAt < 0 ? "none" : json.readTree(lines.get(errorAt + 1).substring(6)).path("code").asString();
        assertThat(done.path("status").asString()).as("%s (SSE error=%s)", scenario, error)
                .isEqualTo(success ? "SUCCEEDED" : "FAILED");
        assertThat(done.path("persisted").asBoolean()).isTrue();
        assertThat(response.body()).doesNotContain("Untrusted offline model text", "UPSTREAM_PROTOCOL_ERROR");
        var row = executionMapper.findOwned(merchant, user, target, execution);
        assertThat(row.getStatus()).isEqualTo(success ? "SUCCEEDED" : "FAILED");
        assertThat(row.getModelName()).isEqualTo("phase09-actual");
        assertThat(row.getPromptTokens()).isEqualTo(unknownUsage ? null : 6L);
        assertThat(row.getCompletionTokens()).isEqualTo(unknownUsage ? null : 2L);
        if (unknownUsage) {
            var call = json.readTree(row.getModelUsage()).get(0);
            assertThat(call.path("prompt_tokens").asString()).isEqualTo("0");
            assertThat(call.path("completion_tokens").isNull()).isTrue();
        }
        assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM agent_tool_receipt WHERE execution_id=?", Long.class, execution))
                .isZero();
        var assistant = messageMapper.findRole(merchant, target, execution, "ASSISTANT");
        if (success) {
            assertThat(lines).contains("event: delta").doesNotContain("event: error");
            assertThat(assistant.content()).isEqualTo("你好，我是 ShopPilot AI 经营助手。");
            assertThat(response.body()).contains(assistant.content());
        } else {
            assertThat(lines).contains("event: error").doesNotContain("event: delta");
            assertThat(response.body()).contains("MODEL_CALL_FAILED");
            assertThat(row.getErrorCode()).isEqualTo("MODEL_CALL_FAILED");
            assertThat(assistant).isNull();
        }
        System.out.printf("Phase09 %s confirmed status=%s, receipts=0%n", scenario, row.getStatus());
    }

    private boolean awaitRuntime() {
        long end = System.nanoTime() + TimeUnit.SECONDS.toNanos(4);
        while (runtime.counts().active() != 0 && System.nanoTime() < end) {
            LockSupport.parkNanos(TimeUnit.MILLISECONDS.toNanos(10));
        }
        return runtime.counts().active() == 0;
    }

    @Override @AfterEach void cleanup() {
        if (baseline == null || !resources.canClean("Phase09 fixtures")) return;
        if (resources.attempt("确认 Phase09 目标与无活动 Runtime", () -> {
            verifyTarget(dataSource, jdbc, redis);
            assertThat(awaitRuntime()).isTrue();
        })) {
            orders.forEach((id, owner) -> resources.attempt("清理 Phase09 订单", () ->
                    assertThat(jdbc.update("DELETE FROM orders WHERE id=? AND merchant_id=?", id, owner)).isEqualTo(1)));
            resources.attempt("清理 Phase09 回执", () -> jdbc.update("""
                    DELETE r FROM agent_tool_receipt r JOIN agent_execution e ON e.id=r.execution_id
                    WHERE e.conversation_id=? AND e.merchant_id=? AND e.user_id=?
                    """, conversation, merchant, user));
            super.cleanup();
        }
    }

    @Override Map<String, Long> counts() {
        var counts = super.counts();
        counts.put("agent_tool_receipt", jdbc.queryForObject("SELECT COUNT(*) FROM agent_tool_receipt", Long.class));
        return counts;
    }

    private void order(long owner, String instant, String amount) {
        var money = new BigDecimal(amount);
        var paid = utc(Instant.parse(instant));
        var id = insert("""
                INSERT INTO orders (merchant_id, order_no, status, order_amount, paid_amount, ordered_at, paid_at)
                VALUES (?, ?, 'PAID', ?, ?, ?, ?)
                """, owner, "p09-" + UUID.randomUUID(), money, money, paid.minusMinutes(1), paid);
        orders.put(id, owner);
    }

    @AfterAll static void stopPeer() throws Exception {
        if (input != null) input.close();
        if (peer != null && !peer.waitFor(8, TimeUnit.SECONDS)) {
            peer.destroyForcibly();
            assertThat(peer.waitFor(5, TimeUnit.SECONDS)).isTrue();
            throw new AssertionError("Python J01 did not exit normally");
        }
        if (output != null) output.close();
    }

    private final class Client {
        final HttpClient client = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(3)).build();

        HttpRequest.Builder request(String path) {
            return HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + port + path)).timeout(Duration.ofSeconds(20))
                    .header("Authorization", "Bearer " + session.token());
        }

        JsonNode get(String path) throws Exception {
            var result = client.send(request(path).GET().build(), HttpResponse.BodyHandlers.ofString());
            assertThat(result.statusCode()).isEqualTo(200);
            return json.readTree(result.body());
        }

    }

    @TestConfiguration(proxyBeanMethods = false)
    static class ProbeConfig {
        @Bean CommitProbe commitProbe() { return new CommitProbe(); }
    }

    @Intercepts(@Signature(type = Executor.class, method = "update", args = {MappedStatement.class, Object.class}))
    static final class CommitProbe implements Interceptor {
        final CountDownLatch reached = new CountDownLatch(1);
        final CountDownLatch release = new CountDownLatch(1);

        @Override public Object intercept(Invocation invocation) throws Throwable {
            var result = invocation.proceed();
            if (((MappedStatement) invocation.getArgs()[0]).getId().equals(AgentExecutionMapper.class.getName() + ".finish")) {
                reached.countDown();
                assertThat(release.await(8, TimeUnit.SECONDS)).isTrue();
            }
            return result;
        }
    }
}
