package com.shoppilot.backend.dto;

import com.shoppilot.backend.common.exception.BusinessException;
import com.shoppilot.backend.common.web.ReadRequest;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import static org.assertj.core.api.Assertions.*;

class ProductListQueryTests {
    @Test
    void defaultsLimitsAndEmptyKeywordAreExplicit() {
        var query = ProductListQuery.parse(null, null, "", null, null);
        assertThat(query.page()).isEqualTo(1);
        assertThat(query.pageSize()).isEqualTo(20);
        assertThat(query.keywordPattern()).isNull();
        assertThat(ProductListQuery.parse("10000", "100", null, "a".repeat(64), "OFF_SHELF").page()).isEqualTo(10000);
    }

    @ParameterizedTest
    @ValueSource(strings = {"0", "-1", "10001", "", "1.0", "2147483648", " 1"})
    void rejectsInvalidPage(String page) {
        assertThatThrownBy(() -> ProductListQuery.parse(page, null, null, null, null)).isInstanceOf(BusinessException.class);
    }

    @ParameterizedTest
    @ValueSource(strings = {"0", "101", "", "-1", "abc"})
    void rejectsInvalidPageSize(String size) {
        assertThatThrownBy(() -> ProductListQuery.parse(null, size, null, null, null)).isInstanceOf(BusinessException.class);
    }

    @Test
    void unicodeKeywordLimitCountsCodePointsAndDoesNotTrimOrInterpretWildcards() {
        assertThat(ProductListQuery.parse(null, null, "😀".repeat(128), null, null).keywordPattern()).startsWith("%😀");
        assertThatThrownBy(() -> ProductListQuery.parse(null, null, "😀".repeat(129), null, null)).isInstanceOf(BusinessException.class);
        assertThat(ProductListQuery.parse(null, null, " %_!\\ ", null, null).keywordPattern()).isEqualTo("% !%!_!!\\ %");
    }

    @ParameterizedTest
    @ValueSource(strings = {"", "中文", "😀"})
    void skuRequiresOneTo64AsciiCharacters(String sku) {
        assertThatThrownBy(() -> ProductListQuery.parse(null, null, null, sku, null)).isInstanceOf(BusinessException.class);
    }

    @Test
    void rejectsOversizedSkuAndUnknownStatus() {
        assertThatThrownBy(() -> ProductListQuery.parse(null, null, null, "a".repeat(65), null)).isInstanceOf(BusinessException.class);
        for (String status : new String[]{"", "on_sale", "ACTIVE"}) {
            assertThatThrownBy(() -> ProductListQuery.parse(null, null, null, null, status)).isInstanceOf(BusinessException.class);
        }
    }

    @ParameterizedTest
    @ValueSource(strings = {"0", "01", "-1", "+1", "1.0", "9223372036854775808", " 1"})
    void rejectsNonCanonicalOrOverflowingProductIds(String id) {
        assertThatThrownBy(() -> ReadRequest.positiveId(id)).isInstanceOf(BusinessException.class);
    }

    @Test
    void acceptsEntireSignedLongPositiveIdRange() {
        assertThat(ReadRequest.positiveId("9223372036854775807")).isEqualTo(Long.MAX_VALUE);
    }
}
