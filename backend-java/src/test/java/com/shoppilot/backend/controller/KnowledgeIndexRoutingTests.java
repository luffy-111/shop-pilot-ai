package com.shoppilot.backend.controller;

import com.shoppilot.backend.common.auth.InternalServiceAuthenticator;
import com.shoppilot.backend.service.AgentContextService;
import com.shoppilot.backend.service.KnowledgeIndexGrants;
import com.shoppilot.backend.vo.AgentContextView;
import org.junit.jupiter.api.Test;
import org.springframework.http.MediaType;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;

import java.util.List;
import java.util.Map;

import static org.mockito.Mockito.*;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.*;

class KnowledgeIndexRoutingTests {
    @Test
    void sameP01AddressSeparatesChatFromIndexByInternalHeader() throws Exception {
        final String id = "abcdefab-abcd-abcd-abcd-abcdefabcdef";
        final String time = "2026-11-29T14:00:00.000Z";
        var chat = mock(AgentContextService.class);
        var index = mock(KnowledgeIndexGrants.class);
        when(index.context("index-grant", 25L, 2L, id)).thenReturn(Map.of("purpose", "INDEX", "merchant_id", "101"));
        when(chat.context("chat-grant", 25L, 2L, id)).thenReturn(new AgentContextView(
                "CHAT", "101", "7", "25", "2", id, "question", List.of("context.read"), time, time, time, null, null));
        var mvc = MockMvcBuilders.standaloneSetup(new InternalAgentContextController(chat),
                new InternalIndexContextController(new InternalServiceAuthenticator("incoming-test", "outgoing-test"), index)).build();
        mvc.perform(post("/internal/v1/agent/context")
                        .header("X-ShopPilot-Index-Context", "1")
                        .header("X-Service-Key", "incoming-test")
                        .header("X-Execution-Grant", "index-grant").header("X-Request-ID", id)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"purpose\":\"INDEX\",\"document_id\":\"25\",\"index_attempt\":2}"))
                .andExpect(status().isOk()).andExpect(jsonPath("$.data.purpose").value("INDEX"));
        verifyNoInteractions(chat);
        mvc.perform(post("/internal/v1/agent/context").header("X-Execution-Grant", "chat-grant").header("X-Request-ID", id)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"purpose\":\"CHAT\",\"execution_id\":\"25\",\"conversation_id\":\"2\"}"))
                .andExpect(status().isOk()).andExpect(jsonPath("$.data.purpose").value("CHAT"));
        verify(index, times(1)).context("index-grant", 25L, 2L, id);
    }
}
