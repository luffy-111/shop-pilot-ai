package com.shoppilot.backend.service;

import com.shoppilot.backend.common.exception.BusinessException;
import com.shoppilot.backend.common.exception.ErrorCode;
import com.shoppilot.backend.entity.SysUser;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.data.redis.RedisConnectionFailureException;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.data.redis.core.ValueOperations;
import org.springframework.data.redis.core.script.RedisScript;
import tools.jackson.databind.json.JsonMapper;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.SecureRandom;
import java.time.Instant;
import java.util.HexFormat;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatCode;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

@SuppressWarnings("unchecked")
class LoginSessionServiceTests {
    private static final Instant NOW = Instant.parse("2026-11-06T10:00:00.123Z");
    private final SysUser user = new SysUser(101L, 1L, "demo_admin", "hash", "演示商家",
            "MERCHANT_ADMIN", "ACTIVE", "ACTIVE");
    private StringRedisTemplate redis;
    private ValueOperations<String, String> values;
    private LoginSessionService sessions;
    private JsonMapper json;

    @BeforeEach
    void initialize() {
        redis = mock(StringRedisTemplate.class);
        values = mock(ValueOperations.class);
        when(redis.opsForValue()).thenReturn(values);
        when(values.setIfAbsent(anyString(), anyString(), eq(LoginSessionService.SESSION_TTL))).thenReturn(true);
        json = JsonMapper.builder().build();
        sessions = new LoginSessionService(redis, json, new SecureRandom(), "unit:login:");
    }

    @Test
    void storesOnlyDigestKeyWithAtomicTwoHourExpiryAndServerIdentity() throws Exception {
        var session = sessions.create(user, NOW);
        assertThat(session.token()).matches("[A-Za-z0-9_-]{43}");
        String digest = HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256")
                .digest(session.token().getBytes(StandardCharsets.US_ASCII)));
        assertThat(session.key()).isEqualTo("unit:login:" + digest);
        assertThat(session.value()).doesNotContain(session.token(), "password", "hash");
        var stored = json.readTree(session.value());
        assertThat(stored.get("user_id").asString()).isEqualTo("101");
        assertThat(stored.get("merchant_id").asString()).isEqualTo("1");
        assertThat(stored.get("role").asString()).isEqualTo("MERCHANT_ADMIN");
        assertThat(stored.get("issued_at").asString()).isEqualTo("2026-11-06T10:00:00.123Z");
        verify(values).setIfAbsent(session.key(), session.value(), java.time.Duration.ofHours(2));
        assertThat(session.toString()).doesNotContain(session.token(), session.value());
    }

    @Test
    void eachDeviceGetsAnIndependentTokenAndRedisRecord() {
        var first = sessions.create(user, NOW);
        var second = sessions.create(user, NOW);
        assertThat(first.token()).isNotEqualTo(second.token());
        assertThat(first.key()).isNotEqualTo(second.key());
        assertThat(first.value()).isNotEqualTo(second.value());
    }

    @Test
    void preservesNullableMerchantForSystemAdministrator() {
        var admin = new SysUser(102L, null, "admin", "hash", "系统管理员", "SYSTEM_ADMIN", "ACTIVE", null);
        assertThat(json.readTree(sessions.create(admin, NOW).value()).get("merchant_id").isNull()).isTrue();
    }

    @Test
    void keyCollisionNeverOverwritesOrDeletesAnotherSession() {
        when(values.setIfAbsent(anyString(), anyString(), any(java.time.Duration.class))).thenReturn(false);
        expectUnavailable(() -> sessions.create(user, NOW));
        verify(redis, never()).execute(any(RedisScript.class), anyList(), anyString());
    }

    @Test
    void uncertainCreateFailureAttemptsOnlyConditionalCompensation() {
        when(values.setIfAbsent(anyString(), anyString(), any(java.time.Duration.class)))
                .thenThrow(new RedisConnectionFailureException("不可用"));
        expectUnavailable(() -> sessions.create(user, NOW));
        verify(redis).execute(argThat((RedisScript<Long> script) -> script.getScriptAsString().contains("DEL")
                && script.getScriptAsString().contains("ARGV[1]")), anyList(), anyString());
    }

    @Test
    void compensationFailureCannotTurnFailedLoginIntoSuccess() {
        when(values.setIfAbsent(anyString(), anyString(), any(java.time.Duration.class)))
                .thenThrow(new RedisConnectionFailureException("不可用"));
        when(redis.execute(any(RedisScript.class), anyList(), anyString()))
                .thenThrow(new RedisConnectionFailureException("补偿也不可用"));
        expectUnavailable(() -> sessions.create(user, NOW));
    }

    @Test
    void unknownCreateAcknowledgementIsNotTreatedAsSuccessfulLogin() {
        when(values.setIfAbsent(anyString(), anyString(), any(java.time.Duration.class))).thenReturn(null);
        expectUnavailable(() -> sessions.create(user, NOW));
        verify(redis).execute(any(RedisScript.class), anyList(), anyString());
    }

    @Test
    void returnsConservativeRemainingSecondsAfterOwnershipCheck() {
        var session = sessions.create(user, NOW);
        when(redis.execute(any(RedisScript.class), anyList(), anyString())).thenReturn(7_199_999L);
        assertThat(sessions.remainingSeconds(session)).isEqualTo(7199);
    }

    @ParameterizedTest
    @ValueSource(longs = {-2, -1, 0, 999, 7_200_001})
    void rejectsMissingExpiredUnboundedOrUnexpectedExpiry(long millis) {
        var session = sessions.create(user, NOW);
        when(redis.execute(any(RedisScript.class), anyList(), anyString())).thenReturn(millis);
        expectUnavailable(() -> sessions.remainingSeconds(session));
    }

    @Test
    void redisConfirmationFailureIsAuthStateUnavailable() {
        var session = sessions.create(user, NOW);
        when(redis.execute(any(RedisScript.class), anyList(), anyString()))
                .thenThrow(new RedisConnectionFailureException("不可用"));
        expectUnavailable(() -> sessions.remainingSeconds(session));
        assertThatCode(() -> sessions.revokeBestEffort(session)).doesNotThrowAnyException();
    }

    private void expectUnavailable(Runnable operation) {
        assertThatThrownBy(operation::run).isInstanceOfSatisfying(BusinessException.class,
                error -> assertThat(error.getErrorCode()).isEqualTo(ErrorCode.AUTH_STATE_UNAVAILABLE));
    }
}
