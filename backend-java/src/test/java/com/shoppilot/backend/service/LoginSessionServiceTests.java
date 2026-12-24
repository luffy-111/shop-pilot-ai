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

    @Test
    void readsExistingSessionWithoutRenewalAndNeverLogsItsValue() {
        var created = sessions.create(user, NOW);
        when(redis.execute(any(RedisScript.class), anyList())).thenReturn(created.value());
        var identity = sessions.readIdentity(created.token());
        assertThat(identity.userId()).isEqualTo(101L);
        assertThat(identity.merchantId()).isEqualTo(1L);
        assertThat(identity.role()).isEqualTo("MERCHANT_ADMIN");
        assertThat(identity.toString()).doesNotContain(created.value(), created.token());
        when(redis.execute(any(RedisScript.class), anyList(), anyString())).thenReturn(7_000_000L);
        assertThatCode(() -> sessions.verifyActive(identity)).doesNotThrowAnyException();
        verify(values, times(1)).setIfAbsent(anyString(), anyString(), any(java.time.Duration.class));
        verify(redis, never()).expire(anyString(), any(java.time.Duration.class));
    }

    @ParameterizedTest
    @ValueSource(strings = {"null", "{}", "invalid", "[]"})
    void malformedStoredIdentityIsNotTrusted(String stored) {
        when(redis.execute(any(RedisScript.class), anyList())).thenReturn(stored);
        expectRequired(() -> sessions.readIdentity("token"));
    }

    @Test
    void missingExpiredOrRevokedSessionIs401() {
        when(redis.execute(any(RedisScript.class), anyList())).thenReturn(null);
        expectRequired(() -> sessions.readIdentity("token"));
        expectRequired(() -> sessions.verifyActive(new LoginSessionService.SessionIdentity("key", "value", 101L, 1L, "MERCHANT_ADMIN")));
    }

    @Test
    void redisReadFailureIs503() {
        when(redis.execute(any(RedisScript.class), anyList())).thenThrow(new RedisConnectionFailureException("测试故障"));
        expectUnavailable(() -> sessions.readIdentity("token"));
    }

    @ParameterizedTest
    @ValueSource(strings = {"id-number", "id-overflow", "merchant", "role", "timestamp", "extra"})
    void invalidStoredClaimsCannotBecomeTrustedIdentity(String variant) {
        var node = json.readTree(sessions.create(user, NOW).value()).deepCopy();
        var object = (tools.jackson.databind.node.ObjectNode) node;
        switch (variant) {
            case "id-number" -> object.put("user_id", 101);
            case "id-overflow" -> object.put("user_id", "9223372036854775808");
            case "merchant" -> object.putNull("merchant_id");
            case "role" -> object.put("role", "SYSTEM_ADMIN");
            case "timestamp" -> object.put("issued_at", "invalid");
            default -> object.put("extra", "unexpected");
        }
        when(redis.execute(any(RedisScript.class), anyList())).thenReturn(json.writeValueAsString(node));
        expectRequired(() -> sessions.readIdentity("token"));
    }

    @Test
    void logoutDeletesOnlyCurrentDigestAndItsIndexAndAcceptsMissingKeys() {
        var created = sessions.create(user, NOW);
        var keys = java.util.List.of(created.key(), created.key() + ":conversations");
        when(redis.delete(keys)).thenReturn(2L, 0L);
        sessions.logout(created.token());
        sessions.logout(created.token());
        verify(redis, times(2)).delete(keys);
    }

    @Test
    void logoutUnknownAcknowledgementAndFailureAre503() {
        when(redis.delete(anyList())).thenReturn(null).thenThrow(new RedisConnectionFailureException("测试故障"));
        expectUnavailable(() -> sessions.logout("token"));
        expectUnavailable(() -> sessions.logout("token"));
    }

    @Test
    void visitorMembershipUsesOnlyAuthenticatedSessionAndFailsClosed() {
        var a = sessions.create(user, NOW);
        var b = sessions.create(user, NOW);
        var sets = (org.springframework.data.redis.core.SetOperations<String, String>) mock(
                org.springframework.data.redis.core.SetOperations.class);
        when(redis.opsForSet()).thenReturn(sets);
        when(sets.members(a.key() + ":conversations")).thenReturn(java.util.Set.of("701"));
        when(sets.isMember(a.key() + ":conversations", "701")).thenReturn(true);
        when(sets.isMember(b.key() + ":conversations", "701")).thenReturn(false, null);
        assertThat(sessions.demoConversations(a.token())).containsExactly(701L);
        sessions.requireDemoConversation(a.token(), 701L);
        assertThatThrownBy(() -> sessions.requireDemoConversation(b.token(), 701L))
                .isInstanceOfSatisfying(BusinessException.class,
                        error -> assertThat(error.getErrorCode()).isEqualTo(ErrorCode.RESOURCE_NOT_FOUND));
        expectUnavailable(() -> sessions.requireDemoConversation(b.token(), 701L));
        when(sets.members(b.key() + ":conversations")).thenThrow(new RedisConnectionFailureException("测试故障"));
        expectUnavailable(() -> sessions.demoConversations(b.token()));
    }

    @Test
    void expiredOrUnconfirmedVisitorBindingCannotSucceed() {
        var session = sessions.create(user, NOW);
        when(redis.execute(any(RedisScript.class), eq(java.util.List.of(session.key(),
                session.key() + ":conversations")), eq("701"))).thenReturn(0L, null);
        expectRequired(() -> sessions.bindDemoConversation(session.token(), "701"));
        expectUnavailable(() -> sessions.bindDemoConversation(session.token(), "701"));
    }

    private void expectRequired(Runnable operation) {
        assertThatThrownBy(operation::run).isInstanceOfSatisfying(BusinessException.class,
                error -> assertThat(error.getErrorCode()).isEqualTo(ErrorCode.AUTH_REQUIRED));
    }

    @Test
    void restoredSnapshotCannotReplaceTheIdentityInsideOriginalSessionJson() {
        var created = sessions.create(user, NOW);
        expectRequired(() -> sessions.verifyActive(new LoginSessionService.SessionIdentity(created.key(), created.value(), 999L, 1L, "MERCHANT_ADMIN")));
        expectRequired(() -> sessions.verifyActive(new LoginSessionService.SessionIdentity(created.key(), created.value(), 101L, 2L, "MERCHANT_ADMIN")));
    }
}
