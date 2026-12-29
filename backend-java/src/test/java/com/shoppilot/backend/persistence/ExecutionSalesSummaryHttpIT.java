package com.shoppilot.backend.persistence;

import com.shoppilot.backend.service.AgentExecutionService.StartResult;
import com.shoppilot.backend.service.AnalyticsService;
import com.shoppilot.backend.service.ExecutionGrantService;
import org.apache.ibatis.executor.Executor;
import org.apache.ibatis.mapping.MappedStatement;
import org.apache.ibatis.plugin.Interceptor;
import org.apache.ibatis.plugin.Intercepts;
import org.apache.ibatis.plugin.Invocation;
import org.apache.ibatis.plugin.Signature;
import org.apache.ibatis.session.ResultHandler;
import org.apache.ibatis.session.RowBounds;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIf;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.context.TestConfiguration;
import org.springframework.boot.test.web.server.LocalServerPort;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Import;
import org.springframework.dao.DuplicateKeyException;
import org.springframework.test.annotation.DirtiesContext;
import org.springframework.test.context.ContextConfiguration;
import org.springframework.test.context.bean.override.mockito.MockitoSpyBean;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.node.ObjectNode;

import java.math.BigDecimal;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.sql.SQLException;
import java.time.Duration;
import java.time.Instant;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.ConcurrentLinkedQueue;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.CyclicBarrier;
import java.util.concurrent.TimeUnit;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;

@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT,
        properties = {"server.address=127.0.0.1", "execution.agent.runtime.enabled=false"})
@ContextConfiguration(initializers = AuthP01HttpIT.ApprovedTarget.class)
@Import(ExecutionSalesSummaryHttpIT.ReceiptClaimTestConfig.class)
@DirtiesContext(classMode = DirtiesContext.ClassMode.AFTER_CLASS)
class ExecutionSalesSummaryHttpIT extends ExecutionFixture {
    private static final String PATH = "/internal/v1/tools/sales-summary";
    private static final String START = "2026-11-01T16:00:00.000Z";
    private static final String END = "2026-11-03T16:00:00.000Z";
    private static final String PHASE08_LIVE = "SHOPPILOT_PHASE08_ALLOW_LIVE";
    private static final String PHASE08_SELECTION = "ExecutionSalesSummaryHttpIT#phase08LiveManual";
    private static final String BODY = """
            {"tool_call_id":"sales-1","start_time":"2026-11-01T16:00:00.000Z",
             "end_time":"2026-11-03T16:00:00.000Z","time_zone":"Asia/Shanghai"}
            """;

    @LocalServerPort int port;
    @Value("${execution.service.incoming-key}") String incoming;
    @Value("${execution.service.outgoing-key}") String outgoing;
    @Value("${execution.agent.runtime.enabled}") boolean runtimeEnabled;
    @Value("${execution.recovery.enabled}") boolean recoveryEnabled;
    @MockitoSpyBean AnalyticsService analytics;
    @Autowired ReceiptClaimBarrier receiptClaimBarrier;
    private final HttpClient http = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(2)).build();
    private final Map<Long, Long> ownedOrders = new LinkedHashMap<>();
    private boolean phase08CleanupConfirmed = true;

    @Override @BeforeEach
    void fixtures() {
        assertThat(runtimeEnabled || recoveryEnabled).isFalse();
        verifyIsolation();
        super.fixtures();
        System.out.printf("P02 preflight MySQL=shop_pilot_rc_test UTC=+00:00 V004=tables tables=%s RedisDB15=%d%n",
                baseline, baselineKeys);
    }

    @Override @AfterEach
    void cleanup() {
        if (!phase08CleanupConfirmed) {
            throw new AssertionError("Phase 08 子进程资源未确认关闭，保留本轮夹具，执行=" + ownedExecutions.keySet()
                    + "，订单=" + ownedOrders.keySet() + "，Redis 命名空间=" + PREFIX);
        }
        try {
            if (baseline != null && resources.canClean("P02 receipt fixtures")
                    && resources.attempt("确认 P02 回执清理目标", this::verifyIsolation)) {
                for (long id : ownedConversations) cleanReceipts(merchant, user, id);
                for (var actor : ownedActors) {
                    if (actor.conversationId > 0) cleanReceipts(actor.merchantId, actor.userId, actor.conversationId);
                }
            }
            if (!ownedOrders.isEmpty() && resources.attempt("确认 P02 订单清理目标", () -> verifyDatabaseTarget(dataSource, jdbc))) {
                ownedOrders.forEach((id, owner) -> resources.attempt("清理本轮 P02 订单", () ->
                        assertThat(jdbc.update("DELETE FROM orders WHERE id=? AND merchant_id=?", id, owner)).isEqualTo(1)));
            }
        } finally {
            super.cleanup();
        }
        if (baseline != null) {
            verifyIsolation();
            var after = counts();
            var afterKeys = redisSize();
            assertThat(after).isEqualTo(baseline);
            assertThat(afterKeys).isEqualTo(baselineKeys);
            System.out.printf("P02 postflight MySQL=shop_pilot_rc_test UTC=+00:00 V004=tables tables=%s RedisDB15=%d%n",
                    after, afterKeys);
        }
    }

    @Test
    void phase08WorkerWithFixtureModel() throws Exception {
        runPhase08(false);
    }

    @Test
    @EnabledIf("explicitPhase08Live")
    void phase08LiveManual() throws Exception {
        assertThat(System.getenv("LLM_API_KEY") != null && !System.getenv("LLM_API_KEY").isBlank())
                .as("必须通过受控环境注入 LLM_API_KEY").isTrue();
        runPhase08(true);
    }

    static boolean explicitPhase08Live() {
        return PHASE08_SELECTION.equals(System.getProperty("it.test"))
                && "1".equals(System.getenv(PHASE08_LIVE))
                && System.getenv("CI") == null;
    }

    private void runPhase08(boolean live) throws Exception {
        var other = createActor(true);
        order(merchant, START, "12.50");
        order(merchant, END, "99.00");
        order(other.merchantId, START, "91.00");
        var owner = start("phase08-agent", "请统计 2026 年 11 月 2 日至 3 日的销售额。");
        assertThat(owner.execution().getStatus()).isEqualTo("RUNNING");
        assertThat(redis.hasKey(grantKey(owner))).isTrue();
        var report = invokePhase08(owner, live);
        assertThat(report.path("mode").asString()).isEqualTo(live ? "live" : "fixture");
        assertThat(report.path("p01_verified").asBoolean()).isTrue();
        for (var expected : Map.of("p01", 1, "qwen", 2, "p02", 1).entrySet()) {
            assertThat(report.path("counts").path(expected.getKey()).asInt(-1)).isEqualTo(expected.getValue());
        }
        assertThat(report.path("tool").asString()).isEqualTo("get_sales_summary");
        assertThat(report.path("usage").size()).isEqualTo(2);
        var sales = report.path("sales");
        assertTotals(sales, "12.50", "1", true);
        assertThat(sales.path("interval").path("start_time").asString()).isEqualTo(START);
        assertThat(sales.path("interval").path("end_time").asString()).isEqualTo(END);
        assertThat(sales.path("interval").path("time_zone").asString()).isEqualTo("Asia/Shanghai");
        assertThat(sales.path("interval").path("boundary").asString()).isEqualTo("[start,end)");
        assertThat(report.path("answer").asString()).contains(START, END, "12.50 CNY", "支付订单 1 笔", "PAID_AT_GROSS");
        System.out.printf("Phase08 mode=%s counts=%s usage=%s registry=%s child_exit=0 answer=%s%n", report.path("mode").asString(),
                report.path("counts"), report.path("usage"), report.path("registry"), report.path("answer").asString());
    }

    private JsonNode invokePhase08(StartResult owner, boolean live) throws Exception {
        Path root = Path.of("../agent-python").toRealPath();
        var args = new java.util.ArrayList<>(List.of(
                root.resolve(".venv/Scripts/python.exe").toString(), "-B", "tests/phase08_agent_runner.py"));
        if (live) args.add("--live");
        var builder = new ProcessBuilder(args).directory(root.toFile()).redirectError(ProcessBuilder.Redirect.DISCARD);
        var childEnv = builder.environment();
        childEnv.clear();
        for (String name : List.of("PATH", "SystemRoot", "WINDIR", "TEMP", "TMP")) {
            var value = System.getenv(name);
            if (value != null) childEnv.put(name, value);
        }
        childEnv.put("PYTHONPATH", root.toString());
        childEnv.put("JAVA_INTERNAL_BASE_URL", uri("").toString());
        childEnv.put("PYTHON_TO_JAVA_SERVICE_KEY", incoming);
        childEnv.put("JAVA_TO_PYTHON_SERVICE_KEY", outgoing);
        if (live) {
            for (String name : List.of(PHASE08_LIVE, "LLM_API_KEY", "LLM_PROVIDER", "LLM_MODEL", "LLM_BASE_URL",
                    "LLM_ENABLE_THINKING", "LLM_MAX_OUTPUT_TOKENS")) {
                var value = System.getenv(name);
                if (value != null) childEnv.put(name, value);
            }
        }
        var process = builder.start();
        phase08CleanupConfirmed = false;
        try {
            try (var input = process.getOutputStream()) {
                input.write(json.writeValueAsBytes(Map.of(
                        "grant", owner.grant().raw(), "execution_id", owner.execution().getId().toString(),
                        "conversation_id", owner.execution().getConversationId().toString(),
                        "request_id", owner.execution().getRequestId())));
            }
            assertThat(process.waitFor(195, TimeUnit.SECONDS)).as("Phase 08 子进程在期限内退出").isTrue();
            byte[] bytes = process.getInputStream().readNBytes(8193);
            assertThat(bytes.length).isBetween(1, 8192);
            String output = new String(bytes, StandardCharsets.UTF_8);
            var credential = live ? System.getenv("LLM_API_KEY") : "";
            boolean leaked = List.of(owner.grant().raw(), incoming, outgoing, session.token(), credential).stream()
                    .anyMatch(secret -> !secret.isEmpty() && output.contains(secret));
            assertThat(leaked).as("子进程报告不含凭据").isFalse();
            JsonNode report;
            try { report = json.readTree(output); }
            catch (RuntimeException invalid) { throw new AssertionError("Phase 08 子进程报告无效"); }
            String modelCleanup = report.path("model_cleanup").asString();
            phase08CleanupConfirmed = report.path("java_client_closed").asBoolean()
                    && ("closed".equals(modelCleanup) || "not_started".equals(modelCleanup))
                    && report.path("registry").path("pending_tasks").asInt(-1) == 0
                    && report.path("registry").path("active_slots").asInt(-1) == 0
                    && report.path("registry").path("unconfirmed_resources").asInt(-1) == 0;
            assertThat(phase08CleanupConfirmed).as("Phase 08 子进程资源确认关闭").isTrue();
            assertThat(process.exitValue()).as("Phase 08 子进程退出码").isZero();
            assertThat(report.has("error")).isFalse();
            return report;
        } finally {
            if (process.isAlive()) {
                process.destroyForcibly();
                process.waitFor(5, TimeUnit.SECONDS);
            }
            process.getInputStream().close();
            process.getErrorStream().close();
        }
    }

    @Test
    void realHttpUsesOnlyGrantTenantAndMatchesV09Data() throws Exception {
        var owner = start("p02-owner", "销售统计");
        var other = createActor(true);
        var foreign = other.start("p02-foreign", "另一商家的销售统计");
        order(merchant, START, "12.50");
        order(merchant, END, "99.00");
        order(other.merchantId, START, "91.00");
        var response = send(owner, incoming, owner.execution().getRequestId(), BODY);
        assertThat(response.statusCode()).isEqualTo(200);
        assertThat(response.headers().firstValue("X-Request-ID")).contains(owner.execution().getRequestId());
        var envelope = json.readTree(response.body());
        assertThat(envelope.get("requestId").asString()).isEqualTo(owner.execution().getRequestId());
        assertThat(envelope.get("code").asString()).isEqualTo("OK");
        var data = envelope.get("data");
        assertTotals(data, "12.50", "1", true);
        assertThat(data.get("interval").get("start_time").asString()).isEqualTo(START);
        assertThat(data.get("interval").get("end_time").asString()).isEqualTo(END);
        assertThat(data.get("daily").get(0).get("business_date").asString()).isEqualTo("2026-11-02");
        assertThat(data.get("daily").get(1).get("paid_order_count").asString()).isEqualTo("0");
        assertThat(data).isEqualTo(v09(session.token()));
        assertTotals(ok(foreign), "91.00", "1", true);
        rejected(send(owner, incoming, foreign.execution().getRequestId(), BODY), 403, "EXECUTION_SCOPE_DENIED");
    }

    @Test
    void realEmptyResultsDifferFromARealZeroAmountPayment() throws Exception {
        var run = start("p02-zero", "支付金额");
        var empty = ok(run);
        assertTotals(empty, "0.00", "0", false);
        assertThat(empty.get("daily").size()).isEqualTo(2);
        assertThat(empty).isEqualTo(v09(session.token()));
        order(merchant, START, "0.00");
        assertThat(ok(run)).isEqualTo(empty);
        var zero = ok(run, BODY.replace("sales-1", "sales-2"));
        assertTotals(zero, "0.00", "1", true);
        assertThat(zero.get("daily").get(0).get("paid_order_count").asString()).isEqualTo("1");
        assertThat(zero).isEqualTo(v09(session.token()));
    }

    @Test
    void sameIdIsClaimedOnceWhileAnotherHttpRequestWaitsForTheQuery() throws Exception {
        var run = start("p02-duplicate", "销售统计");
        order(merchant, START, "12.50");
        var querying = new CountDownLatch(1);
        var release = new CountDownLatch(1);
        doAnswer(call -> {
            querying.countDown();
            assertThat(release.await(8, TimeUnit.SECONDS)).isTrue();
            return call.callRealMethod();
        }).when(analytics).salesSummary(eq(merchant), any());
        var pool = resources.pool(2);
        var first = pool.submit(() -> ok(run));
        try {
            assertThat(querying.await(5, TimeUnit.SECONDS)).isTrue();
            long id = run.execution().getId();
            assertThat(receiptStates(id)).containsExactly("PENDING");
            var duplicate = pool.submit(() -> send(run, incoming, run.execution().getRequestId(), BODY));
            rejected(duplicate.get(5, TimeUnit.SECONDS), 503, "DATA_SERVICE_UNAVAILABLE");
            rejected(send(run, incoming, run.execution().getRequestId(), BODY.replace(END, "2026-11-04T16:00:00.000Z")),
                    400, "PARAM_INVALID");
            release.countDown();
            var data = first.get(5, TimeUnit.SECONDS);
            assertTotals(data, "12.50", "1", true);
            order(merchant, START, "10.00");
            assertThat(ok(run)).isEqualTo(data);
            assertThat(receiptStates(id)).containsExactly("SUCCEEDED");
            assertThat(json.readTree(jdbc.queryForObject(
                    "SELECT tool_result FROM agent_tool_receipt WHERE execution_id=?", String.class, id))).isEqualTo(data);
            verify(analytics, times(1)).salesSummary(eq(merchant), any());
        } finally {
            release.countDown();
        }
    }

    @Test
    void differentIdsCanQueryConcurrentlyWithContinuousSequencesAndBoundedCount() throws Exception {
        var run = start("p02-sequence", "销售统计");
        long id = run.execution().getId();
        var querying = new CountDownLatch(2);
        var release = new CountDownLatch(1);
        doAnswer(call -> {
            querying.countDown();
            assertThat(release.await(8, TimeUnit.SECONDS)).isTrue();
            return call.callRealMethod();
        }).when(analytics).salesSummary(eq(merchant), any());
        var pool = resources.pool(2);
        var first = pool.submit(() -> ok(run));
        var second = pool.submit(() -> ok(run, BODY.replace("sales-1", "sales-2")));
        try {
            assertThat(querying.await(5, TimeUnit.SECONDS)).isTrue();
            assertThat(receiptStates(id)).containsExactly("PENDING", "PENDING");
            release.countDown();
            assertThat(first.get(5, TimeUnit.SECONDS)).isEqualTo(second.get(5, TimeUnit.SECONDS));
            for (int i = 3; i <= 5; i++) ok(run, BODY.replace("sales-1", "sales-" + i));
            rejected(send(run, incoming, run.execution().getRequestId(), BODY.replace("sales-1", "sales-6")),
                    400, "PARAM_INVALID");
            assertThat(jdbc.queryForList("SELECT tool_seq FROM agent_tool_receipt WHERE execution_id=? ORDER BY tool_seq",
                    Integer.class, id)).containsExactly(1, 2, 3, 4, 5);
            verify(analytics, times(5)).salesSummary(eq(merchant), any());
            assertThatThrownBy(() -> jdbc.update("""
                    INSERT INTO agent_tool_receipt
                        (execution_id, tool_call_id, tool_seq, tool_name, tool_arguments, tool_status, created_at)
                    SELECT execution_id, tool_call_id, tool_seq, tool_name, tool_arguments, 'PENDING', created_at
                    FROM agent_tool_receipt WHERE execution_id=? AND tool_seq=1
                    """, id)).isInstanceOf(DuplicateKeyException.class);
        } finally {
            release.countDown();
        }
    }

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void independentExecutionsClaimTogetherWithoutGapDeadlock(boolean withHistory) throws Exception {
        assertThat(baseline.get("agent_tool_receipt")).as("并发测试需要空回执基线").isZero();
        if (withHistory) {
            var history = createActor(true).start("p02-history", "销售统计");
            ok(history);
        }
        var first = start("p02-first", "销售统计");
        var other = createActor(true);
        var second = other.start("p02-second", "销售统计");
        long firstId = first.execution().getId();
        long secondId = second.execution().getId();
        var existing = jdbc.queryForList("SELECT execution_id FROM agent_tool_receipt", Long.class);
        assertThat(existing).hasSize(withHistory ? 1 : 0)
                .allSatisfy(id -> assertThat(id).isLessThan(Math.min(firstId, secondId)));
        order(merchant, START, "12.50");
        order(other.merchantId, START, "91.00");

        var claim = new ReceiptClaimBarrier.Claim(Set.of(firstId, secondId));
        receiptClaimBarrier.claim = claim;
        var pool = resources.pool(2);
        try {
            var left = pool.submit(() -> send(first, incoming, first.execution().getRequestId(),
                    BODY.replace("sales-1", "parallel-first")));
            var right = pool.submit(() -> send(second, incoming, second.execution().getRequestId(),
                    BODY.replace("sales-1", "parallel-second")));
            var leftResponse = left.get(10, TimeUnit.SECONDS);
            var rightResponse = right.get(10, TimeUnit.SECONDS);

            assertThat(claim.misses).containsExactlyInAnyOrder(firstId, secondId);
            System.out.printf("P02 concurrent claims history=%s misses=%d HTTP=%d,%d insert errors=%s%n",
                    withHistory, claim.misses.size(), leftResponse.statusCode(), rightResponse.statusCode(),
                    claim.insertErrors);
            assertThat(claim.insertErrors).isEmpty();
            assertThat(List.of(leftResponse.statusCode(), rightResponse.statusCode())).containsExactly(200, 200);
            var leftData = json.readTree(leftResponse.body()).path("data");
            var rightData = json.readTree(rightResponse.body()).path("data");
            assertTotals(leftData, "12.50", "1", true);
            assertTotals(rightData, "91.00", "1", true);
            assertSingleReceipt(firstId, "parallel-first", leftData);
            assertSingleReceipt(secondId, "parallel-second", rightData);
            assertThat(counts().get("agent_tool_receipt")).isEqualTo(withHistory ? 3L : 2L);
            verify(analytics, times(1)).salesSummary(eq(merchant), any());
            verify(analytics, times(1)).salesSummary(eq(other.merchantId), any());
        } finally {
            receiptClaimBarrier.claim = null;
        }
    }

    private void assertSingleReceipt(long executionId, String callId, JsonNode data) {
        var receipt = jdbc.queryForMap("""
                SELECT CONVERT(tool_call_id USING utf8mb4) AS call_id, tool_seq, tool_status, tool_result
                FROM agent_tool_receipt WHERE execution_id=?
                """, executionId);
        assertThat(receipt.get("call_id")).isEqualTo(callId);
        assertThat(receipt.get("tool_seq")).isEqualTo(1);
        assertThat(receipt.get("tool_status")).isEqualTo("SUCCEEDED");
        assertThat(json.readTree((String) receipt.get("tool_result"))).isEqualTo(data);
    }

    @TestConfiguration(proxyBeanMethods = false)
    static class ReceiptClaimTestConfig {
        @Bean
        ReceiptClaimBarrier receiptClaimBarrier() {
            return new ReceiptClaimBarrier();
        }
    }

    @Intercepts({
            @Signature(type = Executor.class, method = "query",
                    args = {MappedStatement.class, Object.class, RowBounds.class, ResultHandler.class}),
            @Signature(type = Executor.class, method = "update", args = {MappedStatement.class, Object.class})
    })
    static class ReceiptClaimBarrier implements Interceptor {
        private static final String MAPPER = "com.shoppilot.backend.mapper.AgentToolReceiptMapper.";
        private volatile Claim claim;

        @Override
        public Object intercept(Invocation invocation) throws Throwable {
            var active = claim;
            var statement = (MappedStatement) invocation.getArgs()[0];
            if (active == null || !statement.getId().startsWith(MAPPER)
                    || !(invocation.getArgs()[1] instanceof Map<?, ?> parameters)
                    || !(parameters.get("executionId") instanceof Long executionId)
                    || !active.executions.contains(executionId)) {
                return invocation.proceed();
            }
            String method = statement.getId().substring(MAPPER.length());
            try {
                Object result = invocation.proceed();
                if (("lockCall".equals(method) || "findCallId".equals(method))
                        && result instanceof List<?> rows && rows.isEmpty()) {
                    active.misses.add(executionId);
                    active.afterLookup.await(3, TimeUnit.SECONDS);
                }
                return result;
            } catch (Throwable failure) {
                if ("insertPending".equals(method)) {
                    for (Throwable cause = failure; cause != null; cause = cause.getCause()) {
                        if (cause instanceof SQLException sql) {
                            active.insertErrors.add(sql.getSQLState() + "/" + sql.getErrorCode());
                            break;
                        }
                    }
                }
                throw failure;
            }
        }

        private record Claim(Set<Long> executions, CyclicBarrier afterLookup, ConcurrentLinkedQueue<Long> misses,
                             ConcurrentLinkedQueue<String> insertErrors) {
            Claim(Set<Long> executions) {
                this(executions, new CyclicBarrier(2), new ConcurrentLinkedQueue<>(), new ConcurrentLinkedQueue<>());
            }
        }
    }

    @Test
    void maximumRangePersistsExactUtcArgumentsAndSummary() throws Exception {
        var run = start("p02-max", "全年销售统计");
        String end = "2027-11-02T16:00:00.000Z";
        order(merchant, START, "9999999999.99");
        order(merchant, end, "1.00");
        var data = ok(run, BODY.replace(END, end));
        assertTotals(data, "9999999999.99", "1", true);
        assertThat(data.get("daily").size()).isEqualTo(366);
        var stored = jdbc.queryForMap("""
                SELECT tool_arguments, tool_result, tool_status, duration_ms
                FROM agent_tool_receipt WHERE execution_id=?
                """, run.execution().getId());
        assertThat(stored.get("tool_status")).isEqualTo("SUCCEEDED");
        assertThat((Number) stored.get("duration_ms")).isNotNull();
        assertThat(json.readTree((String) stored.get("tool_arguments")).get("end_time").asString()).isEqualTo(end);
        assertThat(json.readTree((String) stored.get("tool_result"))).isEqualTo(data);
    }

    @Test
    void realHttpRejectsUnauthorizedDirectionAndForgedFields() throws Exception {
        var run = start("p02-denied", "销售统计");
        String trace = run.execution().getRequestId();
        rejected(send(run, outgoing, trace, BODY), 401, "SERVICE_AUTH_FAILED");
        rejected(send(run, incoming, UUID.randomUUID().toString(), BODY), 403, "EXECUTION_SCOPE_DENIED");
        rejected(send(run, incoming, trace, "{\"merchant_id\":\"999\"," + BODY.substring(1)), 400, "PARAM_INVALID");
        assertThat(receiptStates(run.execution().getId())).isEmpty();
    }

    @ParameterizedTest
    @ValueSource(strings = {"revoked", "expired", "logout", "deadline", "terminal"})
    void realGrantAndDatabaseStateAreRevalidatedOnEveryCall(String condition) throws Exception {
        var run = start("p02-state", "销售统计");
        long id = run.execution().getId();
        assertTotals(ok(run), "0.00", "0", false);
        switch (condition) {
            case "revoked" -> grants.revoke(merchant, user, conversation, id);
            case "expired" -> expireOwnedGrant(grantKey(run));
            case "logout" -> sessions.logout(session.token());
            case "deadline" -> expire(id, "CHAT_API");
            case "terminal" -> assertThat(jdbc.update("""
                    UPDATE agent_execution SET status='FAILED', finished_at=started_at
                    WHERE id=? AND merchant_id=? AND user_id=? AND conversation_id=?
                    """, id, merchant, user, conversation)).isEqualTo(1);
            default -> throw new AssertionError(condition);
        }
        rejected(send(run, incoming, run.execution().getRequestId(), BODY), 403, "EXECUTION_GRANT_INVALID");
    }

    @ParameterizedTest
    @ValueSource(strings = {"action", "execution", "conversation"})
    void wrongGrantStateCannotSelectAnotherExecutionOrConversation(String field) throws Exception {
        var run = start("p02-binding", "销售统计");
        String key = grantKey(run);
        String original = redis.opsForValue().get(key);
        assertThat(original).isNotNull();
        var altered = (ObjectNode) json.readTree(original);
        switch (field) {
            case "action" -> altered.putArray("actions").add("context.read").add("products.top.read").add("refunds.read");
            case "execution" -> altered.put("executionId", Long.MAX_VALUE);
            case "conversation" -> altered.put("conversationId", createConversation());
            default -> throw new AssertionError(field);
        }
        var ttl = redis.getExpire(key, java.util.concurrent.TimeUnit.MILLISECONDS);
        assertThat(ttl).isPositive();
        redis.opsForValue().set(key, json.writeValueAsString(altered), Duration.ofMillis(ttl));
        try {
            rejected(send(run, incoming, run.execution().getRequestId(), BODY), 403, "EXECUTION_GRANT_INVALID");
        } finally {
            var remaining = redis.getExpire(key, java.util.concurrent.TimeUnit.MILLISECONDS);
            if (remaining != null && remaining > 0) {
                redis.opsForValue().set(key, original, Duration.ofMillis(remaining));
            }
        }
    }

    private void verifyIsolation() {
        verifyTarget(dataSource, jdbc, redis);
        assertThat(jdbc.queryForObject("SELECT CURRENT_USER()", String.class)).isEqualTo(IntegrationEndpoint.RC_USER + "@127.0.0.1");
        V004SchemaContract.load().verifyBusiness(jdbc, "merchant", "sys_user", "conversation",
                "agent_execution", "chat_message", "agent_tool_receipt", "orders");
        assertThat(executionMapper.sourceColumnPresent()).isEqualTo(1);
        assertThat(jdbc.queryForList("""
                SELECT COLUMN_NAME FROM information_schema.COLUMNS
                WHERE TABLE_SCHEMA=DATABASE() AND TABLE_NAME='agent_tool_receipt'
                """, String.class)).containsExactlyInAnyOrder("id", "execution_id", "tool_call_id", "tool_seq", "tool_name",
                "tool_arguments", "tool_result", "tool_status", "error_code", "created_at", "completed_at", "duration_ms");
        try (var connection = redis.getConnectionFactory().getConnection()) {
            assertThat((String) connection.execute("CLIENT", "INFO".getBytes(StandardCharsets.US_ASCII)))
                    .containsPattern("(?:^| )db=15(?: |$)");
        }
    }

    @Override Map<String, Long> counts() {
        var result = super.counts();
        result.put("agent_tool_receipt", jdbc.queryForObject("SELECT COUNT(*) FROM agent_tool_receipt", Long.class));
        return result;
    }

    private void cleanReceipts(long merchantId, long userId, long conversationId) {
        resources.attempt("清理本轮 P02 回执", () -> jdbc.update("""
                DELETE r FROM agent_tool_receipt r JOIN agent_execution e ON e.id=r.execution_id
                WHERE e.merchant_id=? AND e.user_id=? AND e.conversation_id=?
                """, merchantId, userId, conversationId));
    }

    private List<String> receiptStates(long execution) {
        return jdbc.queryForList("SELECT tool_status FROM agent_tool_receipt WHERE execution_id=? ORDER BY tool_seq",
                String.class, execution);
    }

    private void order(long owner, String at, String amount) {
        var paidAt = utc(Instant.parse(at));
        var money = new BigDecimal(amount);
        long id = insert("""
                INSERT INTO orders (merchant_id, order_no, status, order_amount, paid_amount, ordered_at, paid_at)
                VALUES (?, ?, 'PAID', ?, ?, ?, ?)
                """, owner, "p02-" + UUID.randomUUID(), money, money, paidAt.minusMinutes(1), paidAt);
        ownedOrders.put(id, owner);
    }

    private static void assertTotals(JsonNode result, String amount, String orders, boolean hasData) {
        assertThat(result.get("currency").asString()).isEqualTo("CNY");
        assertThat(result.get("basis").asString()).isEqualTo("PAID_AT_GROSS");
        assertThat(result.get("sales_amount").asString()).isEqualTo(amount);
        assertThat(result.get("paid_order_count").asString()).isEqualTo(orders);
        assertThat(result.get("has_data").asBoolean()).isEqualTo(hasData);
    }

    private void rejected(HttpResponse<String> response, int status, String code) {
        assertThat(response.statusCode()).isEqualTo(status);
        var envelope = json.readTree(response.body());
        assertThat(envelope.get("code").asString()).isEqualTo(code);
        assertThat(envelope.get("data").isNull()).isTrue();
    }

    private JsonNode ok(StartResult run) throws Exception {
        return ok(run, BODY);
    }

    private JsonNode ok(StartResult run, String body) throws Exception {
        var response = send(run, incoming, run.execution().getRequestId(), body);
        assertThat(response.statusCode()).isEqualTo(200);
        return json.readTree(response.body()).get("data");
    }

    private JsonNode v09(String token) throws Exception {
        var request = HttpRequest.newBuilder(uri("/api/v1/analytics/sales-summary?start_time=" + START
                + "&end_time=" + END + "&time_zone=Asia%2FShanghai"))
                .header("Authorization", "Bearer " + token).timeout(Duration.ofSeconds(10)).GET().build();
        var response = http.send(request, HttpResponse.BodyHandlers.ofString());
        assertThat(response.statusCode()).isEqualTo(200);
        return json.readTree(response.body()).get("data");
    }

    private HttpResponse<String> send(StartResult run, String key, String requestId, String body) throws Exception {
        // RC 隧道多次数据库往返，仅限定测试端等待，不改变执行授权期限。
        var request = HttpRequest.newBuilder(uri(PATH)).timeout(Duration.ofSeconds(30))
                .header("Content-Type", "application/json").header("Accept", "application/json")
                .header("X-Service-Key", key).header("X-Execution-Grant", run.grant().raw())
                .header("X-Request-ID", requestId).POST(HttpRequest.BodyPublishers.ofString(body));
        return http.send(request.build(), HttpResponse.BodyHandlers.ofString());
    }

    private URI uri(String path) {
        return URI.create("http://127.0.0.1:" + port + path);
    }

    private void expireOwnedGrant(String key) {
        String value = redis.opsForValue().get(key);
        assertThat(value).isNotBlank();
        assertThat(RedisGrantExpiry.apply(redis, key, value, 1)).isTrue();
        assertThat(redis.getExpire(key, java.util.concurrent.TimeUnit.MILLISECONDS)).isEqualTo(-2L);
        assertThat(redis.hasKey(key)).isFalse();
    }

    @Test void rcExpiredGrant() throws Exception {
        realGrantAndDatabaseStateAreRevalidatedOnEveryCall("expired");
    }

    private static String grantKey(StartResult run) {
        return PREFIX + "grant:" + ExecutionGrantService.digest(run.grant().raw());
    }
}
