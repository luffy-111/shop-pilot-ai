package com.shoppilot.backend.persistence;

import com.shoppilot.backend.common.response.ApiResponse;
import com.shoppilot.backend.controller.InternalAgentContextController;
import com.shoppilot.backend.service.AgentExecutionRuntime;
import jakarta.servlet.FilterChain;
import jakarta.servlet.ServletException;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.context.TestConfiguration;
import org.springframework.boot.test.web.server.LocalServerPort;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Import;
import org.springframework.context.annotation.Profile;
import org.springframework.core.MethodParameter;
import org.springframework.dao.support.DataAccessUtils;
import org.springframework.http.MediaType;
import org.springframework.http.converter.HttpMessageConverter;
import org.springframework.http.server.ServerHttpRequest;
import org.springframework.http.server.ServerHttpResponse;
import org.springframework.test.annotation.DirtiesContext;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.context.ContextConfiguration;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.web.bind.annotation.RestControllerAdvice;
import org.springframework.web.filter.OncePerRequestFilter;
import org.springframework.web.servlet.mvc.method.annotation.ResponseBodyAdvice;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.node.ObjectNode;

import java.io.BufferedReader;
import java.io.IOException;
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
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.sql.Connection;
import java.time.Duration;
import java.time.Instant;
import java.time.LocalDateTime;
import java.time.ZoneOffset;
import java.util.Arrays;
import java.util.HashMap;
import java.util.HexFormat;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentLinkedQueue;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicReference;
import java.util.concurrent.locks.LockSupport;

import static org.assertj.core.api.Assertions.assertThat;

/** 使用两个真实应用，仅替换模型端及注入指定的负向故障。 */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT,
        useMainMethod = SpringBootTest.UseMainMethod.ALWAYS,
        properties = {"server.address=127.0.0.1", "execution.agent.runtime.enabled=true",
                "execution.agent.worker-mode=real", "execution.agent.semantic-mode=llm",
                "execution.agent.context.enabled=true", "execution.agent.context.history-enabled=true"})
@ActiveProfiles({"auth-integration", "stage2b"})
@ContextConfiguration(initializers = AuthP01HttpIT.ApprovedTarget.class, loader = ExecutionV15HttpIT.CoordinatedLoader.class)
@DirtiesContext(classMode = DirtiesContext.ClassMode.AFTER_CLASS)
@Import({Phase11ContextV2HttpIT.FaultConfig.class, Phase11TrustedHistoryIT.ProofConfig.class,
        Phase11PythonHistoryIT.Observations.class, Phase11PythonHistoryIT.DigestFault.class})
@Timeout(75)
class Phase11PythonHistoryIT extends ExecutionFixture {
    private static final String ROOT = "昨天的销售额是多少？";
    private static final String FOLLOW = "那前天呢？";
    private static final String SWITCH = "不对，只查支付订单数";
    private static final String RECHECK = "按刚才的口径再查一次";
    private static final String RECENT = "那最近七天呢？";
    private static final Instant NOW = Instant.parse("2026-11-04T08:15:20.123Z");
    private static final String START = "2026-11-02T16:00:00.000Z";
    private static final String END = "2026-11-03T16:00:00.000Z";
    private static final String EARLIER = "2026-11-01T16:00:00.000Z";
    private static final String P01 = "/internal/v1/agent/context";
    private static final String P02 = "/internal/v1/tools/sales-summary";
    private static final String PERMIT = P02 + "/permit";
    private static final String SERVER_UUID = "9ca7fd2e-d98e-11f1-852c-9ea753048977";
    private static final List<String> CONTEXT_TABLES = List.of("agent_tool_receipt", "execution_turn_binding",
            "execution_context_snapshot", "session_clarification", "clarification_transition");
    private static Process peer;
    private static BufferedReader output;
    private static PrintWriter input;
    private static Connection isolation;
    private static boolean ready;

    @LocalServerPort int port;
    @Autowired Phase11ContextV2HttpIT.TestClock testClock;
    @Autowired Phase11ContextV2HttpIT.CommitFault commitFault;
    @Autowired Phase11TrustedHistoryIT.LostCommitAck lostAck;
    @Autowired Phase09RealV15HttpIT.CommitProbe barrier;
    @Autowired AgentExecutionRuntime runtime;
    @Autowired DigestFault digestFault;
    @Autowired DispatchTrace trace;
    private final HttpClient http = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(4)).build();

    @DynamicPropertySource
    static void python(DynamicPropertyRegistry registry) throws Exception {
        for (int port : List.of(3306, 6379)) {
            try (var socket = new Socket()) {
                socket.connect(new InetSocketAddress("192.168.82.100", port), 2000);
            } catch (IOException denied) {
                throw new IllegalStateException("Phase 11 history approved test endpoint TCP preflight failed on port " + port, denied);
            }
        }
        var root = Path.of("../agent-python").toRealPath();
        var builder = new ProcessBuilder(root.resolve(".venv/Scripts/python.exe").toString(), "-B", "tests/phase11_context_peer.py")
                .directory(root.toFile()).redirectError(ProcessBuilder.Redirect.INHERIT);
        builder.environment().put("PYTHONPATH", root.toString());
        builder.environment().put("SHOPPILOT_PHASE11_STAGE2B", "1");
        for (String flag : List.of("KNOWLEDGE_INDEX_ENABLED", "KNOWLEDGE_RETRIEVAL_ENABLED",
                "KNOWLEDGE_ANSWER_ENABLED", "KNOWLEDGE_HYBRID_ENABLED", "KNOWLEDGE_RERANK_ENABLED")) {
            builder.environment().put(flag, "false");
        }
        var keys = new HashMap<String, String>();
        AuthIntegrationTarget.exportServiceKeys(keys);
        builder.environment().putAll(keys);
        registry.add("execution.service.incoming-key", () -> keys.get("PYTHON_TO_JAVA_SERVICE_KEY"));
        registry.add("execution.service.outgoing-key", () -> keys.get("JAVA_TO_PYTHON_SERVICE_KEY"));
        peer = builder.start();
        output = peer.inputReader(StandardCharsets.UTF_8);
        input = new PrintWriter(peer.outputWriter(StandardCharsets.UTF_8), true);
        try {
            int bound = Integer.parseInt(readPeer());
            registry.add("execution.agent.base-url", () -> "http://127.0.0.1:" + bound);
        } catch (Exception failure) {
            peer.destroyForcibly();
            peer.waitFor(5, TimeUnit.SECONDS);
            throw failure;
        }
    }

    @BeforeAll static void isolate() throws Exception {
        var target = new AuthIntegrationTarget();
        isolation = target.openDatabase();
        try (var query = isolation.createStatement()) {
            try (var rows = query.executeQuery("SELECT DATABASE(), VERSION(), @@server_uuid")) {
                assertThat(rows.next()).isTrue();
                assertThat(rows.getString(1)).isEqualTo("shop_pilot_auth_test");
                assertThat(rows.getString(2)).isEqualTo("8.0.46");
                assertThat(rows.getString(3)).isEqualTo(SERVER_UUID);
            }
            try (var rows = query.executeQuery("SELECT GET_LOCK('shoppilot-auth-integration',0)")) {
                assertThat(rows.next() && rows.getInt(1) == 1).as("专用库联验互斥锁").isTrue();
            }
            try (var rows = query.executeQuery("""
                    SELECT COUNT(*) FROM information_schema.PROCESSLIST
                    WHERE DB='shop_pilot_auth_test' AND ID<>CONNECTION_ID() AND COMMAND<>'Sleep'
                    """)) {
                assertThat(rows.next() && rows.getInt(1) == 0).as("专用库无并发活动测试会话").isTrue();
            }
        }
    }

    @BeforeEach @Override void fixtures() {
        testClock.now.set(NOW);
        verifyTarget(dataSource, jdbc, redis);
        assertThat(jdbc.queryForObject("SELECT @@server_uuid", String.class)).isEqualTo(SERVER_UUID);
        assertThat(AuthIntegrationTarget.redisEvidence(redis.getConnectionFactory())).containsEntry("redis_selected_db", 15);
        V004SchemaContract.load().verifyV004(jdbc);
        resetPeer();
        super.fixtures();
        trace.requests.clear();
        trace.nextP01Time.set(null);
        digestFault.observed.set(null);
        for (var start : List.of(START, EARLIER)) paidOrder(Instant.parse(start), "7.25");
    }

    private void paidOrder(Instant at, String amount) {
        var paid = new BigDecimal(amount);
        assertThat(jdbc.update("""
                INSERT INTO orders (merchant_id,order_no,status,order_amount,paid_amount,ordered_at,paid_at)
                VALUES (?,?,'PAID',?,?,?,?)
                """, merchant, "p11b-" + UUID.randomUUID(), paid, paid, utc(at.minusSeconds(60)), utc(at))).isEqualTo(1);
    }

    private Turn turnAtCommitBarrier(String question) throws Exception {
        var gate = barrier.arm();
        String key = key();
        long id;
        try {
            var response = http.send(request(question, key), HttpResponse.BodyHandlers.ofInputStream());
            try (var wire = new BufferedReader(new InputStreamReader(response.body(), StandardCharsets.UTF_8))) {
                assertThat(response.statusCode()).isEqualTo(200);
                var published = new LinkedBlockingQueue<String>();
                var body = CompletableFuture.supplyAsync(() -> String.join("\n", wire.lines().peek(line -> {
                    if (line.equals("event: delta") || line.equals("event: done")) published.add(line);
                }).toList()));
                try {
                    assertThat(gate.reached().await(6, TimeUnit.SECONDS)).isTrue();
                    id = execution(key);
                    assertThat(count("execution_context_snapshot", id)).isZero();
                    assertThat(status(id)).isEqualTo("RUNNING");
                    assertThat(published.poll(200, TimeUnit.MILLISECONDS)).isNull();
                    System.out.printf("Phase 11 history commit barrier execution=%d status=RUNNING snapshots=0 successFrames=0%n", id);
                } finally { gate.release().countDown(); }
                return new Turn(id, body.get(10, TimeUnit.SECONDS), response.statusCode());
            }
        } finally { gate.release().countDown(); }
    }

    @Test void rootCommitsBeforeSuccessAndOneFollowingTurnInherits() throws Exception {
        var root = turnAtCommitBarrier(ROOT);
        assertSuccess(root.id(), root.body(), null, root.id(), "GROSS_SALES_AMOUNT", START, END, "7.25 CNY");
        var next = turn(FOLLOW);
        assertSuccess(next.id(), next.body(), root.id(), root.id(), "GROSS_SALES_AMOUNT", EARLIER, START, "7.25 CNY");
    }

    @Tag("phase11-stage2c")
    @Test void fourTurnsInheritTheImmediateSourceAndReadNewOrders() throws Exception {
        var first = turn(ROOT);
        var root = assertSuccess(first.id(), first.body(), null, first.id(), "GROSS_SALES_AMOUNT", START, END, "7.25 CNY");
        control("normal");
        var second = turn(FOLLOW);
        var previous = assertSuccess(second.id(), second.body(), first.id(), first.id(), "GROSS_SALES_AMOUNT", EARLIER, START, "7.25 CNY");
        control("normal");
        var third = turn(SWITCH + "。");
        var switched = assertSuccess(third.id(), third.body(), second.id(), first.id(), "PAID_ORDER_COUNT", EARLIER, START, "支付订单数为 1 笔");
        assertThat(third.body()).doesNotContain("销售额为");
        assertThat(receiptResult(third).path("paid_order_count").asString()).isEqualTo("1");

        paidOrder(Instant.parse(EARLIER).plusSeconds(60), "3.50");
        control("normal");
        var fourth = turnAtCommitBarrier(RECHECK + "。");
        var repeated = assertSuccess(fourth.id(), fourth.body(), third.id(), first.id(), "PAID_ORDER_COUNT", EARLIER, START, "支付订单数为 2 笔");
        assertThat(receiptResult(fourth).path("paid_order_count").asString()).isEqualTo("2");
        assertThat(receiptResult(third).path("paid_order_count").asString()).isEqualTo("1");
        assertDistinct(List.of(root, previous, switched, repeated));
    }

    @Tag("phase11-stage2c")
    @Test void threeTurnsKeepTheStartAnchorAndAnAbsoluteRangeAcrossShanghaiMidnight() throws Exception {
        String weekStart = "2026-10-27T16:00:00.000Z";
        Instant beforeMidnight = Instant.parse("2026-11-04T15:59:59.750Z");
        Instant afterMidnight = beforeMidnight.plusMillis(500);
        paidOrder(Instant.parse(weekStart).minusMillis(1), "50.00");
        paidOrder(Instant.parse(weekStart), "2.00");
        paidOrder(Instant.parse(END), "70.00");

        var first = turn(ROOT);
        var root = assertSuccess(first.id(), first.body(), null, first.id(), "GROSS_SALES_AMOUNT", START, END, "7.25 CNY");
        control("normal");
        testClock.now.set(beforeMidnight);
        trace.nextP01Time.set(afterMidnight);
        var second = turn(RECENT);
        var replaced = assertSuccess(second.id(), second.body(), first.id(), first.id(), "GROSS_SALES_AMOUNT", weekStart, END, "16.50 CNY");
        assertThat(bindingAnchor(second.id())).isEqualTo(beforeMidnight);
        assertThat(digestFault.observed.get().serverTime()).isEqualTo(afterMidnight);
        assertThat(receiptResult(second).path("paid_order_count").asString()).isEqualTo("3");
        control("normal");
        var third = turn(RECHECK + "。");
        var repeated = assertSuccess(third.id(), third.body(), second.id(), first.id(), "GROSS_SALES_AMOUNT", weekStart, END, "16.50 CNY");
        assertThat(bindingAnchor(third.id())).isEqualTo(afterMidnight);
        assertThat(receiptResult(third).path("paid_order_count").asString()).isEqualTo("3");
        assertDistinct(List.of(root, replaced, repeated));
        System.out.printf("Stage 2-C midnight execution=%d anchor=%s p01ServerTime=%s repeatExecution=%d repeatAnchor=%s%n",
                second.id(), beforeMidnight, afterMidnight, third.id(), afterMidnight);
    }

    @Tag("phase11-stage2c")
    @Test void independentTurnStartsANewRootAndNewTopicDoesNotInherit() throws Exception {
        var history = twoSuccesses();
        control("normal");
        var independent = turn(ROOT);
        assertSuccess(independent.id(), independent.body(), history.id(), null, independent.id(),
                "GROSS_SALES_AMOUNT", START, END, "7.25 CNY");
        control("normal");
        var newTopic = turn(Map.of("action", "NEW_TOPIC", "content", "帮我查一下销售额。"), conversation);
        assertThat(newTopic.httpStatus()).isEqualTo(200);
        var terminal = done(newTopic.body());
        assertThat(terminal.path("status").asString()).isEqualTo("CLARIFY_REQUIRED");
        assertThat(terminal.path("persisted").asBoolean()).isTrue();
        assertThat(terminal.path("clarification").path("version").asString()).isEqualTo("1");
        assertThat(audit().path("source").isNull()).isTrue();
        assertThat(digestFault.observed.get().sources()).isZero();
        assertThat(events(newTopic.id(), PERMIT)).isEmpty();
        assertThat(events(newTopic.id(), P02)).isEmpty();
        assertThat(count("execution_context_snapshot", newTopic.id())).isZero();
        var pending = http.send(request(FOLLOW, key()), HttpResponse.BodyHandlers.ofString());
        assertThat(pending.statusCode()).isEqualTo(409);
        assertThat(json.readTree(pending.body()).path("code").asString()).isEqualTo("CLARIFICATION_PENDING");
    }

    @Tag("phase11-stage2c")
    @Test void historyCannotCrossConversationUserOrMerchant() throws Exception {
        twoSuccesses();
        control("normal");
        var otherConversation = turn(Map.of("action", "TURN", "content", FOLLOW), createConversation());
        assertRejected(otherConversation, 0, 0);
        assertThat(audit().path("source").isNull()).isTrue();
        for (boolean otherMerchant : List.of(false, true)) {
            var actor = createActor(otherMerchant);
            String key = key();
            var response = http.send(request(Map.of("action", "TURN", "content", FOLLOW), conversation,
                    actor.session.token(), key), HttpResponse.BodyHandlers.ofString());
            assertThat(response.statusCode()).isEqualTo(404);
            assertThat(json.readTree(response.body()).path("code").asString()).isEqualTo("RESOURCE_NOT_FOUND");
            assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM agent_execution WHERE client_request_id=?", Integer.class, key)).isZero();
        }
    }

    @Tag("phase11-stage2c")
    @ParameterizedTest
    @ValueSource(strings = {"conflict", "revoked-before-start", "bad-digest", "hold-permit", "mixed-time-evidence", "foreign-receipt"})
    void failureAfterTwoGoodTurnsNeverBecomesAHistorySource(String mode) throws Exception {
        int registeredBefore = runtime.counts().registered();
        var history = twoSuccesses();
        control(mode.equals("revoked-before-start") || mode.equals("bad-digest") ? "normal" : mode);
        if (mode.equals("revoked-before-start")) invalidate(history.id());
        if (mode.equals("bad-digest")) digestFault.armed.set(true);
        var failure = mode.equals("hold-permit") ? revokeDuringPermit(history.id(), FOLLOW) : turn(FOLLOW);
        int permits = switch (mode) { case "hold-permit", "mixed-time-evidence", "foreign-receipt" -> 1; default -> 0; };
        int tools = mode.equals("mixed-time-evidence") || mode.equals("foreign-receipt") ? 1 : 0;
        assertRejected(failure, permits, tools);
        switch (mode) {
            case "conflict" -> {
                var stages = audit().path("stages");
                assertThat(stages.size()).isEqualTo(2);
                assertThat(stages.get(0).path("candidate")).isNotEqualTo(stages.get(1).path("candidate"));
            }
            case "revoked-before-start" -> assertThat(audit().path("source").isNull()).isTrue();
            case "bad-digest" -> {
                assertThat(digestFault.armed.get()).isFalse();
                assertThat(audit().path("stages").isEmpty()).isTrue();
            }
            case "hold-permit" -> assertThat(events(failure.id(), PERMIT).get(0).status()).isEqualTo(403);
            case "mixed-time-evidence" -> {
                var observed = audit();
                assertThat(observed.path("wireFault").asString()).isEqualTo(mode);
                assertThat(observed.path("evidence").path("end_time").asString()).isEqualTo(START);
                assertThat(observed.path("mixed_interval").path("start_time").asString()).isEqualTo(EARLIER);
                assertThat(observed.path("mixed_interval").path("end_time").asString()).isEqualTo(END);
            }
            default -> assertThat(audit().path("wireFault").asString()).isEqualTo(mode);
        }
        if (mode.equals("bad-digest") || mode.equals("mixed-time-evidence")) {
            assertProtectedFailureRecoversAtDeadline(mode, failure, registeredBefore);
            return;
        }

        assertCommittedFailureAndReleased(failure, registeredBefore);
        control("normal");
        var continuation = turn(RECHECK + "。");
        assertRejected(continuation, 0, 0);
        assertThat(audit().path("source").isNull()).isTrue();
        assertCommittedFailureAndReleased(continuation, registeredBefore);
        control("normal");
        var recovery = turn(ROOT);
        assertSuccess(recovery.id(), recovery.body(), null, recovery.id(), "GROSS_SALES_AMOUNT", START, END, "7.25 CNY");
        System.out.printf("Stage 2-C recovery mode=%s prior=%d failed=%d rejectedContinuation=%d newRoot=%d%n",
                mode, history.id(), failure.id(), continuation.id(), recovery.id());
    }

    private void assertProtectedFailureRecoversAtDeadline(String mode, Turn failure, int registeredBefore) throws Exception {
        if (mode.equals("bad-digest")) {
            assertThat(failure.httpStatus()).isEqualTo(502);
            assertThat(json.readTree(failure.body()).path("code").asString()).isEqualTo("UPSTREAM_PROTOCOL_ERROR");
            assertThat(failure.body()).doesNotContain("event: done");
        } else {
            assertThat(done(failure.body()).path("status").asString()).isEqualTo("FAILED");
            assertThat(done(failure.body()).path("persisted").asBoolean()).isFalse();
            assertThat(failure.body()).contains("\"code\":\"PERSISTENCE_FAILED\"");
        }

        awaitRuntimeRetirement(registeredBefore + 1);
        long id = failure.id();
        var unresolved = executionMapper.findOwned(merchant, user, conversation, id);
        assertThat(unresolved.getStatus()).isEqualTo("RUNNING");
        assertThat(unresolved.getFinishedAt()).isNull();
        String grantKey = PREFIX + "reverse:" + id;
        assertThat(redis.hasKey(grantKey)).isTrue();
        var candidate = candidate(id);
        assertThat(recovery.recoverSelected(List.of(candidate))).isZero();
        control("normal");
        assertProtectedContinuation();

        testClock.now.set(candidate.deadlineAt());
        assertThat(recovery.recoverSelected(List.of(candidate))).isEqualTo(1);
        var recovered = executionMapper.findOwned(merchant, user, conversation, id);
        assertThat(recovered.getStatus()).isEqualTo("INTERRUPTED");
        assertThat(recovered.getErrorCode()).isEqualTo("AGENT_TIMEOUT");
        assertThat(recovered.getFinishedAt()).isEqualTo(candidate.deadlineAt());
        assertThat(redis.hasKey(grantKey)).isFalse();
        assertThat(count("execution_context_snapshot", id)).isZero();
        // 独立恢复提交了超时结果，原 Runtime 登记仍保留原调用的不确定证据。
        assertProtectedContinuation();

        var fresh = turn(Map.of("action", "TURN", "content", ROOT), createConversation());
        assertSuccess(fresh.id(), fresh.body(), null, fresh.id(), "GROSS_SALES_AMOUNT", START, END, "7.25 CNY");
        awaitRuntimeRetirement(registeredBefore + 1);
        System.out.printf("Stage 2-C protected recovery mode=%s execution=%d deadline=%s before=RUNNING after=INTERRUPTED grantRevoked=true originalProtected=true freshRoot=%d%n",
                mode, id, candidate.deadlineAt(), fresh.id());
    }

    private void assertProtectedContinuation() throws Exception {
        int calls = trace.requests.size();
        var denied = turn(RECHECK + "。");
        assertThat(denied.httpStatus()).isEqualTo(409);
        assertThat(json.readTree(denied.body()).path("code").asString()).isEqualTo("CONVERSATION_BUSY");
        assertThat(denied.executionId()).isNull();
        assertThat(trace.requests).hasSize(calls);
        assertThat(audit().path("stages")).isEmpty();
    }

    private void assertCommittedFailureAndReleased(Turn turn, int registeredBefore) throws InterruptedException {
        awaitRuntimeRetirement(registeredBefore);
        var terminal = done(turn.body());
        var row = executionMapper.findOwned(merchant, user, conversation, turn.id());
        assertThat(terminal.path("persisted").asBoolean()).isTrue();
        assertThat(row.getStatus()).isIn("FAILED", "INTERRUPTED").isEqualTo(terminal.path("status").asString());
        assertThat(row.getFinishedAt()).isNotNull();
        assertThat(redis.hasKey(PREFIX + "reverse:" + turn.id())).isFalse();
    }

    private void awaitRuntimeRetirement(int expectedRegistered) throws InterruptedException {
        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(5);
        var counts = runtime.counts();
        while ((counts.active() != 0 || counts.registered() != expectedRegistered) && System.nanoTime() < deadline) {
            LockSupport.parkNanos(TimeUnit.MILLISECONDS.toNanos(10));
            if (Thread.interrupted()) throw new InterruptedException("等待 Runtime 任务退出时被中断");
            counts = runtime.counts();
        }
        assertThat(counts.active()).as("Runtime 活动任务").isZero();
        assertThat(counts.registered()).as("Runtime 保留的保护登记").isEqualTo(expectedRegistered);
    }

    @ParameterizedTest @ValueSource(strings = {SWITCH, RECHECK})
    void switchesMetricOrRechecksAbsoluteInterval(String question) throws Exception {
        Instant beforeMidnight = Instant.parse("2026-11-04T15:59:59.123Z");
        if (RECHECK.equals(question)) testClock.now.set(beforeMidnight);
        long root = root();
        if (RECHECK.equals(question)) testClock.now.set(beforeMidnight.plusSeconds(2));
        var next = turn(question);
        assertSuccess(next.id(), next.body(), root, root, SWITCH.equals(question) ? "PAID_ORDER_COUNT" : "GROSS_SALES_AMOUNT",
                START, END, SWITCH.equals(question) ? "支付订单数为 1 笔" : "7.25 CNY");
        if (SWITCH.equals(question)) assertThat(next.body()).doesNotContain("销售额为");
    }

    @ParameterizedTest @ValueSource(strings = {"missing-usage", "interpret-budget", "review-budget"})
    void missingOrExcessProviderUsageNeverReachesPermit(String mode) throws Exception {
        control(mode);
        assertRejected(turn(ROOT), 0, 0);
        var stages = audit().path("stages");
        assertThat(stages.size()).isEqualTo(mode.equals("review-budget") ? 2 : 1);
        var usage = stages.get(stages.size() - 1).path("prompt_tokens");
        if (mode.equals("missing-usage")) assertThat(usage.isNull()).isTrue();
        else assertThat(usage.asInt()).isEqualTo(1025);
    }

    @Test void continuationWithoutSourceDoesNotDispatch() throws Exception {
        assertRejected(turn(FOLLOW), 0, 0);
        assertThat(audit().path("source").isNull()).isTrue();
    }

    @Test void interpretationConflictDoesNotDispatch() throws Exception {
        root();
        control("conflict");
        assertRejected(turn(FOLLOW), 0, 0);
        var stages = audit().path("stages");
        assertThat(stages.size()).isEqualTo(2);
        assertThat(stages.get(0).path("candidate")).isNotEqualTo(stages.get(1).path("candidate"));
    }

    @Test void revokedSourceBeforeStartCannotBeInherited() throws Exception {
        invalidate(root());
        control("normal");
        assertRejected(turn(FOLLOW), 0, 0);
        assertThat(audit().path("source").isNull()).isTrue();
    }

    @Test void corruptSourceDigestIsRejectedBeforeSemanticCalls() throws Exception {
        root();
        control("normal");
        digestFault.armed.set(true);
        assertRejected(turn(FOLLOW), 0, 0);
        assertThat(digestFault.armed.get()).isFalse();
        assertThat(audit().path("stages").isEmpty()).isTrue();
    }

    @Test void revokedAfterP01IsDeniedByRealPermitAndNeverReachesP02() throws Exception {
        long root = root();
        control("hold-permit");
        var run = revokeDuringPermit(root, FOLLOW);
        assertRejected(run, 1, 0);
        assertThat(events(run.id(), PERMIT).get(0).status()).isEqualTo(403);
    }

    private Turn revokeDuringPermit(long source, String question) throws Exception {
        String key = key();
        var response = http.sendAsync(request(question, key), HttpResponse.BodyHandlers.ofString());
        try {
            long limit = System.nanoTime() + Duration.ofSeconds(8).toNanos();
            while (audit().path("stages").size() < 3 && !response.isDone() && System.nanoTime() < limit) Thread.sleep(25);
            assertThat(audit().path("stages").size()).isEqualTo(3);
            invalidate(source);
        } finally { send("release"); }
        assertThat(readPeer()).isEqualTo("\"released\"");
        var result = response.get(10, TimeUnit.SECONDS);
        return new Turn(execution(key), result.body(), result.statusCode());
    }

    @ParameterizedTest @ValueSource(strings = {"metric-evidence", "time-evidence", "missing-evidence", "foreign-receipt"})
    void tamperedWorkerSuccessNeverCommits(String mode) throws Exception {
        boolean receipt = mode.equals("foreign-receipt");
        if (receipt) root();
        control(mode);
        var result = turn(receipt ? FOLLOW : ROOT);
        assertRejected(result, 1, 1);
        assertThat(count("agent_tool_receipt", result.id())).isEqualTo(1);
        assertThat(audit().path("evidence").path("version").asString()).isEqualTo("p11-sales-evidence-v1");
        assertThat(audit().path("wireFault").asString()).isEqualTo(mode);
    }

    @ParameterizedTest @ValueSource(booleans = {false, true})
    void commitFaultDoesNotPublishSuccess(boolean unknown) throws Exception {
        if (unknown) lostAck.armUnconfirmed(); else {
            commitFault.fired.set(false);
            commitFault.armed.set(true);
        }
        var result = turn(ROOT);
        assertFailedStream(result);
        assertThat(done(result.body()).path("persisted").asBoolean()).isFalse();
        assertThat(audit().path("evidence").path("version").asString()).isEqualTo("p11-sales-evidence-v1");
        assertThat(count("agent_tool_receipt", result.id())).isEqualTo(1);
        assertThat(count("execution_context_snapshot", result.id())).isEqualTo(unknown ? 1 : 0);
        assertThat(unknown ? lostAck.unconfirmedFaultFired() : commitFault.fired.get()).isTrue();
    }

    private record Turn(Long executionId, String body, int httpStatus) {
        long id() {
            assertThat(executionId).as("HTTP %s 对应的本轮执行", httpStatus).isNotNull();
            return executionId;
        }
    }
    private record Proof(long execution, String attempt, long receipt, long assistant, byte[] grantDigest) { }

    private static void assertDistinct(List<Proof> turns) {
        assertThat(turns).extracting(Proof::execution).doesNotHaveDuplicates();
        assertThat(turns).extracting(Proof::attempt).doesNotHaveDuplicates();
        assertThat(turns).extracting(Proof::receipt).doesNotHaveDuplicates();
        assertThat(turns).extracting(Proof::assistant).doesNotHaveDuplicates();
        assertThat(turns.stream().map(turn -> HexFormat.of().formatHex(turn.grantDigest())).distinct().count())
                .as("每轮使用独立 Grant").isEqualTo(turns.size());
    }

    private long root() throws Exception {
        var turn = turn(ROOT);
        assertSuccess(turn.id(), turn.body(), null, turn.id(), "GROSS_SALES_AMOUNT", START, END, "7.25 CNY");
        return turn.id();
    }

    private Turn twoSuccesses() throws Exception {
        int registeredBefore = runtime.counts().registered();
        long root = root();
        awaitRuntimeRetirement(registeredBefore);
        control("normal");
        var next = turn(FOLLOW);
        assertSuccess(next.id(), next.body(), root, root, "GROSS_SALES_AMOUNT", EARLIER, START, "7.25 CNY");
        awaitRuntimeRetirement(registeredBefore);
        return next;
    }

    private Turn turn(String question) throws Exception {
        return turn(Map.of("action", "TURN", "content", question), conversation);
    }

    private Turn turn(Map<String, String> fields, long scope) throws Exception {
        String key = key();
        var response = http.send(request(fields, scope, session.token(), key), HttpResponse.BodyHandlers.ofString());
        return new Turn(findExecution(scope, key), response.body(), response.statusCode());
    }

    private HttpRequest request(String question, String key) {
        return request(Map.of("action", "TURN", "content", question), conversation, session.token(), key);
    }

    private HttpRequest request(Map<String, String> fields, long scope, String token, String key) {
        var body = new HashMap<>(fields);
        body.put("conversation_id", Long.toString(scope));
        body.put("client_request_id", key);
        return HttpRequest.newBuilder(URI.create(origin() + "/api/v2/chat/stream")).timeout(Duration.ofSeconds(22))
                .header("Accept", "text/event-stream").header("Content-Type", "application/json")
                .header("Authorization", "Bearer " + token)
                .POST(HttpRequest.BodyPublishers.ofString(json.writeValueAsString(body))).build();
    }

    private long execution(String key) {
        Long id = findExecution(conversation, key);
        assertThat(id).as("已进入执行流程的本轮请求").isNotNull();
        return id;
    }

    private Long findExecution(long scope, String key) {
        return DataAccessUtils.singleResult(jdbc.queryForList("""
                SELECT id FROM agent_execution WHERE merchant_id=? AND user_id=? AND conversation_id=? AND client_request_id=?
                """, Long.class, merchant, user, scope, key));
    }

    private String status(long id) {
        return jdbc.queryForObject("SELECT status FROM agent_execution WHERE id=?", String.class, id);
    }

    private Instant bindingAnchor(long id) {
        return jdbc.queryForObject("SELECT turn_time_anchor FROM execution_turn_binding WHERE execution_id=?",
                (row, number) -> row.getObject(1, LocalDateTime.class).toInstant(ZoneOffset.UTC), id);
    }

    private JsonNode receiptResult(Turn turn) {
        return json.readTree(jdbc.queryForObject("SELECT tool_result FROM agent_tool_receipt WHERE execution_id=?",
                String.class, turn.id()));
    }

    private Proof assertSuccess(long id, String body, Long source, long root, String metric, String start, String end,
                                String expectedText) throws Exception {
        return assertSuccess(id, body, source, source, root, metric, start, end, expectedText);
    }

    private Proof assertSuccess(long id, String body, Long projectedSource, Long source, long root, String metric,
                                String start, String end, String expectedText) throws Exception {
        var terminal = done(body);
        assertThat(body).contains("event: delta", expectedText).doesNotContain("999.99");
        assertThat(body.indexOf("event: delta")).isLessThan(body.indexOf("event: done"));
        assertThat(terminal.path("execution_id").asLong()).isEqualTo(id);
        assertThat(terminal.path("status").asString()).isEqualTo("SUCCEEDED");
        assertThat(terminal.path("persisted").asBoolean()).isTrue();
        var audited = audit();
        assertThat(audited.path("sameInput").asBoolean()).isTrue();
        var anchor = bindingAnchor(id);
        assertThat(Instant.parse(audited.path("anchor").asString())).isEqualTo(anchor);
        var p01Body = digestFault.observed.get();
        assertThat(p01Body.execution()).isEqualTo(id);
        assertThat(p01Body.serverTime()).isAfterOrEqualTo(anchor);
        assertThat(p01Body.sources()).isEqualTo(projectedSource == null ? 0 : 1);
        if (projectedSource == null) assertThat(audited.path("source").isNull()).isTrue();
        else {
            assertThat(audited.path("source").path("execution_id").asLong()).isEqualTo(projectedSource);
            assertThat(audited.path("source").path("user_seq").asString()).isEqualTo(Long.toString(jdbc.queryForObject(
                    "SELECT source_user_seq FROM execution_context_snapshot WHERE execution_id=?", Long.class, projectedSource)));
        }
        var evidence = audited.path("evidence");
        assertThat(evidence.path("version").asString()).isEqualTo("p11-sales-evidence-v1");
        assertThat(evidence.path("projection_digest").asString()).isEqualTo(jdbc.queryForObject(
                "SELECT LOWER(HEX(projection_digest)) FROM execution_turn_binding WHERE execution_id=?", String.class, id));
        assertThat(evidence.path("metric").asString()).isEqualTo(metric);
        assertThat(evidence.path("relation").asString()).isEqualTo(source == null ? "INDEPENDENT" : "CONTINUE");
        assertThat(evidence.path("start_time").asString()).isEqualTo(start);
        assertThat(evidence.path("end_time").asString()).isEqualTo(end);
        assertThat(evidence.path("source_execution_id").isNull() ? null : evidence.path("source_execution_id").asLong()).isEqualTo(source);
        assertThat(jdbc.queryForObject("SELECT inherited_from_execution_id FROM execution_context_snapshot WHERE execution_id=?", Long.class, id))
                .isEqualTo(source);
        assertThat(jdbc.queryForObject("SELECT source_execution_id FROM execution_turn_binding WHERE execution_id=?", Long.class, id))
                .isEqualTo(source);
        assertThat(jdbc.queryForObject("SELECT topic_root_execution_id FROM execution_context_snapshot WHERE execution_id=?", Long.class, id))
                .isEqualTo(root);
        var approved = json.readTree(jdbc.queryForObject("SELECT approved_context FROM execution_context_snapshot WHERE execution_id=?",
                String.class, id));
        assertThat(approved.path("metrics").toString()).isEqualTo("[\"" + metric + "\"]");
        assertThat(approved.path("basis").asString()).isEqualTo("PAID_AT_GROSS");
        assertThat(approved.path("interval").path("time_zone").asString()).isEqualTo("Asia/Shanghai");
        assertThat(approved.path("interval").path("start_time").asString()).isEqualTo(start);
        assertThat(approved.path("interval").path("end_time").asString()).isEqualTo(end);
        assertThat(status(id)).isEqualTo("SUCCEEDED");
        long assistant = jdbc.queryForObject("SELECT source_assistant_message_id FROM execution_context_snapshot WHERE execution_id=?",
                Long.class, id);
        assertThat(assistant).isEqualTo(terminal.path("assistant_message_id").asLong());
        assertThat(jdbc.queryForObject("SELECT content FROM chat_message WHERE id=? AND execution_id=? AND role='ASSISTANT' AND status='COMPLETE'",
                String.class, assistant, id)).contains(expectedText).doesNotContain("999.99");
        assertThat(jdbc.queryForObject("SELECT tool_status FROM agent_tool_receipt WHERE execution_id=?", String.class, id))
                .isEqualTo("SUCCEEDED");
        var toolArguments = json.readTree(jdbc.queryForObject("SELECT tool_arguments FROM agent_tool_receipt WHERE execution_id=?",
                String.class, id));
        assertThat(toolArguments.path("start_time").asString()).isEqualTo(start);
        assertThat(toolArguments.path("end_time").asString()).isEqualTo(end);
        assertThat(toolArguments.path("time_zone").asString()).isEqualTo("Asia/Shanghai");
        long receipt = jdbc.queryForObject("SELECT id FROM agent_tool_receipt WHERE execution_id=?", Long.class, id);
        var p01 = oneSuccessful(id, P01);
        var permit = oneSuccessful(id, PERMIT);
        var p02 = oneSuccessful(id, P02);
        assertThat(p01.grantDigest() != null && Arrays.equals(p01.grantDigest(), permit.grantDigest())
                && Arrays.equals(permit.grantDigest(), p02.grantDigest()))
                .as("P01、许可、P02 使用同一执行 Grant").isTrue();
        String attempt = jdbc.queryForObject("SELECT dispatch_attempt_id FROM execution_turn_binding WHERE execution_id=?", String.class, id);
        assertThat(p02.attempt()).isEqualTo(attempt).isNotBlank();
        if (source != null) assertThat(attempt).isNotEqualTo(jdbc.queryForObject(
                "SELECT dispatch_attempt_id FROM execution_turn_binding WHERE execution_id=?", String.class, source));
        System.out.printf("Phase 11 history execution=%d source=%s root=%d attempt=%s receipt=%d snapshot=%d assistant=%d metric=%s utc=[%s,%s) result=%s%n",
                id, source, root, attempt, receipt, id, assistant, metric, start, end, expectedText);
        return new Proof(id, attempt, receipt, assistant, p01.grantDigest());
    }

    private Wire oneSuccessful(long id, String path) {
        var events = events(id, path);
        assertThat(events).hasSize(1);
        assertThat(events.get(0).status()).isEqualTo(200);
        return events.get(0);
    }

    private List<Wire> events(long id, String path) {
        var request = jdbc.queryForObject("SELECT request_id FROM agent_execution WHERE id=?", String.class, id);
        return trace.requests.stream().filter(event -> event.path().equals(path) && request.equals(event.request())).toList();
    }

    private void assertRejected(Turn result, int permits, int tools) {
        if (result.httpStatus() == 200) assertFailedStream(result);
        else {
            assertThat(result.httpStatus()).isEqualTo(502);
            assertThat(result.body()).doesNotContain("event: delta", "\"status\":\"SUCCEEDED\"");
        }
        assertThat(events(result.id(), PERMIT)).hasSize(permits);
        assertThat(events(result.id(), P02)).hasSize(tools);
        assertThat(status(result.id())).isNotEqualTo("SUCCEEDED");
        assertThat(count("agent_tool_receipt", result.id())).isEqualTo(tools);
        assertThat(count("execution_context_snapshot", result.id())).isZero();
        assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM chat_message WHERE execution_id=? AND role='ASSISTANT' AND status='COMPLETE'",
                Integer.class, result.id())).isZero();
        System.out.printf("Phase 11 history rejected execution=%d permitRequests=%d p02Requests=%d%n", result.id(), permits, tools);
    }

    private void assertFailedStream(Turn result) {
        assertThat(result.httpStatus()).isEqualTo(200);
        assertThat(result.body()).doesNotContain("event: delta");
        var terminal = done(result.body());
        assertThat(terminal.path("status").asString()).isNotEqualTo("SUCCEEDED");
    }

    private JsonNode done(String body) {
        var lines = body.lines().toList();
        assertThat(lines.stream().filter("event: done"::equals)).hasSize(1);
        String data = lines.get(lines.indexOf("event: done") + 1);
        assertThat(data).startsWith("data: ");
        return json.readTree(data.substring(6));
    }

    private void invalidate(long source) {
        assertThat(jdbc.update("""
                UPDATE chat_message m JOIN agent_execution e ON e.id=m.execution_id SET m.content='Stage 2-B fixture withdrawn'
                WHERE e.id=? AND e.merchant_id=? AND e.user_id=? AND e.conversation_id=? AND m.role='ASSISTANT'
                """, source, merchant, user, conversation)).isEqualTo(1);
    }

    private int count(String table, long id) {
        return jdbc.queryForObject("SELECT COUNT(*) FROM " + table + " WHERE execution_id=?", Integer.class, id);
    }

    @Override Map<String, Long> counts() {
        var result = super.counts();
        CONTEXT_TABLES.forEach(table -> result.put(table, jdbc.queryForObject("SELECT COUNT(*) FROM " + table, Long.class)));
        result.put("running", jdbc.queryForObject("SELECT COUNT(*) FROM agent_execution WHERE status='RUNNING'", Long.class));
        result.put("open_permits", jdbc.queryForObject("""
                SELECT COUNT(*) FROM execution_turn_binding b JOIN agent_execution e ON e.id=b.execution_id
                WHERE b.dispatch_attempt_id IS NOT NULL AND e.status='RUNNING'
                """, Long.class));
        return result;
    }

    @AfterEach @Override void cleanup() {
        if (baseline == null || !resources.canClean("Phase 11 history fixtures")) return;
        if (!resources.attempt("等待联验运行时释放并核对实例", () -> {
            long limit = System.nanoTime() + TimeUnit.SECONDS.toNanos(5);
            while (runtime.counts().active() > 0 && System.nanoTime() < limit) Thread.sleep(20);
            assertThat(runtime.counts().active()).isZero();
            verifyDatabaseTarget(dataSource, jdbc);
            assertThat(jdbc.queryForObject("SELECT @@server_uuid", String.class)).isEqualTo(SERVER_UUID);
        })) return;
        for (long scope : ownedConversations) {
            resources.attempt("按历史链倒序删除本次快照", () -> {
                for (long id : jdbc.queryForList("""
                        SELECT execution_id FROM execution_context_snapshot WHERE merchant_id=? AND user_id=? AND conversation_id=?
                        ORDER BY source_user_seq DESC
                        """, Long.class, merchant, user, scope)) {
                    jdbc.update("""
                            DELETE FROM execution_context_snapshot WHERE execution_id=? AND merchant_id=? AND user_id=? AND conversation_id=?
                            """, id, merchant, user, scope);
                }
            });
            resources.attempt("清理本次澄清状态变更", () -> jdbc.update(
                    "DELETE FROM clarification_transition WHERE merchant_id=? AND user_id=? AND conversation_id=?", merchant, user, scope));
            resources.attempt("清理本次绑定", () -> jdbc.update(
                    "DELETE FROM execution_turn_binding WHERE merchant_id=? AND user_id=? AND conversation_id=?", merchant, user, scope));
            resources.attempt("清理本次澄清", () -> jdbc.update(
                    "DELETE FROM session_clarification WHERE merchant_id=? AND user_id=? AND conversation_id=?", merchant, user, scope));
            resources.attempt("清理本次回执", () -> jdbc.update("""
                    DELETE r FROM agent_tool_receipt r JOIN agent_execution e ON e.id=r.execution_id
                    WHERE e.merchant_id=? AND e.user_id=? AND e.conversation_id=?
                    """, merchant, user, scope));
        }
        resources.attempt("清理本次订单", () -> jdbc.update("DELETE FROM orders WHERE merchant_id=? AND order_no LIKE 'p11b-%'", merchant));
        super.cleanup();
        resources.attempt("输出历史联验清理证据", () -> {
            var after = counts();
            var redisAfter = redisSize();
            assertThat(after).isEqualTo(baseline);
            assertThat(redisAfter).isEqualTo(baselineKeys);
            System.out.printf("Phase 11 history cleanup mysqlBefore=%s mysqlAfter=%s redisBefore=%d redisAfter=%d%n",
                    baseline, after, baselineKeys, redisAfter);
        });
    }

    private JsonNode audit() throws Exception { send("audit"); return json.readTree(readPeer()); }

    private void control(String mode) throws Exception {
        send("scenario " + mode);
        assertThat(json.readTree(readPeer()).asString()).isEqualTo(mode);
    }

    private void resetPeer() {
        try {
            if (!ready) {
                send(origin());
                assertThat(readPeer()).isEqualTo("ready");
                ready = true;
            }
            // J01 进程跨用例复用，每个用例必须从无故障模式开始。
            control("normal");
        } catch (Exception failure) {
            throw new IllegalStateException("Python J01 fixture could not be initialized", failure);
        }
    }

    private static String readPeer() throws Exception {
        return CompletableFuture.supplyAsync(() -> {
            try { return output.readLine(); }
            catch (IOException failure) { throw new java.io.UncheckedIOException(failure); }
        }).get(12, TimeUnit.SECONDS);
    }

    @AfterAll static void close() throws Exception {
        try {
            if (input != null) input.close();
            if (peer != null) {
                if (!peer.waitFor(10, TimeUnit.SECONDS)) {
                    peer.destroyForcibly();
                    peer.waitFor(5, TimeUnit.SECONDS);
                    throw new AssertionError("Python J01 closure was not confirmed");
                }
                try (var report = output) {
                    assertThat(peer.exitValue()).isZero();
                    if (ready) {
                        var closed = report.readLine();
                        assertThat(closed).matches("closed [0-9]+ 0 0 0");
                        System.out.printf("Phase 11 history Python %s%n", closed);
                    }
                }
            }
        } finally {
            if (isolation != null) isolation.close();
        }
    }

    private static void send(String value) { input.println(value); }
    private String origin() { return "http://127.0.0.1:" + port; }
    private static String key() { return UUID.randomUUID().toString(); }

    @TestConfiguration(proxyBeanMethods = false)
    static class Observations {
        @Bean DispatchTrace dispatchTrace(Phase11ContextV2HttpIT.TestClock clock) { return new DispatchTrace(clock); }
    }

    private record Wire(String path, String request, String attempt, byte[] grantDigest, int status) { }

    static final class DispatchTrace extends OncePerRequestFilter {
        private final Phase11ContextV2HttpIT.TestClock clock;
        final AtomicReference<Instant> nextP01Time = new AtomicReference<>();
        final ConcurrentLinkedQueue<Wire> requests = new ConcurrentLinkedQueue<>();

        DispatchTrace(Phase11ContextV2HttpIT.TestClock clock) { this.clock = clock; }

        @Override protected void doFilterInternal(HttpServletRequest request, HttpServletResponse response, FilterChain chain)
                throws ServletException, IOException {
            var path = request.getRequestURI();
            if (P01.equals(path)) {
                var next = nextP01Time.getAndSet(null);
                if (next != null) clock.now.set(next);
            }
            chain.doFilter(request, response);
            if (List.of(P01, P02, PERMIT).contains(path)) {
                var grant = request.getHeader("X-Execution-Grant");
                byte[] digest = null;
                if (grant != null) {
                    try { digest = MessageDigest.getInstance("SHA-256").digest(grant.getBytes(StandardCharsets.UTF_8)); }
                    catch (NoSuchAlgorithmException impossible) { throw new IllegalStateException(impossible); }
                }
                requests.add(new Wire(path, request.getHeader("X-Request-ID"), request.getHeader("X-ShopPilot-Dispatch-Attempt"),
                        digest, response.getStatus()));
            }
        }
    }

    private record ContextRead(long execution, Instant serverTime, int sources) { }

    @RestControllerAdvice(assignableTypes = InternalAgentContextController.class)
    @Profile("stage2b")
    static class DigestFault implements ResponseBodyAdvice<Object> {
        final AtomicBoolean armed = new AtomicBoolean();
        final AtomicReference<ContextRead> observed = new AtomicReference<>();
        @Override public boolean supports(MethodParameter type, Class<? extends HttpMessageConverter<?>> converter) { return true; }
        @Override public Object beforeBodyWrite(Object body, MethodParameter type, MediaType media,
                                                Class<? extends HttpMessageConverter<?>> converter,
                                                ServerHttpRequest request, ServerHttpResponse response) {
            if (body instanceof ApiResponse<?> envelope && envelope.data() instanceof ObjectNode data) {
                var sources = data.path("context_projection").path("snapshots");
                observed.set(new ContextRead(data.path("execution_id").asLong(), Instant.parse(data.path("server_time").asString()), sources.size()));
                if (armed.compareAndSet(true, false)) {
                    var ref = (ObjectNode) sources.get(0).path("ref");
                    var digest = ref.path("digest").asString();
                    ref.put("digest", (digest.startsWith("0") ? "1" : "0") + digest.substring(1));
                }
            }
            return body;
        }
    }
}
