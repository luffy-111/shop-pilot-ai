package com.shoppilot.backend.controller;

import com.shoppilot.backend.common.auth.ExecutionIdentity;
import com.shoppilot.backend.common.exception.BusinessException;
import com.shoppilot.backend.common.exception.ErrorCode;
import com.shoppilot.backend.mapper.KnowledgeDocumentMapper;
import com.shoppilot.backend.mapper.KnowledgeDocumentMapper.ReadyEvidence;
import com.shoppilot.backend.service.ExecutionGrantService;
import com.shoppilot.backend.service.LoginSessionService;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc;
import org.springframework.boot.webmvc.test.autoconfigure.MockMvcPrint;
import org.springframework.dao.DataAccessResourceFailureException;
import org.springframework.test.context.bean.override.mockito.MockitoBean;
import org.springframework.test.web.servlet.MockMvc;

import java.time.Instant;
import java.util.List;

import static org.mockito.Mockito.*;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.*;

@SpringBootTest(properties = {"knowledge.retrieval.enabled=true", "knowledge.index.config-id=knowledge-dense-v1",
        "knowledge.index.collection=shared_dense", "KNOWLEDGE_ARCHIVED_DOCUMENTS=101:28,202:25"})
@AutoConfigureMockMvc(print = MockMvcPrint.NONE)
class InternalKnowledgeEvidenceControllerTests {
    private static final String PATH = "/internal/v1/knowledge/validate-candidates";
    private static final String TRACE = "759aaba7-6ebe-4e13-bbb5-2b22f0f7d8fa";
    private static final String GRANT = "G".repeat(43);
    private static final String CURRENT = "3241ea27-feb7-5819-94bc-e1865aff7cd6";
    private static final String OLD = "ddd726b7-f65c-529c-a14b-e7e8c3294a7c";
    private static final String FOREIGN = "bf1111f6-6595-54ea-838c-7b69c47846f5";
    private static final String OUTSIDE_CHUNK_COUNT = "e091ea48-98a8-5667-a9ad-1dabc4fc233e";

    @Autowired MockMvc mvc;
    @Value("${execution.service.incoming-key}") String incoming;
    @MockitoBean ExecutionGrantService grants;
    @MockitoBean KnowledgeDocumentMapper documents;

    @Test
    void exactPartitionUsesOnlyJavaTenantAndCurrentPointIdentity() throws Exception {
        when(grants.verifyKnowledgeCandidates(GRANT, TRACE)).thenReturn(authorization());
        when(documents.findReadyEvidence(101L, List.of(25L, 26L))).thenReturn(
                List.of(row(25L, 101L, "knowledge-dense-v1"), row(26L, 202L, "knowledge-dense-v1")));
        mvc.perform(request(body(point(25, CURRENT), point(25, CURRENT), point(25, OLD), point(25, FOREIGN),
                        point(25, OUTSIDE_CHUNK_COUNT), point(26, CURRENT))).header("X-Merchant-ID", "202"))
                .andExpect(status().isOk()).andExpect(header().string("X-Request-ID", TRACE))
                .andExpect(jsonPath("$.requestId").value(TRACE))
                .andExpect(jsonPath("$.data.allowed.length()").value(1))
                .andExpect(jsonPath("$.data.allowed[0].document_id").value("25"))
                .andExpect(jsonPath("$.data.allowed[0].chunk_id").value(CURRENT))
                .andExpect(jsonPath("$.data.allowed[0].original_filename").value("policy.md"))
                .andExpect(jsonPath("$.data.allowed[0].index_attempt").value(2))
                .andExpect(jsonPath("$.data.allowed[0].index_config_id").value("knowledge-dense-v1"))
                .andExpect(jsonPath("$.data.rejected.length()").value(4))
                .andExpect(jsonPath("$.data.rejected[0].reason").value("NOT_AVAILABLE"))
                .andExpect(jsonPath("$.data.rejected[0].original_filename").doesNotHaveJsonPath());
        var order = inOrder(grants, documents);
        order.verify(grants).verifyKnowledgeCandidates(GRANT, TRACE);
        order.verify(documents).findReadyEvidence(101L, List.of(25L, 26L));
        order.verify(grants).verifyKnowledgeCandidates(GRANT, TRACE);
    }

    @Test
    void rejectsMissingReadyEvidenceAndLegacyOrWrongConfiguration() throws Exception {
        when(grants.verifyKnowledgeCandidates(GRANT, TRACE)).thenReturn(authorization());
        when(documents.findReadyEvidence(101L, List.of(25L, 26L, 27L))).thenReturn(
                List.of(row(26L, 101L, null), row(27L, 101L, "old-configuration")));
        mvc.perform(request(body(point(25, CURRENT), point(26, CURRENT), point(27, CURRENT))))
                .andExpect(status().isOk()).andExpect(jsonPath("$.data.allowed.length()").value(0))
                .andExpect(jsonPath("$.data.rejected.length()").value(3));
    }

    @Test
    void archivedDocumentCannotBeValidatedEvenIfStillReady() throws Exception {
        when(grants.verifyKnowledgeCandidates(GRANT, TRACE)).thenReturn(authorization());
        when(documents.findReadyEvidence(101L, List.of(28L))).thenReturn(List.of(row(28L, 101L, "knowledge-dense-v1")));
        mvc.perform(request(body(point(28, CURRENT))))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.allowed.length()").value(0))
                .andExpect(jsonPath("$.data.rejected[0].reason").value("NOT_AVAILABLE"));
    }

    @Test
    void authenticatesEmptyBatchAndRejectsWrongServiceBeforeParsing() throws Exception {
        mvc.perform(post(PATH).contentType("application/json").content("malformed"))
                .andExpect(status().isUnauthorized());
        verifyNoInteractions(grants, documents);
        when(grants.verifyKnowledgeCandidates(GRANT, TRACE)).thenReturn(authorization());
        mvc.perform(request(body())).andExpect(status().isOk()).andExpect(jsonPath("$.data.allowed.length()").value(0));
        verify(grants).verifyKnowledgeCandidates(GRANT, TRACE);
        verifyNoInteractions(documents);
    }

    @ParameterizedTest
    @ValueSource(strings = {"{\"candidates\":[],\"tenant\":\"101\"}", "{\"candidates\":[],\"candidates\":[]}",
            "{\"candidates\":[]} {}", "{\"candidates\":[{\"document_id\":25,\"chunk_id\":\"other\"}]}", "{\"candidates\":[null]}"})
    void rejectsMalformedAndForgedRequestFields(String payload) throws Exception {
        mvc.perform(request(payload)).andExpect(status().isBadRequest());
        verifyNoInteractions(grants, documents);
    }

    @Test
    void rejectsBatchOverflowAndInvalidChunkIdentifier() throws Exception {
        String[] repeated = new String[51];
        java.util.Arrays.fill(repeated, point(25, CURRENT));
        mvc.perform(request(body(repeated))).andExpect(status().isBadRequest());
        mvc.perform(request(body(point(25, "not-a-point")))).andExpect(status().isBadRequest());
        verifyNoInteractions(grants, documents);
    }

    @Test
    void rechecksGrantAfterReadAndFailsClosedWhenDatabaseIsUnavailable() throws Exception {
        when(grants.verifyKnowledgeCandidates(GRANT, TRACE)).thenReturn(authorization())
                .thenThrow(new BusinessException(ErrorCode.EXECUTION_GRANT_INVALID));
        when(documents.findReadyEvidence(101L, List.of(25L))).thenReturn(List.of(row(25L, 101L, "knowledge-dense-v1")));
        mvc.perform(request(body(point(25, CURRENT)))).andExpect(status().isForbidden())
                .andExpect(jsonPath("$.data.allowed").doesNotHaveJsonPath());
        when(documents.findReadyEvidence(101L, List.of(25L))).thenThrow(new DataAccessResourceFailureException("offline"));
        doReturn(authorization()).when(grants).verifyKnowledgeCandidates(GRANT, TRACE);
        mvc.perform(request(body(point(25, CURRENT)))).andExpect(status().isServiceUnavailable())
                .andExpect(jsonPath("$.code").value("DATA_SERVICE_UNAVAILABLE"));
    }

    private org.springframework.test.web.servlet.request.MockHttpServletRequestBuilder request(String payload) {
        return post(PATH).header("X-Service-Key", incoming).header("X-Execution-Grant", GRANT)
                .header("X-Request-ID", TRACE).contentType("application/json").content(payload);
    }

    private static String body(String... points) {
        return "{\"candidates\":[" + String.join(",", points) + "]}";
    }

    private static String point(long doc, String id) {
        return "{\"document_id\":\"" + doc + "\",\"chunk_id\":\"" + id + "\"}";
    }

    private static ReadyEvidence row(long id, long owner, String config) {
        return new ReadyEvidence(id, owner, "policy.md", 2L, 1L, "qwen", "text-embedding-v4", 1024, "shared_dense", config);
    }

    private static ExecutionGrantService.AuthorizedExecution authorization() {
        var identity = new ExecutionIdentity(101L, 7L,
                new LoginSessionService.SessionIdentity("test:" + "a".repeat(64), "offline", 7L, 101L, "MERCHANT_ADMIN"));
        return new ExecutionGrantService.AuthorizedExecution(identity, 801L, 701L, TRACE, Instant.MAX);
    }
}
