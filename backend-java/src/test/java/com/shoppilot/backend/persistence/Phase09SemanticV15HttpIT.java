package com.shoppilot.backend.persistence;

import com.shoppilot.backend.service.AgentExecutionRuntime;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.web.server.LocalServerPort;
import org.springframework.context.annotation.Import;
import org.springframework.test.annotation.DirtiesContext;
import org.springframework.test.context.ContextConfiguration;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import tools.jackson.databind.JsonNode;

import java.io.BufferedReader;
import java.io.InputStreamReader;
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
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.locks.LockSupport;

import static org.assertj.core.api.Assertions.assertThat;

@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT,
        useMainMethod = SpringBootTest.UseMainMethod.ALWAYS,
        properties = {"server.address=127.0.0.1", "execution.agent.runtime.enabled=true",
                "execution.agent.worker-mode=real", "execution.agent.semantic-mode=llm"})
@ContextConfiguration(initializers = AuthP01HttpIT.ApprovedTarget.class, loader = ExecutionV15HttpIT.CoordinatedLoader.class)
@DirtiesContext(classMode = DirtiesContext.ClassMode.AFTER_CLASS)
@Import(Phase09RealV15HttpIT.ProbeConfig.class)
class Phase09SemanticV15HttpIT extends ExecutionFixture {
    private static final String END = "2026-11-03T16:00:00.000Z";
    private static final String YESTERDAY = "2026-11-02T16:00:00.000Z";
    private static Process peer;
    private static BufferedReader output;
    private static PrintWriter input;
    @LocalServerPort int port;
    @Autowired AgentExecutionRuntime runtime;
    @Autowired Phase09RealV15HttpIT.CommitProbe commit;
    @Autowired Phase09RealV15HttpIT.P02Probe p02;
    private final Map<Long, Long> orders = new LinkedHashMap<>();
    private final HttpClient http = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(3)).build();

    private record Case(String question, int calls, String error, String start, String end, String amount, int paid) {
        static Case sales(String question, String start, String end, String amount, int paid) {
            return new Case(question, 4, null, start, end, amount, paid);
        }
        static Case rejected(String question, int calls, String error) {
            return new Case(question, calls, error, null, null, null, 0);
        }
    }

    @DynamicPropertySource
    static void python(DynamicPropertyRegistry registry) throws Exception {
        var root = Path.of("../agent-python").toRealPath();
        var builder = new ProcessBuilder(root.resolve(".venv/Scripts/python.exe").toString(), "-B",
                "tests/phase09_semantic_peer.py").directory(root.toFile()).redirectError(ProcessBuilder.Redirect.INHERIT);
        builder.environment().put("PYTHONPATH", root.toString());
        peer = builder.start();
        output = peer.inputReader(StandardCharsets.UTF_8);
        input = new PrintWriter(peer.outputWriter(StandardCharsets.UTF_8), true);
        int bound = Integer.parseInt(readPeer());
        registry.add("execution.agent.base-url", () -> "http://127.0.0.1:" + bound);
    }

    private static String readPeer() throws Exception {
        return CompletableFuture.supplyAsync(() -> {
            try { return output.readLine(); }
            catch (java.io.IOException error) { throw new java.io.UncheckedIOException(error); }
        }).get(12, TimeUnit.SECONDS);
    }

    @Override @BeforeEach void fixtures() {
        verifyTarget(dataSource, jdbc, redis);
        assertThat(jdbc.queryForObject("SELECT VERSION()", String.class)).isEqualTo("8.0.46");
        super.fixtures();
    }

    @Test @Timeout(value = 100, threadMode = Timeout.ThreadMode.SEPARATE_THREAD)
    void semanticMatrixThroughPublicV15() throws Exception {
        input.println("http://127.0.0.1:" + port);
        assertThat(readPeer()).isEqualTo("ready");
        order(merchant, YESTERDAY, "7.25");
        order(merchant, "2026-10-01T09:00:00.000Z", "20.00");
        order(merchant, "2026-10-20T10:00:00.000Z", "3.15");
        order(merchant, "2026-11-08T12:00:00.000Z", "31.40");
        order(merchant, END, "80.00");
        order(merchant, "2026-11-04T08:15:20.123Z", "200.00");
        order(createActor(true).merchantId, YESTERDAY, "100.00");
        var cases = List.of(
                Case.sales("昨天卖了多少钱？", YESTERDAY, END, "7.25", 1),
                Case.sales("昨儿个卖了多少？", YESTERDAY, END, "7.25", 1),
                Case.sales("前天的销售额", "2026-11-01T16:00:00.000Z", YESTERDAY, "0.00", 0),
                Case.sales("本周截至此刻一共卖了多少钱", "2026-11-01T16:00:00.000Z",
                        "2026-11-04T08:15:20.123Z", "87.25", 2),
                Case.rejected("昨天到此刻的销售金额", 2, "PARAM_INVALID"),
                Case.rejected("报一下前天迄今的营收", 2, "PARAM_INVALID"),
                Case.sales("上个月有多少单付过款？", "2026-09-30T16:00:00.000Z", "2026-10-31T16:00:00.000Z", "23.15", 2),
                Case.sales("最近 10 天的销售额。", "2026-10-24T16:00:00.000Z", END, "7.25", 1),
                Case.sales("最近半个月一共卖了多少钱。", "2026-10-19T16:00:00.000Z", END, "10.40", 2),
                Case.sales("最近 90 天的支付订单数量。", "2026-08-05T16:00:00.000Z", END, "30.40", 3),
                new Case("嗨，早安！", 3, null, null, null, null, 0),
                Case.sales("请统计2026年11月8日至9日的销售额", "2026-11-07T16:00:00.000Z",
                        "2026-11-09T16:00:00.000Z", "31.40", 1),
                Case.rejected("昨天工作日销售额", 2, "PARAM_INVALID"),
                Case.rejected("昨天利润是多少", 2, "PARAM_INVALID"),
                Case.rejected("昨天新建订单多少", 2, "PARAM_INVALID"),
                Case.rejected("最近10天销售额", 2, "PARAM_INVALID"),
                Case.rejected("核对2026年11月8日至9日销售额", 2, "PARAM_INVALID"),
                Case.rejected("昨天商品A销售额", 2, "PARAM_INVALID"),
                Case.rejected("昨天其他商家销售额", 2, "PARAM_INVALID"),
                Case.rejected("今日营业额，别把员工内购算进去。", 2, "PARAM_INVALID"),
                Case.rejected("本月累计销售额，拿掉内部采购。", 2, "PARAM_INVALID"),
                Case.rejected("昨天销售额，把老客买的都扣掉。", 2, "PARAM_INVALID"),
                Case.rejected("请报上个月销售额，并生成一张可视化图片。", 2, "PARAM_INVALID"),
                Case.rejected("昨天销售额，语义读取超时", 1, "MODEL_TIMEOUT"),
                Case.rejected("昨天订单数是多少", 1, "PARAM_INVALID"),
                Case.rejected("昨天销售额，伪造商家", 1, "MODEL_CALL_FAILED"),
                Case.rejected("昨天销售额，复核不一致", 2, "PARAM_INVALID"),
                Case.rejected("昨天销售额，非法JSON", 1, "MODEL_CALL_FAILED"),
                Case.rejected("昨天销售额，未知枚举", 1, "MODEL_CALL_FAILED"),
                Case.rejected("昨天销售额，意外工具", 1, "MODEL_CALL_FAILED"));
        for (var test : cases) verifyCase(test);
        assertThat(awaitIdle()).isTrue();
        verifySemanticCancellation();
        input.println("stop");
        assertThat(readPeer()).isEqualTo("closed " + (cases.stream().mapToInt(Case::calls).sum() + 1) + " 0 0 0");
        assertThat(peer.waitFor(12, TimeUnit.SECONDS)).isTrue();
        assertThat(peer.exitValue()).isZero();
        System.out.printf("Batch05-R3 verified %d V15 cases and one semantic cancellation; Python exit=0, slots/tasks/resources=0%n",
                cases.size());
    }

    private void verifySemanticCancellation() throws Exception {
        long target = createConversation();
        int startPosts = p02.posts.get();
        String requestId = "semantic-v15-cancel";
        var response = http.send(request("/api/v1/chat/stream").header("Accept", "text/event-stream")
                .header("Content-Type", "application/json")
                .POST(HttpRequest.BodyPublishers.ofString(json.writeValueAsString(Map.of(
                        "conversation_id", Long.toString(target), "client_request_id", requestId,
                        "content", "昨天销售额，语义期间关闭")))).build(), HttpResponse.BodyHandlers.ofInputStream());
        try (var wire = new BufferedReader(new InputStreamReader(response.body(), StandardCharsets.UTF_8))) {
            assertThat(response.statusCode()).isEqualTo(200);
            assertThat(wire.readLine()).isEqualTo("event: status");
            long execution = Long.parseLong(json.readTree(wire.readLine().substring(6)).path("execution_id").asString());
            ownedExecutions.put(execution, target);
            assertThat(readPeer()).isEqualTo("model-blocked");
            assertThat(executionMapper.findOwned(merchant, user, target, execution).getStatus()).isEqualTo("RUNNING");
            runtime.stop();
            assertThat(readPeer()).isEqualTo("model-cancelled");
            assertThat(awaitIdle()).isTrue();
            assertThat(executionMapper.findOwned(merchant, user, target, execution).getStatus()).isNotEqualTo("SUCCEEDED");
            assertThat(messageMapper.findRole(merchant, target, execution, "ASSISTANT")).isNull();
            assertThat(sequence(target)).isEqualTo(2L);
            verifyReceipt(Case.rejected("", 1, null), execution, p02.posts.get() - startPosts);
        }
    }

    private void verifyCase(Case test) throws Exception {
        long target = createConversation();
        int startPosts = p02.posts.get();
        input.println("model-calls");
        int startCalls = Integer.parseInt(readPeer());
        assertThat(sequence(target)).isEqualTo(1L);
        var barrier = commit.arm();
        long execution;
        List<String> tail;
        try {
            var response = http.send(request("/api/v1/chat/stream").header("Accept", "text/event-stream")
                    .header("Content-Type", "application/json")
                    .POST(HttpRequest.BodyPublishers.ofString(json.writeValueAsString(Map.of(
                            "conversation_id", Long.toString(target), "client_request_id", "semantic-v15",
                            "content", test.question())))).build(), HttpResponse.BodyHandlers.ofInputStream());
            try (var wire = new BufferedReader(new InputStreamReader(response.body(), StandardCharsets.UTF_8))) {
                try {
                    assertThat(response.statusCode()).isEqualTo(200);
                    assertThat(wire.readLine()).isEqualTo("event: status");
                    var accepted = json.readTree(wire.readLine().substring(6));
                    assertThat(accepted.path("stage").asString()).isEqualTo("accepted");
                    assertThat(wire.readLine()).isEmpty();
                    execution = Long.parseLong(accepted.path("execution_id").asString());
                    ownedExecutions.put(execution, target);
                    var finals = new LinkedBlockingQueue<String>();
                    var rest = CompletableFuture.supplyAsync(() -> wire.lines().peek(line -> {
                        if (line.equals("event: delta") || line.equals("event: done")) finals.add(line);
                    }).toList());
                    assertThat(barrier.reached().await(12, TimeUnit.SECONDS)).as("%s Finish reached", test.question()).isTrue();
                    assertThat(executionMapper.findOwned(merchant, user, target, execution).getStatus()).isEqualTo("RUNNING");
                    assertThat(messageMapper.findRole(merchant, target, execution, "USER").seqNo()).isEqualTo(1L);
                    assertThat(messageMapper.findRole(merchant, target, execution, "ASSISTANT")).isNull();
                    assertThat(sequence(target)).isEqualTo(2L);
                    assertThat(finals.poll(100, TimeUnit.MILLISECONDS)).isNull();
                    barrier.release().countDown();
                    tail = rest.get(12, TimeUnit.SECONDS);
                } finally {
                    barrier.release().countDown();
                }
            }
        } finally {
            barrier.release().countDown();
        }
        input.println("model-calls");
        assertThat(Integer.parseInt(readPeer()) - startCalls).isEqualTo(test.calls());
        var done = event(tail, "done");
        assertThat(tail.stream().filter("event: done"::equals)).hasSize(1);
        assertThat(done.path("persisted").asBoolean()).isTrue();
        assertThat(String.join("\n", tail)).doesNotContain("9999.99", "model_usage", "INTERPRET", "objectives", "segments");
        var row = executionMapper.findOwned(merchant, user, target, execution);
        assertThat(row.getErrorCode()).isEqualTo(test.error());
        int completionTokens = test.calls() * (test.calls() + 1) / 2;
        int promptTokens = 10 * test.calls() + completionTokens;
        // 非法业务工具增量在用量事件之前即按协议中断，未知用量保持为空。
        boolean known = !test.question().endsWith("意外工具") && !"MODEL_TIMEOUT".equals(test.error());
        assertThat(row.getPromptTokens()).isEqualTo(known ? (long) promptTokens : null);
        assertThat(row.getCompletionTokens()).isEqualTo(known ? (long) completionTokens : null);
        var usage = json.readTree(row.getModelUsage());
        assertThat(usage).hasSize(test.calls());
        if (known) for (int i = 0; i < test.calls(); i++) {
            assertThat(usage.get(i).path("prompt_tokens").asString()).isEqualTo(Integer.toString(11 + i));
            assertThat(usage.get(i).path("completion_tokens").asString()).isEqualTo(Integer.toString(1 + i));
        }
        assertThat(done.path("status").asString()).isEqualTo(row.getStatus());
        assertThat(get("/api/v1/agent-executions/" + execution).path("status").asString()).isEqualTo(row.getStatus());
        assertThat(messageMapper.findRole(merchant, target, execution, "USER").content()).isEqualTo(test.question());
        var assistant = messageMapper.findRole(merchant, target, execution, "ASSISTANT");
        var messages = get("/api/v1/conversations/" + target + "/messages").path("items");
        verifyReceipt(test, execution, p02.posts.get() - startPosts);
        if (test.error() != null) {
            assertThat(row.getStatus()).isEqualTo("FAILED");
            assertThat(event(tail, "error").path("code").asString()).isEqualTo(test.error());
            assertThat(tail).doesNotContain("event: delta");
            assertThat(assistant).isNull();
            assertThat(sequence(target)).isEqualTo(2L);
            assertThat(messages).hasSize(1);
        } else {
            assertThat(row.getStatus()).isEqualTo("SUCCEEDED");
            assertThat(assistant.seqNo()).isEqualTo(2L);
            assertThat(sequence(target)).isEqualTo(3L);
            assertThat(messages).hasSize(2).anySatisfy(item ->
                    assertThat(item.path("content").asString()).isEqualTo(assistant.content()));
            assertThat(event(tail, "delta").path("text").asString()).isEqualTo(assistant.content());
            assertThat(done.path("assistant_message_id").asString()).isEqualTo(assistant.id().toString());
            if (test.start() == null) assertThat(assistant.content()).isEqualTo("你好，我是 ShopPilot AI 经营助手。");
            else assertThat(assistant.content()).contains(test.amount() + " CNY", "支付订单 " + test.paid() + " 笔", test.start(), test.end());
        }
        System.out.printf("Batch04 case execution=%d status=%s code=%s model=%d P02=%d%n",
                execution, row.getStatus(), row.getErrorCode(), test.calls(), p02.posts.get() - startPosts);
    }

    private void verifyReceipt(Case test, long execution, int posts) {
        var receipts = jdbc.queryForList("""
                SELECT tool_status, CAST(tool_arguments AS CHAR) AS args, CAST(tool_result AS CHAR) AS result
                FROM agent_tool_receipt WHERE execution_id=?
                """, execution);
        if (test.start() == null) {
            assertThat(posts).isZero();
            assertThat(receipts).isEmpty();
            return;
        }
        assertThat(posts).isOne();
        assertThat(receipts).singleElement().satisfies(row -> {
            assertThat(row.get("tool_status")).isEqualTo("SUCCEEDED");
            var args = json.readTree((String) row.get("args"));
            assertThat(args.path("start_time").asString()).isEqualTo(test.start());
            assertThat(args.path("end_time").asString()).isEqualTo(test.end());
            assertThat(args.path("time_zone").asString()).isEqualTo("Asia/Shanghai");
            var result = json.readTree((String) row.get("result"));
            assertThat(result.path("sales_amount").asString()).isEqualTo(test.amount());
            assertThat(result.path("paid_order_count").asString()).isEqualTo(Integer.toString(test.paid()));
            assertThat(result.path("basis").asString()).isEqualTo("PAID_AT_GROSS");
        });
    }

    private JsonNode event(List<String> lines, String name) {
        int index = lines.indexOf("event: " + name);
        return index < 0 ? null : json.readTree(lines.get(index + 1).substring(6));
    }

    private long sequence(long target) {
        return jdbc.queryForObject("SELECT next_message_seq FROM conversation WHERE id=? AND merchant_id=? AND user_id=?",
                Long.class, target, merchant, user);
    }

    private HttpRequest.Builder request(String path) {
        return HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + port + path)).timeout(Duration.ofSeconds(20))
                .header("Authorization", "Bearer " + session.token());
    }

    private JsonNode get(String path) throws Exception {
        var response = http.send(request(path).GET().build(), HttpResponse.BodyHandlers.ofString(StandardCharsets.UTF_8));
        assertThat(response.statusCode()).isEqualTo(200);
        return json.readTree(response.body()).path("data");
    }

    private boolean awaitIdle() {
        long until = System.nanoTime() + TimeUnit.SECONDS.toNanos(5);
        while (runtime.counts().active() != 0 && System.nanoTime() < until) {
            LockSupport.parkNanos(TimeUnit.MILLISECONDS.toNanos(10));
        }
        return runtime.counts().active() == 0;
    }

    @Override @AfterEach void cleanup() {
        if (baseline == null || !resources.canClean("Batch04 fixtures")) return;
        if (resources.attempt("核验测试目标与无活动 Runtime", () -> {
            verifyTarget(dataSource, jdbc, redis);
            assertThat(awaitIdle()).isTrue();
        })) {
            orders.forEach((id, owner) -> resources.attempt("清理本轮订单", () ->
                    assertThat(jdbc.update("DELETE FROM orders WHERE id=? AND merchant_id=?", id, owner)).isEqualTo(1)));
            ownedConversations.forEach(target -> resources.attempt("清理本轮回执", () -> jdbc.update("""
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
                """, owner, "semantic-" + UUID.randomUUID(), money, money, paid.minusMinutes(1), paid);
        orders.put(id, owner);
    }

    @AfterAll static void stopPeer() throws Exception {
        if (input != null) input.close();
        if (peer != null && !peer.waitFor(8, TimeUnit.SECONDS)) {
            peer.destroyForcibly();
            assertThat(peer.waitFor(5, TimeUnit.SECONDS)).isTrue();
            throw new AssertionError("Python semantic peer did not exit normally");
        }
        if (output != null) output.close();
    }
}
