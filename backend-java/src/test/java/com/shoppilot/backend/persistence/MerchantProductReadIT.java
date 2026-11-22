package com.shoppilot.backend.persistence;

import com.shoppilot.backend.mapper.MerchantMapper;
import com.shoppilot.backend.mapper.ProductMapper;
import com.zaxxer.hikari.HikariDataSource;
import org.junit.jupiter.api.*;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc;
import org.springframework.boot.webmvc.test.autoconfigure.MockMvcPrint;
import org.springframework.dao.DataAccessResourceFailureException;
import org.springframework.data.redis.connection.lettuce.LettuceConnectionFactory;
import org.springframework.data.redis.core.ScanOptions;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.support.GeneratedKeyHolder;
import org.springframework.security.crypto.password.PasswordEncoder;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.test.context.bean.override.mockito.MockitoSpyBean;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.MvcResult;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

import java.math.BigDecimal;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.sql.Statement;
import java.time.Duration;
import java.time.LocalDateTime;
import java.util.*;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.doThrow;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.*;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.*;

/** 在专用库创建双商家夹具，HTTP 查询使用真实认证、Service、Mapper 和 MySQL。 */
@ActiveProfiles("auth-integration")
@SpringBootTest
@AutoConfigureMockMvc(print = MockMvcPrint.NONE)
class MerchantProductReadIT {
    private static final String PREFIX = "shop-pilot:test:read:" + UUID.randomUUID() + ":";
    private static final Set<String> TABLES = Set.of("merchant", "sys_user", "product", "orders", "order_item",
            "refund", "conversation", "agent_execution", "chat_message", "knowledge_document");
    private static Map<String, Long> baselineRows;
    private static Long baselineKeys;
    private static String passwordHash;
    @Autowired JdbcTemplate jdbc;
    @Autowired StringRedisTemplate redis;
    @Autowired MockMvc mvc;
    @Autowired JsonMapper json;
    @MockitoSpyBean MerchantMapper merchantMapper;
    @MockitoSpyBean ProductMapper productMapper;
    private final Map<Long, String> merchants = new LinkedHashMap<>();
    private final Map<Long, String> users = new LinkedHashMap<>();
    private final Map<Long, Long> products = new LinkedHashMap<>();
    private final List<Long> aProducts = new ArrayList<>();
    private Long merchantA;
    private Long merchantB;
    private Long foreignProduct;
    private String tokenA;
    private String tokenB;
    private String adminToken;

    @DynamicPropertySource
    static void dedicatedTargets(DynamicPropertyRegistry registry) {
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
        passwordHash = passwords.encode("read-integration-only");
        System.out.println("只读接口测试环境已校验：shop_pilot_auth_test，10 张表，UTC 会话，Redis DB 15。");
    }

    @BeforeEach
    void createOwnedTwoMerchantFixtures() throws Exception {
        assertDedicatedDatabase();
        String suffix = "br" + UUID.randomUUID().toString().replace("-", "").substring(0, 20);
        merchantA = merchant(suffix + "a");
        merchantB = merchant(suffix + "b");
        String userA = suffix + "a";
        String userB = suffix + "b";
        String admin = suffix + "s";
        user(merchantA, userA, "MERCHANT_ADMIN");
        user(merchantB, userB, "MERCHANT_ADMIN");
        user(null, admin, "SYSTEM_ADMIN");
        var sameTime = LocalDateTime.parse("2026-01-01T00:00:00");
        aProducts.add(product(merchantA, "SKU", "套餐100%_!\\😀组合", "30.00", "ON_SALE", sameTime));
        aProducts.add(product(merchantA, "sku", "套餐普通", "0.00", "OFF_SHELF", sameTime));
        aProducts.add(product(merchantA, "THIRD", "另一件", "9999999999.99", "ON_SALE", sameTime.plusDays(1).plusNanos(123000000)));
        aProducts.add(product(merchantA, "FOURTH", "不相关", "1.00", "OFF_SHELF", sameTime.minusDays(1)));
        foreignProduct = product(merchantB, "SKU", "套餐100%_!\\😀组合", "99.00", "ON_SALE", sameTime.plusYears(1));
        product(merchantB, "ONLY_B", "乙商家专属", "7.00", "ON_SALE", sameTime);
        tokenA = login(userA);
        tokenB = login(userB);
        adminToken = login(admin);
    }

    @AfterEach
    void removeOnlyOwnedKeysAndRows() {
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
            products.forEach((id, merchant) -> jdbc.update("DELETE FROM product WHERE id = ? AND merchant_id = ?", id, merchant));
            users.forEach((id, username) -> jdbc.update("DELETE FROM sys_user WHERE id = ? AND username = ?", id, username));
            merchants.forEach((id, code) -> jdbc.update("DELETE FROM merchant WHERE id = ? AND merchant_code = ?", id, code));
        }
        assertThat(rowCounts(jdbc)).isEqualTo(baselineRows);
        assertNoOwnedKeys(redis);
        assertThat(keyCount(redis)).isEqualTo(baselineKeys);
    }

    @AfterAll
    static void verifyAllDataRestored(@Autowired JdbcTemplate jdbc, @Autowired StringRedisTemplate redis) {
        if (baselineRows == null) return;
        assertThat(rowCounts(jdbc)).isEqualTo(baselineRows);
        assertNoOwnedKeys(redis);
        assertThat(keyCount(redis)).isEqualTo(baselineKeys);
        System.out.println("只读接口测试清理已校验：10 张表行数、Redis DB 15 总键数恢复，本次命名空间无残留。");
    }

    @Test
    void currentMerchantComesFromTrustedPrincipal() throws Exception {
        mvc.perform(get("/api/v1/merchants/me").header("Authorization", "Bearer " + tokenA))
                .andExpect(status().isOk()).andExpect(jsonPath("$.data.id").value(merchantA.toString()))
                .andExpect(jsonPath("$.data.status").value("ACTIVE"));
        mvc.perform(get("/api/v1/merchants/me").header("Authorization", "Bearer " + tokenB))
                .andExpect(status().isOk()).andExpect(jsonPath("$.data.id").value(merchantB.toString()));
    }

    @Test
    void paginationUsesCreatedTimeThenIdDescendingAndTenantScopedTotal() throws Exception {
        var first = data(mvc.perform(get("/api/v1/products").header("Authorization", "Bearer " + tokenA)
                .param("page_size", "2")).andExpect(status().isOk()).andReturn());
        assertThat(first.get("total").asString()).isEqualTo("4");
        assertThat(first.get("items").get(0).get("id").asString()).isEqualTo(aProducts.get(2).toString());
        assertThat(first.get("items").get(1).get("id").asString()).isEqualTo(aProducts.get(1).toString());
        var second = data(mvc.perform(get("/api/v1/products").header("Authorization", "Bearer " + tokenA)
                .param("page", "2").param("page_size", "2")).andExpect(status().isOk()).andReturn());
        assertThat(second.get("items").get(0).get("id").asString()).isEqualTo(aProducts.get(0).toString());
        assertThat(second.get("items").get(1).get("id").asString()).isEqualTo(aProducts.get(3).toString());
        mvc.perform(get("/api/v1/products").header("Authorization", "Bearer " + tokenA).param("page", "10000"))
                .andExpect(status().isOk()).andExpect(jsonPath("$.data.total").value("4"))
                .andExpect(jsonPath("$.data.items").isEmpty());
    }

    @Test
    void defaultsAndFiltersUseAndWithCaseSensitiveSku() throws Exception {
        mvc.perform(get("/api/v1/products").header("Authorization", "Bearer " + tokenA))
                .andExpect(status().isOk()).andExpect(jsonPath("$.data.page").value(1))
                .andExpect(jsonPath("$.data.page_size").value(20)).andExpect(jsonPath("$.data.total").value("4"));
        mvc.perform(get("/api/v1/products").header("Authorization", "Bearer " + tokenA)
                        .param("keyword", "套餐").param("sku", "SKU").param("status", "ON_SALE"))
                .andExpect(status().isOk()).andExpect(jsonPath("$.data.total").value("1"))
                .andExpect(jsonPath("$.data.items[0].id").value(aProducts.get(0).toString()));
        mvc.perform(get("/api/v1/products").header("Authorization", "Bearer " + tokenA).param("sku", "sku"))
                .andExpect(status().isOk()).andExpect(jsonPath("$.data.total").value("1"))
                .andExpect(jsonPath("$.data.items[0].price").value("0.00"));
        mvc.perform(get("/api/v1/products").header("Authorization", "Bearer " + tokenA)
                        .param("sku", "SKU").param("status", "OFF_SHELF"))
                .andExpect(status().isOk()).andExpect(jsonPath("$.data.total").value("0"));
    }

    @ParameterizedTest
    @ValueSource(strings = {"%", "_", "!", "\\", "😀"})
    void wildcardEscapeAndUnicodeKeywordsMatchLiteralNames(String keyword) throws Exception {
        mvc.perform(get("/api/v1/products").header("Authorization", "Bearer " + tokenA).param("keyword", keyword))
                .andExpect(status().isOk()).andExpect(jsonPath("$.data.total").value("1"))
                .andExpect(jsonPath("$.data.items[0].id").value(aProducts.get(0).toString()));
    }

    @Test
    void emptyAndWhitespaceKeywordPoliciesAreExplicit() throws Exception {
        mvc.perform(get("/api/v1/products").header("Authorization", "Bearer " + tokenA).param("keyword", ""))
                .andExpect(status().isOk()).andExpect(jsonPath("$.data.total").value("4"));
        mvc.perform(get("/api/v1/products").header("Authorization", "Bearer " + tokenA).param("keyword", " 套餐"))
                .andExpect(status().isOk()).andExpect(jsonPath("$.data.total").value("0"));
    }

    @Test
    void injectionPayloadCannotChangePredicateOrRevealForeignRows() throws Exception {
        for (String parameter : new String[]{"keyword", "sku"}) {
            mvc.perform(get("/api/v1/products").header("Authorization", "Bearer " + tokenA)
                            .param(parameter, "' OR 1=1 --"))
                    .andExpect(status().isOk()).andExpect(jsonPath("$.data.total").value("0"))
                    .andExpect(jsonPath("$.data.items").isEmpty());
        }
        mvc.perform(get("/api/v1/products").header("Authorization", "Bearer " + tokenA).param("keyword", "乙商家专属"))
                .andExpect(status().isOk()).andExpect(jsonPath("$.data.total").value("0"));
        mvc.perform(get("/api/v1/products").header("Authorization", "Bearer " + tokenB))
                .andExpect(status().isOk()).andExpect(jsonPath("$.data.total").value("2"));
    }

    @Test
    void detailRestoresUtcInstantAndExactDecimalSnapshot() throws Exception {
        mvc.perform(get("/api/v1/products/" + aProducts.get(2)).header("Authorization", "Bearer " + tokenA))
                .andExpect(status().isOk()).andExpect(jsonPath("$.data.id").value(aProducts.get(2).toString()))
                .andExpect(jsonPath("$.data.price").value("9999999999.99"))
                .andExpect(jsonPath("$.data.created_at").value("2026-01-02T00:00:00.123Z"))
                .andExpect(jsonPath("$.data.updated_at").value("2026-01-02T00:00:00.123Z"))
                .andExpect(jsonPath("$.data.merchant_id").doesNotExist());
    }

    @Test
    void foreignAndMissingProductHaveSame404() throws Exception {
        for (Long id : List.of(foreignProduct, Long.MAX_VALUE)) {
            mvc.perform(get("/api/v1/products/" + id).header("Authorization", "Bearer " + tokenA))
                    .andExpect(status().isNotFound()).andExpect(jsonPath("$.code").value("RESOURCE_NOT_FOUND"))
                    .andExpect(jsonPath("$.data").isEmpty());
        }
    }

    @Test
    void authenticationAndSystemAdminCannotBypassMerchantScope() throws Exception {
        for (String path : List.of("/api/v1/merchants/me", "/api/v1/products", "/api/v1/products/" + aProducts.get(0))) {
            mvc.perform(get(path)).andExpect(status().isUnauthorized());
            mvc.perform(get(path).header("Authorization", "Bearer " + adminToken))
                    .andExpect(status().isForbidden()).andExpect(jsonPath("$.code").value("MERCHANT_SCOPE_REQUIRED"));
            mvc.perform(get(path).header("Authorization", "Bearer " + tokenA).param("merchant_id", merchantB.toString()))
                    .andExpect(status().isBadRequest()).andExpect(jsonPath("$.code").value("PARAM_INVALID"));
        }
    }

    @ParameterizedTest
    @ValueSource(strings = {"merchant", "list", "detail"})
    void databaseFaultUsesExisting503Envelope(String variant) throws Exception {
        var fault = new DataAccessResourceFailureException("只读测试故障注入");
        String path;
        if (variant.equals("merchant")) {
            doThrow(fault).when(merchantMapper).findById(merchantA);
            path = "/api/v1/merchants/me";
        } else if (variant.equals("list")) {
            doThrow(fault).when(productMapper).count(eq(merchantA), any());
            path = "/api/v1/products";
        } else {
            doThrow(fault).when(productMapper).findById(merchantA, aProducts.get(0));
            path = "/api/v1/products/" + aProducts.get(0);
        }
        mvc.perform(get(path).header("Authorization", "Bearer " + tokenA))
                .andExpect(status().isServiceUnavailable()).andExpect(jsonPath("$.code").value("DATA_SERVICE_UNAVAILABLE"));
    }

    @Test
    void readsDoNotRenewTokenOrModifyAnyFixtureSnapshot() throws Exception {
        var before = jdbc.queryForList("SELECT * FROM product WHERE merchant_id = ? ORDER BY id", merchantA);
        var loginAudit = jdbc.queryForList("SELECT id, last_login_at, updated_at FROM sys_user WHERE merchant_id = ?", merchantA);
        String key = PREFIX + HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256")
                .digest(tokenA.getBytes(StandardCharsets.US_ASCII)));
        assertThat(redis.hasKey(key)).isTrue();
        // 显著缩短实际请求会话的 TTL，使用 Redis 相对时间，避免两小时续期被误判为自然倒计时。
        assertThat(redis.expire(key, Duration.ofSeconds(120))).isTrue();
        Long beforePttl = redis.getExpire(key, java.util.concurrent.TimeUnit.MILLISECONDS);
        assertThat(beforePttl).isPositive().isLessThanOrEqualTo(120_000L);
        mvc.perform(get("/api/v1/products").header("Authorization", "Bearer " + tokenA)).andExpect(status().isOk());
        mvc.perform(get("/api/v1/products/" + aProducts.get(0)).header("Authorization", "Bearer " + tokenA)).andExpect(status().isOk());
        Long afterPttl = redis.getExpire(key, java.util.concurrent.TimeUnit.MILLISECONDS);
        assertThat(jdbc.queryForList("SELECT * FROM product WHERE merchant_id = ? ORDER BY id", merchantA)).isEqualTo(before);
        assertThat(jdbc.queryForList("SELECT id, last_login_at, updated_at FROM sys_user WHERE merchant_id = ?", merchantA)).isEqualTo(loginAudit);
        assertThat(redis.hasKey(key)).isTrue();
        assertThat(afterPttl).isPositive().isLessThanOrEqualTo(beforePttl);
        assertThat(keyCount(redis)).isEqualTo(baselineKeys + 3);
    }

    private long merchant(String code) {
        long id = insert("INSERT INTO merchant (merchant_code, name) VALUES (?, ?)", code, "只读接口测试商家");
        merchants.put(id, code);
        return id;
    }

    private void user(Long merchant, String username, String role) {
        long id = insert("INSERT INTO sys_user (merchant_id, username, password_hash, display_name, role) VALUES (?, ?, ?, ?, ?)",
                merchant, username, passwordHash, "只读测试用户", role);
        users.put(id, username);
    }

    private long product(Long merchant, String sku, String name, String price, String status, LocalDateTime time) {
        long id = insert("INSERT INTO product (merchant_id, sku, name, price, status, created_at, updated_at) VALUES (?, ?, ?, ?, ?, ?, ?)",
                merchant, sku, name, new BigDecimal(price), status, time, time);
        products.put(id, merchant);
        return id;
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
        var result = mvc.perform(post("/api/v1/auth/login").contentType("application/json")
                        .content(json.writeValueAsString(Map.of("username", username, "password", "read-integration-only"))))
                .andExpect(status().isOk()).andReturn();
        return data(result).get("access_token").asString();
    }

    private JsonNode data(MvcResult result) throws Exception {
        return json.readTree(result.getResponse().getContentAsString()).get("data");
    }

    private void assertDedicatedDatabase() {
        assertThat(jdbc.queryForObject("SELECT DATABASE()", String.class)).isEqualTo("shop_pilot_auth_test");
    }

    private static Map<String, Long> rowCounts(JdbcTemplate jdbc) {
        Map<String, Long> rows = new HashMap<>();
        for (String table : TABLES) rows.put(table, jdbc.queryForObject("SELECT COUNT(*) FROM `" + table + "`", Long.class));
        return rows;
    }

    private static Long keyCount(StringRedisTemplate redis) {
        try (var connection = redis.getConnectionFactory().getConnection()) {
            return connection.serverCommands().dbSize();
        }
    }

    private static void assertNoOwnedKeys(StringRedisTemplate redis) {
        try (var keys = redis.scan(ScanOptions.scanOptions().match(PREFIX + "*").count(100).build())) {
            assertThat(keys.hasNext()).isFalse();
        }
    }
}
