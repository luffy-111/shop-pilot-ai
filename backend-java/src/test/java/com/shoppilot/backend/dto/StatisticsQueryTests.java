package com.shoppilot.backend.dto;

import com.shoppilot.backend.common.exception.BusinessException;
import com.shoppilot.backend.common.exception.ErrorCode;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.NullAndEmptySource;
import org.junit.jupiter.params.provider.ValueSource;

import java.time.Clock;
import java.time.Instant;

import static org.assertj.core.api.Assertions.*;
import static org.mockito.Mockito.*;

class StatisticsQueryTests {
    private final Clock clock = mock(Clock.class);

    @Test
    void defaultUsesSevenShanghaiDaysAndReadsOneAnchorEvenAcrossMidnight() {
        when(clock.instant()).thenReturn(Instant.parse("2026-11-07T15:59:59.999Z"), Instant.parse("2026-11-07T16:00:00Z"));
        var query = StatisticsQuery.parse(null, null, "Asia/Shanghai", clock);
        assertThat(query.startTime()).isEqualTo(Instant.parse("2026-10-30T16:00:00Z"));
        assertThat(query.endTime()).isEqualTo(Instant.parse("2026-11-06T16:00:00Z"));
        verify(clock).instant();
        verifyNoMoreInteractions(clock);
    }

    @Test
    void explicitOffsetsPreservePartialIntervalAndNeverReadClock() {
        var query = StatisticsQuery.parse("2026-11-08T12:00:00.123+08:00", "2026-11-09T01:00:00+08:00", "Asia/Shanghai", clock);
        assertThat(query.startTime()).isEqualTo(Instant.parse("2026-11-08T04:00:00.123Z"));
        assertThat(query.endTime()).isEqualTo(Instant.parse("2026-11-08T17:00:00Z"));
        verifyNoInteractions(clock);
    }

    @Test
    void acceptsExactly366DaysAndRejectsOneMoreMillisecond() {
        var query = StatisticsQuery.parse("2024-01-01T00:00:00Z", "2025-01-01T00:00:00Z", "Asia/Shanghai", clock);
        assertThat(query.startTime()).isEqualTo(Instant.parse("2024-01-01T00:00:00Z"));
        invalid("2024-01-01T00:00:00Z", "2025-01-01T00:00:00.001Z", "Asia/Shanghai");
    }

    @Test
    void validatesConfirmedMysqlConversionBoundsIncludingExclusiveEnd() {
        StatisticsQuery.parse("1970-01-01T00:00:01Z", "1970-01-01T00:00:01.001Z", "Asia/Shanghai", clock);
        StatisticsQuery.parse("3001-01-18T23:59:59.999Z", "3001-01-19T00:00:00Z", "Asia/Shanghai", clock);
        invalid("1970-01-01T00:00:00.999Z", "1970-01-01T00:00:02Z", "Asia/Shanghai");
        invalid("3001-01-18T23:59:59Z", "3001-01-19T00:00:00.001Z", "Asia/Shanghai");
    }

    @ParameterizedTest
    @ValueSource(strings = {"", "bad", "2026-11-08", "2026-11-08T00:00:00", "2026-02-30T00:00:00Z",
            "2026-11-08T00:00:00.1234Z", "2026-11-08T00:00:00.1230Z", "2026-11-08T00:00:00.000000Z",
            " 2026-11-08T00:00:00Z", "2026-11-08T00:00:00Z ", "' OR 1=1 --"})
    void rejectsInvalidOffsetOrPrecisionWithoutCorrection(String start) {
        invalid(start, "2026-11-09T00:00:00Z", "Asia/Shanghai");
    }

    @ParameterizedTest
    @NullAndEmptySource
    @ValueSource(strings = {"UTC", "+08:00", "Asia/Tokyo", "asia/shanghai", "Asia/Shanghai "})
    void requiresExactBusinessZone(String zone) {
        invalid("2026-11-08T00:00:00Z", "2026-11-09T00:00:00Z", zone);
    }

    @Test
    void rejectsHalfRangesEqualAndReversedRanges() {
        invalid("2026-11-08T00:00:00Z", null, "Asia/Shanghai");
        invalid(null, "2026-11-09T00:00:00Z", "Asia/Shanghai");
        invalid("2026-11-08T00:00:00Z", "2026-11-08T00:00:00Z", "Asia/Shanghai");
        invalid("2026-11-09T00:00:00Z", "2026-11-08T00:00:00Z", "Asia/Shanghai");
        invalid("2026-11-08T00:00:00Z", "bad", "Asia/Shanghai");
    }

    private void invalid(String start, String end, String zone) {
        assertThatThrownBy(() -> StatisticsQuery.parse(start, end, zone, clock))
                .isInstanceOfSatisfying(BusinessException.class, error -> assertThat(error.getErrorCode()).isEqualTo(ErrorCode.PARAM_INVALID));
    }
}
