package com.shoppilot.backend.controller;

import com.fasterxml.jackson.annotation.JsonProperty;
import com.shoppilot.backend.common.auth.BearerTokens;
import com.shoppilot.backend.common.auth.ExecutionIdentity;
import com.shoppilot.backend.common.auth.LoginPrincipal;
import com.shoppilot.backend.common.exception.BusinessException;
import com.shoppilot.backend.common.exception.ErrorCode;
import com.shoppilot.backend.common.response.ApiResponse;
import com.shoppilot.backend.common.web.ReadRequest;
import com.shoppilot.backend.common.web.RequestIdFilter;
import com.shoppilot.backend.service.KnowledgeDocuments;
import com.shoppilot.backend.service.KnowledgeIndexGrants;
import com.shoppilot.backend.service.LoginSessionService;
import com.shoppilot.backend.vo.PageView;
import jakarta.servlet.ServletException;
import jakarta.servlet.http.HttpServletRequest;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RequestPart;
import org.springframework.web.bind.annotation.ResponseStatus;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.web.multipart.MultipartFile;
import tools.jackson.databind.JsonNode;

import java.io.IOException;
import java.util.Map;
import java.util.Set;

@RestController
@RequestMapping(value = "/api/v1/knowledge/documents", produces = MediaType.APPLICATION_JSON_VALUE)
@ConditionalOnProperty(name = "knowledge.index.enabled", havingValue = "true")
public class KnowledgeDocumentController {
    private final KnowledgeDocuments documents;
    private final LoginSessionService sessions;

    public KnowledgeDocumentController(KnowledgeDocuments documents, LoginSessionService sessions) {
        this.documents = documents;
        this.sessions = sessions;
    }

    @ResponseStatus(HttpStatus.CREATED)
    @PostMapping(consumes = MediaType.MULTIPART_FORM_DATA_VALUE)
    public ApiResponse<Map<String, Object>> upload(@RequestPart("file") MultipartFile file, HttpServletRequest request)
            throws IOException, ServletException {
        var parts = request.getParts();
        if (request.getQueryString() != null || parts.size() != 1 || !parts.iterator().next().getName().equals("file")) {
            throw new BusinessException(ErrorCode.PARAM_INVALID);
        }
        String requestId = RequestIdFilter.getRequestId(request);
        return ApiResponse.success(documents.upload(identity(request), file, requestId), requestId);
    }

    @GetMapping
    public ApiResponse<PageView<Map<String, Object>>> list(@RequestParam(required = false) String page,
            @RequestParam(name = "page_size", required = false) String pageSize,
            @RequestParam(name = "index_status", required = false) String status,
            @RequestParam(required = false) String keyword, HttpServletRequest request) throws IOException {
        ReadRequest.validate(request, Set.of("page", "page_size", "index_status", "keyword"));
        if ((status != null && !Set.of("PROCESSING", "READY", "FAILED").contains(status))
                || (keyword != null && (keyword.isBlank() || keyword.codePointCount(0, keyword.length()) > 128))) {
            throw new BusinessException(ErrorCode.PARAM_INVALID);
        }
        return ApiResponse.success(documents.list(merchant(request), number(page, 1, 10000),
                number(pageSize, 20, 100), status, keyword), RequestIdFilter.getRequestId(request));
    }

    @GetMapping("/{document_id}")
    public ApiResponse<Map<String, Object>> detail(@PathVariable("document_id") String id, HttpServletRequest request)
            throws IOException {
        ReadRequest.validate(request, Set.of());
        return ApiResponse.success(documents.detail(merchant(request), ReadRequest.positiveId(id)),
                RequestIdFilter.getRequestId(request));
    }

    @PostMapping(value = "/{document_id}/reindex", consumes = MediaType.APPLICATION_JSON_VALUE)
    public ApiResponse<Map<String, Object>> retry(@PathVariable("document_id") String id, @RequestBody Retry body,
                                                  HttpServletRequest request) {
        JsonNode attempt = body.attempt();
        if (request.getQueryString() != null || attempt == null || !attempt.isIntegralNumber() || !attempt.canConvertToLong()
                || attempt.longValue() < 1 || attempt.longValue() > KnowledgeIndexGrants.MAX_ATTEMPT) {
            throw new BusinessException(ErrorCode.PARAM_INVALID);
        }
        String requestId = RequestIdFilter.getRequestId(request);
        return ApiResponse.success(documents.retry(identity(request), ReadRequest.positiveId(id),
                attempt.longValue(), requestId), requestId);
    }

    private ExecutionIdentity identity(HttpServletRequest request) {
        return ExecutionIdentity.from(LoginPrincipal.require(request), sessions.readIdentity(BearerTokens.read(request)));
    }

    private static long merchant(HttpServletRequest request) { return LoginPrincipal.require(request).requireMerchantId(); }

    private static int number(String raw, int fallback, int max) {
        if (raw == null) return fallback;
        try {
            int parsed = Integer.parseInt(raw);
            if (parsed >= 1 && parsed <= max) return parsed;
        } catch (NumberFormatException ignored) { }
        throw new BusinessException(ErrorCode.PARAM_INVALID);
    }

    public record Retry(@JsonProperty("expected_index_attempt") JsonNode attempt) { }
}
