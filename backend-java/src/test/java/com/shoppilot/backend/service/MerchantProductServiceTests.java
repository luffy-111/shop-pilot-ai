package com.shoppilot.backend.service;

import com.shoppilot.backend.common.exception.BusinessException;
import com.shoppilot.backend.common.exception.ErrorCode;
import com.shoppilot.backend.dto.ProductListQuery;
import com.shoppilot.backend.entity.Merchant;
import com.shoppilot.backend.entity.Product;
import com.shoppilot.backend.mapper.MerchantMapper;
import com.shoppilot.backend.mapper.ProductMapper;
import org.junit.jupiter.api.Test;
import org.springframework.dao.DataAccessResourceFailureException;
import org.springframework.dao.QueryTimeoutException;

import java.math.BigDecimal;
import java.time.Instant;
import java.util.List;

import static org.assertj.core.api.Assertions.*;
import static org.mockito.Mockito.*;

class MerchantProductServiceTests {
    private final MerchantMapper merchants = mock(MerchantMapper.class);
    private final ProductMapper products = mock(ProductMapper.class);
    private final MerchantService merchantService = new MerchantService(merchants);
    private final ProductService productService = new ProductService(products);
    private static final Instant NOW = Instant.parse("2026-11-08T00:00:00.000Z");

    @Test
    void merchantViewKeepsStringIdsAndMillisecondUtcFields() {
        when(merchants.findById(1L)).thenReturn(new Merchant(1L, "M1", "餐厅", "ACTIVE", NOW, NOW));
        var result = merchantService.current(1L);
        assertThat(result.id()).isEqualTo("1");
        assertThat(result.createdAt()).isEqualTo("2026-11-08T00:00:00.000Z");
        verify(merchants).findById(1L);
    }

    @Test
    void merchantMissingOrDisabledDoesNotBecomeSuccess() {
        expect(() -> merchantService.current(1L), ErrorCode.RESOURCE_NOT_FOUND);
        when(merchants.findById(1L)).thenReturn(new Merchant(1L, "M1", "餐厅", "DISABLED", NOW, NOW));
        expect(() -> merchantService.current(1L), ErrorCode.ACCOUNT_DISABLED);
    }

    @Test
    void productDetailIsTenantScopedAndFormatsExactPrice() {
        when(products.findById(1L, Long.MAX_VALUE)).thenReturn(new Product(Long.MAX_VALUE, 1L, "SKU", "商品",
                new BigDecimal("9999999999.99"), "ON_SALE", NOW, NOW));
        var result = productService.detail(1L, Long.MAX_VALUE);
        assertThat(result.id()).isEqualTo("9223372036854775807");
        assertThat(result.price()).isEqualTo("9999999999.99");
        assertThat(result.createdAt()).isEqualTo("2026-11-08T00:00:00.000Z");
        verify(products).findById(1L, Long.MAX_VALUE);
    }

    @Test
    void missingAndCrossTenantProductsHaveSame404() {
        expect(() -> productService.detail(1L, 99L), ErrorCode.RESOURCE_NOT_FOUND);
        expect(() -> productService.detail(2L, 99L), ErrorCode.RESOURCE_NOT_FOUND);
    }

    @Test
    void listUsesSameTenantAndConditionsForCountAndPage() {
        var query = ProductListQuery.parse("2", "2", "套餐", "SKU", "ON_SALE");
        when(products.count(1L, query)).thenReturn(3L);
        when(products.findPage(1L, query, 2L)).thenReturn(List.of(new Product(3L, 1L, "SKU", "套餐",
                BigDecimal.ZERO, "ON_SALE", NOW, NOW)));
        var result = productService.list(1L, query);
        assertThat(result.total()).isEqualTo("3");
        assertThat(result.page()).isEqualTo(2);
        assertThat(result.items().get(0).price()).isEqualTo("0.00");
        verify(products).count(1L, query);
        verify(products).findPage(1L, query, 2L);
    }

    @Test
    void pageOutsideResultsStillReturnsTotalAndEmptyItems() {
        var query = ProductListQuery.parse("10000", "100", null, null, null);
        when(products.count(1L, query)).thenReturn(1L);
        when(products.findPage(1L, query, 999900L)).thenReturn(List.of());
        var result = productService.list(1L, query);
        assertThat(result.total()).isEqualTo("1");
        assertThat(result.items()).isEmpty();
    }

    @Test
    void databaseUnavailabilityAndTimeoutUseExisting503Code() {
        when(merchants.findById(1L)).thenThrow(new DataAccessResourceFailureException("敏感连接信息"));
        expect(() -> merchantService.current(1L), ErrorCode.DATA_SERVICE_UNAVAILABLE);
        when(products.findById(1L, 1L)).thenThrow(new QueryTimeoutException("查询超时"));
        expect(() -> productService.detail(1L, 1L), ErrorCode.DATA_SERVICE_UNAVAILABLE);
        var query = ProductListQuery.parse(null, null, null, null, null);
        when(products.count(1L, query)).thenThrow(new DataAccessResourceFailureException("不可用"));
        expect(() -> productService.list(1L, query), ErrorCode.DATA_SERVICE_UNAVAILABLE);
        doReturn(1L).when(products).count(1L, query);
        when(products.findPage(1L, query, 0)).thenThrow(new QueryTimeoutException("不可用"));
        expect(() -> productService.list(1L, query), ErrorCode.DATA_SERVICE_UNAVAILABLE);
    }

    private void expect(Runnable action, ErrorCode code) {
        assertThatThrownBy(action::run).isInstanceOfSatisfying(BusinessException.class,
                error -> assertThat(error.getErrorCode()).isEqualTo(code));
    }
}
