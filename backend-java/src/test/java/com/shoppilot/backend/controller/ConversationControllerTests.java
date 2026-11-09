package com.shoppilot.backend.controller;

import com.shoppilot.backend.common.auth.LoginPrincipal;
import com.shoppilot.backend.common.exception.BusinessException;
import com.shoppilot.backend.common.exception.ErrorCode;
import com.shoppilot.backend.dto.CreateConversationRequest;
import com.shoppilot.backend.service.ConversationService;
import com.shoppilot.backend.service.LoginAuthenticationService;
import com.shoppilot.backend.vo.ConversationView;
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
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.*;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.*;

@SpringBootTest
@AutoConfigureMockMvc(print = MockMvcPrint.NONE)
class ConversationControllerTests {
    private static final String PATH = "/api/v1/conversations";
    private static final String TOKEN = "A".repeat(43);
    @Autowired MockMvc mvc;
    @Autowired JsonMapper json;
    @MockitoBean LoginAuthenticationService authentication;
    @MockitoBean ConversationService conversations;

    @BeforeEach
    void initialize() {
        when(authentication.authenticate(TOKEN)).thenReturn(new LoginPrincipal(new UserView("101", "1", "demo", "用户", "MERCHANT_ADMIN", "ACTIVE")));
        when(conversations.create(eq(1L), eq(101L), any())).thenAnswer(call -> new ConversationView("701",
                ((CreateConversationRequest) call.getArgument(2)).normalizedTitle(), "2026-11-09T02:00:00.123Z", "2026-11-09T02:00:00.123Z"));
    }

    @ParameterizedTest
    @ValueSource(strings = {"{}", "{\"title\":null}", "{\"title\":\"  本周经营分析  \"}"})
    void creates201WithOnlyFourDataFieldsAndTrustedPrincipal(String body) throws Exception {
        var response = mvc.perform(post(PATH).contentType("application/json").content(body)
                        .header("Authorization", "Bearer " + TOKEN).header("X-Merchant-ID", "999").header("X-User-ID", "888"))
                .andExpect(status().isCreated()).andReturn().getResponse();
        var envelope = json.readTree(response.getContentAsString());
        assertThat(envelope.propertyNames()).containsExactlyInAnyOrder("code", "message", "data", "timestamp", "requestId");
        assertThat(envelope.get("code").asString()).isEqualTo("OK");
        assertThat(envelope.get("requestId").asString()).isEqualTo(response.getHeader("X-Request-ID"));
        var data = envelope.get("data");
        assertThat(data.propertyNames()).containsExactlyInAnyOrder("id", "title", "created_at", "updated_at");
        assertThat(data.get("id").isString()).isTrue();
        assertThat(data.get("created_at").asString()).isEqualTo("2026-11-09T02:00:00.123Z");
        if (body.contains("本周")) assertThat(data.get("title").asString()).isEqualTo("本周经营分析");
        else assertThat(data.get("title").isNull()).isTrue();
        verify(conversations).create(eq(1L), eq(101L), any());
    }

    @ParameterizedTest
    @ValueSource(strings = {"", "null", "[]", "[{}]", "\"标题\"", "123", "true", "{", "{\"title\":12}",
            "{\"title\":true}", "{\"title\":[]}", "{\"title\":{}}", "{\"unknown\":1}",
            "{\"merchant_id\":2}", "{\"user_id\":2}", "{\"id\":2}", "{\"next_message_seq\":2}"})
    void rejectsMissingMalformedScalarAndForbiddenFieldsBeforeService(String body) throws Exception {
        mvc.perform(post(PATH).header("Authorization", "Bearer " + TOKEN).contentType("application/json").content(body))
                .andExpect(status().isBadRequest()).andExpect(jsonPath("$.code").value("PARAM_INVALID"));
        verifyNoInteractions(conversations);
    }

    @ParameterizedTest
    @ValueSource(strings = {"title", "merchant_id", "user_id", "page"})
    void rejectsAnyQuery(String field) throws Exception {
        mvc.perform(post(PATH).header("Authorization", "Bearer " + TOKEN).contentType("application/json").content("{}").param(field, "1"))
                .andExpect(status().isBadRequest()).andExpect(jsonPath("$.code").value("PARAM_INVALID"));
        verifyNoInteractions(conversations);
    }

    @Test
    void retains405406415Protocol() throws Exception {
        mvc.perform(put(PATH).header("Authorization", "Bearer " + TOKEN).contentType("application/json").content("{}"))
                .andExpect(status().isMethodNotAllowed()).andExpect(jsonPath("$.code").value("METHOD_NOT_ALLOWED"));
        mvc.perform(post(PATH).header("Authorization", "Bearer " + TOKEN).contentType("application/json").accept("application/xml").content("{}"))
                .andExpect(status().isNotAcceptable()).andExpect(jsonPath("$.code").value("NOT_ACCEPTABLE"));
        mvc.perform(post(PATH).header("Authorization", "Bearer " + TOKEN).contentType("text/plain").content("{}"))
                .andExpect(status().isUnsupportedMediaType()).andExpect(jsonPath("$.code").value("REQUEST_MEDIA_TYPE_UNSUPPORTED"));
        verifyNoInteractions(conversations);
    }

    @Test
    void authenticationAndAdminFailuresDoNotCreateAnyConversation() throws Exception {
        mvc.perform(post(PATH).contentType("application/json").content("{}")).andExpect(status().isUnauthorized());
        doThrow(new BusinessException(ErrorCode.AUTH_REQUIRED)).when(authentication).authenticate(TOKEN);
        mvc.perform(post(PATH).header("Authorization", "Bearer " + TOKEN).contentType("application/json").content("{}"))
                .andExpect(status().isUnauthorized());
        doReturn(new LoginPrincipal(new UserView("1", null, "admin", "管理员", "SYSTEM_ADMIN", "ACTIVE"))).when(authentication).authenticate(TOKEN);
        mvc.perform(post(PATH).header("Authorization", "Bearer " + TOKEN).contentType("application/json").content("{}"))
                .andExpect(status().isForbidden()).andExpect(jsonPath("$.code").value("MERCHANT_SCOPE_REQUIRED"));
        verifyNoInteractions(conversations);
    }

    @Test
    void databaseRedisAndUnknownFailuresNeverReturn201() throws Exception {
        doThrow(new BusinessException(ErrorCode.DATA_SERVICE_UNAVAILABLE)).when(conversations).create(any(), any(), any());
        mvc.perform(post(PATH).header("Authorization", "Bearer " + TOKEN).contentType("application/json").content("{}"))
                .andExpect(status().isServiceUnavailable()).andExpect(jsonPath("$.code").value("DATA_SERVICE_UNAVAILABLE"));
        doThrow(new IllegalStateException("内部错误")).when(conversations).create(any(), any(), any());
        mvc.perform(post(PATH).header("Authorization", "Bearer " + TOKEN).contentType("application/json").content("{}"))
                .andExpect(status().isInternalServerError()).andExpect(jsonPath("$.code").value("INTERNAL_ERROR"));
        doThrow(new BusinessException(ErrorCode.AUTH_STATE_UNAVAILABLE)).when(authentication).authenticate(TOKEN);
        mvc.perform(post(PATH).header("Authorization", "Bearer " + TOKEN).contentType("application/json").content("{}"))
                .andExpect(status().isServiceUnavailable()).andExpect(jsonPath("$.code").value("AUTH_STATE_UNAVAILABLE"));
    }
}
