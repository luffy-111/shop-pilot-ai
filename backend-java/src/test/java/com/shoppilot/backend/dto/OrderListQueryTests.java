package com.shoppilot.backend.dto;

import com.shoppilot.backend.common.exception.BusinessException;
import com.shoppilot.backend.common.exception.ErrorCode;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import java.time.Instant;

import static org.assertj.core.api.Assertions.*;

class OrderListQueryTests {
    @Test
    void defaultsAndMaximumPaginationAreExact() {
        var defaults = OrderListQuery.parse(null, null, null, null, null, null);
        assertThat(defaults.page()).isEqualTo(1);
        assertThat(defaults.pageSize()).isEqualTo(20);
        assertThat(defaults.orderedStart()).isNull();
        var max = OrderListQuery.parse("10000", "100", "X".repeat(64), "CREATED", null, null);
        assertThat(max.page()).isEqualTo(10000);
        assertThat(max.pageSize()).isEqualTo(100);
    }

    @ParameterizedTest
    @ValueSource(strings = {"0", "-1", "10001", "", "1.5", "2147483648", " 1"})
    void invalidPageIsNotCorrected(String raw) {
        invalid(() -> OrderListQuery.parse(raw, null, null, null, null, null));
    }

    @ParameterizedTest
    @ValueSource(strings = {"0", "101", "-1", "", " 20", "abc"})
    void invalidPageSizeIsNotCorrected(String raw) {
        invalid(() -> OrderListQuery.parse(null, raw, null, null, null, null));
    }

    @ParameterizedTest
    @ValueSource(strings = {"", "中文", "😀"})
    void invalidOrderNumbersAreRejected(String raw) {
        invalid(() -> OrderListQuery.parse(null, null, raw, null, null, null));
    }

    @Test
    void orderNumberIsNotTrimmedAndRemainsLiteral() {
        assertThat(OrderListQuery.parse(null, null, " O1 ", null, null, null).orderNo()).isEqualTo(" O1 ");
        assertThat(OrderListQuery.parse(null, null, "' OR 1=1 --", null, null, null).orderNo()).isEqualTo("' OR 1=1 --");
        invalid(() -> OrderListQuery.parse(null, null, "x".repeat(65), null, null, null));
    }

    @ParameterizedTest
    @ValueSource(strings = {"CREATED", "PAID", "COMPLETED", "CANCELLED"})
    void acceptsExactlyKnownStatuses(String status) {
        assertThat(OrderListQuery.parse(null, null, null, status, null, null).status()).isEqualTo(status);
    }

    @ParameterizedTest
    @ValueSource(strings = {"", "paid", "REFUNDED", "ACTIVE", "PAID,COMPLETED"})
    void rejectsUnknownStatus(String status) {
        invalid(() -> OrderListQuery.parse(null, null, null, status, null, null));
    }

    @Test
    void offsetInputsBecomeUtcInstants() {
        var query = OrderListQuery.parse(null, null, null, null, "2026-11-08T08:00:00.123+08:00", "2026-11-08T09:00:00.123+08:00");
        assertThat(query.orderedStart()).isEqualTo(Instant.parse("2026-11-08T00:00:00.123Z"));
        assertThat(query.orderedEnd()).isEqualTo(Instant.parse("2026-11-08T01:00:00.123Z"));
    }

    @ParameterizedTest
    @ValueSource(strings = {"", "2026-11-08T00:00:00", "2026-11-08T00:00:00+25:00", "2026-02-30T00:00:00Z",
            "2026-11-08T00:00:00.1234Z", "2026-11-08T00:00:00.123000Z", "invalid", "2026-11-08T00:00:00Z[Asia/Shanghai]"})
    void rejectsMissingOffsetOrExcessPrecision(String start) {
        invalid(() -> OrderListQuery.parse(null, null, null, null, start, "2026-11-09T00:00:00Z"));
    }

    @Test
    void requiresBothBoundariesAndStrictlyIncreasingRange() {
        String instant = "2026-11-08T00:00:00Z";
        invalid(() -> OrderListQuery.parse(null, null, null, null, instant, null));
        invalid(() -> OrderListQuery.parse(null, null, null, null, null, instant));
        invalid(() -> OrderListQuery.parse(null, null, null, null, instant, instant));
        invalid(() -> OrderListQuery.parse(null, null, null, null, "2026-11-09T00:00:00Z", instant));
    }

    private void invalid(Runnable action) {
        assertThatThrownBy(action::run).isInstanceOfSatisfying(BusinessException.class,
                error -> assertThat(error.getErrorCode()).isEqualTo(ErrorCode.PARAM_INVALID));
    }
}
