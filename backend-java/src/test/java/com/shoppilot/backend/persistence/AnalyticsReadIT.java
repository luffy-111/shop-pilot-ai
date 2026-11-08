package com.shoppilot.backend.persistence;

import com.shoppilot.backend.mapper.AnalyticsMapper;
import com.zaxxer.hikari.HikariDataSource;
import org.apache.ibatis.executor.Executor;
import org.apache.ibatis.executor.statement.StatementHandler;
import org.apache.ibatis.mapping.MappedStatement;
import org.apache.ibatis.plugin.*;
import org.apache.ibatis.reflection.SystemMetaObject;
import org.apache.ibatis.session.ResultHandler;
import org.apache.ibatis.session.RowBounds;
import org.junit.jupiter.api.*;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.context.TestConfiguration;
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc;
import org.springframework.boot.webmvc.test.autoconfigure.MockMvcPrint;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Import;
import org.springframework.dao.DataAccessResourceFailureException;
import org.springframework.data.redis.RedisConnectionFailureException;
import org.springframework.data.redis.connection.lettuce.LettuceConnectionFactory;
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
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.sql.Connection;
import java.sql.Statement;
import java.time.*;
import java.util.*;
import java.util.concurrent.TimeUnit;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.*;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.*;

@ActiveProfiles("auth-integration")
@SpringBootTest
@AutoConfigureMockMvc(print = MockMvcPrint.NONE)
@Import(AnalyticsReadIT.ProbeConfig.class)
class AnalyticsReadIT {
    private static final String PATH = "/api/v1/analytics/sales-summary";
    private static final String PREFIX = "shop-pilot:test:analytics:" + UUID.randomUUID() + ":";
    private static final String START = "2026-10-31T16:00:00Z";
    private static final String END = "2026-11-07T16:00:00Z";
    private static final Set<String> TABLES = Set.of("merchant", "sys_user", "product", "orders", "order_item",
            "refund", "conversation", "agent_execution", "chat_message", "knowledge_document");
    private static Map<String, Long> baselineRows;
    private static Long baselineKeys;
    private static String passwordHash;
    @Autowired JdbcTemplate jdbc;
    @Autowired HikariDataSource source;
    @Autowired MockMvc mvc;
    @Autowired JsonMapper json;
    @Autowired QueryProbe probe;
    @Autowired PlatformTransactionManager transactions;
    @MockitoSpyBean Clock clock;
    @MockitoSpyBean AnalyticsMapper analytics;
    @MockitoSpyBean StringRedisTemplate redis;
    private final Map<Long, String> merchants = new LinkedHashMap<>();
    private final Map<Long, String> users = new LinkedHashMap<>();
    private final Map<Long, Long> products = new LinkedHashMap<>();
    private final Map<Long, Long> orders = new LinkedHashMap<>();
    private final Map<Long, Long> items = new LinkedHashMap<>();
    private final Map<Long, Long> refunds = new LinkedHashMap<>();
    private Long merchantA;
    private Long merchantB;
    private Long userA;
    private Long productA;
    private Long firstOrder;
    private String tokenA;
    private String tokenB;
    private String adminToken;

    @TestConfiguration(proxyBeanMethods = false)
    static class ProbeConfig {
        @Bean QueryProbe analyticsQueryProbe() { return new QueryProbe(); }
    }

    /** 仅测试统计查询，记录真实 JDBC 状态；延迟注入不进入生产 Mapper 或应用 JAR。 */
    @Intercepts({
            @Signature(type = Executor.class, method = "query", args = {MappedStatement.class, Object.class, RowBounds.class, ResultHandler.class}),
            @Signature(type = StatementHandler.class, method = "prepare", args = {Connection.class, Integer.class})
    })
    public static class QueryProbe implements Interceptor {
        record Observation(int isolation, boolean readOnly, boolean autoCommit) { }
        final List<Observation> queries = new ArrayList<>();
        final List<Integer> jdbcTimeouts = new ArrayList<>();
        boolean delayNext;

        void reset() { queries.clear(); jdbcTimeouts.clear(); delayNext = false; }

        @Override
        public Object intercept(Invocation invocation) throws Throwable {
            if (invocation.getTarget() instanceof Executor executor) {
                var statement = (MappedStatement) invocation.getArgs()[0];
                if (statement.getId().startsWith(AnalyticsMapper.class.getName() + ".")) {
                    var connection = executor.getTransaction().getConnection();
                    queries.add(new Observation(connection.getTransactionIsolation(), connection.isReadOnly(), connection.getAutoCommit()));
                }
                return invocation.proceed();
            }
            var handler = (StatementHandler) invocation.getTarget();
            var mapped = (MappedStatement) SystemMetaObject.forObject(handler).getValue("delegate.mappedStatement");
            if (!mapped.getId().startsWith(AnalyticsMapper.class.getName() + ".")) return invocation.proceed();
            if (delayNext) {
                delayNext = false;
                var bound = handler.getBoundSql();
                SystemMetaObject.forObject(bound).setValue("sql", bound.getSql().replace("GROUP BY", "AND SLEEP(10) = 0 GROUP BY"));
            }
            var prepared = (Statement) invocation.proceed();
            jdbcTimeouts.add(prepared.getQueryTimeout());
            return prepared;
        }
    }

    @DynamicPropertySource
    static void dedicatedEnvironment(DynamicPropertyRegistry registry) {
        registry.add("spring.datasource.url", () -> "jdbc:mysql://192.168.82.100:3306/shop_pilot_auth_test?connectionTimeZone=UTC&forceConnectionTimeZoneToSession=true&connectTimeout=5000");
        registry.add("spring.datasource.username", () -> "shop_pilot_auth_test");
        registry.add("spring.data.redis.host", () -> "192.168.82.100");
        registry.add("spring.data.redis.port", () -> 6379);
        registry.add("spring.data.redis.database", () -> 15);
        registry.add("auth.redis-key-prefix", () -> PREFIX);
    }

    @BeforeAll
    static void verifyEnvironment(@Autowired HikariDataSource source, @Autowired JdbcTemplate jdbc,
                                  @Autowired StringRedisTemplate redis, @Autowired PasswordEncoder encoder) {
        assertThat(source.getJdbcUrl()).startsWith("jdbc:mysql://192.168.82.100:3306/shop_pilot_auth_test?");
        assertThat(source.getUsername()).isEqualTo("shop_pilot_auth_test");
        var factory = (LettuceConnectionFactory) redis.getConnectionFactory();
        assertThat(factory.getHostName()).isEqualTo("192.168.82.100");
        assertThat(factory.getPort()).isEqualTo(6379);
        assertThat(factory.getDatabase()).isEqualTo(15);
        assertThat(jdbc.queryForObject("SELECT DATABASE()", String.class)).isEqualTo("shop_pilot_auth_test");
        assertThat(jdbc.queryForObject("SELECT @@session.time_zone", String.class)).isEqualTo("+00:00");
        assertThat(jdbc.queryForObject("SELECT CONVERT_TZ('2026-11-08 00:00:00', '+00:00', 'Asia/Shanghai')", LocalDateTime.class))
                .isEqualTo(LocalDateTime.parse("2026-11-08T08:00:00"));
        assertThat(jdbc.queryForList("SHOW TABLES", String.class)).containsExactlyInAnyOrderElementsOf(TABLES);
        baselineRows = rowCounts(jdbc);
        baselineKeys = keyCount(redis);
        passwordHash = encoder.encode("analytics-integration-only");
        System.out.println("V09 环境校验通过：shop_pilot_auth_test、UTC、上海时区转换、十张表、Redis DB 15。");
    }

    @BeforeEach
    void fixtures() throws Exception {
        assertThat(jdbc.queryForObject("SELECT DATABASE()", String.class)).isEqualTo("shop_pilot_auth_test");
        String name = "an" + UUID.randomUUID().toString().replace("-", "").substring(0, 20);
        merchantA = merchant(name + "a");
        merchantB = merchant(name + "b");
        userA = user(merchantA, name + "a", "MERCHANT_ADMIN");
        user(merchantB, name + "b", "MERCHANT_ADMIN");
        user(null, name + "s", "SYSTEM_ADMIN");
        productA = insert("INSERT INTO product (merchant_id, sku, name, price) VALUES (?, 'P1', '统计临时商品', 0.00)", merchantA);
        products.put(productA, merchantA);
        firstOrder = order(merchantA, "O1", "100.00", "2026-11-01T02:00:00Z", "PAID");
        order(merchantA, "O2", "50.00", "2026-11-02T02:00:00Z", "COMPLETED");
        order(merchantA, "O3", "0.00", "2026-11-03T02:00:00Z", "PAID");
        order(merchantA, "O4", "40.00", "2026-11-04T02:00:00Z", "CANCELLED");
        order(merchantA, "UNPAID", "30.00", null, "CREATED");
        order(merchantA, "EARLIER", "200.00", "2026-10-30T02:00:00Z", "PAID");
        order(merchantA, "TODAY", "300.00", "2026-11-08T02:00:00Z", "PAID");
        order(merchantB, "O1", "1000.00", "2026-11-01T02:00:00Z", "PAID");
        item(1L);
        item(2L);
        refund("R1", "SUCCEEDED", "20.00");
        refund("R2", "SUCCEEDED", "10.00");
        refund("R3", "FAILED", "5.00");
        refund("R4", "PROCESSING", "5.00");
        tokenA = login(name + "a");
        tokenB = login(name + "b");
        adminToken = login(name + "s");
        probe.reset();
    }

    @AfterEach
    void cleanup() {
        probe.reset();
        if (merchants.isEmpty()) return;
        assertThat(jdbc.queryForObject("SELECT DATABASE()", String.class)).isEqualTo("shop_pilot_auth_test");
        try {
            try (var keys = redis.scan(ScanOptions.scanOptions().match(PREFIX + "*").count(100).build())) {
                while (keys.hasNext()) { String key = keys.next(); assertThat(key).startsWith(PREFIX); redis.delete(key); }
            }
        } finally {
            refunds.forEach((id, owner) -> jdbc.update("DELETE FROM refund WHERE id = ? AND merchant_id = ?", id, owner));
            items.forEach((id, owner) -> jdbc.update("DELETE FROM order_item WHERE id = ? AND merchant_id = ?", id, owner));
            orders.forEach((id, owner) -> jdbc.update("DELETE FROM orders WHERE id = ? AND merchant_id = ?", id, owner));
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
        System.out.println("V09 清理校验通过：十张表行数、DB 15 键数恢复，本轮命名空间无残留。");
    }

    @Test
    void paidFactsIncludeZeroRefundedAndCancelledOrdersWithOneReadOnlyQuery() throws Exception {
        var data = summary(tokenA, START, END);
        assertTotals(data, "190.00", "4", true);
        assertThat(data.get("daily").size()).isEqualTo(7);
        assertThat(data.get("daily").get(0).get("business_date").asString()).isEqualTo("2026-11-01");
        assertThat(data.get("daily").get(6).get("business_date").asString()).isEqualTo("2026-11-07");
        assertThat(data.get("daily").get(5).get("sales_amount").asString()).isEqualTo("0.00");
        assertThat(data.get("daily").get(2).get("paid_order_count").asString()).isEqualTo("1");
        assertTransaction();
    }

    @Test
    void defaultReadsExistingClockOnceAndExcludesToday() throws Exception {
        doReturn(Instant.parse("2026-11-08T01:00:00Z")).when(clock).instant();
        clearInvocations(clock);
        var data = json.readTree(mvc.perform(get(PATH).param("time_zone", "Asia/Shanghai").header("Authorization", "Bearer " + tokenA))
                .andExpect(status().isOk()).andReturn().getResponse().getContentAsString()).get("data");
        assertTotals(data, "190.00", "4", true);
        assertThat(data.get("interval").get("start_time").asString()).isEqualTo("2026-10-31T16:00:00.000Z");
        assertThat(data.get("interval").get("end_time").asString()).isEqualTo("2026-11-07T16:00:00.000Z");
        verify(clock).instant();
    }

    @Test
    void onlyZeroPaidOrderIsDataAndEmptyDatesAreStillReturned() throws Exception {
        var zero = summary(tokenA, "2026-11-02T16:00:00Z", "2026-11-03T16:00:00Z");
        assertTotals(zero, "0.00", "1", true);
        assertThat(zero.get("daily").size()).isEqualTo(1);
        probe.reset();
        var empty = summary(tokenA, "2026-11-05T16:00:00Z", "2026-11-06T16:00:00Z");
        assertTotals(empty, "0.00", "0", false);
        assertThat(empty.get("daily").get(0).get("business_date").asString()).isEqualTo("2026-11-06");
        assertTransaction();
    }

    @Test
    void moreItemsAndRefundsNeverMultiplySalesOrDeduplicateEqualAmounts() throws Exception {
        var before = summary(tokenA, START, END);
        item(3L);
        refund("R5", "SUCCEEDED", "15.00");
        probe.reset();
        assertThat(summary(tokenA, START, END)).isEqualTo(before);
        order(merchantA, "SAME_AMOUNT", "100.00", "2026-11-01T03:00:00Z", "PAID");
        probe.reset();
        assertTotals(summary(tokenA, START, END), "290.00", "5", true);
        assertTransaction();
    }

    @Test
    void exactStartIsIncludedAndExactEndExcludedAtMillisecondPrecision() throws Exception {
        order(merchantA, "AT_START", "1.23", START, "PAID");
        order(merchantA, "BEFORE_START", "8.88", "2026-10-31T15:59:59.999Z", "PAID");
        order(merchantA, "BEFORE_END", "3.45", "2026-11-07T15:59:59.999Z", "PAID");
        order(merchantA, "AT_END", "2.34", END, "PAID");
        assertTotals(summary(tokenA, START, END), "194.68", "6", true);
    }

    @Test
    void partialOffsetRangeGroupsByShanghaiDateInsteadOfUtcDate() throws Exception {
        order(merchantA, "BEFORE_MIDNIGHT", "5.00", "2026-11-02T15:59:59.999Z", "PAID");
        order(merchantA, "AFTER_MIDNIGHT", "7.00", "2026-11-02T16:00:00Z", "PAID");
        var data = summary(tokenA, "2026-11-02T23:59:59.999+08:00", "2026-11-03T00:00:00.001+08:00");
        assertTotals(data, "12.00", "2", true);
        assertThat(data.get("daily").size()).isEqualTo(2);
        assertThat(data.get("daily").get(0).get("business_date").asString()).isEqualTo("2026-11-02");
        assertThat(data.get("daily").get(0).get("sales_amount").asString()).isEqualTo("5.00");
        assertThat(data.get("daily").get(1).get("business_date").asString()).isEqualTo("2026-11-03");
        assertThat(data.get("daily").get(1).get("sales_amount").asString()).isEqualTo("7.00");
    }

    @Test
    void maximumAmountsAggregateBeyondSingleRowDecimalLimit() throws Exception {
        order(merchantA, "MAX1", "9999999999.99", "2026-11-06T02:00:00Z", "PAID");
        order(merchantA, "MAX2", "9999999999.99", "2026-11-06T03:00:00Z", "PAID");
        assertTotals(summary(tokenA, "2026-11-05T16:00:00Z", "2026-11-06T16:00:00Z"), "19999999999.98", "2", true);
    }

    @ParameterizedTest
    @CsvSource({"1970-01-01T00:00:01Z,1970-01-01T00:00:01.001Z,1970-01-01",
            "3001-01-18T23:59:59.999Z,3001-01-19T00:00:00Z,3001-01-19"})
    void conversionRangeEndpointsPreserveTheirShanghaiBusinessDate(String start, String end, String date) throws Exception {
        order(merchantA, "TECHNICAL_BOUND", "0.01", start, "PAID");
        var data = summary(tokenA, start, end);
        assertTotals(data, "0.01", "1", true);
        assertThat(data.get("daily").size()).isEqualTo(1);
        assertThat(data.get("daily").get(0).get("business_date").asString()).isEqualTo(date);
    }

    @Test
    void historicalShanghaiSummerTimeIsNotReplacedWithFixedEightHours() throws Exception {
        // 该时刻上海使用夏令时，是次日 00:30；固定加八小时会错误归到前一天。
        order(merchantA, "SUMMER_TIME", "0.01", "1991-07-01T15:30:00Z", "PAID");
        var data = summary(tokenA, "1991-07-01T15:00:00Z", "1991-07-02T15:00:00Z");
        assertTotals(data, "0.01", "1", true);
        assertThat(data.get("daily").size()).isEqualTo(1);
        assertThat(data.get("daily").get(0).get("business_date").asString()).isEqualTo("1991-07-02");
    }

    @Test
    void tenantIsolationAndForgedMerchantAreEnforced() throws Exception {
        assertTotals(summary(tokenA, START, END), "190.00", "4", true);
        probe.reset();
        assertTotals(summary(tokenB, START, END), "1000.00", "1", true);
        probe.reset();
        mvc.perform(get(PATH).header("Authorization", "Bearer " + tokenA).param("time_zone", "Asia/Shanghai")
                        .param("merchant_id", merchantB.toString()))
                .andExpect(status().isBadRequest()).andExpect(jsonPath("$.code").value("PARAM_INVALID"));
        assertThat(probe.queries).isEmpty();
    }

    @Test
    void missingInvalidRevokedTokensAndSystemAdminCannotQuery() throws Exception {
        mvc.perform(get(PATH).param("time_zone", "Asia/Shanghai")).andExpect(status().isUnauthorized());
        mvc.perform(get(PATH).param("time_zone", "Asia/Shanghai").header("Authorization", "Bearer " + "A".repeat(43)))
                .andExpect(status().isUnauthorized());
        mvc.perform(get(PATH).param("time_zone", "Asia/Shanghai").header("Authorization", "Bearer " + adminToken))
                .andExpect(status().isForbidden()).andExpect(jsonPath("$.code").value("MERCHANT_SCOPE_REQUIRED"));
        redis.delete(tokenKey(tokenA));
        mvc.perform(get(PATH).param("time_zone", "Asia/Shanghai").header("Authorization", "Bearer " + tokenA))
                .andExpect(status().isUnauthorized());
        assertThat(probe.queries).isEmpty();
    }

    @ParameterizedTest
    @ValueSource(strings = {"user", "merchant"})
    void disabledIdentityFailsBeforeAggregate(String target) throws Exception {
        if (target.equals("user")) jdbc.update("UPDATE sys_user SET status = 'DISABLED' WHERE id = ? AND merchant_id = ?", userA, merchantA);
        else jdbc.update("UPDATE merchant SET status = 'DISABLED' WHERE id = ?", merchantA);
        mvc.perform(get(PATH).param("time_zone", "Asia/Shanghai").header("Authorization", "Bearer " + tokenA))
                .andExpect(status().isForbidden()).andExpect(jsonPath("$.code").value("ACCOUNT_DISABLED"));
        assertThat(probe.queries).isEmpty();
    }

    @Test
    void redisAndDatabaseFailuresKeep503InsteadOfReturningZero() throws Exception {
        doThrow(new DataAccessResourceFailureException("统计数据库故障注入")).when(analytics).dailySales(eq(merchantA), any());
        mvc.perform(get(PATH).param("time_zone", "Asia/Shanghai").header("Authorization", "Bearer " + tokenA))
                .andExpect(status().isServiceUnavailable()).andExpect(jsonPath("$.code").value("DATA_SERVICE_UNAVAILABLE"));
        doThrow(new RedisConnectionFailureException("统计认证故障注入"))
                .when(redis).execute(org.mockito.ArgumentMatchers.<RedisScript<String>>any(), anyList());
        mvc.perform(get(PATH).param("time_zone", "Asia/Shanghai").header("Authorization", "Bearer " + tokenA))
                .andExpect(status().isServiceUnavailable()).andExpect(jsonPath("$.code").value("AUTH_STATE_UNAVAILABLE"));
    }

    @Test
    void realSlowMysqlSelectIsCancelledAndMappedTo504() throws Exception {
        probe.delayNext = true;
        long started = System.nanoTime();
        mvc.perform(get(PATH).param("time_zone", "Asia/Shanghai").param("start_time", START).param("end_time", END)
                        .header("Authorization", "Bearer " + tokenA))
                .andExpect(status().isGatewayTimeout()).andExpect(jsonPath("$.code").value("TOOL_TIMEOUT"))
                .andExpect(jsonPath("$.data").value(org.hamcrest.Matchers.nullValue()));
        long elapsed = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - started);
        assertThat(elapsed).isBetween(1000L, 15000L);
        assertTransaction();
        assertThat(jdbc.queryForObject("SELECT 1", Integer.class)).isEqualTo(1);
        System.out.println("V09 真实 SQL 超时取消通过，耗时毫秒：" + elapsed);
    }

    @Test
    void readSuspendsOuterWriteTransactionAndRestoresIt() throws Exception {
        var outer = new TransactionTemplate(transactions);
        outer.setIsolationLevel(TransactionDefinition.ISOLATION_READ_COMMITTED);
        outer.executeWithoutResult(status -> {
            jdbc.update("UPDATE orders SET order_amount = 99.00, paid_amount = 99.00 WHERE merchant_id = ? AND id = ?", merchantA, firstOrder);
            try { assertTotals(summary(tokenA, START, END), "190.00", "4", true); }
            catch (Exception exception) { throw new IllegalStateException("嵌套读取失败", exception); }
            assertTransaction();
            assertThat(jdbc.queryForObject("SELECT paid_amount FROM orders WHERE merchant_id = ? AND id = ?", BigDecimal.class, merchantA, firstOrder))
                    .isEqualByComparingTo("99.00");
            status.setRollbackOnly();
        });
        assertThat(jdbc.queryForObject("SELECT paid_amount FROM orders WHERE merchant_id = ? AND id = ?", BigDecimal.class, merchantA, firstOrder))
                .isEqualByComparingTo("100.00");
    }

    @Test
    void readsDoNotRenewTheExactTokenOrChangeOrderSnapshots() throws Exception {
        String key = tokenKey(tokenA);
        assertThat(redis.expire(key, Duration.ofSeconds(120))).isTrue();
        Long before = redis.getExpire(key, TimeUnit.MILLISECONDS);
        var rows = jdbc.queryForList("SELECT * FROM orders WHERE merchant_id = ? ORDER BY id", merchantA);
        summary(tokenA, START, END);
        Long after = redis.getExpire(key, TimeUnit.MILLISECONDS);
        assertThat(before).isPositive();
        assertThat(after).isPositive().isLessThanOrEqualTo(before);
        assertThat(redis.hasKey(key)).isTrue();
        assertThat(jdbc.queryForList("SELECT * FROM orders WHERE merchant_id = ? ORDER BY id", merchantA)).isEqualTo(rows);
    }

    @Test
    void explainUsesAnExistingTenantPaymentIndexCandidate() {
        var rows = jdbc.queryForList("EXPLAIN SELECT DATE(CONVERT_TZ(o.paid_at, '+00:00', 'Asia/Shanghai')) AS business_date, SUM(o.paid_amount), COUNT(*) FROM orders o WHERE o.merchant_id = ? AND o.paid_at IS NOT NULL AND o.paid_at >= ? AND o.paid_at < ? GROUP BY business_date ORDER BY business_date ASC",
                merchantA, utc(START), utc(END));
        assertThat(rows).hasSize(1);
        var plan = rows.get(0);
        assertThat(Objects.toString(plan.get("possible_keys"), "")).contains("idx_orders_merchant_paid");
        System.out.println("V09 EXPLAIN：type=" + plan.get("type") + ", possible_keys=" + plan.get("possible_keys")
                + ", key=" + plan.get("key") + ", rows=" + plan.get("rows") + ", Extra=" + plan.get("Extra"));
    }

    private JsonNode summary(String token, String start, String end) throws Exception {
        return json.readTree(mvc.perform(get(PATH).header("Authorization", "Bearer " + token).param("time_zone", "Asia/Shanghai")
                        .param("start_time", start).param("end_time", end))
                .andExpect(status().isOk()).andReturn().getResponse().getContentAsString()).get("data");
    }

    private void assertTotals(JsonNode data, String amount, String count, boolean hasData) {
        assertThat(data.get("sales_amount").asString()).isEqualTo(amount);
        assertThat(data.get("paid_order_count").asString()).isEqualTo(count);
        assertThat(data.get("has_data").asBoolean()).isEqualTo(hasData);
        assertThat(data.get("basis").asString()).isEqualTo("PAID_AT_GROSS");
        assertThat(data.get("currency").asString()).isEqualTo("CNY");
    }

    private void assertTransaction() {
        assertThat(probe.queries).hasSize(1);
        var query = probe.queries.get(0);
        assertThat(query.isolation()).isEqualTo(Connection.TRANSACTION_REPEATABLE_READ);
        assertThat(query.readOnly()).isTrue();
        assertThat(query.autoCommit()).isFalse();
        assertThat(probe.jdbcTimeouts).hasSize(1).allSatisfy(timeout -> assertThat(timeout).isBetween(1, 5));
    }

    private long merchant(String code) {
        long id = insert("INSERT INTO merchant (merchant_code, name) VALUES (?, 'V09临时测试商家')", code);
        merchants.put(id, code); return id;
    }

    private long user(Long merchant, String username, String role) {
        long id = insert("INSERT INTO sys_user (merchant_id, username, password_hash, display_name, role) VALUES (?, ?, ?, 'V09测试用户', ?)", merchant, username, passwordHash, role);
        users.put(id, username); return id;
    }

    private long order(Long merchant, String number, String amount, String paidAt, String status) {
        var paid = paidAt == null ? null : utc(paidAt);
        var ordered = paid == null ? utc("2026-11-05T02:00:00Z") : paid.minusMinutes(1);
        long id = insert("INSERT INTO orders (merchant_id, order_no, status, order_amount, paid_amount, ordered_at, paid_at, completed_at, cancelled_at) VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?)",
                merchant, number, status, new BigDecimal(amount), paid == null ? BigDecimal.ZERO : new BigDecimal(amount), ordered, paid,
                status.equals("COMPLETED") ? paid.plusMinutes(1) : null, status.equals("CANCELLED") ? paid.plusMinutes(2) : null);
        orders.put(id, merchant); return id;
    }

    private void item(Long line) {
        long id = insert("INSERT INTO order_item (merchant_id, order_id, line_no, product_id, product_name, unit_price, quantity, line_amount) VALUES (?, ?, ?, ?, '历史快照', 10.00, 2, 20.00)", merchantA, firstOrder, line, productA);
        items.put(id, merchantA);
    }

    private void refund(String number, String status, String amount) {
        var at = utc("2026-11-02T03:00:00Z");
        long id = insert("INSERT INTO refund (merchant_id, order_id, refund_no, status, amount, requested_at, succeeded_at) VALUES (?, ?, ?, ?, ?, ?, ?)",
                merchantA, firstOrder, number, status, new BigDecimal(amount), at, status.equals("SUCCEEDED") ? at.plusMinutes(1) : null);
        refunds.put(id, merchantA);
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

    private String login(String username) throws Exception {
        return json.readTree(mvc.perform(post("/api/v1/auth/login").contentType("application/json")
                        .content(json.writeValueAsString(Map.of("username", username, "password", "analytics-integration-only"))))
                .andExpect(status().isOk()).andReturn().getResponse().getContentAsString()).get("data").get("access_token").asString();
    }

    private String tokenKey(String token) throws Exception {
        return PREFIX + HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(token.getBytes(StandardCharsets.UTF_8)));
    }

    private static LocalDateTime utc(String at) { return LocalDateTime.ofInstant(Instant.parse(at), ZoneOffset.UTC); }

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
