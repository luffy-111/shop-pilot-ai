package com.shoppilot.backend.controller;

import com.shoppilot.backend.common.auth.ExecutionIdentity;
import com.shoppilot.backend.common.exception.BusinessException;
import com.shoppilot.backend.common.exception.ErrorCode;
import com.shoppilot.backend.dto.StatisticsQuery;
import com.shoppilot.backend.service.AnalyticsService;
import com.shoppilot.backend.service.ExecutionGrantService;
import com.shoppilot.backend.service.LoginSessionService;
import com.shoppilot.backend.vo.SalesSummaryView;
import com.shoppilot.backend.vo.StatisticsIntervalView;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc;
import org.springframework.boot.webmvc.test.autoconfigure.MockMvcPrint;
import org.springframework.test.context.bean.override.mockito.MockitoBean;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.request.MockHttpServletRequestBuilder;
import tools.jackson.databind.json.JsonMapper;

import java.time.Instant;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;
import static org.hamcrest.Matchers.nullValue;
import static org.mockito.Mockito.inOrder;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.header;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

@SpringBootTest
@AutoConfigureMockMvc(print = MockMvcPrint.NONE)
class InternalSalesSummaryControllerTests {
    private static final String PATH = "/internal/v1/tools/sales-summary";
    private static final String TRACE = "759aaba7-6ebe-4e13-bbb5-2b22f0f7d8fa";
    private static final String GRANT = "G".repeat(43);
    private static final String START = "2026-11-01T16:00:00.000Z";
    private static final String END = "2026-11-03T16:00:00.000Z";
    private static final String BODY = """
            {"tool_call_id":"sales-1","start_time":"2026-11-01T16:00:00.000Z",
             "end_time":"2026-11-03T16:00:00.000Z","time_zone":"Asia/Shanghai"}
            """;
    private static final StatisticsQuery INTERVAL = new StatisticsQuery(Instant.parse(START), Instant.parse(END));
    @Autowired MockMvc mvc;
    @Autowired JsonMapper json;
    @Value("${execution.service.incoming-key}") String incoming;
    @Value("${execution.service.outgoing-key}") String outgoing;
    @MockitoBean ExecutionGrantService grants;
    @MockitoBean AnalyticsService analytics;

    @Test
    void validGrantSuppliesTenantAndVerifiedTraceBeforeAnalytics() throws Exception {
        when(grants.verifySalesSummary(GRANT, TRACE)).thenReturn(authorized());
        when(analytics.salesSummary(7L, INTERVAL)).thenReturn(new SalesSummaryView(StatisticsIntervalView.from(INTERVAL),
                "CNY", "PAID_AT_GROSS", "0.00", "1", true, List.of(
                new SalesSummaryView.Daily("2026-11-02", "0.00", "1"),
                new SalesSummaryView.Daily("2026-11-03", "0.00", "0"))));
        var response = mvc.perform(request(incoming, GRANT, TRACE, BODY).header("X-Merchant-ID", "999"))
                .andExpect(status().isOk()).andExpect(header().string("X-Request-ID", TRACE))
                .andExpect(jsonPath("$.requestId").value(TRACE)).andReturn().getResponse();
        var envelope = json.readTree(response.getContentAsString());
        assertThat(envelope.propertyNames()).containsExactlyInAnyOrder("code", "message", "data", "timestamp", "requestId");
        var data = envelope.get("data");
        assertThat(data.propertyNames()).containsExactlyInAnyOrder("interval", "currency", "basis", "sales_amount",
                "paid_order_count", "has_data", "daily");
        assertThat(data.get("interval").propertyNames()).containsExactlyInAnyOrder("start_time", "end_time", "time_zone", "boundary");
        assertThat(data.get("sales_amount").asString()).isEqualTo("0.00");
        assertThat(data.get("paid_order_count").asString()).isEqualTo("1");
        assertThat(data.get("has_data").asBoolean()).isTrue();
        var order = inOrder(grants, analytics);
        order.verify(grants).verifySalesSummary(GRANT, TRACE);
        order.verify(analytics).salesSummary(7L, INTERVAL);
        order.verify(grants).verifySalesSummary(GRANT, TRACE);
        order.verifyNoMoreInteractions();
    }

    @ParameterizedTest
    @ValueSource(strings = {"missing", "duplicate", "wrong", "opposite"})
    void rejectsUnverifiedServicesBeforeParsingOrGrantLookup(String kind) throws Exception {
        var request = switch (kind) {
            case "missing" -> request(null, GRANT, TRACE, "not-json");
            case "duplicate" -> request(incoming, GRANT, TRACE, "not-json").header("X-Service-Key", incoming);
            case "opposite" -> request(outgoing, GRANT, TRACE, "not-json");
            default -> request("wrong-test-key", GRANT, TRACE, "not-json");
        };
        mvc.perform(request).andExpect(status().isUnauthorized()).andExpect(jsonPath("$.code").value("SERVICE_AUTH_FAILED"))
                .andExpect(header().string("WWW-Authenticate", "ServiceKey realm=\"internal\""));
        verifyNoInteractions(grants, analytics);
    }

    @Test
    void mvcPathAliasCannotBypassTheServiceFilter() throws Exception {
        mvc.perform(post(PATH + ";alias=1").contentType("application/json").content(BODY)
                        .header("X-Execution-Grant", GRANT).header("X-Request-ID", TRACE))
                .andExpect(status().isUnauthorized()).andExpect(jsonPath("$.code").value("SERVICE_AUTH_FAILED"));
        verifyNoInteractions(grants, analytics);
    }

    @ParameterizedTest
    @ValueSource(strings = {"missing", "duplicate", "invalid", "combined"})
    void rejectsBadRequestTraceHeaders(String kind) throws Exception {
        var request = switch (kind) {
            case "missing" -> request(incoming, GRANT, null, BODY);
            case "duplicate" -> request(incoming, GRANT, TRACE, BODY).header("X-Request-ID", TRACE);
            case "combined" -> request(incoming, GRANT, TRACE + "," + TRACE, BODY);
            default -> request(incoming, GRANT, "abc", BODY);
        };
        var response = mvc.perform(request).andExpect(status().isBadRequest()).andExpect(jsonPath("$.code").value("PARAM_INVALID"))
                .andReturn().getResponse();
        assertThat(response.getHeader("X-Request-ID")).isNotEqualTo(TRACE);
        verifyNoInteractions(grants, analytics);
    }

    @Test
    void missingAndRepeatedGrantsDoNotEnterGrantLookupOrAnalytics() throws Exception {
        for (var request : List.of(request(incoming, null, TRACE, BODY),
                request(incoming, GRANT, TRACE, BODY).header("X-Execution-Grant", GRANT))) {
            mvc.perform(request).andExpect(status().isForbidden()).andExpect(jsonPath("$.code").value("EXECUTION_GRANT_INVALID"));
        }
        verifyNoInteractions(grants, analytics);
    }

    @ParameterizedTest
    @ValueSource(strings = {"merchant_id", "user_id", "execution_id", "conversation_id", "SQL", "top_n", "basis"})
    void rejectsUnapprovedFields(String field) throws Exception {
        mvc.perform(request(incoming, GRANT, TRACE, "{\"" + field + "\":\"private\"," + BODY.substring(1)))
                .andExpect(status().isBadRequest()).andExpect(jsonPath("$.code").value("PARAM_INVALID"));
        verifyNoInteractions(grants, analytics);
    }

    @ParameterizedTest
    @ValueSource(strings = {"missing", "partial", "null", "wrong-type", "duplicate", "trailing", "wrong-zone", "bad-date",
            "reversed", "same", "offset", "missing-millis", "extra-precision", "too-long", "before-minimum", "after-maximum",
            "empty-id", "long-id", "query"})
    void rejectsInvalidTimeRangesAndJsonBeforeAuthorization(String kind) throws Exception {
        String body = switch (kind) {
            case "missing" -> "{\"tool_call_id\":\"sales-1\",\"time_zone\":\"Asia/Shanghai\"}";
            case "partial" -> "{\"tool_call_id\":\"sales-1\",\"start_time\":\"" + START + "\",\"time_zone\":\"Asia/Shanghai\"}";
            case "null" -> "null";
            case "wrong-type" -> BODY.replace("\"sales-1\"", "123");
            case "duplicate" -> "{\"tool_call_id\":\"other\"," + BODY.substring(1);
            case "trailing" -> BODY + "{}";
            case "wrong-zone" -> BODY.replace("Asia/Shanghai", "UTC");
            case "bad-date" -> BODY.replace(START, "2026-11-32T16:00:00.000Z");
            case "reversed" -> BODY.replace(START, "2026-11-04T16:00:00.000Z");
            case "same" -> BODY.replace(START, END);
            case "offset" -> BODY.replace(START, "2026-11-02T00:00:00.000+08:00");
            case "missing-millis" -> BODY.replace(START, "2026-11-01T16:00:00Z");
            case "extra-precision" -> BODY.replace(START, "2026-11-01T16:00:00.0000Z");
            case "too-long" -> BODY.replace(END, "2027-11-03T16:00:00.000Z");
            case "before-minimum" -> BODY.replace(START, "1970-01-01T00:00:00.000Z").replace(END, "1970-01-02T00:00:00.000Z");
            case "after-maximum" -> BODY.replace(START, "3001-01-18T16:00:00.000Z").replace(END, "3001-01-19T00:00:00.001Z");
            case "empty-id" -> BODY.replace("sales-1", "");
            case "long-id" -> BODY.replace("sales-1", "a".repeat(65));
            default -> BODY;
        };
        var request = kind.equals("query") ? post(PATH + "?merchant_id=7").header("X-Service-Key", incoming)
                .header("X-Execution-Grant", GRANT).header("X-Request-ID", TRACE).contentType("application/json").content(body)
                : request(incoming, GRANT, TRACE, body);
        mvc.perform(request).andExpect(status().isBadRequest()).andExpect(jsonPath("$.code").value("PARAM_INVALID"));
        verifyNoInteractions(grants, analytics);
    }

    @ParameterizedTest
    @ValueSource(strings = {"EXECUTION_GRANT_INVALID", "EXECUTION_SCOPE_DENIED", "ACCOUNT_DISABLED",
            "AUTH_STATE_UNAVAILABLE", "DATA_SERVICE_UNAVAILABLE"})
    void authorizationFailureStopsBeforeQueryAndDoesNotAdoptSuppliedTrace(String name) throws Exception {
        var code = ErrorCode.valueOf(name);
        when(grants.verifySalesSummary(GRANT, TRACE)).thenThrow(new BusinessException(code));
        var response = mvc.perform(request(incoming, GRANT, TRACE, BODY))
                .andExpect(status().is(code.getStatus().value())).andExpect(jsonPath("$.code").value(name))
                .andExpect(jsonPath("$.data").value(nullValue())).andReturn().getResponse();
        assertThat(response.getHeader("X-Request-ID")).isNotEqualTo(TRACE);
        verifyNoInteractions(analytics);
    }

    @ParameterizedTest
    @ValueSource(strings = {"DATA_SERVICE_UNAVAILABLE", "TOOL_TIMEOUT"})
    void analyticsFailureIsSafeAndRetainsVerifiedRequestId(String name) throws Exception {
        var code = ErrorCode.valueOf(name);
        when(grants.verifySalesSummary(GRANT, TRACE)).thenReturn(authorized());
        when(analytics.salesSummary(7L, INTERVAL)).thenThrow(new BusinessException(code));
        mvc.perform(request(incoming, GRANT, TRACE, BODY))
                .andExpect(status().is(code.getStatus().value())).andExpect(jsonPath("$.code").value(name))
                .andExpect(jsonPath("$.message").value(code.getMessage())).andExpect(jsonPath("$.data").value(nullValue()))
                .andExpect(header().string("X-Request-ID", TRACE)).andExpect(jsonPath("$.requestId").value(TRACE));
    }

    @Test
    void grantInvalidatedDuringQueryCannotReleaseSalesResult() throws Exception {
        when(grants.verifySalesSummary(GRANT, TRACE)).thenReturn(authorized())
                .thenThrow(new BusinessException(ErrorCode.EXECUTION_GRANT_INVALID));
        when(analytics.salesSummary(7L, INTERVAL)).thenReturn(new SalesSummaryView(StatisticsIntervalView.from(INTERVAL),
                "CNY", "PAID_AT_GROSS", "12.00", "1", true, List.of()));
        mvc.perform(request(incoming, GRANT, TRACE, BODY)).andExpect(status().isForbidden())
                .andExpect(jsonPath("$.code").value("EXECUTION_GRANT_INVALID")).andExpect(jsonPath("$.data").value(nullValue()));
        var order = inOrder(grants, analytics);
        order.verify(grants).verifySalesSummary(GRANT, TRACE);
        order.verify(analytics).salesSummary(7L, INTERVAL);
        order.verify(grants).verifySalesSummary(GRANT, TRACE);
        order.verifyNoMoreInteractions();
    }

    private static MockHttpServletRequestBuilder request(String key, String grant, String requestId, String body) {
        var request = post(PATH).contentType("application/json").accept("application/json").content(body);
        if (key != null) request.header("X-Service-Key", key);
        if (grant != null) request.header("X-Execution-Grant", grant);
        if (requestId != null) request.header("X-Request-ID", requestId);
        return request;
    }

    private static ExecutionGrantService.AuthorizedExecution authorized() {
        var session = new LoginSessionService.SessionIdentity("test:" + "a".repeat(64), "fixture", 31L, 7L, "MERCHANT_ADMIN");
        var identity = new ExecutionIdentity(7L, 31L, session);
        return new ExecutionGrantService.AuthorizedExecution(identity, 3L, 13L, TRACE, Instant.MAX);
    }
}
