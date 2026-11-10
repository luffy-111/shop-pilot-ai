package com.shoppilot.backend.service;

import com.shoppilot.backend.common.exception.BusinessException;
import com.shoppilot.backend.common.exception.ErrorCode;
import com.shoppilot.backend.entity.SysUser;
import com.shoppilot.backend.mapper.SysUserMapper;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.dao.DataAccessResourceFailureException;

import static org.assertj.core.api.Assertions.*;
import static org.mockito.Mockito.*;

class LoginAuthenticationServiceTests {
    private final LoginSessionService sessions = mock(LoginSessionService.class);
    private final SysUserMapper users = mock(SysUserMapper.class);
    private final LoginAuthenticationService authentication = new LoginAuthenticationService(sessions, users);
    private final LoginSessionService.SessionIdentity session = new LoginSessionService.SessionIdentity(
            "key", "value", 101L, 1L, "MERCHANT_ADMIN");

    @BeforeEach
    void initialize() {
        when(sessions.readIdentity("token")).thenReturn(session);
        when(users.findById(101L)).thenReturn(user(1L, "MERCHANT_ADMIN", "ACTIVE", "ACTIVE"));
    }

    @Test
    void returnsDatabaseIdentityAndRechecksSessionAfterLookup() {
        var principal = authentication.authenticate("token");
        assertThat(principal.user().id()).isEqualTo("101");
        assertThat(principal.user().username()).isEqualTo("current_name");
        var order = inOrder(sessions, users);
        order.verify(sessions).readIdentity("token");
        order.verify(users).findById(101L);
        order.verify(sessions).verifyActive(session);
    }

    @Test
    void snapshotEntryUsesSameDatabaseChecksWithoutOriginalToken() {
        assertThat(authentication.authenticateSession(session).user().id()).isEqualTo("101");
        verify(sessions, never()).readIdentity(anyString());
        verify(sessions).verifyActive(session);
    }

    @Test
    void systemAdminMayHaveNullMerchant() {
        var admin = new LoginSessionService.SessionIdentity("key", "value", 101L, null, "SYSTEM_ADMIN");
        when(sessions.readIdentity("token")).thenReturn(admin);
        when(users.findById(101L)).thenReturn(user(null, "SYSTEM_ADMIN", "ACTIVE", null));
        assertThat(authentication.authenticate("token").user().merchantId()).isNull();
    }

    @ParameterizedTest
    @ValueSource(strings = {"user", "merchant", "missing-merchant"})
    void disabledAccountOrMerchantReturns403(String variant) {
        when(users.findById(101L)).thenReturn(user(1L, "MERCHANT_ADMIN",
                variant.equals("user") ? "DISABLED" : "ACTIVE",
                variant.equals("missing-merchant") ? null : variant.equals("merchant") ? "DISABLED" : "ACTIVE"));
        expect(ErrorCode.ACCOUNT_DISABLED);
    }

    @ParameterizedTest
    @ValueSource(strings = {"missing-user", "merchant", "role", "invalid-role"})
    void staleOrInconsistentIdentityIsRejected(String variant) {
        when(users.findById(101L)).thenReturn(switch (variant) {
            case "missing-user" -> null;
            case "merchant" -> user(2L, "MERCHANT_ADMIN", "ACTIVE", "ACTIVE");
            case "role" -> user(null, "SYSTEM_ADMIN", "ACTIVE", null);
            default -> user(null, "MERCHANT_ADMIN", "ACTIVE", null);
        });
        expect(ErrorCode.AUTH_REQUIRED);
    }

    @Test
    void dataServiceFailureIs503AndNeverGrantsAccess() {
        when(users.findById(101L)).thenThrow(new DataAccessResourceFailureException("测试数据库故障"));
        expect(ErrorCode.DATA_SERVICE_UNAVAILABLE);
        verify(sessions, never()).verifyActive(session);
    }

    @Test
    void invalidSessionDoesNotQueryDatabase() {
        when(sessions.readIdentity("token")).thenThrow(new BusinessException(ErrorCode.AUTH_REQUIRED));
        expect(ErrorCode.AUTH_REQUIRED);
        verifyNoInteractions(users);
    }

    @Test
    void concurrentRevocationIsNotAccepted() {
        doThrow(new BusinessException(ErrorCode.AUTH_REQUIRED)).when(sessions).verifyActive(session);
        expect(ErrorCode.AUTH_REQUIRED);
    }

    private void expect(ErrorCode code) {
        assertThatThrownBy(() -> authentication.authenticate("token")).isInstanceOfSatisfying(BusinessException.class,
                exception -> assertThat(exception.getErrorCode()).isEqualTo(code));
    }

    private SysUser user(Long merchant, String role, String status, String merchantStatus) {
        return new SysUser(101L, merchant, "current_name", null, "数据库当前用户", role, status, merchantStatus);
    }
}
