package com.shoppilot.bootstrap;

import com.shoppilot.backend.BackendJavaApplication;
import com.shoppilot.backend.mapper.MerchantMapper;
import com.shoppilot.backend.mapper.SysUserMapper;
import com.zaxxer.hikari.HikariDataSource;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc;
import org.springframework.boot.webmvc.test.autoconfigure.MockMvcPrint;
import org.springframework.data.redis.connection.lettuce.LettuceConnectionFactory;
import org.springframework.data.redis.core.ScanOptions;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.http.MediaType;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.security.crypto.password.PasswordEncoder;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.transaction.PlatformTransactionManager;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

import javax.sql.DataSource;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/**
 * 真实 MySQL 8.0.46（shop_pilot_auth_test）+ 隔离 Redis（DB 15）双角色端到端认证与权限边界集成测试。
 * 验证通过 Bootstrap 原子创建的 MERCHANT_ADMIN 与 SYSTEM_ADMIN 分别登录、核验身份、权限隔离及登出撤销。
 */
@ActiveProfiles("auth-integration")
@SpringBootTest(classes = BackendJavaApplication.class)
@AutoConfigureMockMvc(print = MockMvcPrint.NONE)
class AuthDualRoleLoginIT {
    private static final String REQUIRED_TEST_DB = "shop_pilot_auth_test";
    private static final String PREFIX = "shop-pilot:test:dual-role:" + UUID.randomUUID() + ":";
    private static final String TEST_DB_HOST = envOrDefault("AUTH_TEST_DB_HOST", "192.168.82.100");
    private static final String TEST_DB_PORT = envOrDefault("AUTH_TEST_DB_PORT", "3306");
    private static final String TEST_DB_USERNAME = envOrDefault("AUTH_TEST_DB_USERNAME", "shop_pilot_auth_test");
    private static final String TEST_REDIS_HOST = envOrDefault("AUTH_TEST_REDIS_HOST", "192.168.82.100");
    private static final String TEST_REDIS_PORT = envOrDefault("AUTH_TEST_REDIS_PORT", "6379");

    @Autowired
    MockMvc mvc;
    @Autowired
    JsonMapper json;
    @Autowired
    DataSource dataSource;
    @Autowired
    JdbcTemplate jdbc;
    @Autowired
    StringRedisTemplate redis;
    @Autowired
    MerchantMapper merchantMapper;
    @Autowired
    SysUserMapper sysUserMapper;
    @Autowired
    PasswordEncoder passwordEncoder;
    @Autowired
    PlatformTransactionManager transactionManager;

    private static String envOrDefault(String key, String defaultValue) {
        String value = System.getenv(key);
        return (value == null || value.isBlank()) ? defaultValue : value.trim();
    }

    @DynamicPropertySource
    static void pinIsolatedTargets(DynamicPropertyRegistry registry) {
        registry.add("spring.datasource.url", () -> "jdbc:mysql://" + TEST_DB_HOST + ":" + TEST_DB_PORT + "/"
                + REQUIRED_TEST_DB + "?connectionTimeZone=UTC&forceConnectionTimeZoneToSession=true&connectTimeout=5000");
        registry.add("spring.datasource.username", () -> TEST_DB_USERNAME);
        registry.add("spring.datasource.password", () -> requireEnv("AUTH_TEST_DB_PASSWORD"));
        registry.add("spring.data.redis.host", () -> TEST_REDIS_HOST);
        registry.add("spring.data.redis.port", () -> Integer.parseInt(TEST_REDIS_PORT));
        registry.add("spring.data.redis.database", () -> 15);
        registry.add("spring.data.redis.password", () -> requireEnv("AUTH_TEST_REDIS_PASSWORD"));
        registry.add("auth.redis-key-prefix", () -> PREFIX);
        registry.add("execution.recovery.enabled", () -> "false");
        registry.add("execution.agent.runtime.enabled", () -> "false");
        registry.add("execution.service.incoming-key", () -> "dual-role-it-in-key");
        registry.add("execution.service.outgoing-key", () -> "dual-role-it-out-key");
        registry.add("execution.agent.base-url", () -> "http://agent.test.invalid");
    }

    private static String requireEnv(String key) {
        String val = System.getenv(key);
        if (val == null || val.isEmpty()) {
            throw new IllegalStateException(key + " 未设置，无法执行隔离集成测试");
        }
        return val;
    }

    @BeforeAll
    static void verifyIsolatedTargets(@Autowired JdbcTemplate jdbc,
                                      @Autowired HikariDataSource ds,
                                      @Autowired StringRedisTemplate redis) {
        assertThat(ds.getJdbcUrl()).contains("/" + REQUIRED_TEST_DB + "?");
        assertThat(jdbc.queryForObject("SELECT DATABASE()", String.class)).isEqualTo(REQUIRED_TEST_DB);
        assertThat(jdbc.queryForObject("SELECT VERSION()", String.class)).startsWith("8.0.");
        assertThat(jdbc.queryForObject("SELECT @@session.time_zone", String.class)).isEqualTo("+00:00");
        assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM merchant", Long.class)).isZero();
        assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM sys_user", Long.class)).isZero();
        var factory = (LettuceConnectionFactory) redis.getConnectionFactory();
        assertThat(factory).isNotNull();
        assertThat(factory.getDatabase()).isEqualTo(15);
    }

    @AfterEach
    void cleanupOwnedData() {
        jdbc.update("DELETE FROM sys_user WHERE username LIKE 'bs_it_%'");
        jdbc.update("DELETE FROM merchant WHERE merchant_code LIKE 'BS_IT_%'");
        List<String> ownedKeys = new ArrayList<>();
        try (var cursor = redis.scan(ScanOptions.scanOptions().match(PREFIX + "*").count(100).build())) {
            cursor.forEachRemaining(ownedKeys::add);
        }
        if (!ownedKeys.isEmpty()) {
            redis.delete(ownedKeys);
        }
        assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM sys_user", Long.class)).isZero();
        assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM merchant", Long.class)).isZero();
    }

    @AfterAll
    static void verifyBaselineRestored(@Autowired JdbcTemplate jdbc) {
        assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM sys_user", Long.class)).isZero();
        assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM merchant", Long.class)).isZero();
    }

    @Test
    void bothRolesAuthenticateWithStrictPermissionIsolationAndCleanLogout() throws Exception {
        var bootstrapService = new MerchantBootstrapService(
                merchantMapper, sysUserMapper, passwordEncoder, transactionManager,
                new MySqlBootstrapLockManager(dataSource));

        String merchantPw = "QiangMerch!ItPass#2026";
        String systemPw = "ShopRootSys!ItPass#2026";

        BootstrapResult bootstrapped = bootstrapService.bootstrap(new BootstrapRequest(
                "BS_IT_qiang-shop", "强A的测试店",
                "BS_IT_Qiang", "强A", merchantPw,
                "BS_IT_Shop-Root", "Shop管理员", systemPw));

        // 1. 未登录访问受保护接口返回 401。
        mvc.perform(get("/api/v1/users/me"))
                .andExpect(status().isUnauthorized())
                .andExpect(jsonPath("$.code").value("AUTH_REQUIRED"));

        // 2. 错误密码统一返回 401 LOGIN_FAILED。
        mvc.perform(post("/api/v1/auth/login")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("""
                                {"username":"bs_it_qiang","password":"WrongPassword!2026"}
                                """))
                .andExpect(status().isUnauthorized())
                .andExpect(jsonPath("$.code").value("LOGIN_FAILED"));

        mvc.perform(post("/api/v1/auth/login")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("""
                                {"username":"bs_it_shop-root","password":"WrongPassword!2026"}
                                """))
                .andExpect(status().isUnauthorized())
                .andExpect(jsonPath("$.code").value("LOGIN_FAILED"));

        // 3. MERCHANT_ADMIN（含大小写变体）登录成功，可访问 /users/me 与 /merchants/me 与商户接口。
        String merchantLoginBody = mvc.perform(post("/api/v1/auth/login")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"username\":\"BS_IT_Qiang\",\"password\":\"" + merchantPw + "\"}"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.code").value("OK"))
                .andExpect(jsonPath("$.data.token_type").value("Bearer"))
                .andExpect(jsonPath("$.data.user.username").value("bs_it_qiang"))
                .andExpect(jsonPath("$.data.user.role").value("MERCHANT_ADMIN"))
                .andExpect(jsonPath("$.data.user.merchant_id").value(bootstrapped.merchantId().toString()))
                .andReturn().getResponse().getContentAsString();
        String merchantToken = extractToken(merchantLoginBody);

        mvc.perform(get("/api/v1/users/me").header("Authorization", "Bearer " + merchantToken))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.username").value("bs_it_qiang"))
                .andExpect(jsonPath("$.data.role").value("MERCHANT_ADMIN"))
                .andExpect(jsonPath("$.data.merchant_id").value(bootstrapped.merchantId().toString()));

        mvc.perform(get("/api/v1/merchants/me").header("Authorization", "Bearer " + merchantToken))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.id").value(bootstrapped.merchantId().toString()))
                .andExpect(jsonPath("$.data.merchant_code").value("BS_IT_qiang-shop"))
                .andExpect(jsonPath("$.data.status").value("ACTIVE"));

        // 4. SYSTEM_ADMIN 登录成功，可访问 /users/me（merchant_id 为 null），但严禁绕过商户隔离访问 /merchants/me 及商户业务接口。
        String systemLoginBody = mvc.perform(post("/api/v1/auth/login")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"username\":\"BS_IT_Shop-Root\",\"password\":\"" + systemPw + "\"}"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.code").value("OK"))
                .andExpect(jsonPath("$.data.token_type").value("Bearer"))
                .andExpect(jsonPath("$.data.user.username").value("bs_it_shop-root"))
                .andExpect(jsonPath("$.data.user.role").value("SYSTEM_ADMIN"))
                .andExpect(jsonPath("$.data.user.merchant_id").isEmpty())
                .andReturn().getResponse().getContentAsString();
        String systemToken = extractToken(systemLoginBody);

        mvc.perform(get("/api/v1/users/me").header("Authorization", "Bearer " + systemToken))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.username").value("bs_it_shop-root"))
                .andExpect(jsonPath("$.data.role").value("SYSTEM_ADMIN"))
                .andExpect(jsonPath("$.data.merchant_id").isEmpty());

        mvc.perform(get("/api/v1/merchants/me").header("Authorization", "Bearer " + systemToken))
                .andExpect(status().isForbidden())
                .andExpect(jsonPath("$.code").value("MERCHANT_SCOPE_REQUIRED"));

        mvc.perform(get("/api/v1/orders").header("Authorization", "Bearer " + systemToken))
                .andExpect(status().isForbidden())
                .andExpect(jsonPath("$.code").value("MERCHANT_SCOPE_REQUIRED"));

        mvc.perform(get("/api/v1/products").header("Authorization", "Bearer " + systemToken))
                .andExpect(status().isForbidden())
                .andExpect(jsonPath("$.code").value("MERCHANT_SCOPE_REQUIRED"));

        // 5. 两个角色分别登出后，Token 立即失效。
        mvc.perform(post("/api/v1/auth/logout").header("Authorization", "Bearer " + merchantToken))
                .andExpect(status().isOk());
        mvc.perform(get("/api/v1/users/me").header("Authorization", "Bearer " + merchantToken))
                .andExpect(status().isUnauthorized());

        mvc.perform(post("/api/v1/auth/logout").header("Authorization", "Bearer " + systemToken))
                .andExpect(status().isOk());
        mvc.perform(get("/api/v1/users/me").header("Authorization", "Bearer " + systemToken))
                .andExpect(status().isUnauthorized());
    }

    private String extractToken(String body) {
        JsonNode root = json.readTree(body);
        String token = root.path("data").path("access_token").asString();
        assertThat(token).isNotBlank();
        return token;
    }
}
