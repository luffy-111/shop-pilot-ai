package com.shoppilot.backend.controller;

import com.shoppilot.backend.common.auth.LoginPrincipal;
import com.shoppilot.backend.common.exception.BusinessException;
import com.shoppilot.backend.common.exception.ErrorCode;
import com.shoppilot.backend.service.LoginAuthenticationService;
import com.shoppilot.backend.service.LoginSessionService;
import com.shoppilot.backend.vo.UserView;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc;
import org.springframework.boot.webmvc.test.autoconfigure.MockMvcPrint;
import org.springframework.test.context.bean.override.mockito.MockitoBean;
import org.springframework.test.web.servlet.MockMvc;
import tools.jackson.databind.json.JsonMapper;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.*;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.*;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.*;

@SpringBootTest
@AutoConfigureMockMvc(print = MockMvcPrint.NONE)
class AuthenticatedEndpointsTests {
    private static final String TOKEN = "A".repeat(43);
    @Autowired MockMvc mvc;
    @Autowired JsonMapper json;
    @MockitoBean LoginAuthenticationService authentication;
    @MockitoBean LoginSessionService sessions;

    @BeforeEach
    void initialize() {
        when(authentication.authenticate(TOKEN)).thenReturn(new LoginPrincipal(
                new UserView("101", "1", "demo_admin", "当前用户", "MERCHANT_ADMIN", "ACTIVE")));
    }

    @Test
    void mePreservesEnvelopeAndReturnsOnlyUserView() throws Exception {
        var result = mvc.perform(get("/api/v1/users/me").header("Authorization", "Bearer " + TOKEN))
                .andExpect(status().isOk()).andExpect(jsonPath("$.data.id").value("101"))
                .andExpect(jsonPath("$.data.merchant_id").value("1")).andReturn();
        var body = json.readTree(result.getResponse().getContentAsString());
        assertThat(body.propertyNames()).containsExactlyInAnyOrder("code", "message", "data", "timestamp", "requestId");
        assertThat(body.get("data").propertyNames()).containsExactlyInAnyOrder("id", "merchant_id", "username", "display_name", "role", "status");
        assertThat(body.get("requestId").asString()).isEqualTo(result.getResponse().getHeader("X-Request-ID"));
        assertThat(result.getResponse().getContentAsString()).doesNotContain("password", TOKEN);
        assertThatThrownPrincipalMissing(result.getRequest());
    }

    @Test
    void systemAdministratorHasNullableMerchant() throws Exception {
        when(authentication.authenticate(TOKEN)).thenReturn(new LoginPrincipal(
                new UserView("1", null, "admin", "系统管理员", "SYSTEM_ADMIN", "ACTIVE")));
        mvc.perform(get("/api/v1/users/me").header("Authorization", "Bearer " + TOKEN))
                .andExpect(status().isOk()).andExpect(jsonPath("$.data.role").value("SYSTEM_ADMIN"))
                .andExpect(jsonPath("$.data.merchant_id").doesNotExist());
    }

    @Test
    void missingTokenUsesJson401EvenBeforeSseOrDownload() throws Exception {
        for (String path : new String[]{"/api/v1/users/me", "/api/v1/conversations/1/messages", "/api/v1/knowledge-documents/1/file"}) {
            mvc.perform(get(path).accept("text/event-stream")).andExpect(status().isUnauthorized())
                    .andExpect(content().contentTypeCompatibleWith("application/json"))
                    .andExpect(header().string("WWW-Authenticate", "Bearer"))
                    .andExpect(jsonPath("$.code").value("AUTH_REQUIRED"));
        }
    }

    @ParameterizedTest
    @ValueSource(strings = {"AUTH_REQUIRED", "ACCOUNT_DISABLED", "AUTH_STATE_UNAVAILABLE", "DATA_SERVICE_UNAVAILABLE"})
    void authenticatedFailureUsesExistingCodes(String code) throws Exception {
        var error = ErrorCode.valueOf(code);
        when(authentication.authenticate(TOKEN)).thenThrow(new BusinessException(error));
        mvc.perform(get("/api/v1/users/me").header("Authorization", "Bearer " + TOKEN))
                .andExpect(status().is(error.getStatus().value())).andExpect(jsonPath("$.code").value(code));
    }

    @Test
    void logoutIsIdempotentWithoutReadingDatabaseIdentity() throws Exception {
        for (int i = 0; i < 2; i++) {
            mvc.perform(post("/api/v1/auth/logout").header("Authorization", "Bearer " + TOKEN))
                    .andExpect(status().isOk()).andExpect(jsonPath("$.data.logged_out").value(true));
        }
        verify(sessions, times(2)).logout(TOKEN);
        verifyNoInteractions(authentication);
    }

    @Test
    void logoutRedisFailureCannotReportSuccess() throws Exception {
        doThrow(new BusinessException(ErrorCode.AUTH_STATE_UNAVAILABLE)).when(sessions).logout(TOKEN);
        mvc.perform(post("/api/v1/auth/logout").header("Authorization", "Bearer " + TOKEN))
                .andExpect(status().isServiceUnavailable()).andExpect(jsonPath("$.code").value("AUTH_STATE_UNAVAILABLE"));
    }

    @Test
    void logoutMissingOrMalformedHeaderIs401() throws Exception {
        mvc.perform(post("/api/v1/auth/logout")).andExpect(status().isUnauthorized());
        mvc.perform(post("/api/v1/auth/logout").header("Authorization", "Bearer invalid"))
                .andExpect(status().isUnauthorized());
        verifyNoInteractions(sessions, authentication);
    }

    @Test
    void wrongMethodsAndResponseNegotiationKeepExistingHttpSemantics() throws Exception {
        mvc.perform(post("/api/v1/users/me").header("Authorization", "Bearer " + TOKEN))
                .andExpect(status().isMethodNotAllowed()).andExpect(jsonPath("$.code").value("METHOD_NOT_ALLOWED"));
        mvc.perform(get("/api/v1/auth/logout").header("Authorization", "Bearer " + TOKEN))
                .andExpect(status().isMethodNotAllowed()).andExpect(jsonPath("$.code").value("METHOD_NOT_ALLOWED"));
        mvc.perform(get("/api/v1/users/me").header("Authorization", "Bearer " + TOKEN).accept("application/xml"))
                .andExpect(status().isNotAcceptable()).andExpect(jsonPath("$.code").value("NOT_ACCEPTABLE"));
    }

    @Test
    void noBodyOrIdentityParametersAreAccepted() throws Exception {
        for (String path : new String[]{"/api/v1/users/me", "/api/v1/auth/logout"}) {
            var method = path.endsWith("logout") ? org.springframework.http.HttpMethod.POST : org.springframework.http.HttpMethod.GET;
            mvc.perform(request(method, path).header("Authorization", "Bearer " + TOKEN).param("merchant_id", "999"))
                    .andExpect(status().isBadRequest()).andExpect(jsonPath("$.code").value("PARAM_INVALID"));
            mvc.perform(request(method, path).header("Authorization", "Bearer " + TOKEN)
                            .contentType("application/json").content("{\"role\":\"SYSTEM_ADMIN\"}"))
                    .andExpect(status().isBadRequest()).andExpect(jsonPath("$.code").value("PARAM_INVALID"));
        }
        verifyNoInteractions(sessions);
    }

    @Test
    void anonymousHealthRemainsUnwrappedEvenWithMalformedAuthorization() throws Exception {
        mvc.perform(get("/actuator/health").header("Authorization", "bad"))
                .andExpect(status().isOk()).andExpect(jsonPath("$.status").value("UP"))
                .andExpect(jsonPath("$.code").doesNotExist());
        verifyNoInteractions(authentication, sessions);
    }

    private void assertThatThrownPrincipalMissing(jakarta.servlet.http.HttpServletRequest request) {
        org.assertj.core.api.Assertions.assertThatThrownBy(() -> LoginPrincipal.require(request))
                .isInstanceOf(BusinessException.class);
    }
}
