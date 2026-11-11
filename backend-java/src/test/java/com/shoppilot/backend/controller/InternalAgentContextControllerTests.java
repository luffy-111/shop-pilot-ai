package com.shoppilot.backend.controller;

import com.shoppilot.backend.common.exception.BusinessException;
import com.shoppilot.backend.common.exception.ErrorCode;
import com.shoppilot.backend.service.AgentContextService;
import com.shoppilot.backend.vo.AgentContextView;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.system.CapturedOutput;
import org.springframework.boot.test.system.OutputCaptureExtension;
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc;
import org.springframework.boot.webmvc.test.autoconfigure.MockMvcPrint;
import org.springframework.test.context.bean.override.mockito.MockitoBean;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.request.MockHttpServletRequestBuilder;
import tools.jackson.databind.json.JsonMapper;

import java.util.List;

import static org.assertj.core.api.Assertions.*;
import static org.mockito.Mockito.*;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.*;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.*;

@SpringBootTest
@AutoConfigureMockMvc(print = MockMvcPrint.NONE)
@ExtendWith(OutputCaptureExtension.class)
class InternalAgentContextControllerTests {
    private static final String PATH="/internal/v1/agent/context", REQUEST="abcdefab-abcd-abcd-abcd-abcdefabcdef";
    private static final String GRANT="A".repeat(43), BODY="{\"purpose\":\"CHAT\",\"execution_id\":\"801\",\"conversation_id\":\"701\"}";
    @Autowired MockMvc mvc;
    @Autowired JsonMapper json;
    @MockitoBean AgentContextService contexts;

    @BeforeEach void setup() {
        when(contexts.context(GRANT,801L,701L,REQUEST)).thenReturn(new AgentContextView("CHAT","1","101","801","701",REQUEST,
                "持久化的问题",List.of("context.read","sales.read","products.top.read","refunds.read"),
                "2026-11-11T02:03:00.123Z","2026-11-11T02:03:30.123Z","2026-11-11T02:00:00.123Z",null,null));
    }
    @Test void successUsesExactlyThirteenFieldsAndVerifiedRequestId(CapturedOutput output) throws Exception {
        var response=mvc.perform(valid().content(BODY)).andExpect(status().isOk()).andReturn().getResponse();
        var envelope=json.readTree(response.getContentAsString());var data=envelope.get("data");
        assertThat(envelope.propertyNames()).containsExactlyInAnyOrder("code","message","data","timestamp","requestId");
        assertThat(data.propertyNames()).containsExactlyInAnyOrder("purpose","merchant_id","user_id","execution_id","conversation_id",
                "requestId","question","allowed_actions","deadline_at","grant_expires_at","server_time","time_policy","statistics_policy");
        assertThat(data.get("time_policy").isNull()).isTrue();assertThat(data.get("statistics_policy").isNull()).isTrue();
        assertThat(response.getHeader("X-Request-ID")).isEqualTo(REQUEST);assertThat(envelope.get("requestId").asString()).isEqualTo(REQUEST);
        assertThat(data.get("requestId").asString()).isEqualTo(REQUEST);
        assertThat(response.getContentAsString()).doesNotContain(GRANT,"unit-python-to-java","unit-java-to-python","StoredGrant","login","redis");
        assertThat(output.getAll()).doesNotContain(GRANT,"unit-python-to-java","unit-java-to-python");
        verify(contexts).context(GRANT,801L,701L,REQUEST);
    }
    @ParameterizedTest @ValueSource(strings={"missing","wrong","reverse","duplicate"})
    void serviceAuthenticationRunsBeforeController(String kind) throws Exception {
        var request=post(PATH).contentType("application/json").header("X-Request-ID",REQUEST).content("not JSON");
        if(!kind.equals("missing"))request.header("X-Service-Key",kind.equals("reverse")?"unit-java-to-python":kind.equals("duplicate")?"unit-python-to-java":"wrong");
        if(kind.equals("duplicate"))request.header("X-Service-Key","unit-python-to-java");
        var result=mvc.perform(request).andExpect(status().isUnauthorized()).andExpect(jsonPath("$.code").value("SERVICE_AUTH_FAILED")).andReturn();
        assertThat(result.getResponse().getHeader("X-Request-ID")).isNotEqualTo(REQUEST);verifyNoInteractions(contexts);
    }
    @ParameterizedTest @ValueSource(strings={"INDEX","UNKNOWN","chat",""})
    void nonChatPurposeIsExplicitlyDenied(String purpose) throws Exception {
        mvc.perform(valid().content(BODY.replace("CHAT",purpose))).andExpect(status().isForbidden())
                .andExpect(jsonPath("$.code").value("EXECUTION_SCOPE_DENIED"));verifyNoInteractions(contexts);
    }
    @ParameterizedTest @ValueSource(strings={"merchant_id","user_id","question","extra"})
    void extraBodyFieldsAreRejected(String field) throws Exception {
        mvc.perform(valid().content(BODY.substring(0,BODY.length()-1)+",\""+field+"\":\"untrusted\"}"))
                .andExpect(status().isBadRequest());verifyNoInteractions(contexts);
    }
    @ParameterizedTest @ValueSource(strings={"0","01","-1","9223372036854775808"})
    void invalidExecutionIdIsRejected(String id) throws Exception {
        mvc.perform(valid().content(BODY.replace("801",id))).andExpect(status().isBadRequest());verifyNoInteractions(contexts);
    }
    @Test void numericIdAndMissingPurposeAreRejected() throws Exception {
        mvc.perform(valid().content(BODY.replace("\"801\"","801"))).andExpect(status().isBadRequest());
        mvc.perform(valid().content("{\"execution_id\":\"801\",\"conversation_id\":\"701\"}")).andExpect(status().isBadRequest());
        verifyNoInteractions(contexts);
    }
    @Test void grantAndOriginalRequestIdAreRequired() throws Exception {
        mvc.perform(post(PATH).contentType("application/json").header("X-Service-Key","unit-python-to-java")
                .header("X-Request-ID",REQUEST).content(BODY)).andExpect(status().isForbidden());
        mvc.perform(post(PATH).contentType("application/json").header("X-Service-Key","unit-python-to-java")
                .header("X-Execution-Grant",GRANT).content(BODY)).andExpect(status().isBadRequest());verifyNoInteractions(contexts);
    }
    @ParameterizedTest @ValueSource(strings={"EXECUTION_GRANT_INVALID","EXECUTION_SCOPE_DENIED","AUTH_STATE_UNAVAILABLE"})
    void rejectedContextNeverAdoptsAnUnverifiedId(String code) throws Exception {
        var error=ErrorCode.valueOf(code);when(contexts.context(GRANT,801L,701L,REQUEST)).thenThrow(new BusinessException(error));
        var response=mvc.perform(valid().content(BODY)).andExpect(status().is(error.getStatus().value()))
                .andExpect(jsonPath("$.code").value(code)).andReturn().getResponse();
        assertThat(response.getHeader("X-Request-ID")).isNotEqualTo(REQUEST);
        assertThat(response.getContentAsString()).doesNotContain(GRANT);
    }
    @Test void duplicateGrantAndQueryAreRejected() throws Exception {
        mvc.perform(valid().header("X-Execution-Grant",GRANT).content(BODY)).andExpect(status().isForbidden());
        mvc.perform(valid().queryParam("merchant_id","2").content(BODY)).andExpect(status().isBadRequest());verifyNoInteractions(contexts);
    }
    @Test void filterDoesNotProtectOtherInternalRoutes() throws Exception {
        mvc.perform(post("/internal/v1/not-implemented").contentType("application/json").content("{}"))
                .andExpect(status().isNotFound());verifyNoInteractions(contexts);
    }
    private MockHttpServletRequestBuilder valid() {
        return post(PATH).contentType("application/json").header("X-Service-Key","unit-python-to-java")
                .header("X-Execution-Grant",GRANT).header("X-Request-ID",REQUEST);
    }
}
