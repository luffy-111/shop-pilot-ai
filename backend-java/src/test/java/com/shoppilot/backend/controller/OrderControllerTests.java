package com.shoppilot.backend.controller;

import com.shoppilot.backend.common.auth.LoginPrincipal;
import com.shoppilot.backend.common.exception.BusinessException;
import com.shoppilot.backend.common.exception.ErrorCode;
import com.shoppilot.backend.dto.OrderListQuery;
import com.shoppilot.backend.service.LoginAuthenticationService;
import com.shoppilot.backend.service.OrderService;
import com.shoppilot.backend.vo.*;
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

import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.*;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.*;

@SpringBootTest
@AutoConfigureMockMvc(print = MockMvcPrint.NONE)
class OrderControllerTests {
    private static final String TOKEN = "A".repeat(43);
    private static final String TIME = "2026-11-08T00:00:00.000Z";
    @Autowired MockMvc mvc;
    @Autowired JsonMapper json;
    @MockitoBean LoginAuthenticationService authentication;
    @MockitoBean OrderService orders;

    @BeforeEach
    void initialize() {
        when(authentication.authenticate(TOKEN)).thenReturn(new LoginPrincipal(
                new UserView("101", "1", "demo", "商家用户", "MERCHANT_ADMIN", "ACTIVE")));
        var order = new OrderView("301", "O1", "PAID", "0.00", "0.00", TIME, TIME, null, null, TIME, TIME);
        when(orders.list(eq(1L), any())).thenReturn(new PageView<>(List.of(order), 1, 20, "1"));
        when(orders.detail(1L, 301L)).thenReturn(new OrderDetailView(order,
                List.of(new OrderItemView("401", 4294967295L, "501", "历史商品", "0.00", 4294967295L, "0.00")),
                List.of(new RefundView("601", "R1", "FAILED", "1.00", null, "失败原因", TIME, null))));
    }

    @Test
    void listUsesExistingEnvelopeAndExactRequestContract() throws Exception {
        var result = mvc.perform(get("/api/v1/orders").header("Authorization", "Bearer " + TOKEN)
                        .param("order_no", "O1").param("status", "PAID")
                        .param("ordered_start", "2026-11-08T08:00:00+08:00").param("ordered_end", "2026-11-08T09:00:00+08:00"))
                .andExpect(status().isOk()).andReturn();
        verify(orders).list(1L, OrderListQuery.parse(null, null, "O1", "PAID", "2026-11-08T00:00:00Z", "2026-11-08T01:00:00Z"));
        var body = json.readTree(result.getResponse().getContentAsString());
        assertThat(body.propertyNames()).containsExactlyInAnyOrder("code", "message", "data", "timestamp", "requestId");
        assertThat(body.get("data").propertyNames()).containsExactlyInAnyOrder("items", "page", "page_size", "total");
        assertThat(body.get("data").get("total").isString()).isTrue();
        assertThat(body.get("requestId").asString()).isEqualTo(result.getResponse().getHeader("X-Request-ID"));
    }

    @Test
    void detailPreservesExactFieldsNullsAndUnsignedNumberRepresentation() throws Exception {
        var result = mvc.perform(get("/api/v1/orders/301").header("Authorization", "Bearer " + TOKEN))
                .andExpect(status().isOk()).andReturn();
        var data = json.readTree(result.getResponse().getContentAsString()).get("data");
        assertThat(data.propertyNames()).containsExactlyInAnyOrder("order", "items", "refunds");
        assertThat(data.get("order").propertyNames()).containsExactlyInAnyOrder("id", "order_no", "status", "order_amount",
                "paid_amount", "ordered_at", "paid_at", "completed_at", "cancelled_at", "created_at", "updated_at");
        assertThat(data.get("order").get("id").isString()).isTrue();
        assertThat(data.get("order").get("paid_amount").isString()).isTrue();
        assertThat(data.get("order").get("completed_at").isNull()).isTrue();
        var item = data.get("items").get(0);
        assertThat(item.propertyNames()).containsExactlyInAnyOrder("id", "line_no", "product_id", "product_name", "unit_price", "quantity", "line_amount");
        assertThat(item.get("quantity").isNumber()).isTrue();
        assertThat(item.get("quantity").asLong()).isEqualTo(4294967295L);
        assertThat(item.get("line_no").isNumber()).isTrue();
        var refund = data.get("refunds").get(0);
        assertThat(refund.propertyNames()).containsExactlyInAnyOrder("id", "refund_no", "status", "amount", "reason", "failure_reason", "requested_at", "succeeded_at");
        assertThat(refund.get("reason").isNull()).isTrue();
        assertThat(refund.get("succeeded_at").isNull()).isTrue();
    }

    @ParameterizedTest
    @ValueSource(strings = {"merchant_id", "user_id", "role", "sort", "sort_by", "paid_start", "keyword", "time_zone"})
    void forgedAndUnknownQueryIsRejected(String name) throws Exception {
        mvc.perform(get("/api/v1/orders").header("Authorization", "Bearer " + TOKEN).param(name, "1"))
                .andExpect(status().isBadRequest()).andExpect(jsonPath("$.code").value("PARAM_INVALID"));
        verifyNoInteractions(orders);
    }

    @Test
    void repeatedQueriesBodiesAndDetailQueryAreRejected() throws Exception {
        mvc.perform(get("/api/v1/orders").header("Authorization", "Bearer " + TOKEN).param("status", "PAID", "CREATED"))
                .andExpect(status().isBadRequest());
        for (String path : List.of("/api/v1/orders", "/api/v1/orders/301")) {
            mvc.perform(get(path).header("Authorization", "Bearer " + TOKEN).content("{}"))
                    .andExpect(status().isBadRequest());
        }
        mvc.perform(get("/api/v1/orders/301").header("Authorization", "Bearer " + TOKEN).param("page", "1"))
                .andExpect(status().isBadRequest());
        verifyNoInteractions(orders);
    }

    @ParameterizedTest
    @ValueSource(strings = {"0", "01", "abc", "-1", "9223372036854775808"})
    void invalidOrderIdStopsBeforeService(String id) throws Exception {
        mvc.perform(get("/api/v1/orders/" + id).header("Authorization", "Bearer " + TOKEN))
                .andExpect(status().isBadRequest()).andExpect(jsonPath("$.code").value("PARAM_INVALID"));
        verifyNoInteractions(orders);
    }

    @ParameterizedTest
    @ValueSource(strings = {"/api/v1/orders", "/api/v1/orders/301"})
    void missingTokenAndSystemAdminCannotReachOrderQueries(String path) throws Exception {
        mvc.perform(get(path)).andExpect(status().isUnauthorized());
        when(authentication.authenticate(TOKEN)).thenReturn(new LoginPrincipal(new UserView("1", null, "admin", "管理员", "SYSTEM_ADMIN", "ACTIVE")));
        mvc.perform(get(path).header("Authorization", "Bearer " + TOKEN))
                .andExpect(status().isForbidden()).andExpect(jsonPath("$.code").value("MERCHANT_SCOPE_REQUIRED"));
        verifyNoInteractions(orders);
    }

    @Test
    void disabledIdentityRedisAndDatabaseFailuresKeepExistingCodes() throws Exception {
        for (ErrorCode code : List.of(ErrorCode.ACCOUNT_DISABLED, ErrorCode.AUTH_STATE_UNAVAILABLE, ErrorCode.DATA_SERVICE_UNAVAILABLE)) {
            doThrow(new BusinessException(code)).when(authentication).authenticate(TOKEN);
            mvc.perform(get("/api/v1/orders").header("Authorization", "Bearer " + TOKEN))
                    .andExpect(status().is(code.getStatus().value())).andExpect(jsonPath("$.code").value(code.name()));
        }
        verifyNoInteractions(orders);
    }

    @Test
    void missingOrderAndDatabaseFailureAreNotEmptySuccess() throws Exception {
        when(orders.detail(1L, 301L)).thenThrow(new BusinessException(ErrorCode.RESOURCE_NOT_FOUND));
        mvc.perform(get("/api/v1/orders/301").header("Authorization", "Bearer " + TOKEN))
                .andExpect(status().isNotFound()).andExpect(jsonPath("$.code").value("RESOURCE_NOT_FOUND"));
        when(orders.list(eq(1L), any())).thenThrow(new BusinessException(ErrorCode.DATA_SERVICE_UNAVAILABLE));
        mvc.perform(get("/api/v1/orders").header("Authorization", "Bearer " + TOKEN))
                .andExpect(status().isServiceUnavailable());
    }

    @Test
    void writeMethodsAndArbitraryAcceptAreNotAdded() throws Exception {
        mvc.perform(post("/api/v1/orders").header("Authorization", "Bearer " + TOKEN))
                .andExpect(status().isMethodNotAllowed());
        mvc.perform(get("/api/v1/orders").header("Authorization", "Bearer " + TOKEN).accept("application/xml"))
                .andExpect(status().isNotAcceptable());
    }
}
