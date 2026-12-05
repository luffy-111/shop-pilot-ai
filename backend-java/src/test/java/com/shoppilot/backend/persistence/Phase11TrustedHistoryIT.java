package com.shoppilot.backend.persistence;

import com.shoppilot.backend.agent.sse.B33WireFixture;
import com.shoppilot.backend.context.SalesTurnPlan;
import com.shoppilot.backend.context.SnapshotEvidence;
import com.shoppilot.backend.dto.TurnRequest;
import com.shoppilot.backend.mapper.AgentExecutionMapper;
import com.shoppilot.backend.mapper.TurnContextMapper;
import com.shoppilot.backend.service.AgentExecutionRuntime;
import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.EnumSource;
import org.apache.ibatis.executor.Executor;
import org.apache.ibatis.mapping.MappedStatement;
import org.apache.ibatis.plugin.Interceptor;
import org.apache.ibatis.plugin.Intercepts;
import org.apache.ibatis.plugin.Invocation;
import org.apache.ibatis.plugin.Signature;
import org.apache.ibatis.session.ResultHandler;
import org.apache.ibatis.session.RowBounds;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.context.TestConfiguration;
import org.springframework.boot.test.web.server.LocalServerPort;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Import;
import org.springframework.test.annotation.DirtiesContext;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.context.ContextConfiguration;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.transaction.support.TransactionSynchronization;
import org.springframework.transaction.support.TransactionSynchronizationManager;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;
import tools.jackson.databind.node.ArrayNode;
import tools.jackson.databind.node.ObjectNode;

import java.io.IOException;
import java.io.BufferedReader;
import java.io.InputStreamReader;
import java.math.BigDecimal;
import java.net.InetSocketAddress;
import java.net.Socket;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.time.Instant;
import java.util.HashMap;
import java.util.HexFormat;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicReference;

import static org.assertj.core.api.Assertions.assertThat;

@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT,
        useMainMethod = SpringBootTest.UseMainMethod.ALWAYS,
        properties = {"server.address=127.0.0.1", "execution.agent.runtime.enabled=true", "execution.agent.worker-mode=real",
                "execution.agent.semantic-mode=llm", "execution.agent.context.enabled=true", "execution.agent.context.history-enabled=true"})
@ActiveProfiles("auth-integration")
@ContextConfiguration(initializers = AuthP01HttpIT.ApprovedTarget.class, loader = ExecutionV15HttpIT.CoordinatedLoader.class)
@DirtiesContext(classMode = DirtiesContext.ClassMode.AFTER_CLASS)
@Import({Phase11ContextV2HttpIT.FaultConfig.class, Phase11TrustedHistoryIT.ProofConfig.class})
@Timeout(60)
class Phase11TrustedHistoryIT extends ExecutionFixture {
    private static final String P02 = "/internal/v1/tools/sales-summary";
    private static final String ROOT = "昨天的销售额是多少？";
    private static final String FOLLOW = "那前天呢？";
    private static final String COUNT = "改查支付订单数";
    private static final AtomicReference<Phase11TrustedHistoryIT> ACTIVE = new AtomicReference<>();
    private static final HttpClient HTTP = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(4)).build();
    private static final JsonMapper JSON = JsonMapper.builder().build();
    private static final Set<String> PUBLIC_EVENTS = Set.of("status", "delta", "done", "error", "heartbeat");
    private static HttpServer peer;
    private static String incomingKey;
    private enum Invalidate { NONE, BEFORE_PERMIT, BEFORE_P02, BEFORE_FINISH }
    private volatile Invalidate invalidate = Invalidate.NONE;
    private final AtomicReference<Throwable> peerFailure = new AtomicReference<>();
    private volatile String inheritedAtP01;
    @LocalServerPort int port;
    @Autowired AgentExecutionRuntime runtime;
    @Autowired Phase11ContextV2HttpIT.CommitFault commitFault;
    @Autowired Phase09RealV15HttpIT.CommitProbe commitBarrier;
    @Autowired LostCommitAck lostAck;

    @DynamicPropertySource
    static void isolatedPeer(DynamicPropertyRegistry registry) throws IOException {
        for (int port : List.of(3306, 6379)) {
            try (var socket = new Socket()) {
                socket.connect(new InetSocketAddress("192.168.82.100", port), 2000);
            } catch (IOException blocked) {
                throw new IllegalStateException("Approved test MySQL/Redis TCP preflight failed on port " + port, blocked);
            }
        }
        var keys = new HashMap<String, String>();
        AuthIntegrationTarget.exportServiceKeys(keys);
        incomingKey = keys.get("PYTHON_TO_JAVA_SERVICE_KEY");
        peer = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        peer.createContext("/internal/v1/agent/stream", exchange -> {
            try (exchange) {
                try {
                    if (!keys.get("JAVA_TO_PYTHON_SERVICE_KEY").equals(exchange.getRequestHeaders().getFirst("X-Service-Key"))) {
                        throw new AssertionError("J01 服务认证失败");
                    }
                    ACTIVE.get().respond(exchange);
                } catch (Throwable failure) {
                    ACTIVE.get().peerFailure.set(failure);
                    exchange.sendResponseHeaders(500, -1);
                }
            }
        });
        peer.start();
        registry.add("execution.agent.base-url", () -> "http://127.0.0.1:" + peer.getAddress().getPort());
        registry.add("execution.service.incoming-key", () -> incomingKey);
        registry.add("execution.service.outgoing-key", () -> keys.get("JAVA_TO_PYTHON_SERVICE_KEY"));
    }

    @AfterAll static void stopPeer() { if (peer != null) peer.stop(0); }

    @BeforeEach @Override void fixtures() {
        verifyTarget(dataSource, jdbc, redis);
        assertThat(jdbc.queryForObject("SELECT VERSION()", String.class)).isEqualTo("8.0.46");
        V004SchemaContract.load().verifyV004(jdbc);
        super.fixtures();
        for (String start : List.of("2026-11-02T16:00:00Z", "2026-11-01T16:00:00Z")) {
            var paid = utc(Instant.parse(start));
            assertThat(jdbc.update("""
                    INSERT INTO orders (merchant_id, order_no, status, order_amount, paid_amount, ordered_at, paid_at)
                    VALUES (?, ?, 'PAID', ?, ?, ?, ?)
                    """, merchant, "p11h-" + key(), new BigDecimal("7.25"), new BigDecimal("7.25"),
                    paid.minusMinutes(1), paid)).isEqualTo(1);
        }
        ACTIVE.set(this);
    }

    @Test void rootAndTwoDescendantsPublishOnlyCommittedSnapshotsUsingCurrentReceipts() throws Exception {
        var root = chat(ROOT);
        long a = execution(root);
        assertCommitted(root, a, null, SalesTurnPlan.GROSS);
        assertThat(root.body()).contains("7.25 CNY").doesNotContain("支付订单数");
        var next = chat(FOLLOW);
        long b = execution(next);
        assertThat(inheritedAtP01).isEqualTo(Long.toString(a));
        assertCommitted(next, a, a, SalesTurnPlan.GROSS);
        var switched = chat(COUNT);
        assertThat(inheritedAtP01).isEqualTo(Long.toString(b));
        assertCommitted(switched, a, b, SalesTurnPlan.COUNT);
        assertThat(switched.body()).contains("支付订单数为 1 笔").doesNotContain("销售额为");
        var bindings = jdbc.queryForObject("SELECT COUNT(DISTINCT dispatch_attempt_id) FROM execution_turn_binding WHERE conversation_id=?",
                Integer.class, conversation);
        assertThat(bindings).isEqualTo(3);
    }

    @ParameterizedTest @EnumSource(value = Invalidate.class, names = "NONE", mode = EnumSource.Mode.EXCLUDE)
    void rejectsRevokedBodyAtEachBoundary(Invalidate at) throws Exception {
        long root = execution(chat(ROOT));
        invalidate = at;
        var next = chat(FOLLOW);
        long child = execution(next);
        assertThat(inheritedAtP01).isEqualTo(Long.toString(root));
        assertThat(done(next).path("status").asString()).isNotEqualTo("SUCCEEDED");
        assertThat(next.body()).doesNotContain("event: delta");
        assertThat(count("execution_context_snapshot", child)).isZero();
        assertThat(count("agent_tool_receipt", child)).isEqualTo(at == Invalidate.BEFORE_FINISH ? 1 : 0);
    }

    @Test void rolledBackFinishDoesNotPublishOrLeaveAnInheritableSnapshot() throws Exception {
        commitFault.fired.set(false);
        commitFault.armed.set(true);
        try {
            var run = chat(ROOT);
            long id = execution(run);
            assertThat(commitFault.fired).isTrue();
            assertThat(done(run).path("persisted").asBoolean()).isFalse();
            assertThat(run.body()).doesNotContain("event: delta");
            assertThat(count("execution_context_snapshot", id)).isZero();
            assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM chat_message WHERE execution_id=? AND role='ASSISTANT'", Integer.class, id)).isZero();
            assertThat(count("agent_tool_receipt", id)).isEqualTo(1);
        } finally { commitFault.armed.set(false); }
    }

    @Test void confirmedCommitWithLostAckStillPublishesOneResult() throws Exception {
        lostAck.fired.set(false);
        lostAck.armed.set(true);
        try {
            var response = chat(ROOT);
            assertThat(lostAck.fired).isTrue();
            assertCommitted(response, execution(response), null, SalesTurnPlan.GROSS);
        } finally { lostAck.armed.set(false); }
    }

    @Test void unconfirmedCommitDoesNotPublishEvenWhenDatabaseHasTheSnapshot() throws Exception {
        lostAck.fired.set(false);
        lostAck.readFaultFired.set(false);
        lostAck.failConfirmation.set(true);
        lostAck.armed.set(true);
        try {
            var response = chat(ROOT);
            long id = execution(response);
            assertThat(lostAck.fired).isTrue();
            assertThat(lostAck.readFaultFired).isTrue();
            assertThat(done(response).path("persisted").asBoolean()).isFalse();
            assertThat(response.body()).doesNotContain("event: delta");
            assertThat(count("execution_context_snapshot", id)).isEqualTo(1);
            assertThat(jdbc.queryForObject("SELECT status FROM agent_execution WHERE id=?", String.class, id)).isEqualTo("SUCCEEDED");
        } finally {
            lostAck.armed.set(false);
            lostAck.failConfirmation.set(false);
            lostAck.denyNextSnapshotRead.set(false);
        }
    }

    @Test void finishDoesNotPublishDeltaOrDoneBeforeDbCommit() throws Exception {
        var gate = commitBarrier.arm();
        try {
            String clientKey = key();
            var response = HTTP.send(chatRequest(ROOT, clientKey), HttpResponse.BodyHandlers.ofInputStream());
            try (var body = response.body()) {
                logHttp("public streaming", response);
                if (response.statusCode() != 200) {
                    logEnvelope("public streaming", JSON.readTree(body));
                    assertPeerHealthy();
                }
                assertThat(response.statusCode()).isEqualTo(200);
                var reader = new BufferedReader(new InputStreamReader(body, StandardCharsets.UTF_8));
                var publicEvents = new LinkedBlockingQueue<String>();
                var read = CompletableFuture.supplyAsync(() -> String.join("\n", reader.lines().peek(line -> {
                    if (line.equals("event: delta") || line.equals("event: done")) publicEvents.add(line);
                }).toList()));
                try {
                    assertThat(gate.reached().await(6, TimeUnit.SECONDS)).isTrue();
                    long id = jdbc.queryForObject("""
                            SELECT id FROM agent_execution WHERE merchant_id=? AND user_id=? AND conversation_id=? AND client_request_id=?
                            """, Long.class, merchant, user, conversation, clientKey);
                    assertThat(count("execution_context_snapshot", id)).isZero();
                    assertThat(jdbc.queryForObject("SELECT status FROM agent_execution WHERE id=?", String.class, id)).isEqualTo("RUNNING");
                    assertThat(publicEvents.poll(200, TimeUnit.MILLISECONDS)).isNull();
                } finally { gate.release().countDown(); }
                var published = read.get(10, TimeUnit.SECONDS);
                assertThat(published).contains("event: delta");
                var done = done(published);
                assertThat(requiredText(done, "status")).isEqualTo("SUCCEEDED");
                assertThat(done.path("persisted").asBoolean()).isTrue();
                long id = Long.parseLong(requiredText(done, "execution_id"));
                assertThat(count("execution_context_snapshot", id)).isEqualTo(1);
                assertThat(jdbc.queryForObject("SELECT status FROM agent_execution WHERE id=?", String.class, id)).isEqualTo("SUCCEEDED");
                assertPeerHealthy();
            }
        } finally { gate.release().countDown(); }
    }

    @Test void mysqlNativeJsonRoundTripRebuildsLegacyFieldOrderAndPreservesDigest() throws Exception {
        long execution = start(key(), ROOT).execution().getId();
        String source = "{\"aa\":\"元\",\"z\":[null,[],\"🚀\"]}";
        byte[] callId = "销售".getBytes(StandardCharsets.UTF_8);
        assertThat(jdbc.update("""
                INSERT INTO agent_tool_receipt (execution_id, tool_call_id, tool_seq, tool_name, tool_arguments, tool_result,
                    tool_status, created_at, completed_at, duration_ms)
                VALUES (?, ?, 1, 'get_sales_summary', '{}', ?, 'SUCCEEDED', UTC_TIMESTAMP(3), UTC_TIMESTAMP(3), 22)
                """, execution, callId, source)).isEqualTo(1);
        // 04-C 的 Finish 序列化的是从 V003 回执读出的 result。
        String receipt = jdbc.queryForObject("SELECT tool_result FROM agent_tool_receipt WHERE execution_id=? AND tool_call_id=?",
                String.class, execution, callId);
        var result = JSON.readTree(receipt);
        assertThat(result.properties().stream().map(Map.Entry::getKey)).containsExactly("z", "aa");
        String beforeWrite = goldenTool(result);
        String stored = writeAndReadToolCalls(execution, beforeWrite);
        assertThat(stored).isNotEqualTo(beforeWrite);
        String rebuilt = goldenTool(JSON.readTree(jdbc.queryForObject(
                "SELECT tool_result FROM agent_tool_receipt WHERE execution_id=? AND tool_call_id=?", String.class, execution, callId)));
        assertThat(JSON.readTree(stored)).isEqualTo(JSON.readTree(rebuilt));
        assertThat(rebuilt).isEqualTo(beforeWrite);
        var sha = java.security.MessageDigest.getInstance("SHA-256");
        byte[] permit = sha.digest("permit".getBytes(StandardCharsets.UTF_8));
        byte[] query = sha.digest("昨天".getBytes(StandardCharsets.UTF_8));
        byte[] reply = sha.digest("¥7.25🚀".getBytes(StandardCharsets.UTF_8));
        String approved = "{\"constraints\":[],\"intent\":\"销售\"}";
        byte[] digest = SnapshotEvidence.legacy(10, "goal", 2, approved, permit, rebuilt, query, reply);
        assertThat(HexFormat.of().formatHex(digest)).isEqualTo("d6680abbe8913494fdeb6313f6e35f786efde5d2a9a962833d2193b7b9630986");
        assertThat(SnapshotEvidence.legacy(10, "goal", 2, approved, permit, goldenTool(JSON.readTree(source)), query, reply))
                .isNotEqualTo(digest);
        System.out.printf("MySQL legacy receipt and tool_calls round-trip SHA-256=%s%n", HexFormat.of().formatHex(digest));
    }

    @Test void mysqlNativeJsonRoundTripPreservesRecursiveTurnDigest() throws Exception {
        long execution = start(key(), ROOT).execution().getId();
        String beforeWrite = goldenTool(JSON.readTree("""
                {"zz":{"aa":7.125,"b":[null,[],{"aa":9007199254740993,"z":true}]},"a":"元🚀"}
                """));
        String stored = writeAndReadToolCalls(execution, beforeWrite);
        assertThat(stored).isNotEqualTo(beforeWrite);
        var sha = java.security.MessageDigest.getInstance("SHA-256");
        byte[] permit = sha.digest("permit".getBytes(StandardCharsets.UTF_8));
        byte[] query = sha.digest("昨天".getBytes(StandardCharsets.UTF_8));
        byte[] reply = sha.digest("¥7.25🚀".getBytes(StandardCharsets.UTF_8));
        String approved = "{\"constraints\":[],\"intent\":\"销售\"}";
        var after = SnapshotEvidence.turn(JSON, 10, 10, null, 31, 32, 1, approved, permit, stored, query, reply);
        assertThat(after).isEqualTo(SnapshotEvidence.turn(JSON, 10, 10, null, 31, 32, 1, approved, permit, beforeWrite, query, reply));
        assertThat(HexFormat.of().formatHex(after)).isEqualTo("a2d59cadb6d7d5f287cc5747e04c215dcf2694faf24d5adf3b99e237229b9aa2");
        System.out.printf("MySQL TURN tool_calls round-trip SHA-256=%s%n", HexFormat.of().formatHex(after));
    }

    private String writeAndReadToolCalls(long execution, String tools) {
        assertThat(jdbc.update("""
                UPDATE agent_execution SET tool_calls=? WHERE id=? AND merchant_id=? AND user_id=? AND conversation_id=?
                """, tools, execution, merchant, user, conversation)).isEqualTo(1);
        return jdbc.queryForObject("SELECT tool_calls FROM agent_execution WHERE id=? AND merchant_id=? AND user_id=? AND conversation_id=?",
                String.class, execution, merchant, user, conversation);
    }

    private static String goldenTool(JsonNode result) {
        return SnapshotEvidence.tool(JSON, "销售", "get_sales_summary", "SUCCEEDED", null, 22L, "a", "b", "Asia/Shanghai", result);
    }

    private void respond(HttpExchange exchange) throws Exception {
        var request = JSON.readTree(exchange.getRequestBody());
        logEnvelope("J01 request", request);
        var requestId = exchange.getRequestHeaders().getFirst("X-Request-ID");
        String grant = exchange.getRequestHeaders().getFirst("X-Execution-Grant");
        String execution = requiredText(request, "execution_id"), scope = requiredText(request, "conversation_id");
        String question = requiredText(request, "question");
        assertThat(exchange.getRequestHeaders().getFirst("X-ShopPilot-Internal-SSE")).isEqualTo(TurnRequest.PROFILE);
        var p01 = internal("/internal/v1/agent/context", grant, requestId, null,
                Map.of("purpose", "CHAT", "execution_id", execution, "conversation_id", scope));
        var p = successData("P01", p01);
        assertThat(requiredText(p, "execution_id")).isEqualTo(execution);
        assertThat(requiredText(p, "conversation_id")).isEqualTo(scope);
        assertThat(requiredText(p, "question")).isEqualTo(question);
        assertThat(requiredObject(p, "context_binding")).isEqualTo(requiredObject(request, "context_binding"));
        var projection = requiredObject(p, "context_projection");
        logEnvelope("P01 context_projection", projection);
        var eligible = projection.get("eligible_source");
        assertThat(eligible != null && (eligible.isObject() || eligible.isNull()))
                .as("P01 必须显式提供 eligible_source 对象或 JSON null").isTrue();
        boolean first = ROOT.equals(question);
        assertThat(eligible.isNull()).as("独立首轮无来源，继承轮必须有来源").isEqualTo(first);
        inheritedAtP01 = eligible.isNull() ? null : requiredText(eligible, "execution_id");
        var start = first ? "2026-11-02T16:00:00.000Z" : "2026-11-01T16:00:00.000Z";
        var end = first ? "2026-11-03T16:00:00.000Z" : "2026-11-02T16:00:00.000Z";
        var body = Map.of("tool_call_id", "sales-1", "start_time", start, "end_time", end, "time_zone", "Asia/Shanghai");
        if (invalidate == Invalidate.BEFORE_PERMIT) invalidateSource();
        var permit = internal(P02 + "/permit", grant, requestId, null, body);
        if (invalidate == Invalidate.BEFORE_PERMIT) {
            assertDenied("P02 permit", permit);
            sendFailedStream(exchange, requestId, execution, scope);
            return;
        }
        var attempt = requiredText(successData("P02 permit", permit), "attempt_id");
        if (invalidate == Invalidate.BEFORE_P02) invalidateSource();
        if (first && invalidate == Invalidate.NONE) {
            var tampered = new HashMap<>(body);
            tampered.put("start_time", "2026-11-02T16:01:00.000Z");
            assertDenied("P02 tampered", internal(P02, grant, requestId, attempt, tampered));
            assertThat(count("agent_tool_receipt", Long.parseLong(execution))).isZero();
        }
        var result = internal(P02, grant, requestId, attempt, body);
        if (invalidate == Invalidate.BEFORE_P02) {
            assertDenied("P02", result);
            sendFailedStream(exchange, requestId, execution, scope);
            return;
        }
        successData("P02", result);
        if (first && invalidate == Invalidate.NONE) {
            successData("P02 replay", internal(P02, grant, requestId, attempt, body));
            assertThat(count("agent_tool_receipt", Long.parseLong(execution))).isEqualTo(1);
        }
        if (invalidate == Invalidate.BEFORE_FINISH) invalidateSource();
        var frame = B33WireFixture.done().put("requestId", requestId).put("execution_id", execution).put("conversation_id", scope);
        var reported = (ObjectNode) frame.path("execution_result");
        var usage = (ArrayNode) reported.get("model_usage");
        var tool = (ObjectNode) usage.get(0);
        var stop = (ObjectNode) usage.get(1);
        var interpret = stop.deepCopy().put("stage", "INTERPRET").put("call_seq", 1).put("model_call_id", key());
        var review = stop.deepCopy().put("stage", "REVIEW").put("call_seq", 2).put("model_call_id", key());
        usage.removeAll().add(interpret).add(review).add(tool.put("stage", "AGENT").put("call_seq", 3))
                .add(stop.put("stage", "AGENT").put("call_seq", 4));
        ((ObjectNode) reported.path("tool_calls").get(0)).putObject("arguments")
                .put("start_time", start).put("end_time", end).put("time_zone", "Asia/Shanghai");
        var decision = frame.putObject("context_decision").put("version", SalesTurnPlan.VERSION)
                .put("projection_digest", requiredText(p, "projection_digest")).put("relation", first ? "INDEPENDENT" : "CONTINUE")
                .put("metric", COUNT.equals(question) ? SalesTurnPlan.COUNT : SalesTurnPlan.GROSS)
                .put("start_time", start).put("end_time", end).put("time_zone", "Asia/Shanghai");
        if (first) decision.putNull("source_execution_id"); else decision.put("source_execution_id", inheritedAtP01);
        sendStream(exchange, requestId, frame);
    }

    private static void sendFailedStream(HttpExchange exchange, String requestId, String execution, String scope) throws IOException {
        var frame = B33WireFixture.done().put("requestId", requestId).put("execution_id", execution)
                .put("conversation_id", scope).put("status", "FAILED").putNull("context_decision");
        var reported = (ObjectNode) frame.get("execution_result");
        reported.putNull("model_provider").putNull("model_name").put("error_code", "TOOL_CALL_FAILED")
                .put("error_message", "工具调用被拒绝");
        reported.putArray("model_usage");
        reported.putArray("tool_calls");
        var error = B33WireFixture.header(frame, 1).put("code", "TOOL_CALL_FAILED")
                .put("message", "工具调用被拒绝").put("retryable", false);
        error.remove("context_decision");
        sendStream(exchange, requestId, "error", error, frame);
    }

    private static void sendStream(HttpExchange exchange, String requestId, ObjectNode frame) throws IOException {
        var status = B33WireFixture.status(frame);
        status.remove("context_decision");
        sendStream(exchange, requestId, "status", status, frame);
    }

    private static void sendStream(HttpExchange exchange, String requestId, String firstEvent, ObjectNode first, ObjectNode frame)
            throws IOException {
        var wire = B33WireFixture.wire(firstEvent, first) + B33WireFixture.wire("done", frame);
        byte[] bytes = wire.getBytes(StandardCharsets.UTF_8);
        exchange.getResponseHeaders().set("Content-Type", "text/event-stream; charset=utf-8");
        exchange.getResponseHeaders().set("X-ShopPilot-Internal-SSE", TurnRequest.PROFILE);
        exchange.getResponseHeaders().set("X-Request-ID", requestId);
        exchange.sendResponseHeaders(200, bytes.length);
        exchange.getResponseBody().write(bytes);
    }

    private void invalidateSource() {
        assertThat(jdbc.update("""
                UPDATE chat_message SET content='阶段测试修订' WHERE merchant_id=? AND conversation_id=? AND execution_id=?
                  AND role='ASSISTANT'
                """, merchant, conversation, Long.parseLong(inheritedAtP01))).isEqualTo(1);
    }

    private HttpResponse<String> internal(String path, String grant, String request, String attempt,
                                          Map<String, String> body) throws Exception {
        var post = post(path, body).header("X-Service-Key", incomingKey).header("X-Execution-Grant", grant)
                .header("X-Request-ID", request);
        if (path.endsWith("/context")) post.header("X-ShopPilot-Internal-SSE", TurnRequest.PROFILE);
        if (attempt != null) post.header("X-ShopPilot-Dispatch-Attempt", attempt);
        return HTTP.send(post.build(), HttpResponse.BodyHandlers.ofString());
    }

    private HttpResponse<String> chat(String content) throws Exception {
        var response = HTTP.send(chatRequest(content, key()), HttpResponse.BodyHandlers.ofString());
        logHttp("public chat", response);
        if (response.statusCode() != 200) logEnvelope("public chat", JSON.readTree(response.body()));
        assertPeerHealthy();
        assertThat(response.statusCode()).isEqualTo(200);
        return response;
    }

    private void assertPeerHealthy() {
        if (peerFailure.get() != null) throw new AssertionError("确定性 J01 替身异常", peerFailure.get());
    }

    private static JsonNode successData(String label, HttpResponse<String> response) {
        logHttp(label, response);
        var envelope = JSON.readTree(response.body());
        logEnvelope(label, envelope);
        assertThat(response.statusCode()).isEqualTo(200);
        assertThat(requiredText(envelope, "code")).isEqualTo("OK");
        var data = requiredObject(envelope, "data");
        logEnvelope(label + " data", data);
        return data;
    }

    private static void assertDenied(String label, HttpResponse<String> response) {
        logHttp(label, response);
        var envelope = JSON.readTree(response.body());
        logEnvelope(label, envelope);
        assertThat(response.statusCode()).isEqualTo(403);
        assertThat(requiredText(envelope, "code")).isEqualTo("EXECUTION_SCOPE_DENIED");
    }

    private static void logHttp(String label, HttpResponse<?> response) {
        System.out.printf("%s HTTP %d content-type=%s%n", label, response.statusCode(),
                response.headers().firstValue("Content-Type").orElse("(missing)"));
    }

    private static void logEnvelope(String label, JsonNode node) {
        var fields = new TreeMap<String, String>();
        node.properties().forEach(field -> fields.put(field.getKey(), field.getValue().getNodeType().name()));
        System.out.printf("%s shape=%s fields=%s%n", label, node.getNodeType(), fields);
    }

    private static JsonNode requiredObject(JsonNode node, String field) {
        var value = node.get(field);
        assertThat(value != null && value.isObject()).as("%s 必须为对象", field).isTrue();
        return value;
    }

    private static String requiredText(JsonNode node, String field) {
        var value = node.get(field);
        assertThat(value != null && value.isString()).as("%s 必须为字符串", field).isTrue();
        return value.stringValue();
    }

    private HttpRequest chatRequest(String content, String clientKey) {
        var body = Map.of("conversation_id", Long.toString(conversation), "client_request_id", clientKey, "content", content, "action", "TURN");
        return post("/api/v2/chat/stream", body).header("Accept", "text/event-stream").header("Authorization", "Bearer " + session.token()).build();
    }

    private HttpRequest.Builder post(String path, Map<String, String> body) {
        return HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + port + path)).timeout(Duration.ofSeconds(18))
                .header("Content-Type", "application/json").POST(HttpRequest.BodyPublishers.ofString(JSON.writeValueAsString(body)));
    }

    private static String key() { return UUID.randomUUID().toString(); }

    private static JsonNode done(HttpResponse<String> response) {
        return done(response.body());
    }

    private static JsonNode done(String body) {
        var lines = body.lines().toList();
        var events = lines.stream().filter(line -> line.startsWith("event: ")).map(line -> line.substring(7))
                .map(event -> PUBLIC_EVENTS.contains(event) ? event : "(unexpected)").toList();
        System.out.printf("public SSE events=%s%n", events);
        assertThat(lines.stream().filter("event: done"::equals)).hasSize(1);
        var payload = lines.get(lines.indexOf("event: done") + 1);
        assertThat(payload.startsWith("data: ")).isTrue();
        var terminal = JSON.readTree(payload.substring(6));
        logEnvelope("public SSE done", terminal);
        return terminal;
    }

    private static long execution(HttpResponse<String> response) {
        return Long.parseLong(done(response).path("execution_id").asString());
    }

    private void assertCommitted(HttpResponse<String> wire, long root, Long parent, String metric) {
        long id = execution(wire);
        var terminal = done(wire);
        assertThat(terminal.path("status").asString()).isEqualTo("SUCCEEDED");
        assertThat(terminal.path("persisted").asBoolean()).isTrue();
        assertThat(wire.body()).contains("event: delta");
        assertThat(jdbc.queryForObject("SELECT topic_root_execution_id FROM execution_context_snapshot WHERE execution_id=?", Long.class, id)).isEqualTo(root);
        assertThat(jdbc.queryForObject("SELECT inherited_from_execution_id FROM execution_context_snapshot WHERE execution_id=?", Long.class, id)).isEqualTo(parent);
        assertThat(jdbc.queryForObject("SELECT approved_context FROM execution_context_snapshot WHERE execution_id=?", String.class, id))
                .contains(metric);
        assertThat(jdbc.queryForObject("SELECT status FROM agent_execution WHERE id=?", String.class, id)).isEqualTo("SUCCEEDED");
        assertThat(jdbc.queryForObject("SELECT tool_status FROM agent_tool_receipt WHERE execution_id=?", String.class, id)).isEqualTo("SUCCEEDED");
        assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM chat_message WHERE execution_id=? AND role='ASSISTANT'", Integer.class, id)).isEqualTo(1);
    }

    private int count(String table, long execution) {
        return jdbc.queryForObject("SELECT COUNT(*) FROM " + table + " WHERE execution_id=?", Integer.class, execution);
    }

    @Override Map<String, Long> counts() {
        var result = super.counts();
        for (String table : List.of("agent_tool_receipt", "execution_context_snapshot", "execution_turn_binding")) {
            result.put(table, jdbc.queryForObject("SELECT COUNT(*) FROM " + table, Long.class));
        }
        return result;
    }

    @AfterEach @Override void cleanup() {
        ACTIVE.compareAndSet(this, null);
        if (baseline == null || !resources.canClean("Stage 1 隔离夹具")) return;
        if (!resources.attempt("确认隔离目标及 Runtime 已释放", () -> {
            verifyTarget(dataSource, jdbc, redis);
            long until = System.nanoTime() + Duration.ofSeconds(5).toNanos();
            while (runtime.counts().active() > 0 && System.nanoTime() < until) Thread.sleep(20);
            assertThat(runtime.counts().active()).isZero();
        })) return;
        for (long scope : ownedConversations) {
            resources.attempt("按直接来源逆序清理夹具快照", () -> {
                var ids = jdbc.queryForList("""
                        SELECT execution_id FROM execution_context_snapshot
                        WHERE merchant_id=? AND user_id=? AND conversation_id=? ORDER BY source_user_seq DESC
                        """, Long.class, merchant, user, scope);
                for (long id : ids) jdbc.update("""
                        DELETE FROM execution_context_snapshot WHERE execution_id=? AND merchant_id=? AND user_id=? AND conversation_id=?
                        """, id, merchant, user, scope);
            });
            resources.attempt("清理夹具绑定", () -> jdbc.update(
                    "DELETE FROM execution_turn_binding WHERE merchant_id=? AND user_id=? AND conversation_id=?", merchant, user, scope));
            resources.attempt("清理夹具回执", () -> jdbc.update("""
                    DELETE r FROM agent_tool_receipt r JOIN agent_execution e ON e.id=r.execution_id
                    WHERE e.merchant_id=? AND e.user_id=? AND e.conversation_id=?
                    """, merchant, user, scope));
        }
        resources.attempt("清理夹具订单", () -> jdbc.update("DELETE FROM orders WHERE merchant_id=? AND order_no LIKE 'p11h-%'", merchant));
        super.cleanup();
    }

    @TestConfiguration(proxyBeanMethods = false)
    static class ProofConfig {
        @Bean LostCommitAck lostCommitAck() { return new LostCommitAck(); }
    }

    @Intercepts({
            @Signature(type = Executor.class, method = "update", args = {MappedStatement.class, Object.class}),
            @Signature(type = Executor.class, method = "query", args = {MappedStatement.class, Object.class, RowBounds.class, ResultHandler.class})
    })
    static final class LostCommitAck implements Interceptor {
        private final AtomicBoolean armed = new AtomicBoolean();
        private final AtomicBoolean fired = new AtomicBoolean();
        private final AtomicBoolean failConfirmation = new AtomicBoolean();
        private final AtomicBoolean denyNextSnapshotRead = new AtomicBoolean();
        private final AtomicBoolean readFaultFired = new AtomicBoolean();

        void armUnconfirmed() {
            fired.set(false);
            readFaultFired.set(false);
            failConfirmation.set(true);
            armed.set(true);
        }

        boolean unconfirmedFaultFired() { return fired.get() && readFaultFired.get(); }

        @Override public Object intercept(Invocation invocation) throws Throwable {
            String statement = ((MappedStatement) invocation.getArgs()[0]).getId();
            if (statement.equals(TurnContextMapper.class.getName() + ".readSnapshot")
                    && denyNextSnapshotRead.compareAndSet(true, false)) {
                readFaultFired.set(true);
                throw new IllegalStateException("提交证据读回不可用");
            }
            var result = invocation.proceed();
            if (statement.equals(AgentExecutionMapper.class.getName() + ".finish") && armed.compareAndSet(true, false)) {
                TransactionSynchronizationManager.registerSynchronization(new TransactionSynchronization() {
                    @Override public void afterCommit() {
                        fired.set(true);
                        denyNextSnapshotRead.set(failConfirmation.get());
                        throw new IllegalStateException("提交确认丢失");
                    }
                });
            }
            return result;
        }
    }
}
