package com.shoppilot.backend.controller;

import com.shoppilot.backend.common.auth.InternalServiceAuthFilter;
import com.shoppilot.backend.common.exception.BusinessException;
import com.shoppilot.backend.common.exception.ErrorCode;
import com.shoppilot.backend.common.response.ApiResponse;
import com.shoppilot.backend.common.web.RequestIdFilter;
import com.shoppilot.backend.context.ContextSalesPermit;
import com.shoppilot.backend.dto.SalesSummaryToolRequest;
import com.shoppilot.backend.service.ExecutionGrantService;
import com.shoppilot.backend.service.SalesSummaryToolService;
import com.shoppilot.backend.vo.SalesSummaryView;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import org.springframework.http.MediaType;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RestController;
import tools.jackson.core.JacksonException;
import tools.jackson.core.StreamReadFeature;
import tools.jackson.databind.DeserializationFeature;
import tools.jackson.databind.ObjectReader;
import tools.jackson.databind.json.JsonMapper;

import java.io.IOException;
import java.time.Clock;
import java.util.Collections;
import java.util.Map;

@RestController
public class InternalSalesSummaryController {
    private final ExecutionGrantService grants;
    private final SalesSummaryToolService tools;
    private final Clock clock;
    private final ObjectReader requestJson;
    private ContextSalesPermit permits;

    @org.springframework.beans.factory.annotation.Autowired(required = false)
    void contextSalesPermit(ContextSalesPermit permit) {
        this.permits = permit;
    }

    public InternalSalesSummaryController(ExecutionGrantService grants, SalesSummaryToolService tools, Clock clock, JsonMapper json) {
        this.grants = grants;
        this.tools = tools;
        this.clock = clock;
        requestJson = json.readerFor(SalesSummaryToolRequest.class).with(StreamReadFeature.STRICT_DUPLICATE_DETECTION)
                .without(StreamReadFeature.INCLUDE_SOURCE_IN_LOCATION)
                .with(DeserializationFeature.FAIL_ON_UNKNOWN_PROPERTIES, DeserializationFeature.FAIL_ON_TRAILING_TOKENS);
    }

    @PostMapping(value = InternalServiceAuthFilter.SALES_SUMMARY_PATH, consumes = MediaType.APPLICATION_JSON_VALUE,
            produces = MediaType.APPLICATION_JSON_VALUE)
    public ApiResponse<SalesSummaryView> salesSummary(HttpServletRequest request, HttpServletResponse response) throws IOException {
        InternalServiceAuthFilter.requireSalesAuthentication(request);
        if (request.getQueryString() != null) throw new BusinessException(ErrorCode.PARAM_INVALID);
        String rawGrant = singleHeader(request, "X-Execution-Grant", ErrorCode.EXECUTION_GRANT_INVALID);
        String requestId = singleHeader(request, RequestIdFilter.HEADER_NAME, ErrorCode.PARAM_INVALID);
        var body = read(request);
        var query = body.toQuery(clock);
        var authorized = grants.verifySalesSummary(rawGrant, requestId);
        var attempts = Collections.list(request.getHeaders(ContextSalesPermit.ATTEMPT_HEADER));
        if (attempts.size() > 1) throw new BusinessException(ErrorCode.PARAM_INVALID);
        RequestIdFilter.adoptVerifiedInternalRequestId(request, response, authorized.requestId());
        var result = attempts.isEmpty() ? tools.execute(authorized, rawGrant, body.toolCallId(), query)
                : tools.execute(authorized, rawGrant, body.toolCallId(), query, attempts.get(0));
        return ApiResponse.success(result, RequestIdFilter.getRequestId(request));
    }

    @PostMapping(value = InternalServiceAuthFilter.SALES_PERMIT_PATH, consumes = MediaType.APPLICATION_JSON_VALUE,
            produces = MediaType.APPLICATION_JSON_VALUE)
    public ApiResponse<Map<String, String>> permit(HttpServletRequest request, HttpServletResponse response) throws IOException {
        InternalServiceAuthFilter.requireSalesAuthentication(request);
        if (request.getQueryString() != null || permits == null) throw new BusinessException(ErrorCode.PARAM_INVALID);
        String rawGrant = singleHeader(request, "X-Execution-Grant", ErrorCode.EXECUTION_GRANT_INVALID);
        String requestId = singleHeader(request, RequestIdFilter.HEADER_NAME, ErrorCode.PARAM_INVALID);
        var body = read(request);
        var query = body.toQuery(clock);
        var authorized = grants.verifySalesSummary(rawGrant, requestId);
        String attempt = permits.authorize(authorized, body.toolCallId(), query);
        RequestIdFilter.adoptVerifiedInternalRequestId(request, response, authorized.requestId());
        return ApiResponse.success(Map.of("attempt_id", attempt), RequestIdFilter.getRequestId(request));
    }

    private SalesSummaryToolRequest read(HttpServletRequest request) throws IOException {
        SalesSummaryToolRequest body;
        try {
            body = requestJson.readValue(request.getInputStream());
        } catch (JacksonException invalidJson) {
            throw new BusinessException(ErrorCode.PARAM_INVALID);
        }
        if (body == null) throw new BusinessException(ErrorCode.PARAM_INVALID);
        return body;
    }

    private static String singleHeader(HttpServletRequest request, String name, ErrorCode error) {
        var values = Collections.list(request.getHeaders(name));
        if (values.size() != 1) throw new BusinessException(error);
        return values.get(0);
    }
}
