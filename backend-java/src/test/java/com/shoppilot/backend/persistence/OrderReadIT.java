package com.shoppilot.backend.persistence;

import com.shoppilot.backend.mapper.OrderMapper;
import com.shoppilot.backend.service.OrderService;
import com.zaxxer.hikari.HikariDataSource;
import org.junit.jupiter.api.*;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.context.TestConfiguration;
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc;
import org.springframework.boot.webmvc.test.autoconfigure.MockMvcPrint;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Import;
import org.springframework.dao.DataAccessResourceFailureException;
import org.springframework.data.redis.connection.lettuce.LettuceConnectionFactory;
import org.springframework.data.redis.RedisConnectionFailureException;
import org.springframework.data.redis.core.ScanOptions;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.data.redis.core.script.RedisScript;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.support.GeneratedKeyHolder;
import org.springframework.security.crypto.password.PasswordEncoder;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.test.context.bean.override.mockito.MockitoSpyBean;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.TransactionDefinition;
import org.springframework.transaction.support.TransactionTemplate;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

import java.math.BigDecimal;
import java.sql.Connection;
import java.sql.SQLException;
import java.sql.Statement;
import java.time.LocalDateTime;
import java.util.*;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.doThrow;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.*;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.*;

@ActiveProfiles("auth-integration")
@SpringBootTest
@AutoConfigureMockMvc(print = MockMvcPrint.NONE)
@Import(OrderReadIT.ProbeConfig.class)
class OrderReadIT {
    private static final String PREFIX = "shop-pilot:test:orders:" + UUID.randomUUID() + ":";
    private static final LocalDateTime START = LocalDateTime.parse("2026-11-08T00:00:00");
    private static final Set<String> TABLES = Set.of("merchant", "sys_user", "product", "orders", "order_item",
            "refund", "conversation", "agent_execution", "chat_message", "knowledge_document");
    private static Map<String, Long> baselineRows;
    private static Long baselineKeys;
    private static String passwordHash;
    @Autowired JdbcTemplate jdbc;
    @Autowired HikariDataSource source;
    @MockitoSpyBean StringRedisTemplate redis;
    @Autowired JsonMapper json;
    @Autowired MockMvc mvc;
    @Autowired OrderQueryProbe probe;
    @Autowired OrderService service;
    @Autowired PlatformTransactionManager transactionManager;
    @MockitoSpyBean OrderMapper orders;
    private final Map<Long, String> merchants = new LinkedHashMap<>();
    private final Map<Long, String> users = new LinkedHashMap<>();
    private final Map<Long, Long> products = new LinkedHashMap<>();
    private final Map<Long, Long> orderIds = new LinkedHashMap<>();
    private final Map<Long, Long> itemIds = new LinkedHashMap<>();
    private final Map<Long, Long> refundIds = new LinkedHashMap<>();
    private final List<Long> aOrders = new ArrayList<>();
    private Long merchantA;
    private Long merchantB;
    private Long productA;
    private Long foreignOrder;
    private String tokenA;
    private String sameMerchantToken;
    private String tokenB;
    private String adminToken;

    @TestConfiguration(proxyBeanMethods = false)
    static class ProbeConfig {
        @Bean OrderQueryProbe orderQueryProbe() { return new OrderQueryProbe(); }
    }

    @DynamicPropertySource
    static void dedicatedEnvironment(DynamicPropertyRegistry registry) {
        registry.add("spring.datasource.url", () -> "jdbc:mysql://192.168.82.100:3306/shop_pilot_auth_test"
                + "?connectionTimeZone=UTC&forceConnectionTimeZoneToSession=true&connectTimeout=5000");
        registry.add("spring.datasource.username", () -> "shop_pilot_auth_test");
        registry.add("spring.data.redis.host", () -> "192.168.82.100");
        registry.add("spring.data.redis.port", () -> 6379);
        registry.add("spring.data.redis.database", () -> 15);
        registry.add("auth.redis-key-prefix", () -> PREFIX);
    }

    @BeforeAll
    static void verifyEnvironment(@Autowired HikariDataSource source, @Autowired JdbcTemplate jdbc,
                                  @Autowired StringRedisTemplate redis, @Autowired PasswordEncoder passwords) {
        assertThat(source.getJdbcUrl()).startsWith("jdbc:mysql://192.168.82.100:3306/shop_pilot_auth_test?");
        assertThat(source.getUsername()).isEqualTo("shop_pilot_auth_test");
        var factory = (LettuceConnectionFactory) redis.getConnectionFactory();
        assertThat(factory.getHostName()).isEqualTo("192.168.82.100");
        assertThat(factory.getPort()).isEqualTo(6379);
        assertThat(factory.getDatabase()).isEqualTo(15);
        assertThat(jdbc.queryForObject("SELECT DATABASE()", String.class)).isEqualTo("shop_pilot_auth_test");
        assertThat(jdbc.queryForObject("SELECT @@session.time_zone", String.class)).isEqualTo("+00:00");
        assertThat(jdbc.queryForList(LegacySchema.BASE_TABLES, String.class)).containsExactlyInAnyOrderElementsOf(TABLES);
        baselineRows = rowCounts(jdbc);
        baselineKeys = keyCount(redis);
        passwordHash = passwords.encode("order-integration-only");
        System.out.println("订单测试环境已校验：shop_pilot_auth_test，10 张表，UTC 会话，Redis DB 15。");
    }

    @BeforeEach
    void fixtures() throws Exception {
        assertDedicatedDatabase();
        String suffix = "or" + UUID.randomUUID().toString().replace("-", "").substring(0, 20);
        merchantA = merchant(suffix + "a");
        merchantB = merchant(suffix + "b");
        user(merchantA, suffix + "a", "MERCHANT_ADMIN");
        user(merchantA, suffix + "c", "MERCHANT_ADMIN");
        user(merchantB, suffix + "b", "MERCHANT_ADMIN");
        user(null, suffix + "s", "SYSTEM_ADMIN");
        productA = product(merchantA);
        long productB = product(merchantB);
        aOrders.add(order(merchantA, "ORD", "PAID", "100.00", START, START));
        aOrders.add(order(merchantA, "ord", "CREATED", "100.00", START.plusHours(1), START.plusHours(3)));
        aOrders.add(order(merchantA, "DONE", "COMPLETED", "100.00", START.plusHours(2), START.plusHours(3)));
        aOrders.add(order(merchantA, "CANCEL", "CANCELLED", "100.00", START.plusHours(3), START.plusHours(1)));
        aOrders.add(order(merchantA, "ZERO", "PAID", "0.00", START.plusHours(4), START.plusHours(2)));
        foreignOrder = order(merchantB, "ORD", "PAID", "100.00", START, START.plusYears(1));
        item(aOrders.get(0), merchantA, productA, 2L, "40.00", 1L, "40.00");
        item(aOrders.get(0), merchantA, productA, 1L, "30.00", 2L, "60.00");
        item(foreignOrder, merchantB, productB, 1L, "100.00", 1L, "100.00");
        refund(aOrders.get(0), merchantA, "R2", "SUCCEEDED", "10.00", START.plusHours(2));
        refund(aOrders.get(0), merchantA, "R1", "PROCESSING", "5.00", START.plusMinutes(90));
        refund(aOrders.get(0), merchantA, "R3", "FAILED", "5.00", START.plusHours(2));
        refund(foreignOrder, merchantB, "R2", "SUCCEEDED", "10.00", START.plusHours(2));
        tokenA = login(suffix + "a");
        sameMerchantToken = login(suffix + "c");
        tokenB = login(suffix + "b");
        adminToken = login(suffix + "s");
        probe.reset();
    }

    @AfterEach
    void cleanup() {
        probe.reset();
        if (merchants.isEmpty()) return;
        assertDedicatedDatabase();
        try {
            try (var keys = redis.scan(ScanOptions.scanOptions().match(PREFIX + "*").count(100).build())) {
                while (keys.hasNext()) {
                    String key = keys.next();
                    assertThat(key).startsWith(PREFIX);
                    redis.delete(key);
                }
            }
        } finally {
            refundIds.forEach((id, owner) -> jdbc.update("DELETE FROM refund WHERE id = ? AND merchant_id = ?", id, owner));
            itemIds.forEach((id, owner) -> jdbc.update("DELETE FROM order_item WHERE id = ? AND merchant_id = ?", id, owner));
            orderIds.forEach((id, owner) -> jdbc.update("DELETE FROM orders WHERE id = ? AND merchant_id = ?", id, owner));
            products.forEach((id, owner) -> jdbc.update("DELETE FROM product WHERE id = ? AND merchant_id = ?", id, owner));
            users.forEach((id, name) -> jdbc.update("DELETE FROM sys_user WHERE id = ? AND username = ?", id, name));
            merchants.forEach((id, code) -> jdbc.update("DELETE FROM merchant WHERE id = ? AND merchant_code = ?", id, code));
        }
        assertThat(rowCounts(jdbc)).isEqualTo(baselineRows);
        assertNoOwnedKeys(redis);
        assertThat(keyCount(redis)).isEqualTo(baselineKeys);
    }

    @AfterAll
    static void verifyCleanup(@Autowired JdbcTemplate jdbc, @Autowired StringRedisTemplate redis) {
        if (baselineRows == null) return;
        assertThat(rowCounts(jdbc)).isEqualTo(baselineRows);
        assertNoOwnedKeys(redis);
        assertThat(keyCount(redis)).isEqualTo(baselineKeys);
        System.out.println("订单测试清理已校验：10 张表行数与 DB 15 总键数恢复，订单命名空间无残留。");
    }

    @Test
    void defaultsPagingFixedSortAndEmptyPage() throws Exception {
        var first = list(tokenA, Map.of());
        assertThat(first.get("page").asInt()).isEqualTo(1);
        assertThat(first.get("page_size").asInt()).isEqualTo(20);
        assertThat(first.get("total").asString()).isEqualTo("5");
        assertTransaction(2);
        var page = list(tokenA, Map.of("page_size", "2", "page", "1"));
        assertThat(page.get("items").get(0).get("id").asString()).isEqualTo(aOrders.get(2).toString());
        assertThat(page.get("items").get(1).get("id").asString()).isEqualTo(aOrders.get(1).toString());
        var next = list(tokenA, Map.of("page_size", "2", "page", "2"));
        assertThat(next.get("items").get(0).get("id").asString()).isEqualTo(aOrders.get(4).toString());
        assertThat(next.get("items").get(1).get("id").asString()).isEqualTo(aOrders.get(3).toString());
        var empty = list(tokenA, Map.of("page", "10000", "page_size", "100"));
        assertThat(empty.get("items").size()).isZero();
        assertThat(empty.get("total").asString()).isEqualTo("5");
    }

    @ParameterizedTest
    @ValueSource(strings = {"CREATED", "PAID", "COMPLETED", "CANCELLED"})
    void eachCurrentStatusCanBeFiltered(String status) throws Exception {
        var data = list(tokenA, Map.of("status", status));
        assertThat(data.get("total").asString()).isEqualTo(status.equals("PAID") ? "2" : "1");
        for (var order : data.get("items")) assertThat(order.get("status").asString()).isEqualTo(status);
    }

    @Test
    void orderNumbersAreLiteralCaseSensitiveAndTenantScoped() throws Exception {
        assertThat(list(tokenA, Map.of("order_no", "ORD")).get("total").asString()).isEqualTo("1");
        assertThat(list(tokenA, Map.of("order_no", "ord", "status", "CREATED")).get("total").asString()).isEqualTo("1");
        assertThat(list(tokenA, Map.of("order_no", "ORD", "status", "CREATED")).get("total").asString()).isEqualTo("0");
        assertThat(list(tokenA, Map.of("order_no", "ORD ")).get("total").asString()).isEqualTo("0");
        assertThat(list(tokenA, Map.of("order_no", " ORD ")).get("total").asString()).isEqualTo("0");
        assertThat(list(tokenA, Map.of("order_no", "' OR 1=1 --")).get("total").asString()).isEqualTo("0");
        assertThat(list(tokenB, Map.of("order_no", "ORD")).get("items").get(0).get("id").asString()).isEqualTo(foreignOrder.toString());
    }

    @Test
    void offsetTimeRangeIsLeftClosedRightOpenAndFiltersOrderedAt() throws Exception {
        var data = list(tokenA, Map.of("ordered_start", "2026-11-08T08:00:00+08:00", "ordered_end", "2026-11-08T10:00:00+08:00"));
        assertThat(data.get("total").asString()).isEqualTo("2");
        assertThat(data.get("items").get(0).get("id").asString()).isEqualTo(aOrders.get(1).toString());
        assertThat(data.get("items").get(1).get("id").asString()).isEqualTo(aOrders.get(0).toString());
        var combined = list(tokenA, Map.of("status", "COMPLETED", "order_no", "DONE", "ordered_start", "2026-11-08T02:00:00Z", "ordered_end", "2026-11-08T03:00:00Z"));
        assertThat(combined.get("total").asString()).isEqualTo("1");
    }

    @Test
    void detailsKeepAllRefundStatesAndIndependentOrdering() throws Exception {
        var result = detail(aOrders.get(0), tokenA);
        assertTransaction(3);
        assertThat(result.get("items").size()).isEqualTo(2);
        assertThat(result.get("items").get(0).get("line_no").asLong()).isEqualTo(1);
        assertThat(result.get("items").get(1).get("line_no").asLong()).isEqualTo(2);
        assertThat(result.get("refunds").size()).isEqualTo(3);
        assertThat(result.get("refunds").get(0).get("status").asString()).isEqualTo("PROCESSING");
        assertThat(result.get("refunds").get(1).get("status").asString()).isEqualTo("SUCCEEDED");
        assertThat(result.get("refunds").get(2).get("status").asString()).isEqualTo("FAILED");
        assertThat(result.get("refunds").get(0).get("reason").isNull()).isTrue();
        assertThat(result.get("refunds").get(0).get("succeeded_at").isNull()).isTrue();
        assertThat(result.get("order").get("paid_amount").asString()).isEqualTo("100.00");
        assertThat(result.get("order").get("paid_at").asString()).isEqualTo("2026-11-08T01:00:00.000Z");
        assertThat(result.get("order").get("completed_at").isNull()).isTrue();
    }

    @Test
    void emptyChildrenAndZeroPaidOrderRemainSuccessful() throws Exception {
        var empty = detail(aOrders.get(1), tokenA);
        assertThat(empty.get("items").size()).isZero();
        assertThat(empty.get("refunds").size()).isZero();
        assertThat(empty.get("order").get("paid_at").isNull()).isTrue();
        var zero = detail(aOrders.get(4), tokenA);
        assertThat(zero.get("order").get("paid_amount").asString()).isEqualTo("0.00");
        assertThat(zero.get("order").get("paid_at").isString()).isTrue();
        assertThat(zero.get("order").get("status").asString()).isEqualTo("PAID");
    }

    @Test
    void maximumDecimalAndCancelledPaymentFactsArePreserved() throws Exception {
        long id = order(merchantA, "MAX", "PAID", "9999999999.99", START, START);
        var maximum = detail(id, tokenA).get("order");
        assertThat(maximum.get("order_amount").isString()).isTrue();
        assertThat(maximum.get("order_amount").asString()).isEqualTo("9999999999.99");
        assertThat(maximum.get("paid_amount").asString()).isEqualTo("9999999999.99");
        refund(aOrders.get(3), merchantA, "RC", "SUCCEEDED", "1.00", START.plusHours(5));
        var cancelled = detail(aOrders.get(3), tokenA);
        assertThat(cancelled.get("order").get("status").asString()).isEqualTo("CANCELLED");
        assertThat(cancelled.get("order").get("paid_amount").asString()).isEqualTo("100.00");
        assertThat(cancelled.get("order").get("paid_at").asString()).isEqualTo("2026-11-08T04:00:00.000Z");
        assertThat(cancelled.get("refunds").size()).isEqualTo(1);
    }

    @Test
    void currentProductChangesCannotReplaceHistoricalSnapshotsOrRecomputeAmounts() throws Exception {
        jdbc.update("UPDATE product SET name = ?, price = ?, status = 'OFF_SHELF' WHERE id = ? AND merchant_id = ?",
                "当前商品已修改", new BigDecimal("999.99"), productA, merchantA);
        jdbc.update("UPDATE order_item SET line_amount = ? WHERE merchant_id = ? AND order_id = ? AND line_no = 1",
                new BigDecimal("7.00"), merchantA, aOrders.get(0));
        var result = detail(aOrders.get(0), tokenA);
        assertThat(result.get("items").get(0).get("product_name").asString()).isEqualTo("历史商品");
        assertThat(result.get("items").get(0).get("unit_price").asString()).isEqualTo("30.00");
        assertThat(result.get("items").get(0).get("line_amount").asString()).isEqualTo("7.00");
        assertThat(result.get("items").get(0).has("sku")).isFalse();
        assertThat(result.get("order").get("order_amount").asString()).isEqualTo("100.00");
    }

    @Test
    void unsignedNumbersAreReturnedWithoutIntegerOverflowOrStringConversion() throws Exception {
        item(aOrders.get(1), merchantA, productA, 4294967295L, "0.00", 4294967295L, "0.00");
        var value = detail(aOrders.get(1), tokenA).get("items").get(0);
        assertThat(value.get("quantity").isNumber()).isTrue();
        assertThat(value.get("quantity").asLong()).isEqualTo(4294967295L);
        assertThat(value.get("line_no").isNumber()).isTrue();
        assertThat(value.get("line_no").asLong()).isEqualTo(4294967295L);
        assertThat(value.get("id").isString()).isTrue();
        assertThat(value.get("product_id").isString()).isTrue();
    }

    @Test
    void queryCountsDoNotGrowWithOneHundredItemsAndRefunds() throws Exception {
        for (int i = 3; i <= 102; i++) {
            item(aOrders.get(0), merchantA, productA, (long) i, "0.00", 1L, "0.00");
            refund(aOrders.get(0), merchantA, "M" + i, "FAILED", "0.01", START.plusHours(3));
        }
        list(tokenA, Map.of());
        assertTransaction(2);
        var detail = detail(aOrders.get(0), tokenA);
        assertTransaction(3);
        assertThat(detail.get("items").size()).isEqualTo(102);
        assertThat(detail.get("refunds").size()).isEqualTo(103);
    }

    @Test
    void absentAndForeignOrdersStopBeforeChildren() throws Exception {
        for (Long id : List.of(foreignOrder, Long.MAX_VALUE)) {
            probe.reset();
            mvc.perform(get("/api/v1/orders/" + id).header("Authorization", "Bearer " + tokenA))
                    .andExpect(status().isNotFound()).andExpect(jsonPath("$.code").value("RESOURCE_NOT_FOUND"));
            assertTransaction(1);
            assertThat(probe.observations.get(0).statement()).endsWith(".findById");
        }
        assertThat(detail(aOrders.get(0), sameMerchantToken).get("order").get("id").asString()).isEqualTo(aOrders.get(0).toString());
    }

    @Test
    void rolesAndForgedMerchantAreRejectedBeforeBusinessSql() throws Exception {
        for (String path : List.of("/api/v1/orders", "/api/v1/orders/" + aOrders.get(0))) {
            mvc.perform(get(path)).andExpect(status().isUnauthorized());
            mvc.perform(get(path).header("Authorization", "Bearer " + adminToken))
                    .andExpect(status().isForbidden()).andExpect(jsonPath("$.code").value("MERCHANT_SCOPE_REQUIRED"));
            mvc.perform(get(path).header("Authorization", "Bearer " + tokenA).param("merchant_id", merchantB.toString()))
                    .andExpect(status().isBadRequest());
        }
        assertThat(probe.observations).isEmpty();
    }

    @ParameterizedTest
    @ValueSource(strings = {"user", "merchant"})
    void disabledUserOrMerchantIsRejectedBeforeBusinessSql(String variant) throws Exception {
        if (variant.equals("user")) {
            var first = users.entrySet().iterator().next();
            jdbc.update("UPDATE sys_user SET status = 'DISABLED' WHERE id = ? AND username = ?", first.getKey(), first.getValue());
        } else {
            jdbc.update("UPDATE merchant SET status = 'DISABLED' WHERE id = ? AND merchant_code = ?", merchantA, merchants.get(merchantA));
        }
        for (String path : List.of("/api/v1/orders", "/api/v1/orders/" + aOrders.get(0))) {
            mvc.perform(get(path).header("Authorization", "Bearer " + tokenA))
                    .andExpect(status().isForbidden()).andExpect(jsonPath("$.code").value("ACCOUNT_DISABLED"));
        }
        assertThat(probe.observations).isEmpty();
    }

    @Test
    void redisFailureDoesNotFallBackToClientIdentity() throws Exception {
        doThrow(new RedisConnectionFailureException("订单认证故障注入"))
                .when(redis).execute(org.mockito.ArgumentMatchers.<RedisScript<String>>any(), anyList());
        mvc.perform(get("/api/v1/orders").header("Authorization", "Bearer " + tokenA))
                .andExpect(status().isServiceUnavailable()).andExpect(jsonPath("$.code").value("AUTH_STATE_UNAVAILABLE"));
        assertThat(probe.observations).isEmpty();
    }

    @Test
    void invalidFiltersAndRepeatedParamsDoNotReachDatabase() throws Exception {
        for (Map<String, String> values : List.of(Map.of("ordered_start", "2026-11-08T00:00:00Z"),
                Map.of("ordered_start", "2026-11-08T00:00:00.1234Z", "ordered_end", "2026-11-09T00:00:00Z"),
                Map.of("status", "REFUNDED"), Map.of("sort", "id"))) {
            var request = get("/api/v1/orders").header("Authorization", "Bearer " + tokenA);
            values.forEach(request::param);
            mvc.perform(request).andExpect(status().isBadRequest()).andExpect(jsonPath("$.code").value("PARAM_INVALID"));
        }
        mvc.perform(get("/api/v1/orders").header("Authorization", "Bearer " + tokenA).param("page", "1", "2"))
                .andExpect(status().isBadRequest());
        mvc.perform(get("/api/v1/orders").header("Authorization", "Bearer " + tokenA).content("{}"))
                .andExpect(status().isBadRequest());
        assertThat(probe.observations).isEmpty();
    }

    @Test
    void listUsesOneSnapshotEvenWhenAnotherConnectionCommitsBetweenQueries() throws Exception {
        probe.afterFirstQuery = () -> concurrentInsertOrder();
        var result = data(mvc.perform(get("/api/v1/orders").header("Authorization", "Bearer " + tokenA)).andExpect(status().isOk()).andReturn().getResponse().getContentAsString());
        assertTransaction(2);
        assertThat(result.get("total").asString()).isEqualTo("5");
        assertThat(result.get("items").size()).isEqualTo(5);
        assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM orders WHERE merchant_id = ?", Long.class, merchantA)).isEqualTo(6);
        assertThat(list(tokenA, Map.of()).get("total").asString()).isEqualTo("6");
    }

    @Test
    void detailUsesOneSnapshotEvenWhenOrderAndRefundsChangeBetweenQueries() throws Exception {
        probe.afterFirstQuery = () -> concurrentCompleteAndRefund();
        var result = data(mvc.perform(get("/api/v1/orders/" + aOrders.get(0)).header("Authorization", "Bearer " + tokenA))
                .andExpect(status().isOk()).andReturn().getResponse().getContentAsString());
        assertTransaction(3);
        assertThat(result.get("order").get("status").asString()).isEqualTo("PAID");
        assertThat(result.get("refunds").size()).isEqualTo(3);
        var latest = detail(aOrders.get(0), tokenA);
        assertThat(latest.get("order").get("status").asString()).isEqualTo("COMPLETED");
        assertThat(latest.get("refunds").size()).isEqualTo(4);
    }

    @Test
    void orderReadSuspendsOuterWriteTransactionAndRestoresIt() {
        var outer = new TransactionTemplate(transactionManager);
        outer.setIsolationLevel(TransactionDefinition.ISOLATION_READ_COMMITTED);
        outer.execute(status -> {
            jdbc.update("UPDATE orders SET status = 'CANCELLED', cancelled_at = ? WHERE id = ? AND merchant_id = ?",
                    START.plusHours(4), aOrders.get(0), merchantA);
            assertThat(service.detail(merchantA, aOrders.get(0)).order().status()).isEqualTo("PAID");
            assertTransaction(3);
            assertThat(jdbc.queryForObject("SELECT status FROM orders WHERE id = ? AND merchant_id = ?", String.class, aOrders.get(0), merchantA)).isEqualTo("CANCELLED");
            status.setRollbackOnly();
            return null;
        });
        assertThat(jdbc.queryForObject("SELECT status FROM orders WHERE id = ? AND merchant_id = ?", String.class, aOrders.get(0), merchantA)).isEqualTo("PAID");
    }

    @ParameterizedTest
    @ValueSource(strings = {"count", "parent", "items", "refunds"})
    void databaseFaultsDoNotReturnPartialSuccess(String phase) throws Exception {
        var fault = new DataAccessResourceFailureException("订单查询故障注入");
        if (phase.equals("count")) doThrow(fault).when(orders).count(eq(merchantA), any());
        if (phase.equals("parent")) doThrow(fault).when(orders).findById(merchantA, aOrders.get(0));
        if (phase.equals("items")) doThrow(fault).when(orders).findItems(merchantA, aOrders.get(0));
        if (phase.equals("refunds")) doThrow(fault).when(orders).findRefunds(merchantA, aOrders.get(0));
        String path = phase.equals("count") ? "/api/v1/orders" : "/api/v1/orders/" + aOrders.get(0);
        mvc.perform(get(path).header("Authorization", "Bearer " + tokenA))
                .andExpect(status().isServiceUnavailable()).andExpect(jsonPath("$.code").value("DATA_SERVICE_UNAVAILABLE"));
    }

    private JsonNode list(String token, Map<String, String> params) throws Exception {
        probe.reset();
        var request = get("/api/v1/orders").header("Authorization", "Bearer " + token);
        params.forEach(request::param);
        return data(mvc.perform(request).andExpect(status().isOk()).andReturn().getResponse().getContentAsString());
    }

    private JsonNode detail(Long id, String token) throws Exception {
        probe.reset();
        return data(mvc.perform(get("/api/v1/orders/" + id).header("Authorization", "Bearer " + token))
                .andExpect(status().isOk()).andReturn().getResponse().getContentAsString());
    }

    private JsonNode data(String text) { return json.readTree(text).get("data"); }

    private void assertTransaction(int count) {
        assertThat(probe.observations).hasSize(count);
        assertThat(probe.observations.stream().map(OrderQueryProbe.Observation::connectionId).distinct().count()).isEqualTo(1);
        for (var query : probe.observations) {
            assertThat(query.isolation()).isEqualTo(Connection.TRANSACTION_REPEATABLE_READ);
            assertThat(query.readOnly()).isTrue();
            assertThat(query.autoCommit()).isFalse();
        }
    }

    private long merchant(String code) {
        long id = insert("INSERT INTO merchant (merchant_code, name) VALUES (?, ?)", code, "订单只读测试商家");
        merchants.put(id, code);
        return id;
    }

    private void user(Long merchant, String username, String role) {
        long id = insert("INSERT INTO sys_user (merchant_id, username, password_hash, display_name, role) VALUES (?, ?, ?, ?, ?)", merchant, username, passwordHash, "订单测试用户", role);
        users.put(id, username);
    }

    private long product(Long merchant) {
        long id = insert("INSERT INTO product (merchant_id, sku, name, price) VALUES (?, 'SKU', ?, ?)", merchant, "当前商品", new BigDecimal("30.00"));
        products.put(id, merchant);
        return id;
    }

    private long order(Long merchant, String number, String status, String amount, LocalDateTime at, LocalDateTime created) {
        boolean paid = !status.equals("CREATED");
        long id = insert("INSERT INTO orders (merchant_id, order_no, status, order_amount, paid_amount, ordered_at, paid_at, completed_at, cancelled_at, created_at, updated_at) VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?)",
                merchant, number, status, new BigDecimal(amount), paid ? new BigDecimal(amount) : BigDecimal.ZERO, at,
                paid ? at.plusHours(1) : null, status.equals("COMPLETED") ? at.plusHours(2) : null,
                status.equals("CANCELLED") ? at.plusHours(3) : null, created, created);
        orderIds.put(id, merchant);
        return id;
    }

    private void item(Long order, Long merchant, Long product, Long line, String price, Long quantity, String amount) {
        long id = insert("INSERT INTO order_item (merchant_id, order_id, line_no, product_id, product_name, unit_price, quantity, line_amount) VALUES (?, ?, ?, ?, ?, ?, ?, ?)",
                merchant, order, line, product, "历史商品", new BigDecimal(price), quantity, new BigDecimal(amount));
        itemIds.put(id, merchant);
    }

    private void refund(Long order, Long merchant, String number, String status, String amount, LocalDateTime requested) {
        long id = insert("INSERT INTO refund (merchant_id, order_id, refund_no, status, amount, reason, failure_reason, requested_at, succeeded_at) VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?)",
                merchant, order, number, status, new BigDecimal(amount), null, status.equals("FAILED") ? "业务失败" : null,
                requested, status.equals("SUCCEEDED") ? requested.plusMinutes(1) : null);
        refundIds.put(id, merchant);
    }

    private long insert(String sql, Object... args) {
        var key = new GeneratedKeyHolder();
        jdbc.update(connection -> {
            var statement = connection.prepareStatement(sql, Statement.RETURN_GENERATED_KEYS);
            for (int i = 0; i < args.length; i++) statement.setObject(i + 1, args[i]);
            return statement;
        }, key);
        return key.getKey().longValue();
    }

    private long independentInsert(Connection connection, String sql, Object... args) throws SQLException {
        try (var statement = connection.prepareStatement(sql, Statement.RETURN_GENERATED_KEYS)) {
            for (int i = 0; i < args.length; i++) statement.setObject(i + 1, args[i]);
            statement.executeUpdate();
            try (var keys = statement.getGeneratedKeys()) {
                assertThat(keys.next()).isTrue();
                return keys.getLong(1);
            }
        }
    }

    private void concurrentInsertOrder() {
        try (var connection = source.getConnection()) {
            assertThat(connection.getAutoCommit()).isTrue();
            long id = independentInsert(connection, "INSERT INTO orders (merchant_id, order_no, status, order_amount, ordered_at) VALUES (?, 'CONCURRENT', 'CREATED', 0.00, ?)", merchantA, START);
            orderIds.put(id, merchantA);
        } catch (SQLException exception) { throw new IllegalStateException("并发订单夹具写入失败", exception); }
    }

    private void concurrentCompleteAndRefund() {
        try (var connection = source.getConnection()) {
            connection.setAutoCommit(false);
            try (var statement = connection.prepareStatement("UPDATE orders SET status = 'COMPLETED', completed_at = ? WHERE id = ? AND merchant_id = ?")) {
                statement.setObject(1, START.plusHours(2));
                statement.setLong(2, aOrders.get(0));
                statement.setLong(3, merchantA);
                statement.executeUpdate();
            }
            long id = independentInsert(connection, "INSERT INTO refund (merchant_id, order_id, refund_no, status, amount, requested_at, succeeded_at) VALUES (?, ?, 'CONCURRENT', 'SUCCEEDED', 1.00, ?, ?)", merchantA, aOrders.get(0), START.plusHours(3), START.plusHours(3).plusMinutes(1));
            connection.commit();
            refundIds.put(id, merchantA);
        } catch (SQLException exception) { throw new IllegalStateException("并发退款夹具写入失败", exception); }
    }

    private String login(String username) throws Exception {
        return data(mvc.perform(post("/api/v1/auth/login").contentType("application/json")
                        .content(json.writeValueAsString(Map.of("username", username, "password", "order-integration-only"))))
                .andExpect(status().isOk()).andReturn().getResponse().getContentAsString()).get("access_token").asString();
    }

    private void assertDedicatedDatabase() {
        assertThat(jdbc.queryForObject("SELECT DATABASE()", String.class)).isEqualTo("shop_pilot_auth_test");
    }

    private static Map<String, Long> rowCounts(JdbcTemplate jdbc) {
        var counts = new HashMap<String, Long>();
        for (String table : TABLES) counts.put(table, jdbc.queryForObject("SELECT COUNT(*) FROM `" + table + "`", Long.class));
        return counts;
    }

    private static Long keyCount(StringRedisTemplate redis) {
        try (var connection = redis.getConnectionFactory().getConnection()) { return connection.serverCommands().dbSize(); }
    }

    private static void assertNoOwnedKeys(StringRedisTemplate redis) {
        try (var keys = redis.scan(ScanOptions.scanOptions().match(PREFIX + "*").count(100).build())) { assertThat(keys.hasNext()).isFalse(); }
    }
}
