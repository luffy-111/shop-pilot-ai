package com.shoppilot.backend.controller;

import com.shoppilot.backend.common.auth.LoginPrincipal;
import com.shoppilot.backend.common.response.ApiResponse;
import com.shoppilot.backend.common.web.ReadRequest;
import com.shoppilot.backend.common.web.RequestIdFilter;
import com.shoppilot.backend.dto.StatisticsQuery;
import com.shoppilot.backend.dto.TopProductsQuery;
import com.shoppilot.backend.service.AnalyticsService;
import com.shoppilot.backend.vo.RefundSummaryView;
import com.shoppilot.backend.vo.SalesSummaryView;
import com.shoppilot.backend.vo.TopProductsView;
import jakarta.servlet.http.HttpServletRequest;
import org.springframework.http.MediaType;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RestController;

import java.io.IOException;
import java.time.Clock;
import java.util.Set;

@RestController
public class AnalyticsController {
    private final AnalyticsService analytics;
    private final Clock clock;

    public AnalyticsController(AnalyticsService analytics, Clock clock) {
        this.analytics = analytics;
        this.clock = clock;
    }

    @GetMapping(value = "/api/v1/analytics/sales-summary", produces = MediaType.APPLICATION_JSON_VALUE)
    public ApiResponse<SalesSummaryView> salesSummary(HttpServletRequest request) throws IOException {
        ReadRequest.validate(request, Set.of("start_time", "end_time", "time_zone"));
        var query = StatisticsQuery.parse(request.getParameter("start_time"), request.getParameter("end_time"),
                request.getParameter("time_zone"), clock);
        return ApiResponse.success(analytics.salesSummary(LoginPrincipal.require(request).requireMerchantId(), query),
                RequestIdFilter.getRequestId(request));
    }

    @GetMapping(value = "/api/v1/analytics/top-products", produces = MediaType.APPLICATION_JSON_VALUE)
    public ApiResponse<TopProductsView> topProducts(HttpServletRequest request) throws IOException {
        ReadRequest.validate(request, Set.of("start_time", "end_time", "time_zone", "top_n"));
        var query = TopProductsQuery.parse(request.getParameter("start_time"), request.getParameter("end_time"),
                request.getParameter("time_zone"), request.getParameter("top_n"), clock);
        return ApiResponse.success(analytics.topProducts(LoginPrincipal.require(request).requireMerchantId(), query),
                RequestIdFilter.getRequestId(request));
    }

    @GetMapping(value = "/api/v1/analytics/refund-summary", produces = MediaType.APPLICATION_JSON_VALUE)
    public ApiResponse<RefundSummaryView> refundSummary(HttpServletRequest request) throws IOException {
        ReadRequest.validate(request, Set.of("start_time", "end_time", "time_zone"));
        var query = StatisticsQuery.parse(request.getParameter("start_time"), request.getParameter("end_time"),
                request.getParameter("time_zone"), clock);
        return ApiResponse.success(analytics.refundSummary(LoginPrincipal.require(request).requireMerchantId(), query),
                RequestIdFilter.getRequestId(request));
    }
}
