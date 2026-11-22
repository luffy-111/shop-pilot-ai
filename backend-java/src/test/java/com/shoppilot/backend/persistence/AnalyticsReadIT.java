package com.shoppilot.backend.persistence;

import com.shoppilot.backend.mapper.AnalyticsMapper;
import com.shoppilot.backend.dto.StatisticsQuery;
import com.shoppilot.backend.dto.TopProductsQuery;
import com.zaxxer.hikari.HikariDataSource;
import org.apache.ibatis.executor.Executor;
import org.apache.ibatis.executor.statement.StatementHandler;
import org.apache.ibatis.mapping.MappedStatement;
import org.apache.ibatis.plugin.*;
import org.apache.ibatis.reflection.SystemMetaObject;
import org.apache.ibatis.session.ResultHandler;
import org.apache.ibatis.session.RowBounds;
import org.apache.ibatis.session.SqlSessionFactory;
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
    private static final String TOP_PATH = "/api/v1/analytics/top-products";
    private static final String REFUND_PATH = "/api/v1/analytics/refund-summary";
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
    @Autowired SqlSessionFactory sqlSessions;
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
        boolean delayRefundNext;
        boolean refundDelayApplied;

        void reset() { queries.clear(); jdbcTimeouts.clear(); delayNext = false; delayRefundNext = false; refundDelayApplied = false; }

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
            if (delayRefundNext && mapped.getId().equals(AnalyticsMapper.class.getName() + ".refundSummary")) {
                delayRefundNext = false;
                // V11 没有 GROUP BY，仅在该测试查询的 WHERE 后增加延迟，保留原有参数绑定。
                var bound = handler.getBoundSql();
                SystemMetaObject.forObject(bound).setValue("sql", bound.getSql() + " AND SLEEP(10) = 0");
                refundDelayApplied = true;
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
        assertThat(jdbc.queryForList(LegacySchema.BASE_TABLES, String.class)).containsExactlyInAnyOrderElementsOf(TABLES);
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

    @Test
    void topHandCalculatedFactsSumAllLinesAndIgnoreRefundsUnpaidAndCurrentOrderStatus() throws Exception {
        var fixture = topFixture();
        var data = topData(fixture.token(), START, END, null);
        assertThat(data.get("basis").asString()).isEqualTo("PAID_AT_GROSS_QUANTITY");
        assertThat(data.get("top_n").asInt()).isEqualTo(10);
        assertThat(data.get("has_data").asBoolean()).isTrue();
        assertThat(data.get("items").size()).isEqualTo(3);
        assertThat(topQuantity(data, fixture.p1())).isEqualTo("10");
        assertThat(topQuantity(data, fixture.p2())).isEqualTo("1");
        assertThat(topQuantity(data, fixture.p3())).isEqualTo("1");
        assertThat(data.get("items").get(1).get("product_id").asString()).isEqualTo(fixture.p2().toString());
        assertThat(data.get("items").get(2).get("product_id").asString()).isEqualTo(fixture.p3().toString());
        assertTransaction();
        topRefund(fixture.owner(), fixture.o1(), "ANOTHER", "SUCCEEDED", "5.00");
        probe.reset();
        assertThat(topData(fixture.token(), START, END, null)).isEqualTo(data);
        assertTransaction();
    }

    @Test
    void topCurrentRenameAndOffShelfDoNotChangeQuantityOrV08HistoricalSnapshots() throws Exception {
        var fixture = topFixture();
        jdbc.update("UPDATE product SET name = '新商品名称', status = 'OFF_SHELF' WHERE merchant_id = ? AND id = ?", fixture.owner(), fixture.p1());
        var data = topData(fixture.token(), START, END, "50");
        assertThat(data.get("items").size()).isEqualTo(3);
        assertThat(data.get("items").get(0).get("product_name").asString()).isEqualTo("新商品名称");
        assertThat(topQuantity(data, fixture.p1())).isEqualTo("10");
        var historical = json.readTree(mvc.perform(get("/api/v1/orders/" + fixture.o1()).header("Authorization", "Bearer " + fixture.token()))
                .andExpect(status().isOk()).andReturn().getResponse().getContentAsString()).get("data").get("items");
        assertThat(historical.size()).isEqualTo(3);
        for (var item : historical) assertThat(item.get("product_name").asString()).isEqualTo("历史商品快照");
        assertTransaction();
    }

    @Test
    void topLimitsStableNumericTiesAndManyProductsStillUseOneSelect() throws Exception {
        var fixture = topFixture();
        for (int i = 0; i < 52; i++) {
            long product = topProduct(fixture.owner(), "EXTRA" + i, "追加商品" + i);
            topItem(fixture.owner(), fixture.o1(), i + 4L, product, 1L);
        }
        var expectedIds = products.entrySet().stream().filter(entry -> entry.getValue().equals(fixture.owner()))
                .map(Map.Entry::getKey).sorted().toList();
        for (String limit : new String[]{null, "1", "10", "50"}) {
            probe.reset();
            var data = topData(fixture.token(), START, END, limit);
            int expected = limit == null ? 10 : Integer.parseInt(limit);
            assertThat(data.get("top_n").asInt()).isEqualTo(expected);
            assertThat(data.get("items").size()).isEqualTo(expected);
            for (int i = 0; i < expected; i++) {
                var item = data.get("items").get(i);
                assertThat(item.get("rank").asInt()).isEqualTo(i + 1);
                assertThat(item.get("product_id").asString()).isEqualTo(expectedIds.get(i).toString());
            }
            assertTransaction();
        }
    }

    @Test
    void topEmptyIntervalAndPaidOrdersWithoutItemsAreSuccessfulEmptyRankings() throws Exception {
        var fixture = topFixture();
        order(fixture.owner(), "NO_ITEMS", "10.00", "2026-11-06T02:00:00Z", "PAID");
        var data = topData(fixture.token(), "2026-11-05T16:00:00Z", "2026-11-06T16:00:00Z", "50");
        assertThat(data.get("has_data").asBoolean()).isFalse();
        assertThat(data.get("items").isEmpty()).isTrue();
        assertThat(data.get("top_n").asInt()).isEqualTo(50);
        assertTransaction();
    }

    @Test
    void topMaximumUnsignedQuantitiesAggregateExactly() throws Exception {
        var fixture = topFixture();
        long product = topProduct(fixture.owner(), "MAX", "大数量商品");
        long order = order(fixture.owner(), "MAX", "0.00", "2026-11-06T02:00:00Z", "PAID");
        topItem(fixture.owner(), order, 1L, product, 4294967295L);
        topItem(fixture.owner(), order, 2L, product, 4294967295L);
        var data = topData(fixture.token(), START, END, "1");
        assertThat(data.get("items").get(0).get("product_id").asString()).isEqualTo(Long.toString(product));
        assertThat(data.get("items").get(0).get("quantity").isString()).isTrue();
        assertThat(data.get("items").get(0).get("quantity").asString()).isEqualTo("8589934590");
        assertTransaction();
    }

    @Test
    void topDefaultUsesExistingClockOnceAndExcludesToday() throws Exception {
        var fixture = topFixture();
        long today = order(fixture.owner(), "TODAY", "0.00", "2026-11-08T02:00:00Z", "PAID");
        topItem(fixture.owner(), today, 1L, fixture.p1(), 100L);
        doReturn(Instant.parse("2026-11-08T01:00:00Z")).when(clock).instant();
        clearInvocations(clock);
        var data = topData(fixture.token(), null, null, null);
        assertThat(topQuantity(data, fixture.p1())).isEqualTo("10");
        assertThat(data.get("interval").get("start_time").asString()).isEqualTo("2026-10-31T16:00:00.000Z");
        assertThat(data.get("interval").get("end_time").asString()).isEqualTo("2026-11-07T16:00:00.000Z");
        verify(clock).instant();
    }

    @Test
    void topPaymentRangeIsLeftClosedRightOpenAtMillisecondBoundaries() throws Exception {
        var fixture = topFixture();
        long product = topProduct(fixture.owner(), "BOUND", "边界商品");
        String[] times = {START, "2026-10-31T15:59:59.999Z", "2026-11-07T15:59:59.999Z", END};
        long[] quantities = {2, 100, 3, 100};
        for (int i = 0; i < times.length; i++) {
            long order = order(fixture.owner(), "BOUND" + i, "0.00", times[i], "PAID");
            topItem(fixture.owner(), order, 1L, product, quantities[i]);
        }
        assertThat(topQuantity(topData(fixture.token(), START, END, null), product)).isEqualTo("5");
    }

    @Test
    void topPartialShanghaiMidnightRangePreservesOffsetAndMillisecondPrecision() throws Exception {
        var fixture = topFixture();
        long product = topProduct(fixture.owner(), "MIDNIGHT", "跨日商品");
        long before = order(fixture.owner(), "MIDNIGHT1", "0.00", "2026-11-02T15:59:59.999Z", "PAID");
        long after = order(fixture.owner(), "MIDNIGHT2", "0.00", "2026-11-02T16:00:00Z", "PAID");
        long end = order(fixture.owner(), "MIDNIGHT3", "0.00", "2026-11-02T16:00:00.001Z", "PAID");
        topItem(fixture.owner(), before, 1L, product, 2L);
        topItem(fixture.owner(), after, 1L, product, 3L);
        topItem(fixture.owner(), end, 1L, product, 100L);
        var data = topData(fixture.token(), "2026-11-02T23:59:59.999+08:00", "2026-11-03T00:00:00.001+08:00", null);
        assertThat(data.get("items").size()).isEqualTo(1);
        assertThat(topQuantity(data, product)).isEqualTo("5");
    }

    @ParameterizedTest
    @CsvSource({"1970-01-01T00:00:01Z,1970-01-01T00:00:01.001Z",
            "3001-01-18T23:59:59.999Z,3001-01-19T00:00:00Z"})
    void topInheritsTechnicalRangeEndpointsThroughRealJdbc(String start, String end) throws Exception {
        var fixture = topFixture();
        long order = order(fixture.owner(), "TECHNICAL", "0.00", start, "PAID");
        topItem(fixture.owner(), order, 1L, fixture.p1(), 7L);
        var data = topData(fixture.token(), start, end, null);
        assertThat(data.get("items").size()).isEqualTo(1);
        assertThat(topQuantity(data, fixture.p1())).isEqualTo("7");
    }

    @Test
    void topTenantConditionsIsolateSameSkuAndCurrentName() throws Exception {
        var fixture = topFixture();
        long foreignProduct = topProduct(merchantB, "P1", "商品A");
        long foreignOrder = jdbc.queryForObject("SELECT id FROM orders WHERE merchant_id = ? AND order_no = 'O1'", Long.class, merchantB);
        topItem(merchantB, foreignOrder, 1L, foreignProduct, 1000L);
        assertThat(topQuantity(topData(fixture.token(), START, END, null), fixture.p1())).isEqualTo("10");
        probe.reset();
        var foreign = topData(tokenB, START, END, null);
        assertThat(foreign.get("items").size()).isEqualTo(1);
        assertThat(topQuantity(foreign, foreignProduct)).isEqualTo("1000");
        probe.reset();
        mvc.perform(get(TOP_PATH).header("Authorization", "Bearer " + fixture.token()).param("time_zone", "Asia/Shanghai")
                        .param("merchant_id", merchantB.toString()))
                .andExpect(status().isBadRequest()).andExpect(jsonPath("$.code").value("PARAM_INVALID"));
        assertThat(probe.queries).isEmpty();
    }

    @ParameterizedTest
    @ValueSource(strings = {"0", "-1", "51", "1.5", "", "abc", "1 OR 1=1"})
    void topInvalidLimitsNeverReachTheAggregate(String value) throws Exception {
        mvc.perform(get(TOP_PATH).header("Authorization", "Bearer " + tokenA).param("time_zone", "Asia/Shanghai").param("top_n", value))
                .andExpect(status().isBadRequest()).andExpect(jsonPath("$.code").value("PARAM_INVALID"));
        assertThat(probe.queries).isEmpty();
    }

    @Test
    void topRepeatedUnknownAndBodyInputsRemainInvalidWhileV09StillRejectsTopN() throws Exception {
        mvc.perform(get(TOP_PATH).header("Authorization", "Bearer " + tokenA).param("time_zone", "Asia/Shanghai").param("top_n", "10", "10"))
                .andExpect(status().isBadRequest());
        mvc.perform(get(TOP_PATH).header("Authorization", "Bearer " + tokenA).param("time_zone", "Asia/Shanghai").param("limit", "10"))
                .andExpect(status().isBadRequest());
        mvc.perform(get(TOP_PATH).header("Authorization", "Bearer " + tokenA).param("time_zone", "Asia/Shanghai").content("{}"))
                .andExpect(status().isBadRequest());
        mvc.perform(get(PATH).header("Authorization", "Bearer " + tokenA).param("time_zone", "Asia/Shanghai").param("top_n", "10"))
                .andExpect(status().isBadRequest());
        assertThat(probe.queries).isEmpty();
    }

    @Test
    void topAuthenticationAndAdminRestrictionsArePreserved() throws Exception {
        mvc.perform(get(TOP_PATH).param("time_zone", "Asia/Shanghai")).andExpect(status().isUnauthorized());
        mvc.perform(get(TOP_PATH).param("time_zone", "Asia/Shanghai").header("Authorization", "Bearer " + "A".repeat(43)))
                .andExpect(status().isUnauthorized());
        mvc.perform(get(TOP_PATH).param("time_zone", "Asia/Shanghai").header("Authorization", "Bearer " + adminToken))
                .andExpect(status().isForbidden()).andExpect(jsonPath("$.code").value("MERCHANT_SCOPE_REQUIRED"));
        redis.delete(tokenKey(tokenA));
        mvc.perform(get(TOP_PATH).param("time_zone", "Asia/Shanghai").header("Authorization", "Bearer " + tokenA))
                .andExpect(status().isUnauthorized());
        assertThat(probe.queries).isEmpty();
    }

    @ParameterizedTest
    @ValueSource(strings = {"user", "merchant"})
    void topDisabledIdentityCannotReachAggregate(String target) throws Exception {
        if (target.equals("user")) jdbc.update("UPDATE sys_user SET status = 'DISABLED' WHERE id = ? AND merchant_id = ?", userA, merchantA);
        else jdbc.update("UPDATE merchant SET status = 'DISABLED' WHERE id = ?", merchantA);
        mvc.perform(get(TOP_PATH).param("time_zone", "Asia/Shanghai").header("Authorization", "Bearer " + tokenA))
                .andExpect(status().isForbidden()).andExpect(jsonPath("$.code").value("ACCOUNT_DISABLED"));
        assertThat(probe.queries).isEmpty();
    }

    @Test
    void topDatabaseAndRedisFailuresNeverBecomeEmptySuccess() throws Exception {
        doThrow(new DataAccessResourceFailureException("排行数据故障注入")).when(analytics).topProducts(eq(merchantA), any());
        mvc.perform(get(TOP_PATH).param("time_zone", "Asia/Shanghai").header("Authorization", "Bearer " + tokenA))
                .andExpect(status().isServiceUnavailable()).andExpect(jsonPath("$.code").value("DATA_SERVICE_UNAVAILABLE"));
        doThrow(new RedisConnectionFailureException("排行认证故障注入"))
                .when(redis).execute(org.mockito.ArgumentMatchers.<RedisScript<String>>any(), anyList());
        mvc.perform(get(TOP_PATH).param("time_zone", "Asia/Shanghai").header("Authorization", "Bearer " + tokenA))
                .andExpect(status().isServiceUnavailable()).andExpect(jsonPath("$.code").value("AUTH_STATE_UNAVAILABLE"));
    }

    @Test
    void topMissingProductAssociationIs500WithoutBreakingAnyForeignKey() throws Exception {
        doReturn(List.of(new AnalyticsMapper.TopProductRow(productA, null, BigDecimal.TEN)))
                .when(analytics).topProducts(eq(merchantA), any());
        mvc.perform(get(TOP_PATH).param("time_zone", "Asia/Shanghai").header("Authorization", "Bearer " + tokenA))
                .andExpect(status().isInternalServerError()).andExpect(jsonPath("$.code").value("INTERNAL_ERROR"))
                .andExpect(jsonPath("$.data").value(org.hamcrest.Matchers.nullValue()));
        assertThat(probe.queries).isEmpty();
    }

    @Test
    void topRealSlowSqlIsCancelledAndMappedTo504() throws Exception {
        probe.delayNext = true;
        long started = System.nanoTime();
        mvc.perform(get(TOP_PATH).param("time_zone", "Asia/Shanghai").param("start_time", START).param("end_time", END)
                        .header("Authorization", "Bearer " + tokenA))
                .andExpect(status().isGatewayTimeout()).andExpect(jsonPath("$.code").value("TOOL_TIMEOUT"))
                .andExpect(jsonPath("$.data").value(org.hamcrest.Matchers.nullValue()));
        long elapsed = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - started);
        assertThat(elapsed).isBetween(1000L, 15000L);
        assertTransaction();
        assertThat(jdbc.queryForObject("SELECT 1", Integer.class)).isEqualTo(1);
        System.out.println("V10 SQL timeout elapsed_ms=" + elapsed);
    }

    @Test
    void topReadSuspendsOuterWriteAndDoesNotExposeUncommittedCurrentName() {
        var outer = new TransactionTemplate(transactions);
        outer.setIsolationLevel(TransactionDefinition.ISOLATION_READ_COMMITTED);
        outer.executeWithoutResult(status -> {
            jdbc.update("UPDATE product SET name = '未提交名称' WHERE merchant_id = ? AND id = ?", merchantA, productA);
            try {
                var data = topData(tokenA, START, END, null);
                assertThat(data.get("items").get(0).get("product_name").asString()).isEqualTo("统计临时商品");
            } catch (Exception exception) { throw new IllegalStateException("独立排行读取失败", exception); }
            assertTransaction();
            assertThat(jdbc.queryForObject("SELECT name FROM product WHERE merchant_id = ? AND id = ?", String.class, merchantA, productA)).isEqualTo("未提交名称");
            status.setRollbackOnly();
        });
        assertThat(jdbc.queryForObject("SELECT name FROM product WHERE merchant_id = ? AND id = ?", String.class, merchantA, productA)).isEqualTo("统计临时商品");
    }

    @Test
    void topReadDoesNotRenewTheExactToken() throws Exception {
        String key = tokenKey(tokenA);
        assertThat(redis.expire(key, Duration.ofSeconds(120))).isTrue();
        Long before = redis.getExpire(key, TimeUnit.MILLISECONDS);
        topData(tokenA, START, END, null);
        Long after = redis.getExpire(key, TimeUnit.MILLISECONDS);
        assertThat(before).isPositive();
        assertThat(after).isPositive().isLessThanOrEqualTo(before);
        assertThat(redis.hasKey(key)).isTrue();
    }

    @Test
    void topExplainJsonUsesActualMappedSqlAndExistingIndexes() throws Exception {
        var fixture = topFixture();
        var configuration = sqlSessions.getConfiguration();
        var mapped = configuration.getMappedStatement(AnalyticsMapper.class.getName() + ".topProducts");
        var range = new StatisticsQuery(Instant.parse(START), Instant.parse(END));
        var parameters = Map.of("merchantId", fixture.owner(), "query", new TopProductsQuery(range, 50));
        var bound = mapped.getBoundSql(parameters);
        try (var connection = source.getConnection(); var statement = connection.prepareStatement("EXPLAIN FORMAT=JSON " + bound.getSql())) {
            statement.setQueryTimeout(5);
            configuration.newParameterHandler(mapped, parameters, bound).setParameters(statement);
            try (var result = statement.executeQuery()) {
                assertThat(result.next()).isTrue();
                var plan = json.readTree(result.getString(1));
                assertThat(plan.get("query_block")).isNotNull();
                assertThat(plan.toString()).contains("\"table_name\":\"o\"", "\"table_name\":\"oi\"", "\"table_name\":\"p\"");
                System.out.println("V10 EXPLAIN JSON: " + plan);
            }
        }
    }

    @Test
    void refundFactsAggregateOnlySuccessWithSeparateCountsAndOneRead() throws Exception {
        assertRefundTotals(refundData(tokenA, START, END), "30.00", "2", "1", true);
        assertTransaction();
    }

    @Test
    void refundSingleSuccessAndEqualAmountsAcrossDaysAreNotDeduplicated() throws Exception {
        refundAt(merchantA, firstOrder, "EQUAL1", "SUCCEEDED", "20.00", "2026-11-05T02:00:00Z");
        assertRefundTotals(refundData(tokenA, "2026-11-04T16:00:00Z", "2026-11-05T16:00:00Z"), "20.00", "1", "1", true);
        assertTransaction();
        refundAt(merchantA, firstOrder, "EQUAL2", "SUCCEEDED", "20.00", "2026-11-06T02:00:00Z");
        probe.reset();
        assertRefundTotals(refundData(tokenA, "2026-11-04T16:00:00Z", END), "40.00", "2", "1", true);
        assertTransaction();
    }

    @Test
    void refundExactCentsOnDifferentOrdersCountBothOrders() throws Exception {
        long other = order(merchantA, "CENTS", "1.00", "2026-11-01T02:00:00Z", "PAID");
        refundAt(merchantA, firstOrder, "CENT1", "SUCCEEDED", "0.01", "2026-11-05T02:00:00Z");
        refundAt(merchantA, other, "CENT2", "SUCCEEDED", "0.02", "2026-11-05T03:00:00Z");
        assertRefundTotals(refundData(tokenA, "2026-11-04T16:00:00Z", "2026-11-05T16:00:00Z"), "0.03", "2", "2", true);
        assertTransaction();
    }

    @Test
    void refundMaximumAmountsOnFullyPaidOrdersAreNotClamped() throws Exception {
        for (int i = 0; i < 2; i++) {
            long paid = order(merchantA, "REFUND_MAX" + i, "9999999999.99", "2026-11-01T02:00:00Z", "PAID");
            refundAt(merchantA, paid, "REFUND_MAX" + i, "SUCCEEDED", "9999999999.99", "2026-11-05T02:00:00Z");
        }
        assertRefundTotals(refundData(tokenA, "2026-11-04T16:00:00Z", "2026-11-05T16:00:00Z"), "19999999999.98", "2", "2", true);
        assertTransaction();
    }

    @Test
    void refundManyRecordsStillUseOneAggregateAndNoItemJoin() throws Exception {
        for (int i = 0; i < 25; i++) refundAt(merchantA, firstOrder, "MANY" + i, "SUCCEEDED", "0.01", "2026-11-05T02:00:00Z");
        item(3L);
        item(4L);
        assertRefundTotals(refundData(tokenA, "2026-11-04T16:00:00Z", "2026-11-05T16:00:00Z"), "0.25", "25", "1", true);
        assertTransaction();
    }

    @Test
    void refundEmptyAndOnlyNonSuccessRecordsReturnZeroWithOneSelect() throws Exception {
        assertRefundTotals(refundData(tokenA, "2026-11-04T16:00:00Z", "2026-11-05T16:00:00Z"), "0.00", "0", "0", false);
        assertTransaction();
        refundAt(merchantA, firstOrder, "NOT_SUCCESS1", "FAILED", "2.00", "2026-11-05T02:00:00Z");
        refundAt(merchantA, firstOrder, "NOT_SUCCESS2", "PROCESSING", "3.00", "2026-11-05T02:00:00Z");
        probe.reset();
        assertRefundTotals(refundData(tokenA, "2026-11-04T16:00:00Z", "2026-11-05T16:00:00Z"), "0.00", "0", "0", false);
        assertTransaction();
    }

    @Test
    void refundPreviousPeriodPaymentAndPaidThenCancelledOrderCountInCurrentPeriod() throws Exception {
        long earlier = order(merchantA, "REFUND_PREVIOUS", "100.00", "2026-10-30T02:00:00Z", "PAID");
        long cancelled = order(merchantA, "REFUND_CANCELLED", "50.00", "2026-10-30T03:00:00Z", "CANCELLED");
        refundAt(merchantA, earlier, "CROSS_PERIOD", "SUCCEEDED", "20.00", "2026-11-04T02:00:00Z");
        refundAt(merchantA, cancelled, "AFTER_CANCEL", "SUCCEEDED", "7.00", "2026-11-05T02:00:00Z");
        assertRefundTotals(refundData(tokenA, START, END), "57.00", "4", "3", true);
        assertTransaction();
    }

    @Test
    void refundSuccessRangeIncludesStartAndExcludesEndToTheMillisecond() throws Exception {
        long earlier = order(merchantA, "REFUND_BOUND", "100.00", "2026-10-30T02:00:00Z", "PAID");
        String[] times = {START, "2026-10-31T15:59:59.999Z", "2026-11-07T15:59:59.999Z", END};
        String[] amounts = {"1.23", "8.88", "3.45", "2.34"};
        for (int i = 0; i < times.length; i++) refundAt(merchantA, earlier, "REFUND_BOUND" + i, "SUCCEEDED", amounts[i], times[i]);
        assertRefundTotals(refundData(tokenA, START, END), "34.68", "4", "2", true);
        assertTransaction();
    }

    @Test
    void refundShanghaiMidnightAndExplicitOffsetsUseUtcBoundsWithoutClock() throws Exception {
        refundAt(merchantA, firstOrder, "MIDNIGHT1", "SUCCEEDED", "1.23", "2026-11-02T15:59:59.999Z");
        refundAt(merchantA, firstOrder, "MIDNIGHT2", "SUCCEEDED", "3.45", "2026-11-02T16:00:00Z");
        refundAt(merchantA, firstOrder, "MIDNIGHT3", "SUCCEEDED", "9.00", "2026-11-02T16:00:00.001Z");
        clearInvocations(clock);
        var data = refundData(tokenA, "2026-11-02T23:59:59.999+08:00", "2026-11-03T00:00:00.001+08:00");
        assertRefundTotals(data, "4.68", "2", "1", true);
        assertThat(data.get("interval").get("start_time").asString()).isEqualTo("2026-11-02T15:59:59.999Z");
        assertTransaction();
        verifyNoInteractions(clock);
    }

    @Test
    void refundDefaultReadsClockOnceAndExcludesToday() throws Exception {
        refundAt(merchantA, firstOrder, "TODAY", "SUCCEEDED", "5.00", "2026-11-08T02:00:00Z");
        doReturn(Instant.parse("2026-11-08T01:00:00Z")).when(clock).instant();
        clearInvocations(clock);
        var data = refundData(tokenA, null, null);
        assertRefundTotals(data, "30.00", "2", "1", true);
        assertThat(data.get("interval").get("start_time").asString()).isEqualTo("2026-10-31T16:00:00.000Z");
        assertThat(data.get("interval").get("end_time").asString()).isEqualTo("2026-11-07T16:00:00.000Z");
        verify(clock).instant();
        assertTransaction();
    }

    @ParameterizedTest
    @CsvSource({"2026-11-01T00:00:00Z,,Asia/Shanghai", ",2026-11-08T00:00:00Z,Asia/Shanghai",
            "2026-11-08T00:00:00Z,2026-11-01T00:00:00Z,Asia/Shanghai",
            "2025-01-01T00:00:00Z,2026-11-08T00:00:00Z,Asia/Shanghai",
            "2026-11-01T00:00:00.0000Z,2026-11-08T00:00:00Z,Asia/Shanghai",
            "2026-11-01T00:00:00Z,2026-11-08T00:00:00Z,UTC",
            "1970-01-01T00:00:00Z,1970-01-01T00:00:01Z,Asia/Shanghai",
            "3001-01-18T00:00:00Z,3001-01-19T00:00:00.001Z,Asia/Shanghai"})
    void refundInvalidTimesFailBeforeAggregate(String start, String end, String zone) throws Exception {
        var request = get(REFUND_PATH).header("Authorization", "Bearer " + tokenA).param("time_zone", zone);
        if (start != null) request.param("start_time", start);
        if (end != null) request.param("end_time", end);
        mvc.perform(request).andExpect(status().isBadRequest()).andExpect(jsonPath("$.code").value("PARAM_INVALID"));
        assertThat(probe.queries).isEmpty();
    }

    @Test
    void refundTenantScopeSeparatesIdenticalNumbersAndIgnoresForgedHeader() throws Exception {
        long other = order(merchantB, "REFUND_B", "100.00", "2026-11-01T02:00:00Z", "PAID");
        refundAt(merchantB, other, "R1", "SUCCEEDED", "80.00", "2026-11-02T02:00:00Z");
        var data = json.readTree(mvc.perform(get(REFUND_PATH).param("time_zone", "Asia/Shanghai")
                        .param("start_time", START).param("end_time", END).header("Authorization", "Bearer " + tokenA)
                        .header("X-Merchant-ID", merchantB))
                .andExpect(status().isOk()).andReturn().getResponse().getContentAsString()).get("data");
        assertRefundTotals(data, "30.00", "2", "1", true);
        assertTransaction();
        probe.reset();
        assertRefundTotals(refundData(tokenB, START, END), "80.00", "1", "1", true);
        assertTransaction();
    }

    @Test
    void refundQueryWhitelistDuplicatesAndBodyFailBeforeAggregate() throws Exception {
        for (String name : List.of("merchant_id", "top_n", "page", "page_size", "status", "unknown")) {
            mvc.perform(get(REFUND_PATH).header("Authorization", "Bearer " + tokenA).param("time_zone", "Asia/Shanghai").param(name, "1 OR 1=1"))
                    .andExpect(status().isBadRequest()).andExpect(jsonPath("$.code").value("PARAM_INVALID"));
        }
        mvc.perform(get(REFUND_PATH).header("Authorization", "Bearer " + tokenA).param("time_zone", "Asia/Shanghai", "Asia/Shanghai"))
                .andExpect(status().isBadRequest());
        mvc.perform(get(REFUND_PATH).header("Authorization", "Bearer " + tokenA).param("time_zone", "Asia/Shanghai").content("{}"))
                .andExpect(status().isBadRequest());
        assertThat(probe.queries).isEmpty();
    }

    @Test
    void refundMissingInvalidRevokedTokensAndAdminCannotQuery() throws Exception {
        mvc.perform(get(REFUND_PATH).param("time_zone", "Asia/Shanghai")).andExpect(status().isUnauthorized());
        mvc.perform(get(REFUND_PATH).param("time_zone", "Asia/Shanghai").header("Authorization", "Bearer " + "A".repeat(43)))
                .andExpect(status().isUnauthorized());
        mvc.perform(get(REFUND_PATH).param("time_zone", "Asia/Shanghai").header("Authorization", "Bearer " + adminToken))
                .andExpect(status().isForbidden()).andExpect(jsonPath("$.code").value("MERCHANT_SCOPE_REQUIRED"));
        redis.delete(tokenKey(tokenA));
        mvc.perform(get(REFUND_PATH).param("time_zone", "Asia/Shanghai").header("Authorization", "Bearer " + tokenA))
                .andExpect(status().isUnauthorized());
        assertThat(probe.queries).isEmpty();
    }

    @ParameterizedTest
    @ValueSource(strings = {"user", "merchant"})
    void refundDisabledIdentityCannotQuery(String target) throws Exception {
        if (target.equals("user")) jdbc.update("UPDATE sys_user SET status = 'DISABLED' WHERE id = ? AND merchant_id = ?", userA, merchantA);
        else jdbc.update("UPDATE merchant SET status = 'DISABLED' WHERE id = ?", merchantA);
        mvc.perform(get(REFUND_PATH).param("time_zone", "Asia/Shanghai").header("Authorization", "Bearer " + tokenA))
                .andExpect(status().isForbidden()).andExpect(jsonPath("$.code").value("ACCOUNT_DISABLED"));
        assertThat(probe.queries).isEmpty();
    }

    @Test
    void refundDatabaseAndRedisFailuresDoNotBecomeZeroSuccess() throws Exception {
        doThrow(new DataAccessResourceFailureException("退款统计数据故障注入")).when(analytics).refundSummary(eq(merchantA), any());
        mvc.perform(get(REFUND_PATH).param("time_zone", "Asia/Shanghai").header("Authorization", "Bearer " + tokenA))
                .andExpect(status().isServiceUnavailable()).andExpect(jsonPath("$.code").value("DATA_SERVICE_UNAVAILABLE"))
                .andExpect(jsonPath("$.data").value(org.hamcrest.Matchers.nullValue()));
        doThrow(new RedisConnectionFailureException("退款统计认证故障注入"))
                .when(redis).execute(org.mockito.ArgumentMatchers.<RedisScript<String>>any(), anyList());
        mvc.perform(get(REFUND_PATH).param("time_zone", "Asia/Shanghai").header("Authorization", "Bearer " + tokenA))
                .andExpect(status().isServiceUnavailable()).andExpect(jsonPath("$.code").value("AUTH_STATE_UNAVAILABLE"));
    }

    @Test
    void refundRealSlowSqlWithoutGroupByIsCancelledAndMappedTo504() throws Exception {
        assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM refund WHERE merchant_id = ? AND status = 'SUCCEEDED'", Long.class, merchantA)).isPositive();
        probe.delayRefundNext = true;
        long started = System.nanoTime();
        mvc.perform(get(REFUND_PATH).param("time_zone", "Asia/Shanghai").param("start_time", START).param("end_time", END)
                        .header("Authorization", "Bearer " + tokenA))
                .andExpect(status().isGatewayTimeout()).andExpect(jsonPath("$.code").value("TOOL_TIMEOUT"))
                .andExpect(jsonPath("$.data").value(org.hamcrest.Matchers.nullValue()));
        long elapsed = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - started);
        assertThat(probe.refundDelayApplied).isTrue();
        assertThat(elapsed).isBetween(1000L, 15000L);
        assertTransaction();
        assertThat(jdbc.queryForObject("SELECT 1", Integer.class)).isEqualTo(1);
        System.out.println("V11 真实 SQL 超时取消通过，耗时毫秒：" + elapsed);
    }

    @Test
    void refundReadSuspendsOuterWriteAndRestoresItsTransaction() {
        var outer = new TransactionTemplate(transactions);
        outer.setIsolationLevel(TransactionDefinition.ISOLATION_READ_COMMITTED);
        outer.executeWithoutResult(status -> {
            jdbc.update("UPDATE refund SET amount = 19.00 WHERE merchant_id = ? AND refund_no = 'R1'", merchantA);
            try { assertRefundTotals(refundData(tokenA, START, END), "30.00", "2", "1", true); }
            catch (Exception exception) { throw new IllegalStateException("独立退款统计读取失败", exception); }
            assertTransaction();
            assertThat(jdbc.queryForObject("SELECT amount FROM refund WHERE merchant_id = ? AND refund_no = 'R1'", BigDecimal.class, merchantA)).isEqualByComparingTo("19.00");
            status.setRollbackOnly();
        });
        assertThat(jdbc.queryForObject("SELECT amount FROM refund WHERE merchant_id = ? AND refund_no = 'R1'", BigDecimal.class, merchantA)).isEqualByComparingTo("20.00");
    }

    @Test
    void refundReadDoesNotRenewTokenOrChangePaymentAndRefundFacts() throws Exception {
        String key = tokenKey(tokenA);
        assertThat(redis.expire(key, Duration.ofSeconds(120))).isTrue();
        Long before = redis.getExpire(key, TimeUnit.MILLISECONDS);
        var payments = jdbc.queryForList("SELECT * FROM orders WHERE merchant_id = ? ORDER BY id", merchantA);
        var facts = jdbc.queryForList("SELECT * FROM refund WHERE merchant_id = ? ORDER BY id", merchantA);
        refundData(tokenA, START, END);
        Long after = redis.getExpire(key, TimeUnit.MILLISECONDS);
        assertThat(before).isPositive();
        assertThat(after).isPositive().isLessThanOrEqualTo(before);
        assertThat(redis.hasKey(key)).isTrue();
        assertThat(jdbc.queryForList("SELECT * FROM orders WHERE merchant_id = ? ORDER BY id", merchantA)).isEqualTo(payments);
        assertThat(jdbc.queryForList("SELECT * FROM refund WHERE merchant_id = ? ORDER BY id", merchantA)).isEqualTo(facts);
    }

    @Test
    void refundExplainJsonUsesActualMappedSqlAndRecordsIndexAndDedupCost() throws Exception {
        var configuration = sqlSessions.getConfiguration();
        var mapped = configuration.getMappedStatement(AnalyticsMapper.class.getName() + ".refundSummary");
        var parameters = Map.of("merchantId", merchantA, "query", new StatisticsQuery(Instant.parse(START), Instant.parse(END)));
        var bound = mapped.getBoundSql(parameters);
        try (var connection = source.getConnection(); var statement = connection.prepareStatement("EXPLAIN FORMAT=JSON " + bound.getSql())) {
            statement.setQueryTimeout(5);
            configuration.newParameterHandler(mapped, parameters, bound).setParameters(statement);
            try (var result = statement.executeQuery()) {
                assertThat(result.next()).isTrue();
                var plan = json.readTree(result.getString(1));
                assertThat(plan.get("query_block")).isNotNull();
                assertThat(plan.toString()).contains("\"table_name\":\"r\"", "idx_refund_merchant_success", "rows_examined_per_scan", "cost_info");
                System.out.println("V11 EXPLAIN JSON（扫描、回表及去重成本按实际计划读取）：" + plan);
            }
        }
    }

    private void refundAt(Long owner, Long order, String number, String status, String amount, String at) {
        // 调用方使用已支付订单；申请与成功可发生在同一毫秒，金额必须满足支付及退款累计边界。
        long id = insert("INSERT INTO refund (merchant_id, order_id, refund_no, status, amount, requested_at, succeeded_at) VALUES (?, ?, ?, ?, ?, ?, ?)",
                owner, order, number, status, new BigDecimal(amount), utc(at), status.equals("SUCCEEDED") ? utc(at) : null);
        refunds.put(id, owner);
    }

    private JsonNode refundData(String token, String start, String end) throws Exception {
        var request = get(REFUND_PATH).header("Authorization", "Bearer " + token).param("time_zone", "Asia/Shanghai");
        if (start != null) request.param("start_time", start);
        if (end != null) request.param("end_time", end);
        return json.readTree(mvc.perform(request).andExpect(status().isOk()).andReturn().getResponse().getContentAsString()).get("data");
    }

    private void assertRefundTotals(JsonNode data, String amount, String count, String orderCount, boolean hasData) {
        assertThat(data.get("refund_amount").asString()).isEqualTo(amount);
        assertThat(data.get("refund_count").asString()).isEqualTo(count);
        assertThat(data.get("refunded_order_count").asString()).isEqualTo(orderCount);
        assertThat(data.get("has_data").asBoolean()).isEqualTo(hasData);
        assertThat(data.get("currency").asString()).isEqualTo("CNY");
        assertThat(data.get("basis").asString()).isEqualTo("SUCCEEDED_AT");
    }

    private record TopFixture(Long owner, Long p1, Long p2, Long p3, Long o1, String token) { }

    private TopFixture topFixture() throws Exception {
        // 独立商家与订单，避免改变 V09 共用夹具的金额、时间和原有断言。
        String name = "tp" + UUID.randomUUID().toString().replace("-", "").substring(0, 20);
        long owner = merchant(name);
        user(owner, name, "MERCHANT_ADMIN");
        long p1 = topProduct(owner, "P1", "商品A");
        long p2 = topProduct(owner, "P2", "商品B");
        long p3 = topProduct(owner, "P3", "商品C");
        long o1 = order(owner, "O1", "100.00", "2026-11-01T02:00:00Z", "PAID");
        long o2 = order(owner, "O2", "50.00", "2026-11-02T02:00:00Z", "COMPLETED");
        long o3 = order(owner, "O3", "40.00", "2026-11-04T02:00:00Z", "CANCELLED");
        long o4 = order(owner, "O4", "30.00", null, "CREATED");
        long o5 = order(owner, "O5", "0.00", "2026-11-03T02:00:00Z", "PAID");
        topItem(owner, o1, 1L, p1, 2L);
        topItem(owner, o1, 2L, p2, 1L);
        topItem(owner, o1, 3L, p1, 3L);
        topItem(owner, o2, 1L, p1, 4L);
        topItem(owner, o3, 1L, p1, 1L);
        topItem(owner, o4, 1L, p1, 100L);
        topItem(owner, o5, 1L, p3, 1L);
        topRefund(owner, o1, "R1", "SUCCEEDED", "20.00");
        topRefund(owner, o1, "R2", "SUCCEEDED", "10.00");
        String token = login(name);
        probe.reset();
        return new TopFixture(owner, p1, p2, p3, o1, token);
    }

    private long topProduct(Long owner, String sku, String name) {
        long id = insert("INSERT INTO product (merchant_id, sku, name, price) VALUES (?, ?, ?, 0.00)", owner, sku, name);
        products.put(id, owner); return id;
    }

    private void topItem(Long owner, Long order, Long line, Long product, Long quantity) {
        long id = insert("INSERT INTO order_item (merchant_id, order_id, line_no, product_id, product_name, unit_price, quantity, line_amount) VALUES (?, ?, ?, ?, '历史商品快照', 0.00, ?, 0.00)",
                owner, order, line, product, quantity);
        items.put(id, owner);
    }

    private void topRefund(Long owner, Long order, String number, String status, String amount) {
        var at = utc("2026-11-02T03:00:00Z");
        long id = insert("INSERT INTO refund (merchant_id, order_id, refund_no, status, amount, requested_at, succeeded_at) VALUES (?, ?, ?, ?, ?, ?, ?)",
                owner, order, number, status, new BigDecimal(amount), at, status.equals("SUCCEEDED") ? at.plusMinutes(1) : null);
        refunds.put(id, owner);
    }

    private JsonNode topData(String token, String start, String end, String topN) throws Exception {
        var request = get(TOP_PATH).header("Authorization", "Bearer " + token).param("time_zone", "Asia/Shanghai");
        if (start != null) request.param("start_time", start);
        if (end != null) request.param("end_time", end);
        if (topN != null) request.param("top_n", topN);
        return json.readTree(mvc.perform(request).andExpect(status().isOk()).andReturn().getResponse().getContentAsString()).get("data");
    }

    private String topQuantity(JsonNode data, Long product) {
        for (var item : data.get("items")) {
            if (item.get("product_id").asString().equals(product.toString())) return item.get("quantity").asString();
        }
        throw new AssertionError("预期的自有商品未出现在排行中");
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
