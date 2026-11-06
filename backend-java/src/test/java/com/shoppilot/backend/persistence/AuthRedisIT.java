package com.shoppilot.backend.persistence;

import com.shoppilot.backend.common.exception.BusinessException;
import com.shoppilot.backend.common.exception.ErrorCode;
import com.shoppilot.backend.entity.SysUser;
import com.shoppilot.backend.service.LoginSessionService;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.springframework.data.redis.connection.RedisStandaloneConfiguration;
import org.springframework.data.redis.connection.lettuce.LettuceClientConfiguration;
import org.springframework.data.redis.connection.lettuce.LettuceConnectionFactory;
import org.springframework.data.redis.core.ScanOptions;
import org.springframework.data.redis.core.StringRedisTemplate;
import tools.jackson.databind.json.JsonMapper;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.SecureRandom;
import java.time.Duration;
import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.HexFormat;
import java.util.UUID;
import java.util.concurrent.TimeUnit;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/** 独立验证真实 Redis 登录态组件，不启动 MySQL，也不代表认证或退出接口已实现。 */
class AuthRedisIT {
    private static final String PREFIX = "shop-pilot:test:auth:redis:" + UUID.randomUUID() + ":";
    private static final SysUser USER = new SysUser(1L, 1L, "redis_test", "unused", "测试用户",
            "MERCHANT_ADMIN", "ACTIVE", "ACTIVE");
    private static final JsonMapper JSON = JsonMapper.builder().build();
    private static LettuceConnectionFactory factory;
    private static StringRedisTemplate redis;
    private static LoginSessionService sessions;
    private static Long initialKeys;

    @BeforeAll
    static void connectOnlyToApprovedRedisDatabase() {
        String password = System.getenv("AUTH_TEST_REDIS_PASSWORD");
        if (password == null || password.isEmpty()) {
            throw new IllegalStateException("必须提供 AUTH_TEST_REDIS_PASSWORD");
        }
        var target = new RedisStandaloneConfiguration("192.168.82.100", 6379);
        target.setDatabase(15);
        target.setPassword(password);
        String username = System.getenv("AUTH_TEST_REDIS_USERNAME");
        if (username != null && !username.isEmpty()) {
            target.setUsername(username);
        }
        var client = LettuceClientConfiguration.builder().commandTimeout(Duration.ofSeconds(2))
                .shutdownTimeout(Duration.ZERO).build();
        factory = new LettuceConnectionFactory(target, client);
        factory.afterPropertiesSet();
        factory.start();
        assertThat(factory.getDatabase()).isEqualTo(15);
        redis = new StringRedisTemplate(factory);
        sessions = new LoginSessionService(redis, JSON, new SecureRandom(), PREFIX);
        try (var connection = factory.getConnection()) {
            assertThat(connection.ping()).isEqualTo("PONG");
            initialKeys = connection.serverCommands().dbSize();
            System.out.println("Redis 独立集成环境已校验：192.168.82.100:6379，DB 15，PING 成功。");
        }
    }

    @AfterEach
    void removeOnlyThisRunNamespace() {
        if (initialKeys == null) {
            return;
        }
        try (var keys = redis.scan(ScanOptions.scanOptions().match(PREFIX + "*").count(100).build())) {
            while (keys.hasNext()) {
                String key = keys.next();
                assertThat(key).startsWith(PREFIX);
                redis.delete(key);
            }
        }
        try (var keys = redis.scan(ScanOptions.scanOptions().match(PREFIX + "*").count(100).build())) {
            assertThat(keys.hasNext()).isFalse();
        }
    }

    @AfterAll
    static void verifyCleanupAndCloseClient() {
        if (factory == null) {
            return;
        }
        try {
            if (initialKeys != null) {
                try (var connection = factory.getConnection()) {
                    assertThat(connection.serverCommands().dbSize()).isEqualTo(initialKeys);
                }
                System.out.println("Redis 独立集成清理已校验：本次命名空间无残留，DB 15 总键数恢复。");
            }
        } finally {
            factory.destroy();
        }
    }

    @Test
    void storesDigestAndServerIdentityWithIndependentTwoHourSessions() throws Exception {
        var first = createSession();
        var second = createSession();
        assertThat(first.token().equals(second.token())).isFalse();
        String digest = HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256")
                .digest(first.token().getBytes(StandardCharsets.US_ASCII)));
        assertThat(first.key()).isEqualTo(PREFIX + digest);
        assertThat(first.token().matches("[A-Za-z0-9_-]{43}")).isTrue();
        String value = redis.opsForValue().get(first.key());
        assertThat(value).isNotNull().doesNotContain(first.token());
        assertThat(JSON.readTree(value).get("user_id").asString()).isEqualTo("1");
        assertThat(JSON.readTree(value).get("merchant_id").asString()).isEqualTo("1");
        assertThat(JSON.readTree(value).get("role").asString()).isEqualTo("MERCHANT_ADMIN");
        assertThat(Instant.parse(JSON.readTree(value).get("issued_at").asString())).isEqualTo(first.issuedAt());
        assertThat(redis.getExpire(first.key(), TimeUnit.MILLISECONDS)).isBetween(7_100_000L, 7_200_000L);
        assertThat(sessions.remainingSeconds(first)).isBetween(7100L, 7200L);
        assertThat(sessions.remainingSeconds(second)).isBetween(7100L, 7200L);
    }

    @Test
    void internalCompensationRevokesOnlyMatchingSessionAndIsIdempotent() {
        var first = createSession();
        var other = createSession();
        sessions.revokeBestEffort(first);
        sessions.revokeBestEffort(first);
        assertThat(redis.hasKey(first.key())).isFalse();
        assertThat(sessions.remainingSeconds(other)).isBetween(7100L, 7200L);
        assertThatThrownBy(() -> sessions.remainingSeconds(first)).isInstanceOfSatisfying(BusinessException.class,
                error -> assertThat(error.getErrorCode()).isEqualTo(ErrorCode.AUTH_STATE_UNAVAILABLE));
    }

    @Test
    void staleSessionValueCannotDeleteReplacementAtSameDigestKey() {
        var first = createSession();
        redis.opsForValue().set(first.key(), "replacement-owned-by-this-test", LoginSessionService.SESSION_TTL);
        sessions.revokeBestEffort(first);
        assertThat(redis.opsForValue().get(first.key())).isEqualTo("replacement-owned-by-this-test");
    }

    private LoginSessionService.CreatedSession createSession() {
        return sessions.create(USER, Instant.now().truncatedTo(ChronoUnit.MILLIS));
    }
}
