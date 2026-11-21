package com.shoppilot.backend.controller;

import com.shoppilot.backend.common.auth.InternalServiceAuthFilter;
import com.shoppilot.backend.common.exception.BusinessException;
import com.shoppilot.backend.common.exception.ErrorCode;
import com.shoppilot.backend.common.response.ApiResponse;
import com.shoppilot.backend.common.web.RequestIdFilter;
import com.shoppilot.backend.dto.SalesSummaryToolRequest;
import com.shoppilot.backend.service.AnalyticsService;
import com.shoppilot.backend.service.ExecutionGrantService;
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

@RestController
public class InternalSalesSummaryController {
    private final ExecutionGrantService grants;
    private final AnalyticsService analytics;
    private final Clock clock;
    private final ObjectReader requestJson;

    public InternalSalesSummaryController(ExecutionGrantService grants, AnalyticsService analytics, Clock clock, JsonMapper json) {
        this.grants = grants;
        this.analytics = analytics;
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
        SalesSummaryToolRequest body;
        try {
            body = requestJson.readValue(request.getInputStream());
        } catch (JacksonException invalidJson) {
            throw new BusinessException(ErrorCode.PARAM_INVALID);
        }
        if (body == null) throw new BusinessException(ErrorCode.PARAM_INVALID);
        var query = body.toQuery(clock);
        var authorized = grants.verifySalesSummary(rawGrant, requestId);
        RequestIdFilter.adoptVerifiedInternalRequestId(request, response, authorized.requestId());
        var result = analytics.salesSummary(authorized.identity().merchantId(), query);
        // 查询期间执行期限、授权、登录态或执行状态可能改变，返回前重新核验。
        grants.verifySalesSummary(rawGrant, requestId);
        return ApiResponse.success(result, RequestIdFilter.getRequestId(request));
    }

    private static String singleHeader(HttpServletRequest request, String name, ErrorCode error) {
        var values = Collections.list(request.getHeaders(name));
        if (values.size() != 1) throw new BusinessException(error);
        return values.get(0);
    }
}
