package com.shoppilot.backend.persistence;

import com.shoppilot.backend.common.exception.BusinessException;
import com.shoppilot.backend.common.exception.ErrorCode;
import com.shoppilot.backend.dto.StartExecutionCommand;
import com.shoppilot.backend.dto.StatisticsQuery;
import com.shoppilot.backend.dto.TurnRequest;
import com.shoppilot.backend.mapper.AgentExecutionMapper;
import com.shoppilot.backend.service.AgentExecutionRuntime;
import com.shoppilot.backend.service.AgentExecutionService.StartResult;
import com.shoppilot.backend.service.AnalyticsService;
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
import org.springframework.test.annotation.DirtiesContext;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.context.ContextConfiguration;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.test.context.bean.override.mockito.MockitoSpyBean;
import org.springframework.transaction.support.TransactionSynchronization;
import org.springframework.transaction.support.TransactionSynchronizationManager;
import tools.jackson.databind.JsonNode;

import java.io.BufferedReader;
import java.io.InputStreamReader;
import java.io.PrintWriter;
import java.math.BigDecimal;
import java.net.InetSocketAddress;
import java.net.Socket;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.time.Duration;
import java.time.Clock;
import java.time.Instant;
import java.time.ZoneId;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicReference;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;

@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT,
        useMainMethod = SpringBootTest.UseMainMethod.ALWAYS,
        properties = {"server.address=127.0.0.1", "execution.agent.runtime.enabled=true", "execution.agent.worker-mode=real",
                "execution.agent.semantic-mode=llm", "execution.agent.context.enabled=true"})
@ActiveProfiles("auth-integration")
@ContextConfiguration(initializers = AuthP01HttpIT.ApprovedTarget.class, loader = ExecutionV15HttpIT.CoordinatedLoader.class)
@DirtiesContext(classMode = DirtiesContext.ClassMode.AFTER_CLASS)
@Import(Phase11ContextV2HttpIT.FaultConfig.class)
@Timeout(60)
class Phase11ContextV2HttpIT extends ExecutionFixture {
    private static final String FIRST = "帮我查一下销售额。";
    private static final String START = "2026-11-02T16:00:00.000Z";
    private static final String END = "2026-11-03T16:00:00.000Z";
    private static final Instant NOW = Instant.parse("2026-11-04T08:15:20.123Z");
    private static final String P02 = "/internal/v1/tools/sales-summary";
    private static final List<String> CONTEXT_TABLES = List.of("execution_context_snapshot", "clarification_transition",
            "execution_turn_binding", "session_clarification");
    private static Process peer;
    private static BufferedReader output;
    private static PrintWriter input;
    private static boolean ready;
    private static String incomingKey;
    private final HttpClient http = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(4)).build();
    @LocalServerPort int port;
    @Autowired Phase09RealV15HttpIT.CommitProbe barrier;
    @Autowired Phase09RealV15HttpIT.P02Probe toolCalls;
    @Autowired CommitFault commitFault;
    @Autowired TestClock testClock;
    @Autowired AgentExecutionRuntime runtime;
    @MockitoSpyBean AnalyticsService analytics;

    @DynamicPropertySource
    static void python(DynamicPropertyRegistry registry) throws Exception {
        for (int port : List.of(3306, 6379)) {
            try (var socket = new Socket()) {
                socket.connect(new InetSocketAddress("192.168.82.100", port), 2000);
            } catch (java.io.IOException unavailable) {
                throw new IllegalStateException("Approved test MySQL/Redis TCP preflight failed on port " + port, unavailable);
            }
        }
        var root = Path.of("../agent-python").toRealPath();
        var builder = new ProcessBuilder(root.resolve(".venv/Scripts/python.exe").toString(), "-B", "tests/phase11_context_peer.py")
                .directory(root.toFile()).redirectError(ProcessBuilder.Redirect.INHERIT);
        builder.environment().put("PYTHONPATH", root.toString());
        for (String flag : List.of("KNOWLEDGE_INDEX_ENABLED", "KNOWLEDGE_RETRIEVAL_ENABLED",
                "KNOWLEDGE_ANSWER_ENABLED", "KNOWLEDGE_HYBRID_ENABLED", "KNOWLEDGE_RERANK_ENABLED")) {
            builder.environment().put(flag, "false");
        }
        var keys = new HashMap<String, String>();
        AuthIntegrationTarget.exportServiceKeys(keys);
        builder.environment().putAll(keys);
        incomingKey = keys.get("PYTHON_TO_JAVA_SERVICE_KEY");
        registry.add("execution.service.incoming-key", () -> incomingKey);
        registry.add("execution.service.outgoing-key", () -> keys.get("JAVA_TO_PYTHON_SERVICE_KEY"));
        peer = builder.start();
        output = peer.inputReader(StandardCharsets.UTF_8);
        input = new PrintWriter(peer.outputWriter(StandardCharsets.UTF_8), true);
        int bound = Integer.parseInt(readPeer());
        registry.add("execution.agent.base-url", () -> "http://127.0.0.1:" + bound);
    }

    @BeforeEach @Override void fixtures() {
        testClock.now.set(NOW);
        verifyTarget(dataSource, jdbc, redis);
        assertThat(jdbc.queryForObject("SELECT VERSION()", String.class)).isEqualTo("8.0.46");
        V004SchemaContract.load().verifyV004(jdbc);
        super.fixtures();
        var paid = utc(Instant.parse(START));
        assertThat(jdbc.update("""
                INSERT INTO orders (merchant_id,order_no,status,order_amount,paid_amount,ordered_at,paid_at)
                VALUES (?,?,'PAID',?,?,?,?)
                """, merchant, "p11-" + UUID.randomUUID(), new BigDecimal("7.25"), new BigDecimal("7.25"),
                paid.minusMinutes(1), paid)).isEqualTo(1);
    }

    @Test void clarifiesThenConsumesOnlyAfterCommit() throws Exception {
        var goal = open();
        expectHttpError(submit(conversation, session.token(), key(), "ANSWER", ref(goal, "2")), 409, "CLARIFICATION_CONFLICT");
        expectHttpError(submit(createConversation(), session.token(), key(), "ANSWER", goal.ref()), 404, "RESOURCE_NOT_FOUND");
        for (boolean otherMerchant : List.of(false, true)) {
            var actor = createActor(otherMerchant);
            expectHttpError(submit(actor.conversationId, actor.session.token(), key(), "ANSWER", goal.ref()), 404, "RESOURCE_NOT_FOUND");
        }

        int before = toolCalls.posts.get();
        var gate = barrier.arm();
        var request = key();
        var response = http.send(chat(conversation, session.token(), request, "ANSWER", goal.ref()), HttpResponse.BodyHandlers.ofInputStream());
        assertThat(response.statusCode()).isEqualTo(200);
        try (var wire = new BufferedReader(new InputStreamReader(response.body(), StandardCharsets.UTF_8))) {
            var published = new LinkedBlockingQueue<String>();
            var body = CompletableFuture.supplyAsync(() -> String.join("\n", wire.lines().peek(line -> {
                if (line.equals("event: delta") || line.equals("event: done")) published.add(line);
            }).toList()));
            try {
                assertThat(gate.reached().await(6, TimeUnit.SECONDS)).isTrue();
                var claim = jdbc.queryForMap("SELECT status, version, claimed_by_execution_id FROM session_clarification WHERE id=?", goal.id());
                assertThat(claim.get("status")).isEqualTo("CLAIMED");
                long execution = ((Number) claim.get("claimed_by_execution_id")).longValue();
                assertThat(executionMapper.findOwned(merchant, user, conversation, execution).getStatus()).isEqualTo("RUNNING");
                assertThat(messageMapper.findRole(merchant, conversation, execution, "ASSISTANT")).isNull();
                assertThat(published.poll(200, TimeUnit.MILLISECONDS)).isNull();
            } finally {
                gate.release().countDown();
            }
            String tail = body.get(10, TimeUnit.SECONDS);
            assertThat(tail).contains("7.25 CNY").doesNotContain("999.99");
            var done = done(tail);
            long execution = done.path("execution_id").asLong();
            assertThat(done.path("status").asString()).isEqualTo("SUCCEEDED");
            assertThat(done.path("result_kind").asString()).isEqualTo("ANSWER");
            assertThat(done.path("persisted").asBoolean()).isTrue();
            assertThat(jdbc.queryForObject("SELECT status FROM session_clarification WHERE id=?", String.class, goal.id())).isEqualTo("CONSUMED");
            assertThat(receiptStatus(execution)).isEqualTo("SUCCEEDED");
            assertThat(jdbc.queryForObject("""
                    SELECT COUNT(*) FROM execution_context_snapshot s JOIN execution_turn_binding b ON b.execution_id=s.execution_id
                    JOIN chat_message m ON m.id=s.source_assistant_message_id JOIN agent_execution e ON e.id=b.execution_id
                    JOIN session_clarification c ON c.id=s.clarification_id
                    WHERE s.execution_id=? AND s.merchant_id=? AND m.id=? AND m.execution_id=e.id AND m.role='ASSISTANT'
                      AND e.status='SUCCEEDED' AND b.protocol_version='p11-context-v1' AND b.dispatch_capability='SALES_SUMMARY'
                      AND b.dispatch_attempt_id IS NOT NULL AND c.consumed_by_execution_id=e.id
                    """, Integer.class, execution, merchant, done.path("assistant_message_id").asLong())).isEqualTo(1);
            var status = get("/api/v2/agent-executions/" + execution);
            assertThat(status.path("result_kind").asString()).isEqualTo("ANSWER");
            assertThat(get("/api/v2/conversations/" + conversation + "/executions/by-client-request-id/" + request)).isEqualTo(status);
            assertThat(get("/api/v2/conversations/" + conversation + "/clarification").path("state").asString()).isEqualTo("NONE");
            System.out.printf("P11 committed SSE execution=%d assistant=%s clarification=CONSUMED receipt=SUCCEEDED snapshot=1%n",
                    execution, done.path("assistant_message_id").asString());
        }
        expectHttpError(submit(conversation, session.token(), request, "ANSWER", goal.ref()), 409, "EXECUTION_ALREADY_EXISTS");
        assertThat(toolCalls.posts.get() - before).isEqualTo(1);
    }

    @Test void concurrentClaimAndPermitReplayCannotRepeatTheQuery() throws Exception {
        var goal = open();
        var left = CompletableFuture.supplyAsync(() -> claim(goal));
        var right = CompletableFuture.supplyAsync(() -> claim(goal));
        var results = List.of(left.get(10, TimeUnit.SECONDS), right.get(10, TimeUnit.SECONDS));
        assertThat(results.stream().filter(StartResult.class::isInstance)).hasSize(1);
        assertThat(results).contains(ErrorCode.CONVERSATION_BUSY);
        var run = (StartResult) results.stream().filter(StartResult.class::isInstance).findFirst().orElseThrow();
        long execution = run.execution().getId();
        var permit = internal(run, P02 + "/permit", null, START);
        assertThat(permit.statusCode()).isEqualTo(200);
        String attempt = json.readTree(permit.body()).path("data").path("attempt_id").asString();
        assertThat(attempt).isNotBlank();
        expectHttpError(internal(run, P02, key(), START), 403, "EXECUTION_SCOPE_DENIED");
        expectHttpError(internal(run, P02, attempt, "2026-11-03T00:00:00.000Z"), 403, "EXECUTION_SCOPE_DENIED");
        assertThat(receipts(execution)).isZero();
        assertThat(internal(run, P02, attempt, START).statusCode()).isEqualTo(200);
        assertThat(internal(run, P02, attempt, START).statusCode()).isEqualTo(200);
        assertThat(receipts(execution)).isEqualTo(1);
        verify(analytics, times(1)).salesSummary(eq(merchant), any(StatisticsQuery.class));
        expectHttpError(internal(run, P02 + "/permit", null, START), 403, "EXECUTION_SCOPE_DENIED");
        testClock.now.set(run.execution().getDeadlineAt());
        try { expectHttpError(internal(run, P02, attempt, START), 403, "EXECUTION_GRANT_INVALID"); }
        finally { testClock.now.set(NOW); }
        assertThat(receipts(execution)).isEqualTo(1);
        System.out.printf("P11 single claimant execution=%d; digest/attempt/expired rejected; receipt count=1 after replay%n", execution);
    }

    @Test void databaseCommitFailureCannotPublishSuccess() throws Exception {
        var goal = open();
        commitFault.armed.set(true);
        var result = submit(conversation, session.token(), key(), "ANSWER", goal.ref());
        assertThat(result.statusCode()).isEqualTo(200);
        var terminal = done(result.body());
        assertThat(terminal.path("status").asString()).isEqualTo("FAILED");
        assertThat(terminal.path("persisted").asBoolean()).isFalse();
        assertThat(result.body()).doesNotContain("event: delta");
        assertThat(commitFault.fired.get()).isTrue();
        long execution = terminal.path("execution_id").asLong();
        assertThat(receiptStatus(execution)).isEqualTo("SUCCEEDED");
        assertThat(messageMapper.findRole(merchant, conversation, execution, "ASSISTANT")).isNull();
        assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM execution_context_snapshot WHERE execution_id=?", Long.class, execution)).isZero();
        assertThat(jdbc.queryForObject("SELECT status FROM session_clarification WHERE id=?", String.class, goal.id())).isEqualTo("CLAIMED");
        System.out.printf("P11 finish commit failure execution=%d persisted=false assistant=null snapshot=0%n", execution);
    }

    @Test void unknownToolReceiptCannotPublishSuccess() throws Exception {
        var goal = open();
        doThrow(new BusinessException(ErrorCode.TOOL_TIMEOUT)).when(analytics).salesSummary(eq(merchant), any(StatisticsQuery.class));
        var response = submit(conversation, session.token(), key(), "ANSWER", goal.ref());
        var terminal = done(response.body());
        long execution = terminal.path("execution_id").asLong();
        assertThat(receiptStatus(execution)).isEqualTo("UNKNOWN");
        assertThat(terminal.path("status").asString()).isNotEqualTo("SUCCEEDED");
        assertThat(response.body()).doesNotContain("7.25 CNY", "event: delta");
        assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM execution_context_snapshot WHERE execution_id=?", Long.class, execution)).isZero();
        assertThat(jdbc.queryForObject("SELECT status FROM session_clarification WHERE id=?", String.class, goal.id())).isNotEqualTo("CONSUMED");
        System.out.printf("P11 tool receipt UNKNOWN execution=%d; success SSE absent; snapshot=0%n", execution);
    }

    private Goal open() throws Exception {
        if (!ready) {
            input.println(origin());
            assertThat(readPeer()).isEqualTo("ready");
            ready = true;
        }
        int before = toolCalls.posts.get();
        var response = submit(conversation, session.token(), key(), "TURN", null);
        assertThat(response.statusCode()).isEqualTo(200);
        var terminal = done(response.body());
        assertThat(terminal.path("status").asString()).isEqualTo("CLARIFY_REQUIRED");
        assertThat(terminal.path("persisted").asBoolean()).isTrue();
        long execution = terminal.path("execution_id").asLong();
        assertThat(executionMapper.findOwned(merchant, user, conversation, execution).getStatus()).isEqualTo("CLARIFY_REQUIRED");
        assertThat(receipts(execution)).isZero();
        assertThat(toolCalls.posts.get()).isEqualTo(before);
        String id = terminal.path("clarification").path("id").asString();
        String version = terminal.path("clarification").path("version").asString();
        assertThat(version).isEqualTo("1");
        assertThat(jdbc.queryForObject("SELECT status FROM session_clarification WHERE id=? AND origin_execution_id=?", String.class, id, execution)).isEqualTo("OPEN");
        return new Goal(id, version);
    }

    private Object claim(Goal goal) {
        var turn = new TurnRequest(TurnRequest.Action.ANSWER, new TurnRequest.Ref(goal.id(), Long.parseLong(goal.version())));
        try { return service.start(identity, new StartExecutionCommand(conversation, key(), "昨天", turn)); }
        catch (BusinessException rejected) { return rejected.getErrorCode(); }
    }

    private HttpResponse<String> internal(StartResult run, String path, String attempt, String start) throws Exception {
        var body = Map.of("tool_call_id", "it-p11-sales", "start_time", start, "end_time", END, "time_zone", "Asia/Shanghai");
        var request = post(path, body).header("X-Service-Key", incomingKey).header("X-Execution-Grant", run.grant().raw())
                .header("X-Request-ID", run.execution().getRequestId());
        if (attempt != null) request.header("X-ShopPilot-Dispatch-Attempt", attempt);
        return http.send(request.build(), HttpResponse.BodyHandlers.ofString());
    }

    private HttpResponse<String> submit(long scope, String token, String key, String action, Map<String, String> ref) throws Exception {
        return http.send(chat(scope, token, key, action, ref), HttpResponse.BodyHandlers.ofString());
    }

    private HttpRequest chat(long scope, String token, String key, String action, Map<String, String> ref) {
        var body = new HashMap<String, Object>(Map.of("conversation_id", Long.toString(scope), "client_request_id", key,
                "content", "TURN".equals(action) ? FIRST : "昨天", "action", action));
        if (ref != null) body.put("clarification_ref", ref);
        return post("/api/v2/chat/stream", body).header("Accept", "text/event-stream").header("Authorization", "Bearer " + token).build();
    }

    private HttpRequest.Builder post(String path, Map<String, ?> body) {
        return HttpRequest.newBuilder(URI.create(origin() + path)).timeout(Duration.ofSeconds(15))
                .header("Content-Type", "application/json").POST(HttpRequest.BodyPublishers.ofString(json.writeValueAsString(body)));
    }

    private JsonNode get(String path) throws Exception {
        var request = HttpRequest.newBuilder(URI.create(origin() + path)).timeout(Duration.ofSeconds(10))
                .header("Authorization", "Bearer " + session.token()).GET().build();
        var response = http.send(request, HttpResponse.BodyHandlers.ofString());
        assertThat(response.statusCode()).isEqualTo(200);
        return json.readTree(response.body()).path("data");
    }

    private void expectHttpError(HttpResponse<String> response, int status, String code) {
        assertThat(response.statusCode()).isEqualTo(status);
        assertThat(json.readTree(response.body()).path("code").asString()).isEqualTo(code);
    }

    private JsonNode done(String body) {
        var lines = body.lines().toList();
        assertThat(lines.stream().filter("event: done"::equals)).hasSize(1);
        return json.readTree(lines.get(lines.indexOf("event: done") + 1).substring(6));
    }

    private long receipts(long execution) {
        return jdbc.queryForObject("SELECT COUNT(*) FROM agent_tool_receipt WHERE execution_id=?", Long.class, execution);
    }

    private String receiptStatus(long execution) {
        return jdbc.queryForObject("SELECT tool_status FROM agent_tool_receipt WHERE execution_id=?", String.class, execution);
    }

    private String origin() { return "http://127.0.0.1:" + port; }
    private static String key() { return UUID.randomUUID().toString(); }
    private static Map<String, String> ref(Goal goal, String version) { return Map.of("id", goal.id(), "version", version); }
    private record Goal(String id, String version) {
        Map<String, String> ref() { return Phase11ContextV2HttpIT.ref(this, version); }
    }

    @Override Map<String, Long> counts() {
        var result = super.counts();
        var tables = new ArrayList<>(CONTEXT_TABLES);
        tables.add("agent_tool_receipt");
        tables.forEach(table -> result.put(table, jdbc.queryForObject("SELECT COUNT(*) FROM " + table, Long.class)));
        return result;
    }

    @AfterEach @Override void cleanup() {
        if (baseline == null || !resources.canClean("Phase 11 fixtures")) return;
        if (!resources.attempt("确认本轮公开执行已离开 Runtime", () -> {
            long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(5);
            while (runtime.counts().active() > 0 && System.nanoTime() < deadline) Thread.sleep(20);
            assertThat(runtime.counts().active()).isZero();
        })) return;
        if (!resources.attempt("确认专用数据库", () -> verifyDatabaseTarget(dataSource, jdbc))) return;
        for (long scope : ownedConversations) {
            resources.attempt("清理本轮回执", () -> jdbc.update("""
                    DELETE r FROM agent_tool_receipt r JOIN agent_execution e ON e.id=r.execution_id
                    WHERE e.merchant_id=? AND e.user_id=? AND e.conversation_id=?
                    """, merchant, user, scope));
            for (String table : CONTEXT_TABLES) {
                resources.attempt("清理本轮 " + table, () -> jdbc.update("DELETE FROM " + table
                        + " WHERE merchant_id=? AND user_id=? AND conversation_id=?", merchant, user, scope));
            }
        }
        resources.attempt("清理本轮订单", () -> jdbc.update("DELETE FROM orders WHERE merchant_id=? AND order_no LIKE 'p11-%'", merchant));
        super.cleanup();
    }

    private static String readPeer() throws Exception {
        return CompletableFuture.supplyAsync(() -> {
            try { return output.readLine(); }
            catch (java.io.IOException failure) { throw new java.io.UncheckedIOException(failure); }
        }).get(12, TimeUnit.SECONDS);
    }

    @AfterAll static void closePeer() throws Exception {
        if (input != null) input.close();
        if (peer == null) return;
        if (!peer.waitFor(10, TimeUnit.SECONDS)) {
            peer.destroyForcibly();
            throw new AssertionError("Python J01 closure was not confirmed");
        }
        try { assertThat(peer.exitValue()).isZero(); }
        finally { output.close(); }
    }

    @TestConfiguration(proxyBeanMethods = false)
    static class FaultConfig {
        @Bean CommitFault contextCommitFault() { return new CommitFault(); }
        @Bean Phase09RealV15HttpIT.CommitProbe commitProbe() { return new Phase09RealV15HttpIT.CommitProbe(); }
        @Bean Phase09RealV15HttpIT.P02Probe p02Probe() { return new Phase09RealV15HttpIT.P02Probe(); }
        @Bean @Primary TestClock testClock() { return new TestClock(); }
    }

    static final class TestClock extends Clock {
        final AtomicReference<Instant> now = new AtomicReference<>(NOW);
        @Override public ZoneId getZone() { return ZoneOffset.UTC; }
        @Override public Clock withZone(ZoneId zone) { return Clock.fixed(instant(), zone); }
        @Override public Instant instant() { return now.get(); }
    }

    @Intercepts(@Signature(type = Executor.class, method = "update", args = {MappedStatement.class, Object.class}))
    static final class CommitFault implements Interceptor {
        final AtomicBoolean armed = new AtomicBoolean();
        final AtomicBoolean fired = new AtomicBoolean();

        @Override public Object intercept(Invocation invocation) throws Throwable {
            var result = invocation.proceed();
            if (((MappedStatement) invocation.getArgs()[0]).getId().equals(AgentExecutionMapper.class.getName() + ".finish")
                    && armed.compareAndSet(true, false)) {
                TransactionSynchronizationManager.registerSynchronization(new TransactionSynchronization() {
                    @Override public void beforeCommit(boolean readOnly) {
                        fired.set(true);
                        throw new IllegalStateException("Injected failure before JDBC commit");
                    }
                });
            }
            return result;
        }
    }
}
