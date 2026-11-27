package com.shoppilot.backend.persistence;

import com.shoppilot.backend.mapper.AgentExecutionMapper;
import com.shoppilot.backend.service.AgentExecutionRuntime;
import jakarta.servlet.FilterChain;
import jakarta.servlet.ServletException;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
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
import org.springframework.context.annotation.Primary;
import org.springframework.core.Ordered;
import org.springframework.test.annotation.DirtiesContext;
import org.springframework.test.context.ContextConfiguration;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.web.filter.OncePerRequestFilter;
import tools.jackson.databind.JsonNode;

import java.io.BufferedReader;
import java.io.InputStreamReader;
import java.io.IOException;
import java.io.OutputStreamWriter;
import java.io.PrintWriter;
import java.math.BigDecimal;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import java.util.concurrent.locks.LockSupport;

import static org.assertj.core.api.Assertions.assertThat;

@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT,
        useMainMethod = SpringBootTest.UseMainMethod.ALWAYS,
        properties = {"server.address=127.0.0.1", "execution.agent.runtime.enabled=true", "execution.agent.worker-mode=real"})
@ContextConfiguration(initializers = AuthP01HttpIT.ApprovedTarget.class, loader = ExecutionV15HttpIT.CoordinatedLoader.class)
@DirtiesContext(classMode = DirtiesContext.ClassMode.AFTER_CLASS)
@Import(Phase09RealV15HttpIT.ProbeConfig.class)
class Phase09RealV15HttpIT extends ExecutionFixture {
    private static final String START = "2026-10-19T16:00:00.000Z";
    private static final String END = "2026-11-03T16:00:00.000Z";
    private static final String YESTERDAY_START = "2026-11-02T16:00:00.000Z";
    private static final String QUESTION = "统计一下最近半个月的销售额";
    private static Process peer;
    private static BufferedReader output;
    private static PrintWriter input;
    @LocalServerPort int port;
    @Autowired AgentExecutionRuntime runtime;
    @Autowired CommitProbe commit;
    @Autowired P02Probe p02;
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
            var barrier = commit.arm();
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
                assertThat(barrier.reached().await(15, TimeUnit.SECONDS)).isTrue();
                assertThat(executionMapper.findOwned(merchant, user, conversation, execution).getStatus()).isEqualTo("RUNNING");
                assertThat(messageMapper.findRole(merchant, conversation, execution, "ASSISTANT")).isNull();
                assertThat(finalFrames.poll(250, TimeUnit.MILLISECONDS)).isNull();
                barrier.release().countDown();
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
                barrier.release().countDown();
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
        assertThat(p02.posts.get()).isEqualTo(1);
        order(merchant, YESTERDAY_START, "7.25");
        verifyYesterdaySales(http, "昨天支付订单有多少", "p09-paid-count");
        verifyYesterdaySales(http, "昨天销售额是多少", "p09-sales-amount");
        var ordersBeforeRejections = jdbc.queryForList("SELECT * FROM orders ORDER BY id");
        verifyNoToolResponse(http, "normal", true, false);
        verifyNoToolResponse(http, "unknown-usage", true, true);
        for (var scenario : List.of("length", "content-filter", "missing-terminator", "model-declined", "missing-period",
                "unsupported", "workdays-only", "exclude-weekend-explicit", "last-workday", "new-orders", "created-orders",
                "ambiguous-orders", "mixed-created-orders")) {
            verifyNoToolResponse(http, scenario, false, false);
        }
        assertThat(p02.posts.get()).isEqualTo(3);
        assertThat(jdbc.queryForList("SELECT * FROM orders ORDER BY id")).isEqualTo(ordersBeforeRejections);
        assertThat(awaitRuntime()).isTrue();
        input.println("stop");
        assertThat(readPeer()).isEqualTo("closed 12 0 0 0");
        assertThat(peer.waitFor(5, TimeUnit.SECONDS)).isTrue();
        assertThat(peer.exitValue()).isZero();
        System.out.println("Phase09 public V15 confirmed commit before publication, V14/V16 readback, Python exit=0, slots/tasks/resources=0");
    }

    private void verifyYesterdaySales(Client http, String question, String requestId) throws Exception {
        long target = createConversation();
        int postsBefore = p02.posts.get();
        var response = http.client.send(http.request("/api/v1/chat/stream").header("Accept", "text/event-stream")
                .header("Content-Type", "application/json")
                .POST(HttpRequest.BodyPublishers.ofString(json.writeValueAsString(Map.of(
                        "conversation_id", Long.toString(target), "client_request_id", requestId, "content", question))))
                .build(), HttpResponse.BodyHandlers.ofString(StandardCharsets.UTF_8));
        assertThat(response.statusCode()).isEqualTo(200);
        var lines = response.body().lines().toList();
        assertThat(lines.get(0)).isEqualTo("event: status");
        long execution = Long.parseLong(json.readTree(lines.get(1).substring(6)).path("execution_id").asString());
        ownedExecutions.put(execution, target);
        var done = json.readTree(lines.get(lines.indexOf("event: done") + 1).substring(6));
        assertThat(done.path("status").asString()).isEqualTo("SUCCEEDED");
        assertThat(done.path("persisted").asBoolean()).isTrue();
        assertThat(p02.posts.get()).isEqualTo(postsBefore + 1);
        assertThat(response.body()).contains("7.25 CNY", "支付订单 1 笔", "PAID_AT_GROSS", YESTERDAY_START, END)
                .doesNotContain("event: error", "999.99", "80.00", "12.50");
        var message = messageMapper.findRole(merchant, target, execution, "ASSISTANT");
        assertThat(message.id().toString()).isEqualTo(done.path("assistant_message_id").asString());
        assertThat(jdbc.queryForList("""
                SELECT tool_status, CAST(tool_arguments AS CHAR) AS args, CAST(tool_result AS CHAR) AS result
                FROM agent_tool_receipt WHERE execution_id=?
                """, execution)).singleElement().satisfies(receipt -> {
            assertThat(receipt.get("tool_status")).isEqualTo("SUCCEEDED");
            var args = json.readTree((String) receipt.get("args"));
            assertThat(args.path("start_time").asString()).isEqualTo(YESTERDAY_START);
            assertThat(args.path("end_time").asString()).isEqualTo(END);
            assertThat(args.path("time_zone").asString()).isEqualTo("Asia/Shanghai");
            var result = json.readTree((String) receipt.get("result"));
            assertThat(result.path("basis").asString()).isEqualTo("PAID_AT_GROSS");
            assertThat(result.path("sales_amount").asString()).isEqualTo("7.25");
            assertThat(result.path("paid_order_count").asString()).isEqualTo("1");
        });
        System.out.printf("Phase09 %s confirmed P02=1, V003=SUCCEEDED, basis=PAID_AT_GROSS%n", requestId);
    }

    private void verifyNoToolResponse(Client http, String scenario, boolean success, boolean unknownUsage) throws Exception {
        long target = createConversation();
        int postsBefore = p02.posts.get();
        String question = switch (scenario) {
            case "normal" -> "你好";
            case "unknown-usage" -> "你是谁";
            case "length" -> "您好";
            case "content-filter" -> "早上好";
            case "missing-terminator" -> "晚上好";
            case "model-declined" -> "昨天营业额";
            case "missing-period" -> "帮我分析一下销售情况";
            case "unsupported" -> "昨天的退款金额";
            case "workdays-only" -> "最近 7 天的工作日销售额";
            case "exclude-weekend-explicit" -> "请统计 2026-11-02/2026-11-09 的销售额，周末除外";
            case "last-workday" -> "上个月最后一个工作日的销售额";
            case "new-orders" -> "昨天新订单有多少";
            case "created-orders" -> "昨天新建订单数量是多少";
            case "ambiguous-orders" -> "昨天订单总数是多少";
            case "mixed-created-orders" -> "昨天销售额和新建订单数";
            default -> throw new IllegalArgumentException("Unknown test scenario");
        };
        boolean calledModel = success || List.of("length", "content-filter", "missing-terminator", "model-declined")
                .contains(scenario);
        String expectedError = switch (scenario) {
            case "length", "content-filter", "missing-terminator" -> "MODEL_CALL_FAILED";
            case "model-declined" -> "TOOL_CALL_FAILED";
            default -> "PARAM_INVALID";
        };
        String requestId = "p09-" + scenario;
        var request = http.request("/api/v1/chat/stream").header("Accept", "text/event-stream")
                .header("Content-Type", "application/json")
                .POST(HttpRequest.BodyPublishers.ofString(json.writeValueAsString(Map.of(
                        "conversation_id", Long.toString(target), "client_request_id", requestId, "content", question))))
                .build();
        String body;
        if (scenario.equals("workdays-only") || scenario.equals("ambiguous-orders")) {
            body = verifyRejectedSequence(http, request, target, requestId, scenario);
        } else {
            var response = http.client.send(request, HttpResponse.BodyHandlers.ofString(StandardCharsets.UTF_8));
            assertThat(response.statusCode()).isEqualTo(200);
            body = response.body();
        }
        var lines = body.lines().toList();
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
        assertThat(body).doesNotContain("Untrusted offline model text", "UPSTREAM_PROTOCOL_ERROR");
        var row = executionMapper.findOwned(merchant, user, target, execution);
        assertThat(row.getStatus()).isEqualTo(success ? "SUCCEEDED" : "FAILED");
        assertThat(row.getModelName()).isEqualTo(calledModel ? "phase09-actual" : null);
        assertThat(row.getPromptTokens()).isEqualTo(!calledModel || unknownUsage ? null : 6L);
        assertThat(row.getCompletionTokens()).isEqualTo(!calledModel || unknownUsage ? null : 2L);
        if (unknownUsage) {
            var call = json.readTree(row.getModelUsage()).get(0);
            assertThat(call.path("prompt_tokens").asString()).isEqualTo("0");
            assertThat(call.path("completion_tokens").isNull()).isTrue();
        }
        assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM agent_tool_receipt WHERE execution_id=?", Long.class, execution))
                .isZero();
        assertThat(p02.posts.get()).as("%s P02 POST count", scenario).isEqualTo(postsBefore);
        var assistant = messageMapper.findRole(merchant, target, execution, "ASSISTANT");
        if (success) {
            assertThat(lines).contains("event: delta").doesNotContain("event: error");
            assertThat(assistant.content()).isEqualTo("你好，我是 ShopPilot AI 经营助手。");
            assertThat(body).contains(assistant.content());
        } else {
            assertThat(lines).contains("event: error").doesNotContain("event: delta");
            assertThat(error).isEqualTo(expectedError);
            assertThat(row.getErrorCode()).isEqualTo(expectedError);
            assertThat(assistant).isNull();
        }
        System.out.printf("Phase09 %s confirmed status=%s, P02=0, receipts=0, assistant=%s%n",
                scenario, row.getStatus(), assistant != null);
    }

    private String verifyRejectedSequence(Client http, HttpRequest request, long target, String requestId,
                                          String scenario) throws Exception {
        var before = conversationSnapshot(target);
        int callsBefore = modelCalls();
        var barrier = commit.arm();
        long execution;
        ConversationSnapshot afterStart;
        String body;
        try {
            var response = http.client.send(request, HttpResponse.BodyHandlers.ofInputStream());
            try (var wire = response.body()) {
                try {
                    assertThat(response.statusCode()).isEqualTo(200);
                    assertThat(barrier.reached().await(15, TimeUnit.SECONDS)).as("%s Finish barrier", scenario).isTrue();
                    // 独立连接只能看到已提交的 Start，屏障内的 Finish 尚不可见。
                    var running = executionMapper.findClient(merchant, user, target, requestId);
                    assertThat(running.getStatus()).isEqualTo("RUNNING");
                    execution = running.getId();
                    ownedExecutions.put(execution, target);
                    assertThat(messageMapper.findRole(merchant, target, execution, "USER").seqNo())
                            .isEqualTo(before.nextSequence());
                    afterStart = conversationSnapshot(target);
                    assertThat(afterStart).as("%s after Start", scenario).isEqualTo(before.afterStart());
                } finally {
                    barrier.release().countDown();
                }
                body = new String(wire.readAllBytes(), StandardCharsets.UTF_8);
            }
        } finally {
            barrier.release().countDown();
        }
        var finished = executionMapper.findOwned(merchant, user, target, execution);
        assertThat(finished.getStatus()).isEqualTo("FAILED");
        var afterFinish = conversationSnapshot(target);
        assertThat(afterFinish).as("%s after Finish", scenario).isEqualTo(afterStart);
        assertThat(modelCalls()).as("%s model HTTP call count", scenario).isEqualTo(callsBefore);
        System.out.printf("Phase09 %s observed next_message_seq=%d -> %d -> %d, USER +1, ASSISTANT +0, model +0%n",
                scenario, before.nextSequence(), afterStart.nextSequence(), afterFinish.nextSequence());
        return body;
    }

    private int modelCalls() throws Exception {
        input.println("model-calls");
        return Integer.parseInt(readPeer());
    }

    private ConversationSnapshot conversationSnapshot(long target) {
        return jdbc.queryForObject("""
                SELECT c.next_message_seq,
                    (SELECT COUNT(*) FROM chat_message m
                     WHERE m.merchant_id=c.merchant_id AND m.conversation_id=c.id AND m.role='USER') AS user_count,
                    (SELECT COUNT(*) FROM chat_message m
                     WHERE m.merchant_id=c.merchant_id AND m.conversation_id=c.id AND m.role='ASSISTANT') AS assistant_count
                FROM conversation c WHERE c.merchant_id=? AND c.user_id=? AND c.id=?
                """, (row, index) -> new ConversationSnapshot(row.getLong("next_message_seq"),
                row.getLong("user_count"), row.getLong("assistant_count")), merchant, user, target);
    }

    private record ConversationSnapshot(long nextSequence, long userMessages, long assistantMessages) {
        ConversationSnapshot afterStart() {
            return new ConversationSnapshot(nextSequence + 1, userMessages + 1, assistantMessages);
        }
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
            ownedConversations.forEach(target -> resources.attempt("清理 Phase09 回执", () -> jdbc.update("""
                    DELETE r FROM agent_tool_receipt r JOIN agent_execution e ON e.id=r.execution_id
                    WHERE e.conversation_id=? AND e.merchant_id=? AND e.user_id=?
                    """, target, merchant, user)));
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
        @Bean P02Probe p02Probe() { return new P02Probe(); }
        @Bean @Primary Clock fixedPhase09Clock() {
            return Clock.fixed(Instant.parse("2026-11-04T08:15:20.123Z"), ZoneOffset.UTC);
        }
    }

    static final class P02Probe extends OncePerRequestFilter implements Ordered {
        final AtomicInteger posts = new AtomicInteger();

        @Override public int getOrder() { return Ordered.HIGHEST_PRECEDENCE; }

        @Override
        protected void doFilterInternal(HttpServletRequest request, HttpServletResponse response, FilterChain chain)
                throws ServletException, IOException {
            if ("POST".equals(request.getMethod()) && "/internal/v1/tools/sales-summary".equals(request.getRequestURI())) {
                posts.incrementAndGet();
            }
            chain.doFilter(request, response);
        }
    }

    @Intercepts(@Signature(type = Executor.class, method = "update", args = {MappedStatement.class, Object.class}))
    static final class CommitProbe implements Interceptor {
        private final AtomicReference<FinishBarrier> next = new AtomicReference<>();

        FinishBarrier arm() {
            var barrier = new FinishBarrier(new CountDownLatch(1), new CountDownLatch(1));
            assertThat(next.compareAndSet(null, barrier)).isTrue();
            return barrier;
        }

        @Override public Object intercept(Invocation invocation) throws Throwable {
            var result = invocation.proceed();
            if (((MappedStatement) invocation.getArgs()[0]).getId().equals(AgentExecutionMapper.class.getName() + ".finish")) {
                var barrier = next.getAndSet(null);
                if (barrier != null) {
                    barrier.reached().countDown();
                    assertThat(barrier.release().await(8, TimeUnit.SECONDS)).isTrue();
                }
            }
            return result;
        }
    }

    record FinishBarrier(CountDownLatch reached, CountDownLatch release) { }
}
