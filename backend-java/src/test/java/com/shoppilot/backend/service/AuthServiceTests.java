package com.shoppilot.backend.service;

import com.shoppilot.backend.common.exception.BusinessException;
import com.shoppilot.backend.common.exception.ErrorCode;
import com.shoppilot.backend.dto.LoginRequest;
import com.shoppilot.backend.entity.SysUser;
import com.shoppilot.backend.mapper.SysUserMapper;
import jakarta.validation.Validation;
import jakarta.validation.ValidatorFactory;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.dao.DataAccessResourceFailureException;
import org.springframework.security.crypto.password.PasswordEncoder;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.TransactionStatus;
import org.springframework.transaction.TransactionSystemException;

import java.time.Clock;
import java.time.Instant;
import java.time.ZoneOffset;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

class AuthServiceTests {
    private static ValidatorFactory validation;
    private static final Instant NOW = Instant.parse("2026-11-06T10:00:00.123Z");
    private final SysUser user = new SysUser(101L, 1L, "demo_admin", "encoded-hash", "演示商家",
            "MERCHANT_ADMIN", "ACTIVE", "ACTIVE");
    private final LoginRequest request = new LoginRequest("Demo_Admin", "test-password");
    private final LoginSessionService.CreatedSession session =
            new LoginSessionService.CreatedSession("raw-token", "digest-key", "stored-value", NOW);
    private SysUserMapper users;
    private PasswordEncoder passwords;
    private LoginSessionService sessions;
    private PlatformTransactionManager manager;
    private TransactionStatus transaction;
    private AuthService auth;

    @BeforeAll
    static void initializeValidation() {
        validation = Validation.buildDefaultValidatorFactory();
    }

    @AfterAll
    static void closeValidation() {
        validation.close();
    }

    @BeforeEach
    void initialize() {
        users = mock(SysUserMapper.class);
        passwords = mock(PasswordEncoder.class);
        sessions = mock(LoginSessionService.class);
        manager = mock(PlatformTransactionManager.class);
        transaction = mock(TransactionStatus.class);
        when(passwords.encode(anyString())).thenReturn("dummy-hash");
        when(manager.getTransaction(any())).thenReturn(transaction);
        auth = new AuthService(users, passwords, sessions, validation.getValidator(),
                Clock.fixed(NOW, ZoneOffset.UTC), manager);
        when(users.findByUsername("demo_admin")).thenReturn(user);
        when(passwords.matches("test-password", "encoded-hash")).thenReturn(true);
        when(sessions.create(any(), eq(NOW))).thenReturn(session);
        when(sessions.remainingSeconds(session)).thenReturn(7199L);
        when(users.updateLastLoginAt(any(), eq(NOW))).thenReturn(1);
    }

    @Test
    void returnsOnlyAfterSessionCreationAuditUpdateAndCommit() {
        var response = auth.login(request);
        assertThat(response.accessToken()).isEqualTo("raw-token");
        assertThat(response.tokenType()).isEqualTo("Bearer");
        assertThat(response.expiresIn()).isEqualTo(7199);
        assertThat(response.user().id()).isEqualTo("101");
        assertThat(response.user().merchantId()).isEqualTo("1");
        var order = inOrder(users, sessions, manager);
        order.verify(users).findByUsername("demo_admin");
        order.verify(sessions).create(user, NOW);
        order.verify(users).updateLastLoginAt(user, NOW);
        order.verify(sessions).remainingSeconds(session);
        order.verify(manager).commit(transaction);
        verify(sessions, never()).revokeBestEffort(any());
    }

    @Test
    void rejectsInvalidParametersBeforeAnyDatabaseOrRedisAccess() {
        expectCode(() -> auth.login(new LoginRequest(" Demo_Admin", "test-password")), ErrorCode.PARAM_INVALID);
        expectCode(() -> auth.login(new LoginRequest("demo_admin", "a".repeat(73))), ErrorCode.PARAM_INVALID);
        verifyNoInteractions(users, sessions, manager);
    }

    @Test
    void missingUserStillMatchesDummyHashAndReturnsUniformFailure() {
        when(users.findByUsername(anyString())).thenReturn(null);
        expectCode(() -> auth.login(request), ErrorCode.LOGIN_FAILED);
        verify(passwords).matches("test-password", "dummy-hash");
        verifyNoInteractions(sessions, manager);
    }

    @Test
    void wrongPasswordReturnsUniformFailure() {
        when(passwords.matches(anyString(), eq("encoded-hash"))).thenReturn(false);
        expectCode(() -> auth.login(request), ErrorCode.LOGIN_FAILED);
        verifyNoInteractions(sessions, manager);
    }

    @ParameterizedTest
    @ValueSource(strings = {"user", "merchant", "missing-merchant"})
    void disabledOrMissingMerchantIdentityReturnsUniformFailure(String variant) {
        when(users.findByUsername(anyString())).thenReturn(new SysUser(101L,
                variant.equals("missing-merchant") ? null : 1L, "demo_admin", "encoded-hash", "演示商家",
                "MERCHANT_ADMIN", variant.equals("user") ? "DISABLED" : "ACTIVE",
                variant.equals("merchant") ? "DISABLED" : "ACTIVE"));
        expectCode(() -> auth.login(request), ErrorCode.LOGIN_FAILED);
        verifyNoInteractions(sessions, manager);
    }

    @Test
    void systemAdministratorDoesNotRequireMerchant() {
        when(users.findByUsername(anyString())).thenReturn(new SysUser(101L, null, "demo_admin", "encoded-hash",
                "系统管理员", "SYSTEM_ADMIN", "ACTIVE", null));
        assertThat(auth.login(request).user().merchantId()).isNull();
    }

    @Test
    void redisCreationFailureDoesNotUpdateAuditOrReturnToken() {
        when(sessions.create(any(), any())).thenThrow(new BusinessException(ErrorCode.AUTH_STATE_UNAVAILABLE));
        expectCode(() -> auth.login(request), ErrorCode.AUTH_STATE_UNAVAILABLE);
        verify(users, never()).updateLastLoginAt(any(), any());
        verifyNoInteractions(manager);
    }

    @Test
    void databaseUpdateFailureRollsBackAndRevokesThisSession() {
        when(users.updateLastLoginAt(any(), any())).thenThrow(new DataAccessResourceFailureException("不可用"));
        expectCode(() -> auth.login(request), ErrorCode.DATA_SERVICE_UNAVAILABLE);
        verify(manager).rollback(transaction);
        verify(sessions).revokeBestEffort(session);
    }

    @Test
    void commitFailureStillRevokesSessionBeforeReturning() {
        doThrow(new TransactionSystemException("提交结果不确定")).when(manager).commit(transaction);
        expectCode(() -> auth.login(request), ErrorCode.DATA_SERVICE_UNAVAILABLE);
        verify(sessions).revokeBestEffort(session);
    }

    @Test
    void changedAccountDuringLoginRevokesSession() {
        when(users.updateLastLoginAt(any(), any())).thenReturn(0);
        expectCode(() -> auth.login(request), ErrorCode.LOGIN_FAILED);
        verify(manager).rollback(transaction);
        verify(sessions).revokeBestEffort(session);
    }

    @Test
    void failedFinalRedisConfirmationRollsBackAuditAndRevokesSession() {
        when(sessions.remainingSeconds(session)).thenThrow(new BusinessException(ErrorCode.AUTH_STATE_UNAVAILABLE));
        expectCode(() -> auth.login(request), ErrorCode.AUTH_STATE_UNAVAILABLE);
        verify(manager).rollback(transaction);
        verify(sessions).revokeBestEffort(session);
    }

    @Test
    void databaseReadFailureDoesNotIssueSession() {
        when(users.findByUsername(anyString())).thenThrow(new DataAccessResourceFailureException("不可用"));
        expectCode(() -> auth.login(request), ErrorCode.DATA_SERVICE_UNAVAILABLE);
        verifyNoInteractions(sessions);
    }

    @Test
    void unknownWriteErrorStillCompensatesWithoutMasqueradingAsCredentialFailure() {
        when(users.updateLastLoginAt(any(), any())).thenThrow(new IllegalStateException("实现错误"));
        assertThatThrownBy(() -> auth.login(request)).isInstanceOf(IllegalStateException.class);
        verify(manager).rollback(transaction);
        verify(sessions).revokeBestEffort(session);
    }

    private void expectCode(Runnable operation, ErrorCode code) {
        assertThatThrownBy(operation::run).isInstanceOfSatisfying(BusinessException.class,
                error -> assertThat(error.getErrorCode()).isEqualTo(code));
    }
}
