package com.shoppilot.backend.dto;

import com.shoppilot.backend.common.exception.BusinessException;
import com.shoppilot.backend.common.exception.ErrorCode;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import java.time.Clock;
import java.time.Instant;

import static org.assertj.core.api.Assertions.*;
import static org.mockito.Mockito.*;

class TopProductsQueryTests {
    private final Clock clock = mock(Clock.class);

    @Test
    void defaultsToTenAndDelegatesOneShanghaiAnchorToExistingParser() {
        when(clock.instant()).thenReturn(Instant.parse("2026-11-07T15:59:59.999Z"), Instant.parse("2026-11-07T16:00:00Z"));
        var query = TopProductsQuery.parse(null, null, "Asia/Shanghai", null, clock);
        assertThat(query.topN()).isEqualTo(10);
        assertThat(query.range().startTime()).isEqualTo(Instant.parse("2026-10-30T16:00:00Z"));
        assertThat(query.range().endTime()).isEqualTo(Instant.parse("2026-11-06T16:00:00Z"));
        verify(clock).instant();
        verifyNoMoreInteractions(clock);
    }

    @ParameterizedTest
    @ValueSource(strings = {"1", "10", "50"})
    void acceptsConfirmedLimitsWithoutChangingExplicitRange(String raw) {
        var query = TopProductsQuery.parse("2026-11-01T00:00:00.001+08:00", "2026-11-08T00:00:00+08:00", "Asia/Shanghai", raw, clock);
        assertThat(query.topN()).isEqualTo(Integer.parseInt(raw));
        assertThat(query.range().startTime()).isEqualTo(Instant.parse("2026-10-31T16:00:00.001Z"));
        assertThat(query.range().endTime()).isEqualTo(Instant.parse("2026-11-07T16:00:00Z"));
        verifyNoInteractions(clock);
    }

    @ParameterizedTest
    @ValueSource(strings = {"0", "-1", "51", "1.5", "", "x", " 10", "10 ", "+1", "１", "2147483648", "1 OR 1=1"})
    void invalidLimitsNeverFallBackToTen(String raw) {
        invalid(null, null, "Asia/Shanghai", raw);
        verifyNoInteractions(clock);
    }

    @Test
    void inheritsHalfRangePrecisionZoneAndDurationValidation() {
        invalid("2026-11-01T00:00:00Z", null, "Asia/Shanghai", null);
        invalid(null, "2026-11-08T00:00:00Z", "Asia/Shanghai", null);
        invalid("2026-11-01T00:00:00.0000Z", "2026-11-08T00:00:00Z", "Asia/Shanghai", null);
        invalid("2026-11-01T00:00:00", "2026-11-08T00:00:00Z", "Asia/Shanghai", null);
        invalid("2026-11-08T00:00:00Z", "2026-11-01T00:00:00Z", "Asia/Shanghai", null);
        invalid("2026-11-01T00:00:00Z", "2026-11-08T00:00:00Z", "UTC", null);
        invalid("2026-11-01T00:00:00Z", "2026-11-08T00:00:00Z", null, null);
        TopProductsQuery.parse("2024-01-01T00:00:00Z", "2025-01-01T00:00:00Z", "Asia/Shanghai", "1", clock);
        invalid("2024-01-01T00:00:00Z", "2025-01-01T00:00:00.001Z", "Asia/Shanghai", "1");
    }

    @Test
    void inheritsConfirmedTechnicalBoundsWithoutModifyingStatisticsQuery() {
        TopProductsQuery.parse("1970-01-01T00:00:01Z", "1970-01-01T00:00:01.001Z", "Asia/Shanghai", null, clock);
        TopProductsQuery.parse("3001-01-18T23:59:59.999Z", "3001-01-19T00:00:00Z", "Asia/Shanghai", null, clock);
        invalid("1970-01-01T00:00:00.999Z", "1970-01-01T00:00:02Z", "Asia/Shanghai", null);
        invalid("3001-01-18T23:59:59.999Z", "3001-01-19T00:00:00.001Z", "Asia/Shanghai", null);
    }

    private void invalid(String start, String end, String zone, String topN) {
        assertThatThrownBy(() -> TopProductsQuery.parse(start, end, zone, topN, clock))
                .isInstanceOfSatisfying(BusinessException.class, exception -> assertThat(exception.getErrorCode()).isEqualTo(ErrorCode.PARAM_INVALID));
    }
}
