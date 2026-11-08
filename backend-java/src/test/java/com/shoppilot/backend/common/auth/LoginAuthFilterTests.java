package com.shoppilot.backend.common.auth;

import com.shoppilot.backend.common.exception.BusinessException;
import com.shoppilot.backend.common.exception.ErrorCode;
import com.shoppilot.backend.common.web.ApiErrorWriter;
import com.shoppilot.backend.common.web.RequestIdFilter;
import com.shoppilot.backend.service.LoginAuthenticationService;
import com.shoppilot.backend.vo.UserView;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.mock.web.MockHttpServletRequest;
import org.springframework.mock.web.MockHttpServletResponse;
import tools.jackson.databind.json.JsonMapper;

import static org.assertj.core.api.Assertions.*;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.*;

class LoginAuthFilterTests {
    private static final String TOKEN = "A".repeat(43);
    private final LoginAuthenticationService authentication = mock(LoginAuthenticationService.class);
    private final JsonMapper json = JsonMapper.builder().build();
    private final ApiErrorWriter errors = new ApiErrorWriter(json);
    private final LoginAuthFilter filter = new LoginAuthFilter(authentication, errors);
    private final LoginPrincipal principal = new LoginPrincipal(
            new UserView("101", "1", "demo", "用户", "MERCHANT_ADMIN", "ACTIVE"));

    @ParameterizedTest
    @ValueSource(strings = {"", "Basic abc", "Bearer", "Bearer abc", " Bearer TOKEN", "Bearer TOKEN ",
            "Bearer TOKEN,other", "Bearer TOKEN=", "Bearer BBBBBBBBBBBBBBBBBBBBBBBBBBBBBBBBBBBBBBBBBBB"})
    void rejectsMalformedBearerWithoutLookingUpIdentity(String header) throws Exception {
        var request = request("/api/v1/users/me");
        request.addHeader("Authorization", header.replace("TOKEN", TOKEN));
        var response = new MockHttpServletResponse();
        filter.doFilter(request, response, (req, res) -> fail("非法请求不应继续"));
        assertThat(response.getStatus()).isEqualTo(401);
        assertThat(response.getHeader("WWW-Authenticate")).isEqualTo("Bearer");
        assertThat(json.readTree(response.getContentAsString()).get("code").asString()).isEqualTo("AUTH_REQUIRED");
        verifyNoInteractions(authentication);
    }

    @Test
    void missingAndDuplicateHeadersAreRejected() throws Exception {
        for (int count : new int[]{0, 2}) {
            var request = request("/api/v1/users/me");
            for (int i = 0; i < count; i++) request.addHeader("Authorization", "Bearer " + TOKEN);
            var response = new MockHttpServletResponse();
            filter.doFilter(request, response, (req, res) -> fail("不应通过"));
            assertThat(response.getStatus()).isEqualTo(401);
        }
        verifyNoInteractions(authentication);
    }

    @Test
    void bindsOnlyDuringRequestAndCleansUpEvenAfterException() throws Exception {
        when(authentication.authenticate(TOKEN)).thenReturn(principal);
        var request = request("/api/v1/users/me");
        request.addHeader("Authorization", "bEaReR  " + TOKEN);
        assertThatThrownBy(() -> filter.doFilter(request, new MockHttpServletResponse(), (req, res) -> {
            assertThat(LoginPrincipal.require(request)).isSameAs(principal);
            throw new IllegalStateException("测试下游异常");
        })).isInstanceOf(IllegalStateException.class);
        assertThatThrownBy(() -> LoginPrincipal.require(request)).isInstanceOf(BusinessException.class);
        var next = request("/api/v1/users/me");
        filter.doFilter(next, new MockHttpServletResponse(), (req, res) -> fail("身份不能串到下一请求"));
        verify(authentication, times(1)).authenticate(TOKEN);
    }

    @ParameterizedTest
    @ValueSource(strings = {"AUTH_REQUIRED", "ACCOUNT_DISABLED", "AUTH_STATE_UNAVAILABLE", "DATA_SERVICE_UNAVAILABLE"})
    void retainsBusinessHttpStatusAndCode(String code) throws Exception {
        var error = ErrorCode.valueOf(code);
        when(authentication.authenticate(TOKEN)).thenThrow(new BusinessException(error));
        var request = request("/api/v1/users/me");
        request.addHeader("Authorization", "Bearer " + TOKEN);
        var response = new MockHttpServletResponse();
        new RequestIdFilter(errors).doFilter(request, response,
                (req, res) -> filter.doFilter(req, res, (r, s) -> fail("不应通过")));
        var body = json.readTree(response.getContentAsString());
        assertThat(response.getStatus()).isEqualTo(error.getStatus().value());
        assertThat(body.get("code").asString()).isEqualTo(code);
        assertThat(body.get("requestId").asString()).isEqualTo(response.getHeader("X-Request-ID"));
        assertThat(body.propertyNames()).hasSize(5);
        assertThat(body.get("data").isNull()).isTrue();
    }

    @ParameterizedTest
    @ValueSource(strings = {"/api/v1/auth/login", "/actuator/health"})
    void anonymousPathsDoNotConsumeBearerOrRedis(String path) throws Exception {
        var request = request(path);
        request.addHeader("Authorization", "invalid");
        var response = new MockHttpServletResponse();
        filter.doFilter(request, response, (req, res) -> response.setStatus(204));
        assertThat(response.getStatus()).isEqualTo(204);
        verifyNoInteractions(authentication);
    }

    @Test
    void logoutValidatesFormatWithoutRequiringLiveIdentity() throws Exception {
        var request = request("/api/v1/auth/logout");
        request.setMethod("POST");
        request.addHeader("Authorization", "Bearer " + TOKEN);
        var response = new MockHttpServletResponse();
        filter.doFilter(request, response, (req, res) -> response.setStatus(204));
        assertThat(response.getStatus()).isEqualTo(204);
        verifyNoInteractions(authentication);
    }

    @Test
    void systemAdminHasNoImplicitMerchantScope() throws Exception {
        when(authentication.authenticate(anyString())).thenReturn(new LoginPrincipal(
                new UserView("1", null, "admin", "管理员", "SYSTEM_ADMIN", "ACTIVE")));
        var request = request("/api/v1/merchants/me");
        request.addHeader("Authorization", "Bearer " + TOKEN);
        var response = new MockHttpServletResponse();
        filter.doFilter(request, response, (req, res) -> fail("系统管理员不能自动取得商家权限"));
        assertThat(response.getStatus()).isEqualTo(403);
        assertThat(json.readTree(response.getContentAsString()).get("code").asString()).isEqualTo("MERCHANT_SCOPE_REQUIRED");
    }

    @Test
    void unknownAuthenticationFailureIsSanitized() throws Exception {
        when(authentication.authenticate(TOKEN)).thenThrow(new IllegalStateException("敏感内部信息"));
        var request = request("/api/v1/users/me");
        request.addHeader("Authorization", "Bearer " + TOKEN);
        var response = new MockHttpServletResponse();
        filter.doFilter(request, response, (req, res) -> fail("不应通过"));
        assertThat(response.getStatus()).isEqualTo(500);
        assertThat(response.getContentAsString()).doesNotContain("敏感内部信息", TOKEN);
    }

    private MockHttpServletRequest request(String path) {
        var request = new MockHttpServletRequest("GET", path);
        RequestIdFilter.getRequestId(request);
        return request;
    }
}
