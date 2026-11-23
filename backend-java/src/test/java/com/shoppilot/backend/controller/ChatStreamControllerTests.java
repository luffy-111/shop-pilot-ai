package com.shoppilot.backend.controller;

import com.shoppilot.backend.common.auth.LoginPrincipal;
import com.shoppilot.backend.service.AgentExecutionRuntime;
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

import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.*;

@SpringBootTest
@AutoConfigureMockMvc(print = MockMvcPrint.NONE)
class ChatStreamControllerTests {
    private static final String PATH = "/api/v1/chat/stream";
    private static final String TOKEN = "A".repeat(43);
    private static final String VALID = "{\"conversation_id\":\"701\",\"client_request_id\":\"x-1\",\"content\":\"  问题😀  \"}";
    @Autowired MockMvc mvc;
    @MockitoBean LoginAuthenticationService authentication;
    @MockitoBean LoginSessionService sessions;
    @MockitoBean AgentExecutionRuntime runtime;

    @BeforeEach void authenticated() {
        clearInvocations(runtime);
        when(authentication.authenticate(TOKEN)).thenReturn(new LoginPrincipal(
                new UserView("101", "1", "demo", "用户", "MERCHANT_ADMIN", "ACTIVE")));
        when(sessions.readIdentity(TOKEN)).thenReturn(new LoginSessionService.SessionIdentity(
                "login:" + "a".repeat(64), "snapshot", 101L, 1L, "MERCHANT_ADMIN"));
    }

    @Test void unauthenticatedRequestCannotReachRuntime() throws Exception {
        mvc.perform(post(PATH).contentType("application/json").accept("text/event-stream").content(VALID))
                .andExpect(status().isUnauthorized()).andExpect(jsonPath("$.code").value("AUTH_REQUIRED"));
        verifyNoInteractions(runtime);
    }

    @ParameterizedTest @ValueSource(strings = {"{", "{}", "[]",
            "{\"conversation_id\":701,\"client_request_id\":\"k\",\"content\":\"问题\"}",
            "{\"conversation_id\":\"01\",\"client_request_id\":\"k\",\"content\":\"问题\"}",
            "{\"conversation_id\":\"701\",\"client_request_id\":\"k k\",\"content\":\"问题\"}",
            "{\"conversation_id\":\"701\",\"client_request_id\":\"k\",\"content\":\"问题\",\"merchant_id\":\"1\"}",
            "{\"conversation_id\":\"701\",\"client_request_id\":\"k\",\"content\":\"问题\",\"worker_mode\":\"real\"}",
            "{\"conversation_id\":\"701\",\"client_request_id\":\"k\",\"content\":\"问题\",\"content\":\"替换\"}"})
    void rejectsInvalidJsonBeforeRuntime(String body) throws Exception {
        mvc.perform(post(PATH).header("Authorization", "Bearer " + TOKEN).contentType("application/json")
                        .accept("text/event-stream").content(body))
                .andExpect(status().isBadRequest()).andExpect(jsonPath("$.code").value("PARAM_INVALID"));
        verifyNoInteractions(runtime);
    }

    @ParameterizedTest
    @ValueSource(strings = {"X-Worker-Mode", "X-ShopPilot-Worker-Mode", "X-ShopPilot-Internal-SSE"})
    void rejectsInternalModeHeadersBeforeRuntime(String field) throws Exception {
        mvc.perform(post(PATH).header("Authorization", "Bearer " + TOKEN).header(field, "real")
                        .contentType("application/json").accept("text/event-stream").content(VALID))
                .andExpect(status().isBadRequest()).andExpect(jsonPath("$.code").value("PARAM_INVALID"));
        verifyNoInteractions(runtime);
    }

    @Test void validBodyPassesTrustedIdentityAndExactTextAndKeepsJsonBeforeOpening() throws Exception {
        when(runtime.begin(any(), any(), any())).thenReturn(
                new AgentExecutionRuntime.Admission(null, AgentExecutionRuntime.Rejection.STOPPING));
        mvc.perform(post(PATH).header("Authorization", "Bearer " + TOKEN).contentType("application/json")
                        .accept("text/event-stream").content(VALID))
                .andExpect(status().isServiceUnavailable()).andExpect(content().contentTypeCompatibleWith("application/json"))
                .andExpect(jsonPath("$.code").value("AGENT_UNAVAILABLE"));
        verify(runtime).begin(argThat(identity -> identity.merchantId() == 1L && identity.userId() == 101L),
                argThat(command -> command.conversationId() == 701L && command.content().equals("  问题😀  ")), any());
    }
}
