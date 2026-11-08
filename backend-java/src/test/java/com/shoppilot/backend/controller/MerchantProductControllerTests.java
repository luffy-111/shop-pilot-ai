package com.shoppilot.backend.controller;

import com.shoppilot.backend.common.auth.LoginPrincipal;
import com.shoppilot.backend.common.exception.BusinessException;
import com.shoppilot.backend.common.exception.ErrorCode;
import com.shoppilot.backend.dto.ProductListQuery;
import com.shoppilot.backend.service.LoginAuthenticationService;
import com.shoppilot.backend.service.MerchantService;
import com.shoppilot.backend.service.ProductService;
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
class MerchantProductControllerTests {
    private static final String TOKEN = "A".repeat(43);
    private static final String TIME = "2026-11-08T00:00:00.000Z";
    @Autowired MockMvc mvc;
    @Autowired JsonMapper json;
    @MockitoBean LoginAuthenticationService authentication;
    @MockitoBean MerchantService merchants;
    @MockitoBean ProductService products;

    @BeforeEach
    void initialize() {
        when(authentication.authenticate(TOKEN)).thenReturn(new LoginPrincipal(
                new UserView("101", "1", "demo", "商家用户", "MERCHANT_ADMIN", "ACTIVE")));
        when(merchants.current(1L)).thenReturn(new MerchantView("1", "M1", "餐厅", "ACTIVE", TIME, TIME));
        var view = new ProductView("301", "SKU", "套餐", "30.00", "ON_SALE", TIME, TIME);
        when(products.detail(1L, 301L)).thenReturn(view);
        when(products.list(eq(1L), any())).thenReturn(new PageView<>(List.of(view), 1, 20, "1"));
    }

    @Test
    void merchantUsesExistingEnvelopeAndExactFields() throws Exception {
        var result = mvc.perform(get("/api/v1/merchants/me").header("Authorization", "Bearer " + TOKEN))
                .andExpect(status().isOk()).andExpect(jsonPath("$.data.id").value("1")).andReturn();
        var body = json.readTree(result.getResponse().getContentAsString());
        assertThat(body.propertyNames()).containsExactlyInAnyOrder("code", "message", "data", "timestamp", "requestId");
        assertThat(body.get("data").propertyNames()).containsExactlyInAnyOrder("id", "merchant_code", "name", "status", "created_at", "updated_at");
        assertThat(body.get("requestId").asString()).isEqualTo(result.getResponse().getHeader("X-Request-ID"));
        verify(merchants).current(1L);
    }

    @Test
    void productListAndDetailKeepDocumentedShape() throws Exception {
        mvc.perform(get("/api/v1/products").header("Authorization", "Bearer " + TOKEN)
                        .param("page", "1").param("page_size", "20").param("keyword", "%").param("sku", "SKU").param("status", "ON_SALE"))
                .andExpect(status().isOk()).andExpect(jsonPath("$.data.total").value("1"))
                .andExpect(jsonPath("$.data.page_size").value(20));
        verify(products).list(1L, new ProductListQuery(1, 20, "%!%%", "SKU", "ON_SALE"));
        var result = mvc.perform(get("/api/v1/products/301").header("Authorization", "Bearer " + TOKEN))
                .andExpect(status().isOk()).andExpect(jsonPath("$.data.price").value("30.00")).andReturn();
        assertThat(json.readTree(result.getResponse().getContentAsString()).get("data").propertyNames())
                .containsExactlyInAnyOrder("id", "sku", "name", "price", "status", "created_at", "updated_at");
    }

    @ParameterizedTest
    @ValueSource(strings = {"/api/v1/merchants/me", "/api/v1/products", "/api/v1/products/301"})
    void missingIdentityIs401AndSystemAdministratorIs403(String path) throws Exception {
        mvc.perform(get(path)).andExpect(status().isUnauthorized()).andExpect(jsonPath("$.code").value("AUTH_REQUIRED"));
        when(authentication.authenticate(TOKEN)).thenReturn(new LoginPrincipal(new UserView("1", null, "admin", "管理员", "SYSTEM_ADMIN", "ACTIVE")));
        mvc.perform(get(path).header("Authorization", "Bearer " + TOKEN))
                .andExpect(status().isForbidden()).andExpect(jsonPath("$.code").value("MERCHANT_SCOPE_REQUIRED"));
        verifyNoInteractions(merchants, products);
    }

    @ParameterizedTest
    @ValueSource(strings = {"merchant_id", "user_id", "role", "sort", "sort_by", "stock", "category"})
    void rejectsUndocumentedAndForgedQueryParameters(String parameter) throws Exception {
        mvc.perform(get("/api/v1/products").header("Authorization", "Bearer " + TOKEN).param(parameter, "999"))
                .andExpect(status().isBadRequest()).andExpect(jsonPath("$.code").value("PARAM_INVALID"));
        verifyNoInteractions(products);
    }

    @Test
    void rejectsDuplicateQueryBodyAndQueriesOnDetailOrMerchant() throws Exception {
        mvc.perform(get("/api/v1/products").header("Authorization", "Bearer " + TOKEN).param("page", "1", "2"))
                .andExpect(status().isBadRequest());
        for (String path : new String[]{"/api/v1/merchants/me", "/api/v1/products", "/api/v1/products/301"}) {
            mvc.perform(get(path).header("Authorization", "Bearer " + TOKEN).content("{}"))
                    .andExpect(status().isBadRequest());
        }
        for (String path : new String[]{"/api/v1/merchants/me", "/api/v1/products/301"}) {
            mvc.perform(get(path).header("Authorization", "Bearer " + TOKEN).param("merchant_id", "2"))
                    .andExpect(status().isBadRequest());
        }
        verifyNoInteractions(merchants, products);
    }

    @Test
    void invalidIdsAndFiltersFailBeforeServiceAccess() throws Exception {
        for (String id : new String[]{"01", "-1", "9223372036854775808", "abc"}) {
            mvc.perform(get("/api/v1/products/" + id).header("Authorization", "Bearer " + TOKEN))
                    .andExpect(status().isBadRequest()).andExpect(jsonPath("$.code").value("PARAM_INVALID"));
        }
        mvc.perform(get("/api/v1/products").header("Authorization", "Bearer " + TOKEN).param("status", "ACTIVE"))
                .andExpect(status().isBadRequest());
        verifyNoInteractions(products);
    }

    @Test
    void preserves404And503WithoutSensitiveDetails() throws Exception {
        when(products.detail(1L, 301L)).thenThrow(new BusinessException(ErrorCode.RESOURCE_NOT_FOUND));
        mvc.perform(get("/api/v1/products/301").header("Authorization", "Bearer " + TOKEN))
                .andExpect(status().isNotFound()).andExpect(jsonPath("$.code").value("RESOURCE_NOT_FOUND"));
        when(merchants.current(1L)).thenThrow(new BusinessException(ErrorCode.DATA_SERVICE_UNAVAILABLE));
        mvc.perform(get("/api/v1/merchants/me").header("Authorization", "Bearer " + TOKEN))
                .andExpect(status().isServiceUnavailable()).andExpect(jsonPath("$.code").value("DATA_SERVICE_UNAVAILABLE"));
    }

    @Test
    void wrongHttpMethodAndAcceptKeepExistingErrors() throws Exception {
        mvc.perform(post("/api/v1/products").header("Authorization", "Bearer " + TOKEN))
                .andExpect(status().isMethodNotAllowed()).andExpect(jsonPath("$.code").value("METHOD_NOT_ALLOWED"));
        mvc.perform(get("/api/v1/products").header("Authorization", "Bearer " + TOKEN).accept("application/xml"))
                .andExpect(status().isNotAcceptable()).andExpect(jsonPath("$.code").value("NOT_ACCEPTABLE"));
    }
}
