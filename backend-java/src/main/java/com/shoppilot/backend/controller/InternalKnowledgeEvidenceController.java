package com.shoppilot.backend.controller;

import com.shoppilot.backend.common.auth.InternalServiceAuthenticator;
import com.shoppilot.backend.common.exception.BusinessException;
import com.shoppilot.backend.common.exception.ErrorCode;
import com.shoppilot.backend.common.response.ApiResponse;
import com.shoppilot.backend.common.web.RequestIdFilter;
import com.shoppilot.backend.service.KnowledgeCandidateEvidence;
import com.shoppilot.backend.service.KnowledgeCandidateEvidence.Candidate;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.http.MediaType;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RestController;
import tools.jackson.core.JacksonException;
import tools.jackson.core.StreamReadFeature;
import tools.jackson.databind.DeserializationFeature;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectReader;
import tools.jackson.databind.json.JsonMapper;

import java.io.IOException;
import java.util.Collections;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.concurrent.TimeUnit;

@RestController
@ConditionalOnProperty(name = "knowledge.retrieval.enabled", havingValue = "true")
public class InternalKnowledgeEvidenceController {
    private static final int MAX_BODY = 16 * 1024;
    private final InternalServiceAuthenticator authentication;
    private final KnowledgeCandidateEvidence evidence;
    private final ObjectReader json;

    public InternalKnowledgeEvidenceController(InternalServiceAuthenticator authentication,
                                               KnowledgeCandidateEvidence evidence, JsonMapper json) {
        this.authentication = authentication;
        this.evidence = evidence;
        this.json = json.readerFor(JsonNode.class).with(StreamReadFeature.STRICT_DUPLICATE_DETECTION)
                .without(StreamReadFeature.INCLUDE_SOURCE_IN_LOCATION).with(DeserializationFeature.FAIL_ON_TRAILING_TOKENS);
    }

    @PostMapping(value = "/internal/v1/knowledge/validate-candidates",
            consumes = MediaType.APPLICATION_JSON_VALUE, produces = MediaType.APPLICATION_JSON_VALUE)
    public ApiResponse<KnowledgeCandidateEvidence.Result> validate(HttpServletRequest request, HttpServletResponse response)
            throws IOException {
        long started = System.nanoTime();
        authentication.verifyIncoming(header(request, "X-Service-Key", ErrorCode.SERVICE_AUTH_FAILED));
        if (request.getQueryString() != null || request.getContentLengthLong() > MAX_BODY) {
            throw new BusinessException(ErrorCode.PARAM_INVALID);
        }
        String grant = header(request, "X-Execution-Grant", ErrorCode.EXECUTION_GRANT_INVALID);
        String requestId = header(request, RequestIdFilter.HEADER_NAME, ErrorCode.PARAM_INVALID);
        byte[] body = request.getInputStream().readNBytes(MAX_BODY + 1);
        if (body.length > MAX_BODY) throw new BusinessException(ErrorCode.PARAM_INVALID);
        var result = evidence.validate(grant, requestId, candidates(body));
        if (System.nanoTime() - started >= TimeUnit.SECONDS.toNanos(5)) {
            throw new BusinessException(ErrorCode.DATA_SERVICE_UNAVAILABLE);
        }
        RequestIdFilter.adoptVerifiedInternalRequestId(request, response, requestId);
        return ApiResponse.success(result, requestId);
    }

    private List<Candidate> candidates(byte[] bytes) {
        JsonNode root;
        try { root = json.readValue(bytes); }
        catch (JacksonException invalid) { throw new BusinessException(ErrorCode.PARAM_INVALID); }
        if (root == null || !root.isObject() || root.size() != 1 || !root.path("candidates").isArray()
                || root.path("candidates").size() > KnowledgeCandidateEvidence.MAX_CANDIDATES) {
            throw new BusinessException(ErrorCode.PARAM_INVALID);
        }
        var unique = new LinkedHashSet<Candidate>();
        for (var item : root.path("candidates")) {
            if (!item.isObject() || item.size() != 2 || !item.path("document_id").isString() || !item.path("chunk_id").isString()) {
                throw new BusinessException(ErrorCode.PARAM_INVALID);
            }
            unique.add(Candidate.parse(item.path("document_id").asString(), item.path("chunk_id").asString()));
        }
        return List.copyOf(unique);
    }

    private static String header(HttpServletRequest request, String name, ErrorCode error) {
        var values = Collections.list(request.getHeaders(name));
        if (values.size() != 1) throw new BusinessException(error);
        return values.get(0);
    }
}
