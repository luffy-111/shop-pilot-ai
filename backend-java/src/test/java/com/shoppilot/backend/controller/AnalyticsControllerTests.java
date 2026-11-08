package com.shoppilot.backend.controller;

import com.shoppilot.backend.common.auth.LoginPrincipal;
import com.shoppilot.backend.common.exception.BusinessException;
import com.shoppilot.backend.common.exception.ErrorCode;
import com.shoppilot.backend.dto.StatisticsQuery;
import com.shoppilot.backend.dto.TopProductsQuery;
import com.shoppilot.backend.service.AnalyticsService;
import com.shoppilot.backend.service.LoginAuthenticationService;
import com.shoppilot.backend.vo.RefundSummaryView;
import com.shoppilot.backend.vo.SalesSummaryView;
import com.shoppilot.backend.vo.StatisticsIntervalView;
import com.shoppilot.backend.vo.UserView;
import com.shoppilot.backend.vo.TopProductsView;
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
import tools.jackson.databind.json.JsonMapper;

import java.time.Clock;
import java.time.Instant;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.*;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.*;

@SpringBootTest
@AutoConfigureMockMvc(print = MockMvcPrint.NONE)
class AnalyticsControllerTests {
    private static final String PATH = "/api/v1/analytics/sales-summary";
    private static final String REFUND_PATH = "/api/v1/analytics/refund-summary";
    private static final String TOKEN = "A".repeat(43);
    @Autowired MockMvc mvc;
    @Autowired JsonMapper json;
    @MockitoBean LoginAuthenticationService authentication;
    @MockitoBean AnalyticsService analytics;
    @MockitoBean Clock clock;

    @BeforeEach
    void initialize() {
        when(clock.instant()).thenReturn(Instant.parse("2026-11-08T01:00:00Z"));
        when(authentication.authenticate(TOKEN)).thenReturn(new LoginPrincipal(new UserView("101", "1", "demo", "商家用户", "MERCHANT_ADMIN", "ACTIVE")));
        when(analytics.salesSummary(eq(1L), any())).thenAnswer(call -> new SalesSummaryView(
                StatisticsIntervalView.from(call.getArgument(1)), "CNY", "PAID_AT_GROSS", "0.00", "1", true,
                List.of(new SalesSummaryView.Daily("2026-11-01", "0.00", "1"))));
        when(analytics.topProducts(eq(1L), any())).thenAnswer(call -> {
            TopProductsQuery query = call.getArgument(1);
            return new TopProductsView(StatisticsIntervalView.from(query.range()), "PAID_AT_GROSS_QUANTITY", query.topN(), true,
                    List.of(new TopProductsView.Item(1, "301", "当前商品", "8589934590")));
        });
        when(analytics.refundSummary(eq(1L), any())).thenAnswer(call -> new RefundSummaryView(
                StatisticsIntervalView.from(call.getArgument(1)), "CNY", "SUCCEEDED_AT", "30.00", "2", "1", true));
    }

    @Test
    void defaultIntervalUsesClockAndTrustedIdentityWithExactJsonFields() throws Exception {
        var response = mvc.perform(get(PATH).param("time_zone", "Asia/Shanghai").header("Authorization", "Bearer " + TOKEN)
                        .header("X-Merchant-ID", "999"))
                .andExpect(status().isOk()).andReturn().getResponse();
        verify(analytics).salesSummary(1L, new StatisticsQuery(Instant.parse("2026-10-31T16:00:00Z"), Instant.parse("2026-11-07T16:00:00Z")));
        verify(clock).instant();
        var body = json.readTree(response.getContentAsString());
        assertThat(body.propertyNames()).containsExactlyInAnyOrder("code", "message", "data", "timestamp", "requestId");
        assertThat(body.get("requestId").asString()).isEqualTo(response.getHeader("X-Request-ID"));
        var data = body.get("data");
        assertThat(data.propertyNames()).containsExactlyInAnyOrder("interval", "currency", "basis", "sales_amount", "paid_order_count", "has_data", "daily");
        assertThat(data.get("sales_amount").isString()).isTrue();
        assertThat(data.get("paid_order_count").isString()).isTrue();
        assertThat(data.get("has_data").asBoolean()).isTrue();
        assertThat(data.get("interval").get("start_time").asString()).isEqualTo("2026-10-31T16:00:00.000Z");
        assertThat(data.get("daily").get(0).propertyNames()).containsExactlyInAnyOrder("business_date", "sales_amount", "paid_order_count");
    }

    @Test
    void explicitOffsetRangeDoesNotUseDefaultClock() throws Exception {
        mvc.perform(get(PATH).header("Authorization", "Bearer " + TOKEN).param("time_zone", "Asia/Shanghai")
                        .param("start_time", "2026-11-01T12:00:00.123+08:00").param("end_time", "2026-11-02T00:00:00+08:00"))
                .andExpect(status().isOk());
        verify(analytics).salesSummary(1L, new StatisticsQuery(Instant.parse("2026-11-01T04:00:00.123Z"), Instant.parse("2026-11-01T16:00:00Z")));
        verifyNoInteractions(clock);
    }

    @ParameterizedTest
    @ValueSource(strings = {"merchant_id", "user_id", "role", "top_n", "basis", "sort", "status"})
    void rejectsForgedOrUnsupportedQueryBeforeService(String name) throws Exception {
        mvc.perform(get(PATH).header("Authorization", "Bearer " + TOKEN).param("time_zone", "Asia/Shanghai").param(name, "1"))
                .andExpect(status().isBadRequest()).andExpect(jsonPath("$.code").value("PARAM_INVALID"));
        verifyNoInteractions(analytics);
    }

    @Test
    void missingZoneHalfRangeRepeatedQueryAndBodyAreRejected() throws Exception {
        mvc.perform(get(PATH).header("Authorization", "Bearer " + TOKEN)).andExpect(status().isBadRequest());
        mvc.perform(get(PATH).header("Authorization", "Bearer " + TOKEN).param("time_zone", "Asia/Shanghai").param("start_time", "2026-11-08T00:00:00Z"))
                .andExpect(status().isBadRequest());
        mvc.perform(get(PATH).header("Authorization", "Bearer " + TOKEN).param("time_zone", "Asia/Shanghai", "Asia/Shanghai"))
                .andExpect(status().isBadRequest());
        mvc.perform(get(PATH).header("Authorization", "Bearer " + TOKEN).param("time_zone", "Asia/Shanghai").content("{}"))
                .andExpect(status().isBadRequest());
        verifyNoInteractions(analytics);
    }

    @Test
    void missingTokenAndSystemAdminCannotReachStatistics() throws Exception {
        mvc.perform(get(PATH).param("time_zone", "Asia/Shanghai")).andExpect(status().isUnauthorized());
        when(authentication.authenticate(TOKEN)).thenReturn(new LoginPrincipal(new UserView("1", null, "admin", "管理员", "SYSTEM_ADMIN", "ACTIVE")));
        mvc.perform(get(PATH).header("Authorization", "Bearer " + TOKEN).param("time_zone", "Asia/Shanghai"))
                .andExpect(status().isForbidden()).andExpect(jsonPath("$.code").value("MERCHANT_SCOPE_REQUIRED"));
        verifyNoInteractions(analytics);
    }

    @Test
    void failuresKeepTheirStatusAndNeverReturnZeroSuccess() throws Exception {
        for (var code : List.of(ErrorCode.DATA_SERVICE_UNAVAILABLE, ErrorCode.TOOL_TIMEOUT)) {
            doThrow(new BusinessException(code)).when(analytics).salesSummary(eq(1L), any());
            mvc.perform(get(PATH).header("Authorization", "Bearer " + TOKEN).param("time_zone", "Asia/Shanghai"))
                    .andExpect(status().is(code.getStatus().value())).andExpect(jsonPath("$.code").value(code.name()))
                    .andExpect(jsonPath("$.data").value(org.hamcrest.Matchers.nullValue()));
        }
        doThrow(new IllegalStateException("程序错误")).when(analytics).salesSummary(eq(1L), any());
        mvc.perform(get(PATH).header("Authorization", "Bearer " + TOKEN).param("time_zone", "Asia/Shanghai"))
                .andExpect(status().isInternalServerError()).andExpect(jsonPath("$.code").value("INTERNAL_ERROR"));
    }

    @Test
    void v09RetainsHttpProtocol() throws Exception {
        mvc.perform(post(PATH).header("Authorization", "Bearer " + TOKEN)).andExpect(status().isMethodNotAllowed());
        mvc.perform(get(PATH).header("Authorization", "Bearer " + TOKEN).accept("application/xml")).andExpect(status().isNotAcceptable());
        verifyNoInteractions(analytics);
    }

    @Test
    void topProductsHasExactContractDefaultLimitAndTrustedIdentity() throws Exception {
        var response = mvc.perform(get("/api/v1/analytics/top-products").header("Authorization", "Bearer " + TOKEN)
                        .header("X-Merchant-ID", "999").param("time_zone", "Asia/Shanghai"))
                .andExpect(status().isOk()).andReturn().getResponse();
        verify(analytics).topProducts(1L, new TopProductsQuery(new StatisticsQuery(Instant.parse("2026-10-31T16:00:00Z"), Instant.parse("2026-11-07T16:00:00Z")), 10));
        verify(clock).instant();
        var body = json.readTree(response.getContentAsString());
        assertThat(body.propertyNames()).containsExactlyInAnyOrder("code", "message", "data", "timestamp", "requestId");
        assertThat(body.get("requestId").asString()).isEqualTo(response.getHeader("X-Request-ID"));
        var data = body.get("data");
        assertThat(data.propertyNames()).containsExactlyInAnyOrder("interval", "basis", "top_n", "has_data", "items");
        assertThat(data.get("top_n").isNumber()).isTrue();
        assertThat(data.get("has_data").asBoolean()).isTrue();
        assertThat(data.get("items").get(0).propertyNames()).containsExactlyInAnyOrder("rank", "product_id", "product_name", "quantity");
        assertThat(data.get("items").get(0).get("rank").isNumber()).isTrue();
        assertThat(data.get("items").get(0).get("quantity").isString()).isTrue();
        assertThat(data.get("items").get(0).get("quantity").asString()).isEqualTo("8589934590");
        assertThat(data.get("items").get(0).get("product_id").isString()).isTrue();
    }

    @Test
    void topProductsAcceptsEncodedOffsetQueryAndExplicitLimitWithoutClock() throws Exception {
        var uri = java.net.URI.create("/api/v1/analytics/top-products?time_zone=Asia%2FShanghai&start_time=2026-11-01T00%3A00%3A00%2B08%3A00&end_time=2026-11-08T00%3A00%3A00%2B08%3A00&top_n=50");
        mvc.perform(get(uri).header("Authorization", "Bearer " + TOKEN)).andExpect(status().isOk());
        verify(analytics).topProducts(1L, new TopProductsQuery(new StatisticsQuery(Instant.parse("2026-10-31T16:00:00Z"), Instant.parse("2026-11-07T16:00:00Z")), 50));
        verifyNoInteractions(clock);
    }

    @ParameterizedTest
    @ValueSource(strings = {"0", "-1", "51", "1.2", "", "abc"})
    void topProductsRejectsInvalidLimit(String value) throws Exception {
        mvc.perform(get("/api/v1/analytics/top-products").header("Authorization", "Bearer " + TOKEN)
                        .param("time_zone", "Asia/Shanghai").param("top_n", value))
                .andExpect(status().isBadRequest()).andExpect(jsonPath("$.code").value("PARAM_INVALID"));
        verifyNoInteractions(analytics);
    }

    @ParameterizedTest
    @ValueSource(strings = {"merchant_id", "role", "user_id", "limit", "page_size", "basis", "sort", "status"})
    void topProductsRejectsUnknownOrForgedScope(String name) throws Exception {
        mvc.perform(get("/api/v1/analytics/top-products").header("Authorization", "Bearer " + TOKEN)
                        .param("time_zone", "Asia/Shanghai").param(name, "1"))
                .andExpect(status().isBadRequest()).andExpect(jsonPath("$.code").value("PARAM_INVALID"));
        verifyNoInteractions(analytics);
    }

    @Test
    void topProductsRejectsRepeatedQueryAndGetBody() throws Exception {
        mvc.perform(get("/api/v1/analytics/top-products").header("Authorization", "Bearer " + TOKEN)
                        .param("time_zone", "Asia/Shanghai").param("top_n", "10", "10"))
                .andExpect(status().isBadRequest());
        mvc.perform(get("/api/v1/analytics/top-products").header("Authorization", "Bearer " + TOKEN)
                        .param("time_zone", "Asia/Shanghai").content("{}"))
                .andExpect(status().isBadRequest());
        verifyNoInteractions(analytics);
    }

    @Test
    void topProductsPreservesPermissionAndErrorCodes() throws Exception {
        String path = "/api/v1/analytics/top-products";
        mvc.perform(get(path).param("time_zone", "Asia/Shanghai")).andExpect(status().isUnauthorized());
        when(authentication.authenticate(TOKEN)).thenReturn(new LoginPrincipal(new UserView("1", null, "admin", "管理员", "SYSTEM_ADMIN", "ACTIVE")));
        mvc.perform(get(path).header("Authorization", "Bearer " + TOKEN).param("time_zone", "Asia/Shanghai"))
                .andExpect(status().isForbidden()).andExpect(jsonPath("$.code").value("MERCHANT_SCOPE_REQUIRED"));
        verifyNoInteractions(analytics);
    }

    @Test
    void emptyTopProductsAndFailuresUseExistingEnvelope() throws Exception {
        var interval = new StatisticsIntervalView("2026-10-31T16:00:00.000Z", "2026-11-07T16:00:00.000Z", "Asia/Shanghai", "[start,end)");
        doReturn(new TopProductsView(interval, "PAID_AT_GROSS_QUANTITY", 10, false, List.of())).when(analytics).topProducts(eq(1L), any());
        String path = "/api/v1/analytics/top-products";
        mvc.perform(get(path).header("Authorization", "Bearer " + TOKEN).param("time_zone", "Asia/Shanghai"))
                .andExpect(status().isOk()).andExpect(jsonPath("$.data.items").isEmpty()).andExpect(jsonPath("$.data.has_data").value(false));
        for (var code : List.of(ErrorCode.INTERNAL_ERROR, ErrorCode.DATA_SERVICE_UNAVAILABLE, ErrorCode.TOOL_TIMEOUT)) {
            doThrow(new BusinessException(code)).when(analytics).topProducts(eq(1L), any());
            mvc.perform(get(path).header("Authorization", "Bearer " + TOKEN).param("time_zone", "Asia/Shanghai"))
                    .andExpect(status().is(code.getStatus().value())).andExpect(jsonPath("$.code").value(code.name()))
                    .andExpect(jsonPath("$.data").value(org.hamcrest.Matchers.nullValue()));
        }
    }
    @Test
    void refundsUseTrustedMerchantDefaultClockAndOnlySevenDataFields() throws Exception {
        var response = mvc.perform(get(REFUND_PATH).param("time_zone", "Asia/Shanghai")
                        .header("Authorization", "Bearer " + TOKEN).header("X-Merchant-ID", "999"))
                .andExpect(status().isOk()).andReturn().getResponse();
        verify(analytics).refundSummary(1L, new StatisticsQuery(Instant.parse("2026-10-31T16:00:00Z"), Instant.parse("2026-11-07T16:00:00Z")));
        verify(clock).instant();
        var body = json.readTree(response.getContentAsString());
        assertThat(body.propertyNames()).containsExactlyInAnyOrder("code", "message", "data", "timestamp", "requestId");
        assertThat(body.get("code").asString()).isEqualTo("OK");
        assertThat(body.get("requestId").asString()).isEqualTo(response.getHeader("X-Request-ID"));
        var data = body.get("data");
        assertThat(data.propertyNames()).containsExactlyInAnyOrder("interval", "currency", "basis", "refund_amount", "refund_count", "refunded_order_count", "has_data");
        for (String field : List.of("refund_amount", "refund_count", "refunded_order_count")) assertThat(data.get(field).isString()).isTrue();
        assertThat(data.get("currency").asString()).isEqualTo("CNY");
        assertThat(data.get("basis").asString()).isEqualTo("SUCCEEDED_AT");
        assertThat(data.get("has_data").isBoolean()).isTrue();
        assertThat(data.get("interval").propertyNames()).containsExactlyInAnyOrder("start_time", "end_time", "time_zone", "boundary");
        assertThat(data.get("interval").get("start_time").asString()).isEqualTo("2026-10-31T16:00:00.000Z");
    }

    @Test
    void refundsAcceptExplicitOffsetWithoutReadingClock() throws Exception {
        mvc.perform(get(REFUND_PATH).header("Authorization", "Bearer " + TOKEN).param("time_zone", "Asia/Shanghai")
                        .param("start_time", "2026-11-01T12:00:00.123+08:00").param("end_time", "2026-11-02T00:00:00+08:00"))
                .andExpect(status().isOk());
        verify(analytics).refundSummary(1L, new StatisticsQuery(Instant.parse("2026-11-01T04:00:00.123Z"), Instant.parse("2026-11-01T16:00:00Z")));
        verifyNoInteractions(clock);
    }

    @ParameterizedTest
    @ValueSource(strings = {"merchant_id", "user_id", "role", "top_n", "page", "page_size", "basis", "sort", "status"})
    void refundsRejectUnknownQueryBeforeService(String name) throws Exception {
        mvc.perform(get(REFUND_PATH).header("Authorization", "Bearer " + TOKEN).param("time_zone", "Asia/Shanghai").param(name, "1"))
                .andExpect(status().isBadRequest()).andExpect(jsonPath("$.code").value("PARAM_INVALID"));
        verifyNoInteractions(analytics);
    }

    @Test
    void refundsRejectMissingZoneHalfRangeDuplicatesAndBody() throws Exception {
        mvc.perform(get(REFUND_PATH).header("Authorization", "Bearer " + TOKEN)).andExpect(status().isBadRequest());
        mvc.perform(get(REFUND_PATH).header("Authorization", "Bearer " + TOKEN).param("time_zone", "Asia/Shanghai").param("end_time", "2026-11-08T00:00:00Z"))
                .andExpect(status().isBadRequest());
        mvc.perform(get(REFUND_PATH).header("Authorization", "Bearer " + TOKEN).param("time_zone", "Asia/Shanghai", "Asia/Shanghai"))
                .andExpect(status().isBadRequest());
        mvc.perform(get(REFUND_PATH).header("Authorization", "Bearer " + TOKEN).param("time_zone", "Asia/Shanghai").content("{}"))
                .andExpect(status().isBadRequest());
        verifyNoInteractions(analytics);
    }

    @Test
    void refundsPreserveAuthenticationAdminAndHttpProtocolBoundaries() throws Exception {
        mvc.perform(get(REFUND_PATH).param("time_zone", "Asia/Shanghai")).andExpect(status().isUnauthorized());
        mvc.perform(post(REFUND_PATH).header("Authorization", "Bearer " + TOKEN)).andExpect(status().isMethodNotAllowed());
        mvc.perform(get(REFUND_PATH).header("Authorization", "Bearer " + TOKEN).accept("application/xml")).andExpect(status().isNotAcceptable());
        when(authentication.authenticate(TOKEN)).thenReturn(new LoginPrincipal(new UserView("1", null, "admin", "管理员", "SYSTEM_ADMIN", "ACTIVE")));
        mvc.perform(get(REFUND_PATH).header("Authorization", "Bearer " + TOKEN).param("time_zone", "Asia/Shanghai"))
                .andExpect(status().isForbidden()).andExpect(jsonPath("$.code").value("MERCHANT_SCOPE_REQUIRED"));
        verifyNoInteractions(analytics);
    }

    @Test
    void refundEmptyDataAndFailuresKeepExistingEnvelopeAndHttpStatus() throws Exception {
        doAnswer(call -> new RefundSummaryView(StatisticsIntervalView.from(call.getArgument(1)), "CNY", "SUCCEEDED_AT", "0.00", "0", "0", false))
                .when(analytics).refundSummary(eq(1L), any());
        mvc.perform(get(REFUND_PATH).header("Authorization", "Bearer " + TOKEN).param("time_zone", "Asia/Shanghai"))
                .andExpect(status().isOk()).andExpect(jsonPath("$.data.refund_amount").value("0.00"))
                .andExpect(jsonPath("$.data.refund_count").value("0")).andExpect(jsonPath("$.data.refunded_order_count").value("0"))
                .andExpect(jsonPath("$.data.has_data").value(false));
        for (var code : List.of(ErrorCode.DATA_SERVICE_UNAVAILABLE, ErrorCode.TOOL_TIMEOUT)) {
            doThrow(new BusinessException(code)).when(analytics).refundSummary(eq(1L), any());
            mvc.perform(get(REFUND_PATH).header("Authorization", "Bearer " + TOKEN).param("time_zone", "Asia/Shanghai"))
                    .andExpect(status().is(code.getStatus().value())).andExpect(jsonPath("$.code").value(code.name()))
                    .andExpect(jsonPath("$.data").value(org.hamcrest.Matchers.nullValue()));
        }
        doThrow(new IllegalStateException("程序错误")).when(analytics).refundSummary(eq(1L), any());
        mvc.perform(get(REFUND_PATH).header("Authorization", "Bearer " + TOKEN).param("time_zone", "Asia/Shanghai"))
                .andExpect(status().isInternalServerError()).andExpect(jsonPath("$.code").value("INTERNAL_ERROR"));
        doThrow(new BusinessException(ErrorCode.AUTH_STATE_UNAVAILABLE)).when(authentication).authenticate(TOKEN);
        mvc.perform(get(REFUND_PATH).header("Authorization", "Bearer " + TOKEN).param("time_zone", "Asia/Shanghai"))
                .andExpect(status().isServiceUnavailable()).andExpect(jsonPath("$.code").value("AUTH_STATE_UNAVAILABLE"));
    }
}
