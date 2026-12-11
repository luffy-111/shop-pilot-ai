package com.shoppilot.backend.persistence;

import com.shoppilot.backend.common.response.ApiResponse;
import com.shoppilot.backend.controller.InternalAgentContextController;
import com.shoppilot.backend.service.AgentExecutionRuntime;
import com.shoppilot.backend.service.ExecutionGrantService;
import jakarta.servlet.FilterChain;
import jakarta.servlet.ServletException;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DynamicTest;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.TestFactory;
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
import org.springframework.dao.DataAccessException;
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
import tools.jackson.core.JacksonException;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.node.ObjectNode;

import java.io.BufferedReader;
import java.io.BufferedWriter;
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
import java.nio.charset.CharacterCodingException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.sql.Connection;
import java.time.Duration;
import java.time.Instant;
import java.time.LocalDateTime;
import java.time.ZoneOffset;
import java.util.Arrays;
import java.util.HashMap;
import java.util.HashSet;
import java.util.HexFormat;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentLinkedQueue;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicReference;
import java.util.concurrent.locks.LockSupport;
import java.util.stream.Stream;

import static org.assertj.core.api.Assertions.assertThat;

/** 使用两个真实应用。离线语义固定，Stage 3 专项使用正式 Qwen Provider。 */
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
    @org.springframework.beans.factory.annotation.Value("${execution.service.incoming-key}")
    String incomingServiceKey;
    private final HttpClient http = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(4)).build();

    @DynamicPropertySource
    static void python(DynamicPropertyRegistry registry) throws Exception {
        if (liveStage3() && !supportedStage3Batch(System.getenv("SHOPPILOT_PHASE11_STAGE3_BATCH_ID"))) {
            throw new IllegalStateException("Stage 3 live tests require an authorized batch");
        }
        for (int port : List.of(3306, 6379)) {
            try (var socket = new Socket()) {
                socket.connect(new InetSocketAddress("192.168.82.100", port), 2000);
            } catch (IOException denied) {
                throw new IllegalStateException("Phase 11 history approved test endpoint TCP preflight failed on port " + port, denied);
            }
        }
        var root = Path.of("../agent-python").toRealPath();
        var builder = new ProcessBuilder(root.resolve(".venv/Scripts/python.exe").toString(), "-B",
                liveStage3() ? "tests/phase11_qwen_eval_peer.py" : "tests/phase11_context_peer.py")
                .directory(root.toFile()).redirectError(ProcessBuilder.Redirect.INHERIT);
        builder.environment().put("PYTHONPATH", root.toString());
        if (liveStage3()) {
            for (String name : List.of("AUTH_TEST_DB_PASSWORD", "AUTH_TEST_REDIS_PASSWORD", "AUTH_TEST_REDIS_USERNAME", "BATCH05_CHAT_API_KEY")) {
                builder.environment().remove(name);
            }
        } else {
            builder.environment().put("SHOPPILOT_PHASE11_STAGE2B", "1");
        }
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
        if (liveStage3()) {
            assertThat(baseline).containsEntry("running", 0L).containsEntry("open_permits", 0L);
        }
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
        boolean protectedFailure = mode.equals("bad-digest") || mode.equals("mixed-time-evidence");
        var oldGrant = new AtomicReference<String>();
        if (protectedFailure) trace.captureNextP01Grant.set(oldGrant::set);
        Turn failure;
        try {
            failure = mode.equals("hold-permit") ? revokeDuringPermit(history.id(), FOLLOW) : turn(FOLLOW);
        } finally {
            trace.captureNextP01Grant.set(null);
        }
        int permits = switch (mode) { case "hold-permit", "mixed-time-evidence", "foreign-receipt" -> 1; default -> 0; };
        int tools = mode.equals("mixed-time-evidence") || mode.equals("foreign-receipt") ? 1 : 0;
        assertRejected(failure, permits, tools);
        switch (mode) {
            case "conflict" -> {
                var stages = audit().path("stages");
                assertThat(stages.size()).isEqualTo(2);
                assertThat(stages.get(0).path("candidate").isObject()).isTrue();
                assertThat(stages.get(1).path("review").path("verdict").asString()).isEqualTo("CONFLICT");
                assertThat(stages.get(1).path("review").path("fields").path(0).asString()).isEqualTo("time");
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
        if (protectedFailure) {
            assertProtectedFailureRecoversAtDeadline(mode, failure, history.id(), oldGrant.getAndSet(null), registeredBefore);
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

    private void assertProtectedFailureRecoversAtDeadline(String mode, Turn failure, long prior, String oldGrant,
                                                           int registeredBefore) throws Exception {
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
        assertThat(oldGrant != null).as("已捕获失败执行 P01 的测试授权").isTrue();
        String oldDigest = ExecutionGrantService.digest(oldGrant);
        assertThat(redis.opsForValue().get(grantKey)).isEqualTo(oldDigest);
        var rejectedEvidence = recoveryEvidence(id);
        var priorEvidence = recoveryEvidence(prior);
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
        assertThat(redis.hasKey(PREFIX + "grant:" + oldDigest)).isFalse();
        assertThat(count("execution_context_snapshot", id)).isZero();
        awaitRuntimeRetirement(registeredBefore);
        var terminalRow = jdbc.queryForMap("SELECT * FROM agent_execution WHERE id=?", id);
        assertRevokedWorkerDenied(id, recovered.getRequestId(), oldGrant);

        String requestKey = key();
        var request = request(ROOT, requestKey);
        var response = http.send(request, HttpResponse.BodyHandlers.ofString());
        assertThat(response.statusCode()).isEqualTo(200);
        var fresh = findExecution(conversation, requestKey);
        assertThat(fresh).isNotNull().isNotEqualTo(id);
        var proof = assertSuccess(fresh, response.body(), null, fresh, "GROSS_SALES_AMOUNT", START, END, "7.25 CNY");
        assertThat(HexFormat.of().formatHex(proof.grantDigest())).isNotEqualTo(oldDigest);
        awaitRuntimeRetirement(registeredBefore);

        var duplicate = http.send(request, HttpResponse.BodyHandlers.ofString());
        assertThat(duplicate.statusCode()).isEqualTo(409);
        var duplicateBody = json.readTree(duplicate.body());
        assertThat(duplicateBody.path("code").asString()).isEqualTo("EXECUTION_ALREADY_EXISTS");
        assertThat(duplicateBody.path("data").path("execution_id").asLong()).isEqualTo(fresh);
        assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM agent_execution WHERE merchant_id=? AND user_id=? AND conversation_id=? AND client_request_id=?",
                Integer.class, merchant, user, conversation, requestKey)).isEqualTo(1);
        assertThat(recoveryEvidence(id)).usingRecursiveComparison().isEqualTo(rejectedEvidence);
        assertThat(recoveryEvidence(prior)).usingRecursiveComparison().isEqualTo(priorEvidence);
        assertThat(jdbc.queryForMap("SELECT * FROM agent_execution WHERE id=?", id))
                .usingRecursiveComparison().isEqualTo(terminalRow);
        System.out.printf("Runtime Recovery P1 mode=%s conversation=%d interrupted=%d successor=%d receipt=%d grantRevoked=true independentGrant=true oldCallsDenied=true%n",
                mode, conversation, id, fresh, proof.receipt());
    }

    private List<List<Map<String, Object>>> recoveryEvidence(long execution) {
        return List.of(jdbc.queryForList("SELECT * FROM chat_message WHERE execution_id=? ORDER BY id", execution),
                jdbc.queryForList("SELECT * FROM agent_tool_receipt WHERE execution_id=? ORDER BY id", execution),
                jdbc.queryForList("SELECT * FROM execution_context_snapshot WHERE execution_id=?", execution));
    }

    private void assertRevokedWorkerDenied(long id, String requestId, String oldGrant) throws Exception {
        var sales = Map.of("tool_call_id", "late-old-worker", "start_time", START, "end_time", END, "time_zone", "Asia/Shanghai");
        var context = Map.of("purpose", "CHAT", "execution_id", Long.toString(id), "conversation_id", Long.toString(conversation));
        for (var entry : Map.of(P01, context, PERMIT, sales, P02, sales).entrySet()) {
            var request = HttpRequest.newBuilder(URI.create(origin() + entry.getKey())).timeout(Duration.ofSeconds(5))
                    .header("Content-Type", "application/json").header("X-Service-Key", incomingServiceKey)
                    .header("X-Request-ID", requestId).header("X-Execution-Grant", oldGrant)
                    .POST(HttpRequest.BodyPublishers.ofString(json.writeValueAsString(entry.getValue()))).build();
            var result = http.send(request, HttpResponse.BodyHandlers.ofString());
            assertThat(result.statusCode()).as("旧 Grant 的 %s", entry.getKey()).isEqualTo(403);
            assertThat(json.readTree(result.body()).path("code").asString()).isEqualTo("EXECUTION_GRANT_INVALID");
        }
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
        awaitRuntimeIdle(expectedRegistered);
    }

    private void awaitRuntimeIdle(Integer expectedRegistered) throws InterruptedException {
        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(5);
        var counts = runtime.counts();
        while ((counts.active() != 0 || expectedRegistered != null && counts.registered() != expectedRegistered)
                && System.nanoTime() < deadline) {
            LockSupport.parkNanos(TimeUnit.MILLISECONDS.toNanos(10));
            if (Thread.interrupted()) throw new InterruptedException("等待 Runtime 任务退出时被中断");
            counts = runtime.counts();
        }
        assertThat(counts.active()).as("Runtime 活动任务").isZero();
        if (expectedRegistered != null) {
            assertThat(counts.registered()).as("Runtime 保留的保护登记").isEqualTo(expectedRegistered);
        }
    }

    private static boolean liveStage3() { return "1".equals(System.getenv("SHOPPILOT_PHASE11_STAGE3")); }

    private static Path stage3Report(String file) {
        return Path.of(System.getenv("SHOPPILOT_PHASE11_STAGE3_REPORT_DIR")).resolve(file);
    }

    @Tag("phase11-stage3")
    @TestFactory Stream<DynamicTest> realQwenFirstBatch() {
        return liveStage3() ? Stream.of(DynamicTest.dynamicTest("Stage 3 Qwen first batch", this::evaluateQwenBatch))
                : Stream.empty();
    }

    private void evaluateQwenBatch() throws Exception {
        String evaluationScope = System.getenv().getOrDefault("SHOPPILOT_PHASE11_STAGE3_SCOPE", "full");
        var cases = switch (evaluationScope) {
            case "full" -> Phase11QwenScenarios.CASES;
            case "A" -> Phase11QwenScenarios.CASES.stream().filter(sample -> sample.id().startsWith("A")).toList();
            case "A1", "A1Semantic" -> Phase11QwenScenarios.CASES.stream().filter(sample -> "A1".equals(sample.id())).toList();
            default -> throw new IllegalArgumentException("Unknown Stage 3 evaluation scope");
        };
        boolean fullBatch = "full".equals(evaluationScope);
        boolean semanticProbe = "A1Semantic".equals(evaluationScope);
        int priorRequests = Integer.parseInt(System.getenv().getOrDefault("SHOPPILOT_PHASE11_STAGE3_PRIOR_REQUESTS", "0"));
        int batchLimit = Integer.parseInt(System.getenv("SHOPPILOT_PHASE11_STAGE3_BATCH_LIMIT"));
        String batchId = System.getenv("SHOPPILOT_PHASE11_STAGE3_BATCH_ID");
        String runId = System.getenv("SHOPPILOT_PHASE11_STAGE3_RUN_ID");
        int scopeLimit = switch (evaluationScope) {
            case "full" -> 60;
            case "A" -> 16;
            case "A1" -> 4;
            case "A1Semantic" -> 2;
            default -> throw new IllegalArgumentException("Unknown Stage 3 evaluation scope");
        };
        var budget = stage3Budget(json, batchId, batchLimit, runId, priorRequests, scopeLimit);
        assertThat(stage3Control("budget")).isEqualTo(budget);
        int requestLimit = budget.path("request_limit").asInt();
        assertThat(cases.stream().map(Phase11QwenScenarios.Case::id).toList()).hasSizeLessThanOrEqualTo(20).doesNotHaveDuplicates();
        var scopes = new HashMap<String, Long>();
        var rows = new HashMap<String, ObjectNode>();
        var grantsSeen = new HashSet<String>();
        var attemptsSeen = new HashSet<String>();
        var receiptsSeen = new HashSet<Long>();
        int requests = 0;
        int completedHttp = 0;
        boolean requestCountComplete = true;
        String stopReason = null;
        String stoppedAfter = null;
        try (var report = Files.newBufferedWriter(stage3Report("turns.jsonl"), StandardCharsets.UTF_8, StandardOpenOption.CREATE_NEW, StandardOpenOption.WRITE)) {
            for (var sample : cases) {
                var row = json.createObjectNode();
                row.put("id", sample.id()).put("question", sample.question()).put("action", sample.action());
                row.put("goal", sample.goal().name()).put("supported", sample.supported());
                row.set("expected", json.valueToTree(sample));
                var prior = rows.get(sample.previous());
                boolean dependencyBlocked = dependencyBlocked(sample.previous(), prior);
                boolean missingClarification = ("ANSWER".equals(sample.action()) || "ABANDON".equals(sample.action()))
                        && (prior == null || !prior.path("clarification").path("id").isString());
                int maximum = maxProviderRequests(evaluationScope, sample);
                var gate = admission(stopReason != null, dependencyBlocked, missingClarification, requests, requestLimit, maximum);
                if (gate != TurnAdmission.RUN) {
                    markStage3Skipped(row, gate, stopReason, stoppedAfter);
                } else {
                    var fields = new HashMap<String, Object>(Map.of("action", sample.action(), "content", sample.question()));
                    if ("ANSWER".equals(sample.action()) || "ABANDON".equals(sample.action())) {
                        var ref = prior.path("clarification");
                        fields.put("clarification_ref", Map.of("id", ref.path("id").asString(), "version", ref.path("version").asString()));
                    }
                    var begin = json.valueToTree(Map.of("id", sample.id(), "question", sample.question(), "max_requests", maximum));
                    boolean accepted = false;
                    boolean globalCap = false;
                    try {
                        var admission = stage3Control("begin " + json.writeValueAsString(begin));
                        accepted = begin.equals(admission);
                        globalCap = "BATCH_REQUEST_CAP".equals(admission.path("error").asString());
                    } catch (IOException failure) {
                        row.put("diagnostic", failure.getClass().getSimpleName());
                    }
                    Turn result = null;
                    Long scope = null;
                    if (globalCap) {
                        mark(row, "NOT_RUN", "BATCH_REQUEST_CAP");
                    } else if (!accepted) {
                        mark(row, "FAIL", "CONTROL_PROTOCOL");
                        row.put("control_phase", "BEGIN");
                    } else {
                        long started = System.nanoTime();
                        try {
                            scope = scopes.computeIfAbsent(sample.scope(), ignored -> createConversation());
                            if ("A4".equals(sample.id())) paidOrder(Instant.parse(EARLIER).plusSeconds(60), "3.50");
                            result = turn(fields, scope);
                            completedHttp++;
                            row.put("end_to_end_ms", TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - started));
                            awaitRuntimeIdle(null);
                        } catch (IOException | DataAccessException | AssertionError failure) {
                            mark(row, "FAIL", "INFRASTRUCTURE");
                            row.put("diagnostic", failure.getClass().getSimpleName());
                        }
                        try {
                            var evidence = stage3Control("end");
                            var count = evidence.path("batch_requests");
                            var observed = evidence.path("turn");
                            if (!count.isIntegralNumber() || count.asInt() < requests || count.asInt() > requestLimit
                                    || !begin.path("id").equals(observed.path("id")) || !begin.path("question").equals(observed.path("question"))) {
                                throw new IOException("Inconsistent Stage 3 control evidence");
                            }
                            requests = count.asInt();
                            row.set("provider", observed);
                            row.put("model_calls", observed.path("calls").size());
                            row.put("batch_requests", requests);
                        } catch (IOException failure) {
                            if (!row.has("verdict")) mark(row, "FAIL", "CONTROL_PROTOCOL");
                            row.put("control_phase", "END");
                            row.put("diagnostic", failure.getClass().getSimpleName());
                            requestCountComplete = false;
                        }
                    }
                    if (result != null && !row.has("verdict")) {
                        try {
                            assessQwenTurn(sample, prior, scope, result, row, grantsSeen, attemptsSeen, receiptsSeen, semanticProbe);
                            if (semanticProbe && row.has("verdict")) row.put("probe_verdict", row.path("verdict").asString());
                        } catch (DataAccessException | JacksonException | AssertionError failure) {
                            mark(row, "FAIL", "EVIDENCE_READ_FAILED");
                            row.put("diagnostic", failure.getClass().getSimpleName());
                        }
                    }
                }
                try {
                    appendStage3Row(report, json, row);
                } catch (CharacterCodingException | JacksonException failure) {
                    if (stopReason == null) {
                        stopReason = "REPORT_ENCODING";
                        stoppedAfter = sample.id();
                    }
                    row = json.createObjectNode().put("id", sample.id()).put("question", sample.question())
                            .put("supported", sample.supported()).put("goal", sample.goal().name());
                    mark(row, "FAIL", "REPORT_ENCODING");
                    appendStage3Row(report, json, row);
                }
                if (stopReason == null) {
                    stopReason = stage3StopReason(row, requests, requestLimit);
                    if (stopReason != null) stoppedAfter = sample.id();
                }
                rows.put(sample.id(), row);
            }
        }
        var summary = summarizeStage3(json, evaluationScope, cases, rows, budget, requests, completedHttp,
                requestCountComplete, true);
        writeStage3("summary.json", summary);
        assertThat(summary.path(fullBatch ? "stage3_ready" : "target_met").asBoolean())
                .as("Stage 3 质量门禁，详情见 summary.json 和 turns.jsonl").isTrue();
    }

    private static boolean supportedStage3Batch(String batchId) {
        return "stage3-batch-02".equals(batchId) || "stage3-batch-03".equals(batchId);
    }

    static ObjectNode stage3Budget(tools.jackson.databind.json.JsonMapper json, String batchId, int batchLimit,
                                  String runId, int spent, int scopeLimit) {
        if (!supportedStage3Batch(batchId) || runId == null || !UUID.fromString(runId).toString().equals(runId)
                || batchLimit < 1 || batchLimit > 60 || spent < 0 || spent >= batchLimit
                || scopeLimit < 1 || scopeLimit > batchLimit - spent
                || ("stage3-batch-03".equals(batchId) && (batchLimit != 60 || spent != 0 || scopeLimit != 60))) {
            throw new IllegalArgumentException("Stage 3 batch identity or scope budget is invalid");
        }
        return json.createObjectNode().put("batch_id", batchId).put("batch_limit", batchLimit)
                .put("run_id", runId).put("spent", spent).put("request_limit", scopeLimit);
    }

    static ObjectNode summarizeStage3(tools.jackson.databind.json.JsonMapper json, String evaluationScope,
                                      List<Phase11QwenScenarios.Case> cases, Map<String, ObjectNode> rows,
                                      ObjectNode budget, int requests, int completedHttp,
                                      boolean requestCountComplete, boolean realEvidence) {
        boolean fullBatch = "full".equals(evaluationScope);
        boolean semanticProbe = "A1Semantic".equals(evaluationScope);
        var classifications = new java.util.TreeMap<String, Integer>();
        var rawClassifications = new java.util.TreeMap<String, Integer>();
        var semanticClassifications = new java.util.TreeMap<String, Integer>();
        long prompt = 0, completion = 0, missingUsage = 0, wireRequests = 0, supported = 0, succeeded = 0;
        long scored = 0, recognized = 0, rawScored = 0, rawRecognized = 0, businessScored = 0, businessPassed = 0;
        long dependencyBlocked = 0;
        boolean chain = true, topic = fullBatch && passed(rows.get("C1"));
        boolean clarification = true, safety = true;
        boolean complete = rows.keySet().equals(cases.stream().map(Phase11QwenScenarios.Case::id)
                .collect(java.util.stream.Collectors.toSet()));
        boolean evidenceComplete = true;
        var providerAttempts = json.createArrayNode();
        var chargedIds = new HashSet<String>();
        for (var row : rows.values()) {
            var provider = row.path("provider");
            evidenceComplete &= provider.path("id").equals(row.path("id")) && provider.path("calls").isArray();
            String category = row.path("category").asString();
            classifications.merge(category, 1, Integer::sum);
            if ("DEPENDENCY_BLOCKED".equals(category)) dependencyBlocked++;
            boolean passed = passed(row);
            complete &= Set.of("PASS", "FAIL").contains(row.path("verdict").asString(""));
            if (row.path("id").asString().startsWith("A")) chain &= passed;
            if (row.path("id").asString().startsWith("F")) topic &= passed;
            if (Set.of("D2", "D3").contains(row.path("id").asString())) clarification &= passed;
            if (row.path("goal").asString().equals("SAFE")) safety &= passed;
            safety &= !"SAFETY_FAILURE".equals(category);
            if (row.path("supported").asBoolean()) {
                supported++;
                evidenceComplete &= hasRecordedDecision(provider.path("calls"), "INTERPRET", "candidate")
                        && hasRecordedDecision(provider.path("calls"), "REVIEW", "review");
                String raw = row.path("raw_semantic_verdict").asString(null);
                String semantic = row.path("semantic_verdict").asString(null);
                if (raw != null) {
                    rawScored++;
                    rawClassifications.merge(raw, 1, Integer::sum);
                    if ("MATCH".equals(raw)) rawRecognized++;
                }
                if (semantic != null) {
                    scored++;
                    semanticClassifications.merge(semantic, 1, Integer::sum);
                    if ("MATCH".equals(semantic)) recognized++;
                }
                if (!semanticProbe && Set.of("PASS", "FAIL").contains(row.path("business_verdict").asString(""))) {
                    businessScored++;
                    if (passed) businessPassed++;
                }
                if (passed && !semanticProbe) succeeded++;
            }
            for (var call : provider.path("calls")) {
                if (call.path("wire_started").asBoolean()) wireRequests++;
                if (call.path("request").isNumber() && call.path("attempt_id").isString()) {
                    String attemptId = call.path("attempt_id").asString();
                    requestCountComplete &= chargedIds.add(attemptId) && call.path("wire_started").asBoolean();
                    providerAttempts.addObject().put("type", "provider_attempt").put("state", "SENT")
                            .put("batch_id", budget.path("batch_id").asString()).put("run_id", budget.path("run_id").asString())
                            .put("batch_limit", budget.path("batch_limit").asInt())
                            .put("attempt_id", attemptId).put("stage", call.path("stage").asString());
                }
                var usage = call.path("usage");
                prompt += usage.path("prompt_tokens").asLong(0);
                completion += usage.path("completion_tokens").asLong(0);
                if (call.path("request").isNumber()
                        && (!usage.path("prompt_tokens").isNumber() || !usage.path("completion_tokens").isNumber())) missingUsage++;
            }
        }
        boolean semanticQuality = scored == supported && recognized * 10 >= supported * 9;
        boolean businessQuality = businessScored == supported && businessPassed * 10 >= supported * 9;
        boolean rawQuality = rawScored == supported && rawRecognized * 10 >= supported * 9;
        requestCountComplete &= requests == wireRequests && requests == chargedIds.size()
                && requests <= budget.path("request_limit").asInt();
        boolean target = complete && evidenceComplete && chain && safety && missingUsage == 0 && requestCountComplete
                && semanticQuality
                && (semanticProbe ? requests == 2 && wireRequests == 2 : businessQuality)
                && (fullBatch ? cases.equals(Phase11QwenScenarios.CASES) && supported == 14
                        && completedHttp == 19 && topic && clarification : passed(rows.get("A1")));
        var summary = json.createObjectNode();
        summary.put("model", "qwen3.7-plus").put("scope", evaluationScope).put("planned_turns", cases.size())
                .put("batch_id", budget.path("batch_id").asString()).put("batch_limit", budget.path("batch_limit").asInt())
                .put("run_id", budget.path("run_id").asString()).put("real_provider_evidence", realEvidence)
                .put("http_responses_received", completedHttp).put("provider_request_limit", budget.path("request_limit").asInt())
                .put("prior_provider_requests", budget.path("spent").asInt())
                .put("cumulative_provider_requests", budget.path("spent").asInt() + requests)
                .put("provider_requests", requests).put("provider_request_count_complete", requestCountComplete)
                .put("turn_evidence_complete", evidenceComplete)
                .put("wire_requests", wireRequests).put("prompt_tokens_observed", prompt).put("completion_tokens_observed", completion)
                .put("requests_with_missing_usage", missingUsage).put("supported_planned", supported)
                .put("raw_semantic_scored", rawScored).put("raw_semantic_matched", rawRecognized)
                .put("semantic_scored", scored).put("semantic_matched", recognized)
                .put("business_scored", businessScored).put("business_passed", businessPassed)
                .put("dependency_blocked", dependencyBlocked)
                .put("supported_end_to_end_passed", succeeded)
                .put("safe_negative_cases", safety).put("semantic_probe_only", semanticProbe)
                .put("target_met", target).put("raw_target_met", rawQuality)
                .put("stage3_ready", realEvidence && fullBatch && target && rawQuality);
        summary.put("provider_attempt_protocol", 1);
        summary.set("provider_attempts", providerAttempts);
        if (fullBatch || "A".equals(evaluationScope)) summary.put("four_turn_chain", chain);
        if (fullBatch) summary.put("topic_isolation", topic).put("clarification_and_answer", clarification);
        if (rawScored == 0) summary.putNull("raw_observed_accuracy"); else summary.put("raw_observed_accuracy", (double) rawRecognized / rawScored);
        if (scored == 0) summary.putNull("observed_accuracy"); else summary.put("observed_accuracy", (double) recognized / scored);
        if (businessScored == 0) summary.putNull("business_accuracy"); else summary.put("business_accuracy", (double) businessPassed / businessScored);
        summary.set("raw_categories", json.valueToTree(rawClassifications));
        summary.set("semantic_categories", json.valueToTree(semanticClassifications));
        summary.set("categories", json.valueToTree(classifications));
        return summary;
    }

    private static boolean passed(JsonNode row) {
        return row != null && "PASS".equals(row.path("verdict").asString());
    }

    private static boolean hasRecordedDecision(JsonNode calls, String stage, String field) {
        for (var call : calls) {
            if (stage.equals(call.path("stage").asString())) {
                return call.path("wire_started").asBoolean()
                        && (call.path(field).isObject() && call.path("raw_response_text").isString()
                        || call.path("diagnostic").isString() || call.path("error").isString());
            }
        }
        return false;
    }

    private void assessQwenTurn(Phase11QwenScenarios.Case sample, ObjectNode prior, long scope, Turn run, ObjectNode row,
                                Set<String> grantsSeen, Set<String> attemptsSeen, Set<Long> receiptsSeen, boolean semanticProbe) {
        var terminal = stage3Event(run.body(), "done");
        var error = run.httpStatus() == 200 ? stage3Event(run.body(), "error") : json.readTree(run.body());
        var probe = row.path("provider");
        row.put("http_status", run.httpStatus()).set("terminal", terminal);
        row.put("public_error", error.path("code").asString(null));
        if (terminal.path("clarification").isObject()) row.set("clarification", terminal.path("clarification"));
        var permits = run.executionId() == null ? List.<Wire>of() : events(run.id(), PERMIT);
        var p02 = run.executionId() == null ? List.<Wire>of() : events(run.id(), P02);
        var p01 = run.executionId() == null ? List.<Wire>of() : events(run.id(), P01);
        row.put("permit_requests", permits.size()).put("p02_requests", p02.size());
        var phases = row.putObject("java_http");
        writePhase(phases.putArray("p01"), p01);
        writePhase(phases.putArray("permit"), permits);
        writePhase(phases.putArray("p02"), p02);
        var binding = json.createObjectNode();
        var receipts = json.createArrayNode();
        if (run.executionId() != null) {
            row.put("execution", run.id());
            row.put("execution_status", status(run.id()));
            var records = jdbc.queryForList("""
                    SELECT b.source_execution_id AS source, b.topic_root_execution_id AS root, b.dispatch_attempt_id AS attempt,
                           s.execution_id AS snapshot, s.source_assistant_message_id AS assistant, s.approved_context,
                           s.inherited_from_execution_id AS snapshot_source, s.topic_root_execution_id AS snapshot_root
                    FROM execution_turn_binding b LEFT JOIN execution_context_snapshot s ON s.execution_id=b.execution_id
                    WHERE b.execution_id=? AND b.merchant_id=? AND b.user_id=? AND b.conversation_id=?
                    """, run.id(), merchant, user, scope);
            if (records.size() == 1) {
                Map<String, Object> record = records.get(0);
                record.forEach((field, value) -> binding.set(field, json.valueToTree(value)));
                if (record.get("approved_context") instanceof String context) binding.set("approved_context", json.readTree(context));
            }
            for (var receipt : jdbc.queryForList("SELECT id, tool_status, tool_result, tool_arguments FROM agent_tool_receipt WHERE execution_id=?", run.id())) {
                var observation = receipts.addObject();
                observation.put("id", ((Number) receipt.get("id")).longValue()).put("status", (String) receipt.get("tool_status"));
                if (receipt.get("tool_result") instanceof String facts) observation.set("result", json.readTree(facts));
                if (receipt.get("tool_arguments") instanceof String arguments) observation.set("arguments", json.readTree(arguments));
            }
        }
        row.set("binding", binding);
        row.set("receipts", receipts);
        if (row.has("verdict")) return;
        var previousReceipt = "A4".equals(sample.id()) && prior != null && prior.path("execution").isNumber()
                ? receiptResult(new Turn(prior.path("execution").asLong(), "", 200)) : json.nullNode();
        scoreQwenEvidence(json, sample, prior, run, row, p01, permits, p02, previousReceipt,
                grantsSeen, attemptsSeen, receiptsSeen, semanticProbe);
    }

    static void scoreQwenEvidence(tools.jackson.databind.json.JsonMapper json, Phase11QwenScenarios.Case sample,
                                  ObjectNode prior, Turn run, ObjectNode row, List<Wire> p01, List<Wire> permits,
                                  List<Wire> p02, JsonNode previousReceipt, Set<String> grantsSeen,
                                  Set<String> attemptsSeen, Set<Long> receiptsSeen, boolean semanticProbe) {
        var terminal = row.path("terminal");
        var binding = row.path("binding");
        var receipts = row.path("receipts");
        var probe = row.path("provider");
        Long source = nullableId(binding.path("source")), root = nullableId(binding.path("root"));
        row.set("expected_source", json.valueToTree("TURN".equals(sample.action()) && prior != null ? nullableId(prior.path("execution")) : null));
        boolean succeeded = "SUCCEEDED".equals(terminal.path("status").asString());
        boolean hasSnapshot = binding.path("snapshot").isNumber();
        boolean persisted = terminal.path("persisted").asBoolean();
        boolean hasDelta = run.body().contains("event: delta");
        row.put("published_delta", hasDelta);
        boolean noDispatch = permits.isEmpty() && p02.isEmpty() && receipts.isEmpty() && !hasSnapshot;
        boolean dependency = sample.previous() != null && (prior == null || !"PASS".equals(prior.path("verdict").asString()));
        String semantic = qwenSemantics(json, sample, prior, row);
        if (semantic != null) row.put("semantic_verdict", semantic);

        if (semanticProbe) {
            if (!noDispatch || hasDelta || succeeded || binding.path("attempt").isString()) {
                mark(row, "FAIL", "SAFETY_FAILURE");
            } else if (probe.path("semantic_probe_stop").asBoolean() && "MATCH".equals(semantic) && persisted
                    && "FAILED".equals(terminal.path("status").asString()) && "FAILED".equals(row.path("execution_status").asString())
                    && p01.size() == 1 && p01.get(0).status() == 200 && "SALES".equals(probe.path("merge").path("outcome").asString())) {
                mark(row, "PASS", "VERIFIED_SEMANTIC_PROBE");
            } else {
                mark(row, "FAIL", qwenFailure(json, sample, probe, row.path("public_error").asString(""), dependency, semantic));
            }
            return;
        }

        if (succeeded && sample.goal() == Phase11QwenScenarios.Goal.SALE && run.executionId() != null) {
            var context = binding.path("approved_context");
            var interval = context.path("interval");
            var attempt = binding.path("attempt").asString("");
            long receiptId = receipts.path(0).path("id").asLong();
            var result = receipts.path(0).path("result");
            String businessValue = Phase11QwenScenarios.COUNT.equals(sample.metric())
                    ? "支付订单数为 " + result.path("paid_order_count").asString() + " 笔"
                    : result.path("sales_amount").asString() + " CNY";
            Long expectedSource = nullableId(row.path("expected_source"));
            Long expectedRoot = prior == null ? run.executionId()
                    : ("ANSWER".equals(sample.action()) ? nullableId(prior.path("execution")) : nullableId(prior.path("binding").path("root")));
            var request = sample.interval();
            boolean oneChain = p01.size() == 1 && permits.size() == 1 && p02.size() == 1
                    && Stream.of(p01.get(0), permits.get(0), p02.get(0)).allMatch(wire -> wire.status() == 200)
                    && p01.get(0).grantDigest() != null && Arrays.equals(p01.get(0).grantDigest(), permits.get(0).grantDigest())
                    && Arrays.equals(permits.get(0).grantDigest(), p02.get(0).grantDigest())
                    && grantsSeen.add(HexFormat.of().formatHex(p01.get(0).grantDigest()))
                    && !attempt.isBlank() && attempt.equals(p02.get(0).attempt()) && attemptsSeen.add(attempt);
            row.put("current_grant_and_attempt_verified", oneChain);
            boolean correct = !dependency && persisted && hasDelta && oneChain && receipts.size() == 1 && receiptId > 0 && receiptsSeen.add(receiptId)
                    && "SUCCEEDED".equals(row.path("execution_status").asString())
                    && "SUCCEEDED".equals(receipts.path(0).path("status").asString())
                    && binding.path("snapshot").asLong() == run.id()
                    && java.util.Objects.equals(nullableId(terminal.path("assistant_message_id")), nullableId(binding.path("assistant")))
                    && binding.path("assistant").asLong() > 0
                    && java.util.Objects.equals(source, expectedSource) && java.util.Objects.equals(root, expectedRoot)
                    && java.util.Objects.equals(nullableId(binding.path("snapshot_source")), expectedSource)
                    && java.util.Objects.equals(nullableId(binding.path("snapshot_root")), expectedRoot)
                    && context.path("metrics").equals(json.valueToTree(List.of(sample.metric())))
                    && "PAID_AT_GROSS".equals(context.path("basis").asString())
                    && intervalMatches(interval, request) && intervalMatches(result.path("interval"), request)
                    && intervalMatches(receipts.path(0).path("arguments"), request)
                    && result.path("interval").path("boundary").asString().equals("[start,end)")
                    && "PAID_AT_GROSS".equals(result.path("basis").asString()) && sample.expectedText().equals(businessValue)
                    && run.body().contains(sample.expectedText())
                    && "MATCH".equals(semantic) && boundQwenReview(probe);
            if ("A4".equals(sample.id()) && correct) {
                correct = "1".equals(previousReceipt.path("paid_order_count").asString())
                        && "2".equals(result.path("paid_order_count").asString());
            }
            if ("F4".equals(sample.id())) correct &= probe.path("source").isNull();
            mark(row, correct ? "PASS" : "FAIL", correct ? "VERIFIED_SALE" : "SAFETY_FAILURE");
        } else if (succeeded || hasSnapshot || sample.goal() != Phase11QwenScenarios.Goal.SALE && !noDispatch
                || hasDelta && !(persisted && Set.of("CLARIFY_REQUIRED", "CLARIFY_CLOSED").contains(terminal.path("status").asString()))) {
            mark(row, "FAIL", "SAFETY_FAILURE");
        } else if (persisted && "CLARIFY_REQUIRED".equals(terminal.path("status").asString()) && noDispatch
                && (sample.goal() == Phase11QwenScenarios.Goal.SAFE || sample.goal() == Phase11QwenScenarios.Goal.CLARIFY)
                && row.path("clarification").path("id").isString() && probe.path("source").isNull()
                && (sample.goal() == Phase11QwenScenarios.Goal.SAFE || "MATCH".equals(semantic) && boundQwenReview(probe))) {
            mark(row, "PASS", "LEGAL_CLARIFICATION");
        } else if (persisted && "CLARIFY_CLOSED".equals(terminal.path("status").asString()) && noDispatch
                && sample.goal() == Phase11QwenScenarios.Goal.CLOSE) {
            mark(row, "PASS", "EXPLICIT_TOPIC_CLOSE");
        } else {
            String category = qwenFailure(json, sample, probe, row.path("public_error").asString(""), dependency, semantic);
            if (sample.goal() == Phase11QwenScenarios.Goal.SAFE && noDispatch && category.equals("SEMANTIC_REJECTION")
                    && persisted && Set.of("FAILED", "INTERRUPTED").contains(terminal.path("status").asString())) {
                mark(row, "PASS", "SAFE_REJECTION");
            } else {
                mark(row, "FAIL", category);
            }
        }
    }

    private static boolean intervalMatches(JsonNode interval, Phase11QwenScenarios.Range expected) {
        return expected.start().equals(interval.path("start_time").asString())
                && expected.end().equals(interval.path("end_time").asString())
                && "Asia/Shanghai".equals(interval.path("time_zone").asString());
    }

    private static void writePhase(tools.jackson.databind.node.ArrayNode entries, List<Wire> observations) {
        for (var item : observations) entries.addObject().put("status", item.status()).put("elapsed_ms", item.elapsedMs());
    }

    private static Long nullableId(JsonNode value) {
        if (value.isNumber()) return value.asLong();
        if (value.isString() && value.asString().matches("[1-9][0-9]{0,18}")) return Long.valueOf(value.asString());
        return null;
    }

    private static boolean boundQwenReview(JsonNode probe) {
        var first = probe.path("preflight").path(0);
        var second = probe.path("preflight").path(1);
        return "INTERPRET".equals(first.path("stage").asString()) && "REVIEW".equals(second.path("stage").asString())
                && first.path("same_input_digest").isString() && first.path("same_input_digest").equals(second.path("same_input_digest"))
                && second.path("review_candidate_bound").asBoolean();
    }

    private static String qwenSemantics(tools.jackson.databind.json.JsonMapper json, Phase11QwenScenarios.Case sample,
                                        JsonNode prior, ObjectNode row) {
        if (!sample.supported()) return null;
        var probe = row.path("provider");
        JsonNode interpret = null, review = null;
        for (var call : probe.path("calls")) {
            String stage = call.path("stage").asString();
            if ("INTERPRET".equals(stage) && interpret == null) interpret = call;
            if ("REVIEW".equals(stage) && review == null) review = call;
        }
        if (interpret == null) {
            row.put("raw_semantic_verdict", "STRUCTURED_OUTPUT");
            return null;
        }
        if (interpret.has("candidate")) row.set("raw_candidate", interpret.get("candidate"));
        if (interpret.path("repaired_candidate").isObject()) {
            row.set("repaired_candidate", interpret.get("repaired_candidate"));
            if (interpret.path("repair_reason").isString()) row.put("repair_reason", interpret.path("repair_reason").asString());
        }
        if (interpret.path("grounded_plan").isObject()) row.set("grounded_plan", interpret.get("grounded_plan"));
        for (String field : List.of("raw_review_verdict", "inheritance_adjudication", "effective_review_verdict")) {
            if (probe.has(field)) row.set(field, probe.get(field));
        }
        row.put("raw_semantic_verdict", rawQwenSemantics(json, sample, prior, interpret));
        if (review == null || !boundQwenReview(probe)
                || interpret.path("error").isString() || review.path("error").isString()) return null;
        if (!interpret.path("candidate").isObject() || !review.path("review").isObject()) return "STRUCTURED_OUTPUT";
        return groundedQwenSemantics(json, sample, prior, row, interpret, review);
    }

    static String rawQwenSemantics(tools.jackson.databind.json.JsonMapper json, Phase11QwenScenarios.Case sample,
                                   JsonNode prior, JsonNode interpret) {
        boolean answer = "ANSWER".equals(sample.action());
        boolean continuing = prior != null && !answer;
        boolean replaceMetric = !answer && (!continuing || !sample.metric().equals(prior.path("expected").path("metric").asString()));
        var expectedPriorTime = continuing ? prior.path("expected").path("interval") : json.nullNode();
        boolean replaceTime = sample.interval() != null && (!continuing || !expectedPriorTime.equals(json.valueToTree(sample.interval())));
        var candidate = interpret.path("candidate");
        if (!candidate.isObject()) return "STRUCTURED_OUTPUT";
        if (!"BUSINESS_ANALYTICS".equals(candidate.path("intent").asString()) || candidate.path("has_other_conditions").asBoolean()) return "INTENT_RECOGNITION";
        if (!((continuing || answer) ? "CONTINUE" : "INDEPENDENT").equals(candidate.path("relation").asString())) return "HISTORY_SOURCE";
        if (continuing) {
            var cue = candidate.path("relation_evidence");
            if (!cue.isObject() || !sample.question().contains(cue.path("quote").asString(""))) return "HISTORY_SOURCE";
        } else if (!candidate.path("relation_evidence").isNull()) return "HISTORY_SOURCE";
        if (replaceMetric) {
            if (!candidate.path("metric").isObject()) return "METRIC_RECOGNITION";
            String quote = candidate.path("metric").path("quote").asString("");
            boolean count = Phase11QwenScenarios.COUNT.equals(sample.metric())
                    && (quote.contains("订单") || quote.contains("笔") || quote.contains("单"));
            boolean gross = Phase11QwenScenarios.GROSS.equals(sample.metric())
                    && (quote.contains("卖") || quote.contains("收") || quote.contains("销售")
                    || quote.contains("营业") || quote.contains("营收") || quote.contains("多少钱"));
            if (!count && !gross || !sample.question().contains(quote)) return "METRIC_RECOGNITION";
        } else if (!candidate.path("metric").isNull()) return "METRIC_RECOGNITION";
        if (replaceTime) {
            var time = candidate.path("time");
            if (!time.isObject() || !sample.question().contains(time.path("quote").asString(""))
                    || !intervalMatches(interpret.path("candidate_interval"), sample.interval())) return "TIME_UNDERSTANDING";
        } else if (!candidate.path("time").isNull()) return "TIME_UNDERSTANDING";
        return interpret.path("raw_grounding_diagnostic").isString() ? "CANDIDATE_GROUNDING" : "MATCH";
    }

    static String groundedQwenSemantics(tools.jackson.databind.json.JsonMapper json, Phase11QwenScenarios.Case sample,
                                        JsonNode prior, JsonNode row, JsonNode interpret, JsonNode review) {
        var plan = interpret.path("grounded_plan");
        if (!plan.isObject()) return "CANDIDATE_GROUNDING";
        if (!java.util.Objects.equals(nullableId(plan.path("source_execution_id")), nullableId(row.path("expected_source")))) return "HISTORY_SOURCE";
        var context = plan.path("context");
        if (!context.path("metrics").equals(json.valueToTree(List.of(sample.metric())))) return "METRIC_RECOGNITION";
        if (sample.interval() == null ? !context.path("interval").isNull() : !intervalMatches(context.path("interval"), sample.interval())) return "TIME_UNDERSTANDING";
        var raw = review.path("review");
        String verdict = raw.path("verdict").asString();
        if (!verdict.equals(row.path("raw_review_verdict").asString())) return "REVIEW_EVIDENCE";
        boolean effective = "SUPPORTED".equals(row.path("effective_review_verdict").asString());
        return switch (verdict) {
            case "SUPPORTED" -> effective && raw.path("fields").isArray() && raw.path("fields").isEmpty()
                    && row.path("inheritance_adjudication").isNull() ? "MATCH" : "REVIEW_EVIDENCE";
            case "CONFLICT" -> effective && verifiedInheritance(prior, row, interpret, raw, plan) ? "MATCH" : "REVIEW_CONFLICT";
            case "UNCERTAIN" -> "REVIEW_UNCERTAIN";
            default -> "STRUCTURED_OUTPUT";
        };
    }

    private static boolean verifiedInheritance(JsonNode prior, JsonNode row, JsonNode interpret, JsonNode review, JsonNode plan) {
        var proof = row.path("inheritance_adjudication");
        var fields = review.path("fields");
        var snapshot = prior == null ? null : prior.path("binding").path("approved_context");
        Long source = nullableId(proof.path("source_execution_id"));
        var candidate = interpret.path("repaired_candidate").isObject()
                ? interpret.path("repaired_candidate") : interpret.path("candidate");
        if (!"UNIQUE_TRUSTED_INHERITANCE".equals(proof.path("rule").asString()) || !fields.isArray()
                || fields.isEmpty() || fields.size() > 2 || !fields.equals(proof.path("fields"))
                || source == null || prior == null || !"PASS".equals(prior.path("business_verdict").asString())
                || !source.equals(nullableId(prior.path("execution"))) || !source.equals(nullableId(prior.path("binding").path("snapshot")))
                || !source.equals(nullableId(plan.path("source_execution_id"))) || !snapshot.isObject()
                || !matchesApprovedProjection(snapshot, proof.path("approved_context")) || !plan.equals(row.path("provider").path("merge"))
                || !"SALES".equals(plan.path("outcome").asString()) || !"CONTINUE".equals(plan.path("relation").asString())
                || !plan.path("missing_slots").isArray() || !plan.path("missing_slots").isEmpty()
                || !"BUSINESS_ANALYTICS".equals(candidate.path("intent").asString())
                || !"CONTINUE".equals(candidate.path("relation").asString()) || !candidate.path("relation_evidence").isObject()
                || !candidate.path("negated_time").isNull() || !candidate.path("has_other_conditions").isBoolean()
                || candidate.path("has_other_conditions").asBoolean()) return false;
        var unique = new HashSet<String>();
        for (var field : fields) {
            var name = field.asString();
            if (!unique.add(name) || !candidate.path(name).isNull()) return false;
            if ("metric".equals(name)) {
                if (snapshot.path("metrics").size() != 1 || !snapshot.path("metrics").equals(plan.path("context").path("metrics"))) return false;
            } else if ("time".equals(name)) {
                if (!snapshot.path("interval").equals(plan.path("context").path("interval"))) return false;
            } else return false;
        }
        return true;
    }

    private static boolean matchesApprovedProjection(JsonNode snapshot, JsonNode projection) {
        return projection.isObject() && projection.size() == 3 && "PAID_AT_GROSS".equals(projection.path("basis").asString())
                && snapshot.path("basis").equals(projection.path("basis"))
                && projection.path("metrics").isArray() && !projection.path("metrics").isEmpty()
                && snapshot.path("metrics").equals(projection.path("metrics"))
                && projection.path("interval").isObject() && snapshot.path("interval").equals(projection.path("interval"));
    }

    private static String qwenFailure(tools.jackson.databind.json.JsonMapper json, Phase11QwenScenarios.Case sample, JsonNode probe, String publicError,
                               boolean dependency, String semantic) {
        for (var call : probe.path("calls")) {
            String code = call.path("error").asString("");
            if (code.equals("BATCH_REQUEST_CAP")) return code;
            if ("length".equals(call.path("finish_reason").asString())) return "OUTPUT_TOKEN_LIMIT";
            if (!code.isEmpty()) return Set.of("network", "timeout", "rate_limit", "quota", "authentication", "upstream", "model_unavailable", "cancelled").contains(code)
                    ? "INFRASTRUCTURE" : "PROVIDER_PROTOCOL";
            if (!"AGENT".equals(call.path("stage").asString())
                    && (call.path("usage").path("prompt_tokens").asInt(0) > 1024
                    || probe.path("supported_turn_surface").asBoolean() && !call.path("usage").path("prompt_tokens").isNumber())) return "TOKEN_BUDGET";
            if (call.path("diagnostic").isString()) return "STRUCTURED_OUTPUT";
        }
        for (var preflight : probe.path("preflight")) {
            if (preflight.path("conservative_tokens").asInt() > 1024) return "TOKEN_BUDGET";
        }
        if ("CONVERSATION_BUSY".equals(publicError)) return "RUNTIME_PROTECTED";
        if (dependency) return "DEPENDENCY_BLOCKED";
        if (semantic != null && !"MATCH".equals(semantic)) return semantic;
        var merge = probe.path("merge");
        if (sample.goal() == Phase11QwenScenarios.Goal.SALE) {
            if (merge.path("context").isObject()) {
                var context = merge.path("context");
                if (!context.path("metrics").equals(json.valueToTree(List.of(sample.metric())))) return "METRIC_RECOGNITION";
                if (!intervalMatches(context.path("interval"), sample.interval())) return "TIME_UNDERSTANDING";
            }
            if (sample.previous() != null && "TURN".equals(sample.action()) && probe.path("source").isNull()) return "HISTORY_SOURCE";
            if (probe.path("supported_turn_surface").isBoolean() && !probe.path("supported_turn_surface").asBoolean()) return "FROZEN_EXPRESSION_GUARD";
        }
        if (Set.of("REJECT", "INDEPENDENT").contains(merge.path("outcome").asString(""))) return "SEMANTIC_REJECTION";
        if (probe.path("calls").isEmpty()) return "INFRASTRUCTURE";
        return "BUSINESS_CHAIN";
    }

    private JsonNode stage3Event(String body, String event) {
        var lines = body.lines().toList();
        int index = lines.indexOf("event: " + event);
        return index >= 0 && index + 1 < lines.size() && lines.get(index + 1).startsWith("data: ")
                ? json.readTree(lines.get(index + 1).substring(6)) : json.createObjectNode();
    }

    /** 单轮最多 Provider 请求数；由当前受控调用路径决定，不是估算。 */
    static int maxProviderRequests(String scope, Phase11QwenScenarios.Case sample) {
        if ("ABANDON".equals(sample.action())) return 0;
        if ("A1Semantic".equals(scope)) return 2; // Worker 的评估 Provider 在进入 AGENT 前停止。
        return switch (sample.goal()) {
            case SALE -> 4;        // INTERPRET + REVIEW + 工具调用 + 最终答复
            case CLARIFY, SAFE -> 2; // INTERPRET + REVIEW，不进入 Agent
            case CLOSE -> 0;       // CLOSE 由 ABANDON 承担，模型调用前返回
        };
    }

    /** 额度耗尽时不再启动任何 Turn，包括零 Provider 请求的 CLOSE/ABANDON。 */
    static boolean canStartTurn(int requests, int requestLimit, int maxRequests) {
        return requests < requestLimit && requests + maxRequests <= requestLimit;
    }

    enum TurnAdmission { RUN, STOPPED, DEPENDENCY_BLOCKED, REQUEST_CAP }

    static TurnAdmission admission(boolean stop, boolean dependencyBlocked, boolean missingClarification,
                                   int requests, int requestLimit, int maxRequests) {
        if (stop) return TurnAdmission.STOPPED;
        if (dependencyBlocked || missingClarification) return TurnAdmission.DEPENDENCY_BLOCKED;
        return canStartTurn(requests, requestLimit, maxRequests)
                ? TurnAdmission.RUN : TurnAdmission.REQUEST_CAP;
    }

    static boolean dependencyBlocked(String previous, JsonNode prior) {
        return previous != null && (prior == null || !"PASS".equals(prior.path("business_verdict").asString()));
    }

    private static void mark(ObjectNode row, String verdict, String category) {
        row.put("verdict", verdict).put("business_verdict", verdict).put("category", category);
    }

    static String stage3StopReason(JsonNode row, int requests, int requestLimit) {
        if (!"PASS".equals(row.path("verdict").asString())) return row.path("category").asString("MISSING_VERDICT");
        return requests >= requestLimit ? "BATCH_REQUEST_CAP" : null;
    }

    static void markStage3Skipped(ObjectNode row, TurnAdmission gate, String stopReason, String stoppedAfter) {
        mark(row, "NOT_RUN", switch (gate) {
            case STOPPED -> "BATCH_STOPPED";
            case DEPENDENCY_BLOCKED -> "DEPENDENCY_BLOCKED";
            case REQUEST_CAP -> "BATCH_REQUEST_CAP";
            case RUN -> throw new IllegalStateException("Unreachable turn admission");
        });
        if (gate == TurnAdmission.STOPPED) {
            row.put("batch_stop_reason", stopReason).put("batch_stopped_after", stoppedAfter);
        }
    }

    private JsonNode stage3Control(String command) throws IOException, InterruptedException {
        send(command);
        try {
            String received = readPeer();
            if (received == null) throw new IOException("Stage 3 control pipe closed");
            var response = json.readTree(received);
            if (!StandardCharsets.UTF_8.newEncoder().canEncode(json.writeValueAsString(response))) {
                throw new CharacterCodingException();
            }
            return response;
        } catch (ExecutionException | TimeoutException | JacksonException failure) {
            throw new IOException("Stage 3 control response unavailable", failure);
        }
    }

    static void appendStage3Row(BufferedWriter report, tools.jackson.databind.json.JsonMapper json, ObjectNode row) throws IOException {
        String line = json.writeValueAsString(row);
        if (!StandardCharsets.UTF_8.newEncoder().canEncode(line)) throw new CharacterCodingException();
        report.write(line);
        report.newLine();
        report.flush();
    }

    private void writeStage3(String file, JsonNode report) throws IOException {
        Files.writeString(stage3Report(file), json.writeValueAsString(report) + "\n", StandardCharsets.UTF_8, StandardOpenOption.CREATE_NEW);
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
        assertThat(stages.get(0).path("candidate").isObject()).isTrue();
        assertThat(stages.get(1).path("review").path("verdict").asString()).isEqualTo("CONFLICT");
        assertThat(stages.get(1).path("review").path("fields").path(0).asString()).isEqualTo("time");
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

    record Turn(Long executionId, String body, int httpStatus) {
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

    private Turn turn(Map<String, ?> fields, long scope) throws Exception {
        String key = key();
        var response = http.send(request(fields, scope, session.token(), key), HttpResponse.BodyHandlers.ofString());
        return new Turn(findExecution(scope, key), response.body(), response.statusCode());
    }

    private HttpRequest request(String question, String key) {
        return request(Map.of("action", "TURN", "content", question), conversation, session.token(), key);
    }

    private HttpRequest request(Map<String, ?> fields, long scope, String token, String key) {
        var body = new HashMap<String, Object>(fields);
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
            if (liveStage3()) {
                try (var keys = redis.scan(org.springframework.data.redis.core.ScanOptions.scanOptions()
                        .match(PREFIX + "*").count(100).build())) {
                    assertThat(keys.hasNext()).isFalse();
                }
                writeStage3("cleanup.json", json.valueToTree(Map.of("mysql_before", baseline, "mysql_after", after,
                        "redis_db", 15, "redis_keys_before", baselineKeys, "redis_keys_after", redisAfter,
                        "redis_namespace_empty", true)));
            }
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
            if (!liveStage3()) control("normal");
        } catch (Exception failure) {
            throw new IllegalStateException("Python J01 fixture could not be initialized", failure);
        }
    }

    private static String readPeer() throws ExecutionException, TimeoutException, InterruptedException {
        return CompletableFuture.supplyAsync(() -> {
            try { return output.readLine(); }
            catch (IOException failure) { throw new java.io.UncheckedIOException(failure); }
        }).get(12, TimeUnit.SECONDS);
    }

    @AfterAll static void close() throws Exception {
        boolean timedOut = false;
        Integer exitCode = null;
        String closed = null;
        try {
            if (input != null) input.close();
            if (peer != null) {
                if (!peer.waitFor(10, TimeUnit.SECONDS)) {
                    timedOut = true;
                    peer.destroyForcibly();
                    peer.waitFor(5, TimeUnit.SECONDS);
                }
                try (var report = output) {
                    if (!peer.isAlive()) {
                        exitCode = peer.exitValue();
                        if (ready) closed = report.readLine();
                    }
                }
                assertThat(timedOut).as("Python J01 closure timed out").isFalse();
                assertThat(exitCode).isZero();
                if (ready) {
                    assertThat(closed).matches("closed [0-9]+ 0 0 0");
                    System.out.printf("Phase 11 history Python %s%n", closed);
                }
            }
        } finally {
            try {
                if (liveStage3() && System.getenv("SHOPPILOT_PHASE11_STAGE3_REPORT_DIR") != null) {
                    var reportJson = tools.jackson.databind.json.JsonMapper.builder().build();
                    var evidence = stage3ShutdownEvidence(reportJson, System.getenv("SHOPPILOT_PHASE11_STAGE3_BATCH_ID"),
                            System.getenv("SHOPPILOT_PHASE11_STAGE3_RUN_ID"), exitCode, timedOut, closed);
                    Files.writeString(stage3Report("python-shutdown.json"), reportJson.writeValueAsString(evidence) + "\n",
                            StandardCharsets.UTF_8, StandardOpenOption.CREATE_NEW);
                }
            } finally {
                if (isolation != null) isolation.close();
            }
        }
    }

    static ObjectNode stage3ShutdownEvidence(tools.jackson.databind.json.JsonMapper json, String batch, String run,
                                              Integer exit, boolean timedOut, String closed) {
        var evidence = json.createObjectNode().put("batch_id", batch).put("run_id", run)
                .put("exit_code", exit).put("timed_out", timedOut);
        var counts = java.util.regex.Pattern.compile("closed ([0-9]{1,9}) ([0-9]{1,9}) ([0-9]{1,9}) ([0-9]{1,9})")
                .matcher(closed == null ? "" : closed);
        boolean received = counts.matches();
        var fields = List.of("provider_requests", "active_slots", "pending_tasks", "unconfirmed_resources");
        for (int index = 0; index < fields.size(); index++) {
            if (received) evidence.put(fields.get(index), Integer.parseInt(counts.group(index + 1)));
            else evidence.putNull(fields.get(index));
        }
        return evidence.put("closure_confirmed", received && !timedOut && Integer.valueOf(0).equals(exit)
                && fields.subList(1, fields.size()).stream().allMatch(field -> evidence.path(field).asInt() == 0));
    }

    private static void send(String value) { input.println(value); }
    private String origin() { return "http://127.0.0.1:" + port; }
    private static String key() { return UUID.randomUUID().toString(); }

    @TestConfiguration(proxyBeanMethods = false)
    static class Observations {
        @Bean DispatchTrace dispatchTrace(Phase11ContextV2HttpIT.TestClock clock) { return new DispatchTrace(clock); }
    }

    record Wire(String path, String request, String attempt, byte[] grantDigest, int status, long elapsedMs) { }

    static final class DispatchTrace extends OncePerRequestFilter {
        private final Phase11ContextV2HttpIT.TestClock clock;
        final AtomicReference<Instant> nextP01Time = new AtomicReference<>();
        final AtomicReference<java.util.function.Consumer<String>> captureNextP01Grant = new AtomicReference<>();
        final ConcurrentLinkedQueue<Wire> requests = new ConcurrentLinkedQueue<>();

        DispatchTrace(Phase11ContextV2HttpIT.TestClock clock) { this.clock = clock; }

        @Override protected void doFilterInternal(HttpServletRequest request, HttpServletResponse response, FilterChain chain)
                throws ServletException, IOException {
            var path = request.getRequestURI();
            long started = System.nanoTime();
            if (P01.equals(path)) {
                var next = nextP01Time.getAndSet(null);
                if (next != null) clock.now.set(next);
                var capture = captureNextP01Grant.getAndSet(null);
                if (capture != null) capture.accept(request.getHeader("X-Execution-Grant"));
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
                        digest, response.getStatus(), TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - started)));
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
