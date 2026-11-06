package com.shoppilot.backend.controller;

import com.shoppilot.backend.common.exception.BusinessException;
import com.shoppilot.backend.common.exception.ErrorCode;
import com.shoppilot.backend.service.AuthService;
import com.shoppilot.backend.vo.LoginResponse;
import com.shoppilot.backend.vo.UserView;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc;
import org.springframework.http.MediaType;
import org.springframework.test.context.bean.override.mockito.MockitoBean;
import org.springframework.test.web.servlet.MockMvc;
import tools.jackson.databind.json.JsonMapper;

import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.*;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.*;

@SpringBootTest
@AutoConfigureMockMvc
class AuthControllerTests {
    @Autowired MockMvc mvc;
    @Autowired JsonMapper json;
    @MockitoBean AuthService auth;

    @BeforeEach
    void initialize() {
        when(auth.login(any())).thenReturn(new LoginResponse("test-token", "Bearer", 7200,
                new UserView("101", "1", "demo_admin", "演示商家", "MERCHANT_ADMIN", "ACTIVE")));
    }

    @Test
    void usesExistingEnvelopeAndLoginResponseFields() throws Exception {
        var result = mvc.perform(post("/api/v1/auth/login").contentType(MediaType.APPLICATION_JSON)
                        .content(body("Demo_Admin", "test-password")))
                .andExpect(status().isOk()).andExpect(jsonPath("$.code").value("OK"))
                .andExpect(jsonPath("$.data.access_token").value("test-token"))
                .andExpect(jsonPath("$.data.token_type").value("Bearer"))
                .andExpect(jsonPath("$.data.expires_in").value(7200))
                .andExpect(jsonPath("$.data.user.merchant_id").value("1")).andReturn();
        var response = json.readTree(result.getResponse().getContentAsString());
        assertThat(response.propertyNames()).containsExactlyInAnyOrder("code", "message", "data", "timestamp", "requestId");
        assertThat(result.getResponse().getContentAsString()).doesNotContain("password_hash", "test-password");
        assertThat(result.getResponse().getHeader("X-Request-ID")).isEqualTo(response.get("requestId").asString());
    }

    @ParameterizedTest
    @ValueSource(strings = {"abc", " abcd", "abcd ", "a._b", "中文abcd", "abcd\n"})
    void rejectsRawUsernameWithoutCallingService(String username) throws Exception {
        mvc.perform(post("/api/v1/auth/login").contentType(MediaType.APPLICATION_JSON)
                        .content(body(username, "test-password")))
                .andExpect(status().isBadRequest()).andExpect(jsonPath("$.code").value("PARAM_INVALID"));
        verifyNoInteractions(auth);
    }

    @Test
    void checksUtf8ByteBoundaryAndDoesNotEchoPassword() throws Exception {
        mvc.perform(post("/api/v1/auth/login").contentType(MediaType.APPLICATION_JSON)
                .content(body("abcd", "密".repeat(24)))).andExpect(status().isOk());
        clearInvocations(auth);
        var result = mvc.perform(post("/api/v1/auth/login").contentType(MediaType.APPLICATION_JSON)
                        .content(body("abcd", "密".repeat(25))))
                .andExpect(status().isBadRequest()).andExpect(jsonPath("$.data.fields[0].field").value("password"))
                .andReturn();
        assertThat(result.getResponse().getContentAsString()).doesNotContain("密");
        verifyNoInteractions(auth);
    }

    @ParameterizedTest
    @ValueSource(strings = {"{\"username\":1234,\"password\":\"pass\"}",
            "{\"username\":\"abcd\",\"password\":1234}",
            "{\"username\":\"abcd\",\"password\":true}",
            "{\"username\":\"abcd\",\"password\":\"pass\",\"merchant_id\":2}",
            "{\"username\":\"abcd\",\"password\":\"pass\",\"role\":\"SYSTEM_ADMIN\"}",
            "{\"username\":null,\"password\":\"pass\"}", "{\"username\":\"abcd\"}"})
    void rejectsWrongJsonTypesAndClientIdentityFields(String body) throws Exception {
        mvc.perform(post("/api/v1/auth/login").contentType(MediaType.APPLICATION_JSON).content(body))
                .andExpect(status().isBadRequest()).andExpect(jsonPath("$.code").value("PARAM_INVALID"));
        verifyNoInteractions(auth);
    }

    @Test
    void doesNotAcceptIdentityInQueryParameters() throws Exception {
        mvc.perform(post("/api/v1/auth/login?merchant_id=2").contentType(MediaType.APPLICATION_JSON)
                        .content(body("abcd", "test-password")))
                .andExpect(status().isBadRequest()).andExpect(jsonPath("$.code").value("PARAM_INVALID"));
        verifyNoInteractions(auth);
    }

    @Test
    void credentialRejectionUsesUniform401AndNullData() throws Exception {
        when(auth.login(any())).thenThrow(new BusinessException(ErrorCode.LOGIN_FAILED));
        mvc.perform(post("/api/v1/auth/login").contentType(MediaType.APPLICATION_JSON)
                        .content(body("abcd", "wrong-password")))
                .andExpect(status().isUnauthorized()).andExpect(jsonPath("$.code").value("LOGIN_FAILED"))
                .andExpect(jsonPath("$.message").value("账号或密码错误"))
                .andExpect(jsonPath("$.data").doesNotExist()).andExpect(header().string("WWW-Authenticate", "Bearer"));
    }

    @Test
    void redisFailurePreserves503AndNeverReturnsToken() throws Exception {
        when(auth.login(any())).thenThrow(new BusinessException(ErrorCode.AUTH_STATE_UNAVAILABLE));
        var result = mvc.perform(post("/api/v1/auth/login").contentType(MediaType.APPLICATION_JSON)
                        .content(body("abcd", "test-password")))
                .andExpect(status().isServiceUnavailable()).andExpect(jsonPath("$.code").value("AUTH_STATE_UNAVAILABLE"))
                .andReturn();
        assertThat(json.readTree(result.getResponse().getContentAsString()).get("data").isNull()).isTrue();
        assertThat(result.getResponse().getContentAsString()).doesNotContain("access_token", "test-password");
    }

    @Test
    void systemAdministratorResponseKeepsExplicitNullMerchantAndNeverExposesHash() throws Exception {
        when(auth.login(any())).thenReturn(new LoginResponse("test-token", "Bearer", 7200,
                new UserView("102", null, "admin", "系统管理员", "SYSTEM_ADMIN", "ACTIVE")));
        var result = mvc.perform(post("/api/v1/auth/login").contentType(MediaType.APPLICATION_JSON)
                        .content(body("admin", "test-password")))
                .andExpect(status().isOk()).andReturn();
        var user = json.readTree(result.getResponse().getContentAsString()).get("data").get("user");
        assertThat(user.has("merchant_id")).isTrue();
        assertThat(user.get("merchant_id").isNull()).isTrue();
    }

    private String body(String username, String password) {
        return json.writeValueAsString(Map.of("username", username, "password", password));
    }
}
