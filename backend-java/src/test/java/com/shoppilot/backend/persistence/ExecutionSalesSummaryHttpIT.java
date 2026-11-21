package com.shoppilot.backend.persistence;

import com.shoppilot.backend.service.AgentExecutionService.StartResult;
import com.shoppilot.backend.service.ExecutionGrantService;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.web.server.LocalServerPort;
import org.springframework.test.annotation.DirtiesContext;
import org.springframework.test.context.ContextConfiguration;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.node.ObjectNode;

import java.math.BigDecimal;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.time.Instant;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;

@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT, properties = "server.address=127.0.0.1")
@ContextConfiguration(initializers = AuthP01HttpIT.ApprovedTarget.class)
@DirtiesContext(classMode = DirtiesContext.ClassMode.AFTER_CLASS)
class ExecutionSalesSummaryHttpIT extends ExecutionFixture {
    private static final String PATH = "/internal/v1/tools/sales-summary";
    private static final String START = "2026-11-01T16:00:00.000Z";
    private static final String END = "2026-11-03T16:00:00.000Z";
    private static final String BODY = """
            {"tool_call_id":"sales-1","start_time":"2026-11-01T16:00:00.000Z",
             "end_time":"2026-11-03T16:00:00.000Z","time_zone":"Asia/Shanghai"}
            """;

    @LocalServerPort int port;
    @Value("${execution.service.incoming-key}") String incoming;
    @Value("${execution.service.outgoing-key}") String outgoing;
    private final HttpClient http = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(2)).build();
    private final Map<Long, Long> ownedOrders = new LinkedHashMap<>();

    @Override @BeforeEach
    void fixtures() {
        verifyIsolation();
        super.fixtures();
        System.out.printf("P02 preflight MySQL=shop_pilot_auth_test UTC=+00:00 V002=present tables=%s RedisDB15=%d%n",
                baseline, baselineKeys);
    }

    @Override @AfterEach
    void cleanup() {
        try {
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
            System.out.printf("P02 postflight MySQL=shop_pilot_auth_test UTC=+00:00 V002=present tables=%s RedisDB15=%d%n",
                    after, afterKeys);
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
        var zero = ok(run);
        assertTotals(zero, "0.00", "1", true);
        assertThat(zero.get("daily").get(0).get("paid_order_count").asString()).isEqualTo("1");
        assertThat(zero).isEqualTo(v09(session.token()));
    }

    @Test
    void realHttpRejectsUnauthorizedDirectionAndForgedFields() throws Exception {
        var run = start("p02-denied", "销售统计");
        String trace = run.execution().getRequestId();
        rejected(send(run, outgoing, trace, BODY), 401, "SERVICE_AUTH_FAILED");
        rejected(send(run, incoming, UUID.randomUUID().toString(), BODY), 403, "EXECUTION_SCOPE_DENIED");
        rejected(send(run, incoming, trace, "{\"merchant_id\":\"999\"," + BODY.substring(1)), 400, "PARAM_INVALID");
    }

    @ParameterizedTest
    @ValueSource(strings = {"revoked", "expired", "logout", "deadline", "terminal"})
    void realGrantAndDatabaseStateAreRevalidatedOnEveryCall(String condition) throws Exception {
        var run = start("p02-state", "销售统计");
        long id = run.execution().getId();
        assertTotals(ok(run), "0.00", "0", false);
        switch (condition) {
            case "revoked" -> grants.revoke(merchant, user, conversation, id);
            case "expired" -> assertThat(redis.expireAt(grantKey(run), Instant.now().minusSeconds(1))).isTrue();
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
        assertThat(jdbc.queryForObject("SELECT CURRENT_USER()", String.class)).startsWith("shop_pilot_auth_test@");
        assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM information_schema.TABLES WHERE TABLE_SCHEMA=DATABASE() AND TABLE_TYPE='BASE TABLE'",
                Integer.class)).isEqualTo(10);
        assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM information_schema.COLUMNS WHERE TABLE_SCHEMA=DATABASE()",
                Integer.class)).isEqualTo(123);
        assertThat(executionMapper.sourceColumnPresent()).isEqualTo(1);
        try (var connection = redis.getConnectionFactory().getConnection()) {
            assertThat((String) connection.execute("CLIENT", "INFO".getBytes(StandardCharsets.US_ASCII)))
                    .containsPattern("(?:^| )db=15(?: |$)");
        }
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
        var response = send(run, incoming, run.execution().getRequestId(), BODY);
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
        var request = HttpRequest.newBuilder(uri(PATH)).timeout(Duration.ofSeconds(10))
                .header("Content-Type", "application/json").header("Accept", "application/json")
                .header("X-Service-Key", key).header("X-Execution-Grant", run.grant().raw())
                .header("X-Request-ID", requestId).POST(HttpRequest.BodyPublishers.ofString(body));
        return http.send(request.build(), HttpResponse.BodyHandlers.ofString());
    }

    private URI uri(String path) {
        return URI.create("http://127.0.0.1:" + port + path);
    }

    private static String grantKey(StartResult run) {
        return PREFIX + "grant:" + ExecutionGrantService.digest(run.grant().raw());
    }
}
