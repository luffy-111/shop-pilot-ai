package com.shoppilot.backend.controller;

import com.shoppilot.backend.common.auth.LoginPrincipal;
import com.shoppilot.backend.common.exception.BusinessException;
import com.shoppilot.backend.common.exception.ErrorCode;
import com.shoppilot.backend.context.TurnContextService;
import com.shoppilot.backend.mapper.AgentExecutionMapper;
import com.shoppilot.backend.service.AgentExecutionRuntime;
import com.shoppilot.backend.service.AgentExecutionStatusService;
import com.shoppilot.backend.service.ConversationService;
import com.shoppilot.backend.service.LoginAuthenticationService;
import com.shoppilot.backend.service.LoginSessionService;
import com.shoppilot.backend.vo.UserView;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc;
import org.springframework.boot.webmvc.test.autoconfigure.MockMvcPrint;
import org.springframework.test.context.bean.override.mockito.MockitoBean;
import org.springframework.test.web.servlet.MockMvc;

import static org.mockito.Mockito.*;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.*;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.*;

@SpringBootTest(properties = {"demo.merchant-id=1", "demo.user-id=101", "demo.chat-fen=7", "demo.retrieval-fen=1"})
@AutoConfigureMockMvc(print = MockMvcPrint.NONE)
class DemoVisitorPrivacyTests {
    private static final String TOKEN = "A".repeat(43);
    private static final String CLIENT = "12adcb56-cc2a-42ca-8438-0efca1425530";
    @Autowired MockMvc mvc;
    @MockitoBean LoginAuthenticationService authentication;
    @MockitoBean LoginSessionService sessions;
    @MockitoBean AgentExecutionMapper executions;
    @MockitoBean ConversationService conversations;
    @MockitoBean AgentExecutionStatusService statuses;
    @MockitoBean AgentExecutionRuntime runtime;
    @MockitoBean TurnContextService turns;

    @BeforeEach void visitor() {
        when(authentication.authenticate(TOKEN)).thenReturn(new LoginPrincipal(
                new UserView("101", "1", "demo", "访客", "MERCHANT_ADMIN", "ACTIVE"), true));
        when(turns.enabled()).thenReturn(true);
        when(executions.findStatusByOwner(1L, 101L, 88L)).thenReturn(new AgentExecutionMapper.StatusRow(
                88L, 701L, CLIENT, "RUNNING", null, null, null, null, null, null, null, null, null, "CHAT_API"));
        doThrow(new BusinessException(ErrorCode.RESOURCE_NOT_FOUND)).when(sessions).requireDemoConversation(TOKEN, 701L);
        clearInvocations(runtime);
    }

    @ParameterizedTest
    @ValueSource(strings = {"/api/v1/conversations/701/messages", "/api/v1/agent-executions/88",
            "/api/v2/agent-executions/88", "/api/v2/conversations/701/clarification",
            "/api/v2/conversations/701/executions/by-client-request-id/" + CLIENT})
    void foreignHistoryCannotTriggerRecovery(String path) throws Exception {
        mvc.perform(get(path).header("Authorization", "Bearer " + TOKEN))
                .andExpect(status().isNotFound()).andExpect(jsonPath("$.code").value("RESOURCE_NOT_FOUND"));
        verify(sessions).requireDemoConversation(TOKEN, 701L);
        verifyNoInteractions(statuses, conversations);
        verify(executions, never()).findClient(anyLong(), anyLong(), anyLong(), anyString());
    }

    @ParameterizedTest
    @ValueSource(strings = {"v1", "v2"})
    void foreignConversationCannotStartStream(String version) throws Exception {
        var fields = version.equals("v2") ? "\"action\":\"TURN\"," : "";
        mvc.perform(post("/api/" + version + "/chat/stream").header("Authorization", "Bearer " + TOKEN)
                .contentType("application/json").accept("text/event-stream")
                .content("{" + fields + "\"conversation_id\":\"701\",\"client_request_id\":\"" + CLIENT + "\",\"content\":\"query\"}"))
                .andExpect(status().isNotFound());
        verify(sessions).requireDemoConversation(TOKEN, 701L);
        verifyNoInteractions(runtime);
    }

    @org.junit.jupiter.api.Test
    void visitorListIsolatesSessionsReloginAndPreserves503AndAuthMappings() throws Exception {
        String tokenB = "B".repeat(42) + "A";
        when(authentication.authenticate(tokenB)).thenReturn(new LoginPrincipal(
                new UserView("101", "1", "demo", "访客", "MERCHANT_ADMIN", "ACTIVE"), true));
        // 访客 A 仅可见自己的会话集合；访客 B / 重新登录无绑定会话时返回空集合而不回退账号历史。
        when(sessions.demoConversations(TOKEN)).thenReturn(java.util.Set.of(701L));
        when(sessions.demoConversations(tokenB)).thenReturn(java.util.Set.of());
        when(conversations.listVisitor(eq(1L), eq(101L), any(), eq(java.util.Set.of(701L)))).thenReturn(
                new com.shoppilot.backend.vo.PageView<>(java.util.List.of(
                        new com.shoppilot.backend.vo.ConversationView("701", "A会话", "2026-12-24T00:00:00.000Z", "2026-12-24T00:00:00.000Z")),
                        1, 20, "1"));
        when(conversations.listVisitor(eq(1L), eq(101L), any(), eq(java.util.Set.of()))).thenReturn(
                new com.shoppilot.backend.vo.PageView<>(java.util.List.of(), 1, 20, "0"));

        mvc.perform(get("/api/v1/conversations").header("Authorization", "Bearer " + TOKEN))
                .andExpect(status().isOk()).andExpect(jsonPath("$.data.total").value("1"))
                .andExpect(jsonPath("$.data.items[0].id").value("701"));
        mvc.perform(get("/api/v1/conversations").header("Authorization", "Bearer " + tokenB))
                .andExpect(status().isOk()).andExpect(jsonPath("$.data.total").value("0"))
                .andExpect(jsonPath("$.data.items").isEmpty());
        verify(conversations, never()).list(any(), any(), any());

        // 数据库依赖不可用映射为 503 DATA_SERVICE_UNAVAILABLE。
        doThrow(new BusinessException(ErrorCode.DATA_SERVICE_UNAVAILABLE))
                .when(conversations).listVisitor(eq(1L), eq(101L), any(), eq(java.util.Set.of(701L)));
        mvc.perform(get("/api/v1/conversations").header("Authorization", "Bearer " + TOKEN))
                .andExpect(status().isServiceUnavailable())
                .andExpect(jsonPath("$.code").value("DATA_SERVICE_UNAVAILABLE"));

        // Redis 会话存储不可用映射为 503 AUTH_STATE_UNAVAILABLE。
        doThrow(new BusinessException(ErrorCode.AUTH_STATE_UNAVAILABLE)).when(sessions).demoConversations(TOKEN);
        mvc.perform(get("/api/v1/conversations").header("Authorization", "Bearer " + TOKEN))
                .andExpect(status().isServiceUnavailable())
                .andExpect(jsonPath("$.code").value("AUTH_STATE_UNAVAILABLE"));

        // 未知编程异常保持 500 INTERNAL_ERROR，不伪装为 503。
        reset(sessions, conversations);
        when(sessions.demoConversations(TOKEN)).thenReturn(java.util.Set.of(701L));
        doThrow(new IllegalStateException("未预期异常"))
                .when(conversations).listVisitor(eq(1L), eq(101L), any(), eq(java.util.Set.of(701L)));
        mvc.perform(get("/api/v1/conversations").header("Authorization", "Bearer " + TOKEN))
                .andExpect(status().isInternalServerError())
                .andExpect(jsonPath("$.code").value("INTERNAL_ERROR"));

        // 缺失/失效会话保持 401 AUTH_REQUIRED；权限拒绝保持 403，不映射为 503。
        mvc.perform(get("/api/v1/conversations"))
                .andExpect(status().isUnauthorized()).andExpect(jsonPath("$.code").value("AUTH_REQUIRED"));
        doThrow(new BusinessException(ErrorCode.AUTH_REQUIRED)).when(authentication).authenticate(TOKEN);
        mvc.perform(get("/api/v1/conversations").header("Authorization", "Bearer " + TOKEN))
                .andExpect(status().isUnauthorized()).andExpect(jsonPath("$.code").value("AUTH_REQUIRED"));
        doThrow(new BusinessException(ErrorCode.ACCOUNT_DISABLED)).when(authentication).authenticate(TOKEN);
        mvc.perform(get("/api/v1/conversations").header("Authorization", "Bearer " + TOKEN))
                .andExpect(status().isForbidden()).andExpect(jsonPath("$.code").value("ACCOUNT_DISABLED"));
    }
}
