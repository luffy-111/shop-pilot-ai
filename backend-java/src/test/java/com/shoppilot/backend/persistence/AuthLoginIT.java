package com.shoppilot.backend.persistence;

import com.shoppilot.backend.mapper.SysUserMapper;
import com.shoppilot.backend.service.LoginSessionService;
import com.zaxxer.hikari.HikariDataSource;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc;
import org.springframework.boot.webmvc.test.autoconfigure.MockMvcPrint;
import org.springframework.data.redis.RedisConnectionFailureException;
import org.springframework.data.redis.connection.lettuce.LettuceConnectionFactory;
import org.springframework.data.redis.core.ScanOptions;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.data.redis.core.ValueOperations;
import org.springframework.data.redis.core.script.RedisScript;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.support.GeneratedKeyHolder;
import org.springframework.security.crypto.password.PasswordEncoder;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.test.context.bean.override.mockito.MockitoSpyBean;
import org.springframework.test.web.servlet.MockMvc;
import tools.jackson.databind.json.JsonMapper;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.sql.Statement;
import java.time.Instant;
import java.time.LocalDateTime;
import java.time.ZoneOffset;
import java.util.HashMap;
import java.util.HexFormat;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.TimeUnit;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.AdditionalAnswers.delegatesTo;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.*;

/** 仅在已批准的专用 MySQL 库和 Redis DB 15 执行，故障注入不影响共享服务。 */
@ActiveProfiles("auth-integration")
@SpringBootTest
@AutoConfigureMockMvc(print = MockMvcPrint.NONE)
class AuthLoginIT {
    private static final String PREFIX = "shop-pilot:test:auth:" + UUID.randomUUID() + ":";
    private static final Set<String> TABLES = Set.of("merchant", "sys_user", "product", "orders", "order_item",
            "refund", "conversation", "agent_execution", "chat_message", "knowledge_document");
    private static Map<String, Long> initialRows;
    private static Long initialRedisKeys;
    @Autowired JdbcTemplate jdbc;
    @MockitoSpyBean StringRedisTemplate redis;
    @Autowired PasswordEncoder passwords;
    @Autowired JsonMapper json;
    @Autowired MockMvc mvc;
    @MockitoSpyBean LoginSessionService sessions;
    @MockitoSpyBean SysUserMapper users;
    private Long merchantId;
    private Long userId;
    private String username;
    private String merchantCode;

    @DynamicPropertySource
    static void isolatedNamespace(DynamicPropertyRegistry registry) {
        AuthIntegrationTarget.isolateSpringApplication(registry);
        // 优先于外部 Spring 配置固定测试目标，避免误带生产连接参数。
        registry.add("spring.datasource.url", () -> "jdbc:mysql://192.168.82.100:3306/shop_pilot_auth_test"
                + "?connectionTimeZone=UTC&forceConnectionTimeZoneToSession=true&connectTimeout=5000");
        registry.add("spring.datasource.username", () -> "shop_pilot_auth_test");
        registry.add("spring.data.redis.host", () -> "192.168.82.100");
        registry.add("spring.data.redis.port", () -> 6379);
        registry.add("spring.data.redis.database", () -> 15);
        registry.add("auth.redis-key-prefix", () -> PREFIX);
    }

    @BeforeAll
    static void verifyTargetsAndRecordBaseline(@Autowired JdbcTemplate jdbc,
                                               @Autowired HikariDataSource dataSource,
                                               @Autowired StringRedisTemplate redis) {
        assertThat(dataSource.getJdbcUrl()).startsWith("jdbc:mysql://192.168.82.100:3306/shop_pilot_auth_test?");
        assertThat(dataSource.getUsername()).isEqualTo("shop_pilot_auth_test");
        assertThat(redis.getConnectionFactory()).isInstanceOf(LettuceConnectionFactory.class);
        var factory = (LettuceConnectionFactory) redis.getConnectionFactory();
        assertThat(factory.getHostName()).isEqualTo("192.168.82.100");
        assertThat(factory.getPort()).isEqualTo(6379);
        assertThat(factory.getDatabase()).isEqualTo(15);
        assertThat(jdbc.queryForObject("SELECT DATABASE()", String.class)).isEqualTo("shop_pilot_auth_test");
        assertThat(jdbc.queryForObject("SELECT CURRENT_USER()", String.class)).startsWith("shop_pilot_auth_test@");
        assertThat(jdbc.queryForObject("SELECT @@session.time_zone", String.class)).isEqualTo("+00:00");
        LegacySchema.verify(jdbc);
        assertThat(jdbc.queryForList(LegacySchema.BASE_TABLES, String.class)).containsExactlyInAnyOrderElementsOf(TABLES);
        initialRows = rowCounts(jdbc);
        initialRedisKeys = (Long) AuthIntegrationTarget.redisEvidence(factory).get("redis_keys_before");
        System.out.println("认证集成环境已校验：MySQL shop_pilot_auth_test（10 张核心表），会话 +00:00，Redis DB 15。");
    }

    @AfterAll
    static void verifyBaselineRestored(@Autowired JdbcTemplate jdbc, @Autowired StringRedisTemplate redis) {
        if (initialRows == null) {
            return;
        }
        assertThat(rowCounts(jdbc)).as("全部专用测试表的行数恢复").isEqualTo(initialRows);
        assertThat(ownedKeysRemain(redis)).as("本次 Redis 命名空间清理完成").isFalse();
        assertThat(redisKeyCount(redis)).as("Redis DB 15 总键数恢复").isEqualTo(initialRedisKeys);
        System.out.println("认证集成清理已校验：10 张表行数及 Redis DB 15 总键数恢复，无本次命名空间残留。");
    }

    @BeforeEach
    void createOwnedFixturesOnlyInDedicatedDatabase() {
        assertDedicatedDatabase();
        String suffix = UUID.randomUUID().toString().replace("-", "").substring(0, 20);
        username = "at_" + suffix;
        merchantCode = "at" + suffix;
        var merchantKey = new GeneratedKeyHolder();
        jdbc.update(connection -> {
            var statement = connection.prepareStatement("INSERT INTO merchant (merchant_code, name) VALUES (?, ?)",
                    Statement.RETURN_GENERATED_KEYS);
            statement.setString(1, merchantCode);
            statement.setString(2, "认证集成测试专用商家");
            return statement;
        }, merchantKey);
        merchantId = merchantKey.getKey().longValue();
        String encoded = passwords.encode("integration-only-password");
        var userKey = new GeneratedKeyHolder();
        jdbc.update(connection -> {
            var statement = connection.prepareStatement("""
                    INSERT INTO sys_user (merchant_id, username, password_hash, display_name)
                    VALUES (?, ?, ?, ?)
                    """, Statement.RETURN_GENERATED_KEYS);
            statement.setLong(1, merchantId);
            statement.setString(2, username);
            statement.setString(3, encoded);
            statement.setString(4, "认证测试用户");
            return statement;
        }, userKey);
        userId = userKey.getKey().longValue();
    }

    @AfterEach
    void removeOnlyOwnedFixturesAndNamespace() {
        // 校验失败时没有创建任何数据，不能进入清理流程。
        if (merchantId == null) {
            return;
        }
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
            if (userId != null) {
                jdbc.update("DELETE FROM sys_user WHERE id = ? AND username = ?", userId, username);
            }
            jdbc.update("DELETE FROM merchant WHERE id = ? AND merchant_code = ?", merchantId, merchantCode);
        }
        assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM sys_user WHERE username = ?", Long.class, username)).isZero();
        assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM merchant WHERE merchant_code = ?", Long.class, merchantCode)).isZero();
        assertThat(ownedKeysRemain(redis)).isFalse();
    }

    @Test
    void loginUpdatesUtcAuditAndCreatesIndependentDigestSessions() throws Exception {
        String first = loginToken();
        String second = loginToken();
        assertThat(first).isNotEqualTo(second);
        String key = PREFIX + HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256")
                .digest(second.getBytes(StandardCharsets.US_ASCII)));
        String stored = redis.opsForValue().get(key);
        assertThat(stored).isNotNull().doesNotContain(second, "integration-only-password");
        assertThat(json.readTree(stored).get("user_id").asString()).isEqualTo(userId.toString());
        assertThat(json.readTree(stored).get("merchant_id").asString()).isEqualTo(merchantId.toString());
        assertThat(json.readTree(stored).get("role").asString()).isEqualTo("MERCHANT_ADMIN");
        assertThat(redis.getExpire(key, TimeUnit.SECONDS)).isBetween(7100L, 7200L);
        Instant issuedAt = Instant.parse(json.readTree(stored).get("issued_at").asString());
        LocalDateTime saved = jdbc.queryForObject("SELECT last_login_at FROM sys_user WHERE id = ?",
                (row, index) -> row.getObject(1, LocalDateTime.class), userId);
        assertThat(saved.toInstant(ZoneOffset.UTC)).isEqualTo(issuedAt);
    }

    @Test
    void redisConfirmationFailureRollsBackAuditAndRemovesOwnSession() throws Exception {
        LocalDateTime previous = LocalDateTime.parse("2020-01-01T00:00:00.123");
        jdbc.update("UPDATE sys_user SET last_login_at = ? WHERE id = ?", previous, userId);
        // 首次确认注入连接故障，补偿仍执行真实 Redis Lua，不关闭共享 Redis。
        doThrow(new RedisConnectionFailureException("认证集成测试注入确认故障")).doCallRealMethod()
                .when(redis).execute(org.mockito.ArgumentMatchers.<RedisScript<Long>>any(), anyList(), anyString());
        expectFailure(body(), 503, "AUTH_STATE_UNAVAILABLE");
        assertThat(savedLoginTime()).isEqualTo(previous);
        assertThat(ownedKeysRemain(redis)).isFalse();
    }

    @ParameterizedTest
    @ValueSource(strings = {"wrong-password", "missing-user", "disabled-user"})
    void credentialFailuresDoNotCreateSessionsOrAudit(String scenario) throws Exception {
        String candidate = username;
        String password = "integration-only-password";
        if (scenario.equals("wrong-password")) {
            password = "incorrect-test-password";
        } else if (scenario.equals("missing-user")) {
            candidate = "missing_" + UUID.randomUUID().toString().replace("-", "").substring(0, 20);
        } else {
            jdbc.update("UPDATE sys_user SET status = 'DISABLED' WHERE id = ? AND username = ?", userId, username);
        }
        expectFailure(json.writeValueAsString(Map.of("username", candidate, "password", password)), 401, "LOGIN_FAILED");
        assertThat(savedLoginTime()).isNull();
        assertThat(ownedKeysRemain(redis)).isFalse();
    }

    @Test
    @SuppressWarnings("unchecked")
    void lostRedisWriteAcknowledgementRemovesActuallyWrittenSession() throws Exception {
        ValueOperations<String, String> realValues = redis.opsForValue();
        ValueOperations<String, String> values = mock(ValueOperations.class, delegatesTo(realValues));
        doReturn(values).when(redis).opsForValue();
        doAnswer(invocation -> {
            assertThat(realValues.setIfAbsent(invocation.getArgument(0), invocation.getArgument(1),
                    LoginSessionService.SESSION_TTL)).isTrue();
            // 模拟写入已完成、响应丢失，验证真实条件删除能回收该次登录态。
            throw new RedisConnectionFailureException("认证集成测试注入写入响应丢失");
        }).when(values).setIfAbsent(anyString(), anyString(), eq(LoginSessionService.SESSION_TTL));
        expectFailure(body(), 503, "AUTH_STATE_UNAVAILABLE");
        assertThat(savedLoginTime()).isNull();
        assertThat(ownedKeysRemain(redis)).isFalse();
    }

    @Test
    void mysqlTransactionFailureRollsBackWrittenAuditAndRevokesRedisSession() throws Exception {
        doAnswer(invocation -> {
            jdbc.update("UPDATE sys_user SET last_login_at = ? WHERE id = ?",
                    LocalDateTime.parse("2020-01-01T00:00:00.123"), userId);
            // 仅在当前测试事务内产生 MySQL 瞬态错误，不修改表结构或服务配置。
            jdbc.execute("SIGNAL SQLSTATE '40001' SET MYSQL_ERRNO = 1213, MESSAGE_TEXT = 'auth integration failure'");
            return 1;
        }).when(users).updateLastLoginAt(any(), any());
        expectFailure(body(), 503, "DATA_SERVICE_UNAVAILABLE");
        assertThat(savedLoginTime()).isNull();
        assertThat(ownedKeysRemain(redis)).isFalse();
    }

    @Test
    void accountDisabledAfterRedisCreationCannotCommitLogin() throws Exception {
        doAnswer(invocation -> {
            var session = invocation.callRealMethod();
            jdbc.update("UPDATE sys_user SET status = 'DISABLED' WHERE id = ? AND username = ?", userId, username);
            return session;
        }).when(sessions).create(any(), any());
        expectFailure(body(), 401, "LOGIN_FAILED");
        assertThat(savedLoginTime()).isNull();
        assertThat(ownedKeysRemain(redis)).isFalse();
    }

    @Test
    void disabledMerchantUsesUniformCredentialFailure() throws Exception {
        jdbc.update("UPDATE merchant SET status = 'DISABLED' WHERE id = ? AND merchant_code = ?", merchantId, merchantCode);
        expectFailure(body(), 401, "LOGIN_FAILED");
        assertThat(savedLoginTime()).isNull();
        assertThat(ownedKeysRemain(redis)).isFalse();
    }

    @Test
    void systemAdministratorCanLoginWithoutMerchant() throws Exception {
        jdbc.update("UPDATE sys_user SET merchant_id = NULL, role = 'SYSTEM_ADMIN' WHERE id = ? AND username = ?",
                userId, username);
        mvc.perform(post("/api/v1/auth/login").contentType("application/json").content(body()))
                .andExpect(status().isOk()).andExpect(jsonPath("$.data.user.merchant_id").doesNotExist());
    }

    @Test
    void bearerMeUsesCurrentDatabaseIdentityWithoutRenewingTtlOrAudit() throws Exception {
        String token = loginToken();
        LocalDateTime audit = savedLoginTime();
        long before = redis.getExpire(digestKey(token), TimeUnit.MILLISECONDS);
        jdbc.update("UPDATE sys_user SET display_name = ? WHERE id = ?", "更新后的展示名", userId);
        mvc.perform(get("/api/v1/users/me").header("Authorization", "Bearer " + token))
                .andExpect(status().isOk()).andExpect(jsonPath("$.data.id").value(userId.toString()))
                .andExpect(jsonPath("$.data.merchant_id").value(merchantId.toString()))
                .andExpect(jsonPath("$.data.display_name").value("更新后的展示名"))
                .andExpect(jsonPath("$.data.password_hash").doesNotExist());
        assertThat(redis.getExpire(digestKey(token), TimeUnit.MILLISECONDS)).isPositive().isLessThanOrEqualTo(before);
        assertThat(savedLoginTime()).isEqualTo(audit);
    }

    @ParameterizedTest
    @ValueSource(strings = {"missing", "malformed", "unknown"})
    void protectedEndpointRejectsMissingInvalidOrUnknownTokens(String variant) throws Exception {
        var request = get("/api/v1/users/me");
        if (!variant.equals("missing")) {
            request.header("Authorization", variant.equals("malformed") ? "Bearer invalid" : "Bearer " + "A".repeat(43));
        }
        mvc.perform(request).andExpect(status().isUnauthorized()).andExpect(jsonPath("$.code").value("AUTH_REQUIRED"))
                .andExpect(header().string("WWW-Authenticate", "Bearer"));
    }

    @Test
    void expiredTokenIsRejectedButLogoutRemainsIdempotent() throws Exception {
        String token = loginToken();
        // 使用 Redis 相对过期，不依赖测试机与虚拟机的系统时钟同步。
        assertThat(redis.expire(digestKey(token), java.time.Duration.ofMillis(1))).isTrue();
        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(2);
        while (Boolean.TRUE.equals(redis.hasKey(digestKey(token))) && System.nanoTime() < deadline) {
            Thread.sleep(10);
        }
        assertThat(redis.hasKey(digestKey(token))).as("确认过期样本已失效").isFalse();
        expectMeFailure(token, 401, "AUTH_REQUIRED");
        logout(token);
    }

    @Test
    void revocationDuringDatabaseLookupCannotReachController() throws Exception {
        String token = loginToken();
        var current = users.findById(userId);
        doAnswer(invocation -> {
            redis.delete(digestKey(token));
            return current;
        }).when(users).findById(userId);
        expectMeFailure(token, 401, "AUTH_REQUIRED");
    }

    @ParameterizedTest
    @ValueSource(strings = {"user", "merchant"})
    void disablingAccountOrMerchantImmediatelyRestrictsExistingBearer(String variant) throws Exception {
        String token = loginToken();
        if (variant.equals("user")) {
            jdbc.update("UPDATE sys_user SET status = 'DISABLED' WHERE id = ? AND username = ?", userId, username);
        } else {
            jdbc.update("UPDATE merchant SET status = 'DISABLED' WHERE id = ? AND merchant_code = ?", merchantId, merchantCode);
        }
        expectMeFailure(token, 403, "ACCOUNT_DISABLED");
        logout(token);
        assertThat(redis.hasKey(digestKey(token))).isFalse();
    }

    @Test
    void systemAdministratorCanReadMeButCannotAssumeMerchantScope() throws Exception {
        jdbc.update("UPDATE sys_user SET merchant_id = NULL, role = 'SYSTEM_ADMIN' WHERE id = ? AND username = ?",
                userId, username);
        String token = loginToken();
        mvc.perform(get("/api/v1/users/me").header("Authorization", "Bearer " + token))
                .andExpect(status().isOk()).andExpect(jsonPath("$.data.role").value("SYSTEM_ADMIN"))
                .andExpect(jsonPath("$.data.merchant_id").doesNotExist());
        mvc.perform(get("/api/v1/merchants/me").header("Authorization", "Bearer " + token))
                .andExpect(status().isForbidden()).andExpect(jsonPath("$.code").value("MERCHANT_SCOPE_REQUIRED"));
        logout(token);
    }

    @Test
    void changedRoleOrMerchantInvalidatesOldSessionSnapshot() throws Exception {
        String token = loginToken();
        jdbc.update("UPDATE sys_user SET merchant_id = NULL, role = 'SYSTEM_ADMIN' WHERE id = ? AND username = ?",
                userId, username);
        expectMeFailure(token, 401, "AUTH_REQUIRED");
    }

    @Test
    void logoutRevokesOnlyCurrentDeviceAndRepeatedLogoutSucceeds() throws Exception {
        String first = loginToken();
        String second = loginToken();
        logout(first);
        logout(first);
        expectMeFailure(first, 401, "AUTH_REQUIRED");
        assertThat(redis.hasKey(digestKey(first))).isFalse();
        assertThat(redis.hasKey(digestKey(second))).isTrue();
        mvc.perform(get("/api/v1/users/me").header("Authorization", "Bearer " + second)).andExpect(status().isOk());
    }

    @Test
    void redisAuthenticationReadFailureReturns503AndNeverUsesFallbackIdentity() throws Exception {
        String token = loginToken();
        doThrow(new RedisConnectionFailureException("认证读取故障注入"))
                .when(redis).execute(org.mockito.ArgumentMatchers.<RedisScript<String>>any(), anyList());
        expectMeFailure(token, 503, "AUTH_STATE_UNAVAILABLE");
    }

    @Test
    void logoutDeleteFailureIs503AndCanBeRetried() throws Exception {
        String token = loginToken();
        doThrow(new RedisConnectionFailureException("退出删除故障注入")).doCallRealMethod()
                .when(redis).delete(digestKey(token));
        mvc.perform(post("/api/v1/auth/logout").header("Authorization", "Bearer " + token))
                .andExpect(status().isServiceUnavailable()).andExpect(jsonPath("$.code").value("AUTH_STATE_UNAVAILABLE"));
        assertThat(redis.hasKey(digestKey(token))).isTrue();
        logout(token);
        expectMeFailure(token, 401, "AUTH_REQUIRED");
    }

    @Test
    void mysqlIdentityLookupFailureReturns503WithoutGrantingAccess() throws Exception {
        String token = loginToken();
        doThrow(new org.springframework.dao.DataAccessResourceFailureException("身份查询故障注入"))
                .when(users).findById(userId);
        expectMeFailure(token, 503, "DATA_SERVICE_UNAVAILABLE");
    }

    private void expectMeFailure(String token, int httpStatus, String code) throws Exception {
        mvc.perform(get("/api/v1/users/me").header("Authorization", "Bearer " + token))
                .andExpect(status().is(httpStatus)).andExpect(jsonPath("$.code").value(code));
    }

    private void logout(String token) throws Exception {
        mvc.perform(post("/api/v1/auth/logout").header("Authorization", "Bearer " + token))
                .andExpect(status().isOk()).andExpect(jsonPath("$.data.logged_out").value(true));
    }

    private String digestKey(String token) throws Exception {
        return PREFIX + HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256")
                .digest(token.getBytes(StandardCharsets.US_ASCII)));
    }

    private void assertDedicatedDatabase() {
        assertThat(jdbc.queryForObject("SELECT DATABASE()", String.class)).isEqualTo("shop_pilot_auth_test");
    }

    private String loginToken() throws Exception {
        var result = mvc.perform(post("/api/v1/auth/login").contentType("application/json").content(body()))
                .andExpect(status().isOk()).andExpect(jsonPath("$.code").value("OK"))
                .andExpect(jsonPath("$.data.token_type").value("Bearer"))
                .andExpect(jsonPath("$.data.user.id").value(userId.toString()))
                .andExpect(jsonPath("$.data.user.username").value(username)).andReturn();
        var data = json.readTree(result.getResponse().getContentAsString()).get("data");
        String token = data.get("access_token").asString();
        assertThat(token.matches("[A-Za-z0-9_-]{43}")).as("随机 Token 格式").isTrue();
        assertThat(data.get("expires_in").asLong()).isBetween(7100L, 7200L);
        return token;
    }

    private void expectFailure(String requestBody, int httpStatus, String code) throws Exception {
        var request = mvc.perform(post("/api/v1/auth/login").contentType("application/json").content(requestBody))
                .andExpect(status().is(httpStatus)).andExpect(jsonPath("$.code").value(code))
                .andExpect(jsonPath("$.data").isEmpty()).andReturn();
        if (code.equals("LOGIN_FAILED")) {
            assertThat(json.readTree(request.getResponse().getContentAsString()).get("message").asString())
                    .isEqualTo("账号或密码错误");
        }
    }

    private LocalDateTime savedLoginTime() {
        return jdbc.queryForObject("SELECT last_login_at FROM sys_user WHERE id = ?",
                (row, index) -> row.getObject(1, LocalDateTime.class), userId);
    }

    private static boolean ownedKeysRemain(StringRedisTemplate redis) {
        try (var keys = redis.scan(ScanOptions.scanOptions().match(PREFIX + "*").count(100).build())) {
            return keys.hasNext();
        }
    }

    private static Map<String, Long> rowCounts(JdbcTemplate jdbc) {
        Map<String, Long> counts = new HashMap<>();
        for (String table : TABLES) {
            // 表名仅来自固定白名单；不查询其他库，也不读取其他数据内容。
            counts.put(table, jdbc.queryForObject("SELECT COUNT(*) FROM `" + table + "`", Long.class));
        }
        return counts;
    }

    private static Long redisKeyCount(StringRedisTemplate redis) {
        try (var connection = redis.getConnectionFactory().getConnection()) {
            return connection.serverCommands().dbSize();
        }
    }

    private String body() {
        return json.writeValueAsString(Map.of("username", username, "password", "integration-only-password"));
    }
}
