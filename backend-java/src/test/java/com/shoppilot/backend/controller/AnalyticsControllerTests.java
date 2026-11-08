package com.shoppilot.backend.controller;

import com.shoppilot.backend.common.auth.LoginPrincipal;
import com.shoppilot.backend.common.exception.BusinessException;
import com.shoppilot.backend.common.exception.ErrorCode;
import com.shoppilot.backend.dto.StatisticsQuery;
import com.shoppilot.backend.service.AnalyticsService;
import com.shoppilot.backend.service.LoginAuthenticationService;
import com.shoppilot.backend.vo.SalesSummaryView;
import com.shoppilot.backend.vo.StatisticsIntervalView;
import com.shoppilot.backend.vo.UserView;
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
    void v10AndV11AreNotImplementedAndV09RetainsHttpProtocol() throws Exception {
        for (String path : List.of("/api/v1/analytics/top-products", "/api/v1/analytics/refund-summary")) {
            mvc.perform(get(path).header("Authorization", "Bearer " + TOKEN)).andExpect(status().isNotFound());
        }
        mvc.perform(post(PATH).header("Authorization", "Bearer " + TOKEN)).andExpect(status().isMethodNotAllowed());
        mvc.perform(get(PATH).header("Authorization", "Bearer " + TOKEN).accept("application/xml")).andExpect(status().isNotAcceptable());
        verifyNoInteractions(analytics);
    }
}
