package com.shoppilot.backend.dto;

import com.shoppilot.backend.common.exception.BusinessException;
import com.shoppilot.backend.common.exception.ErrorCode;

import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneId;
import java.time.OffsetDateTime;
import java.time.format.DateTimeParseException;

public record StatisticsQuery(Instant startTime, Instant endTime) {
    public static final ZoneId BUSINESS_ZONE = ZoneId.of("Asia/Shanghai");
    private static final Instant MINIMUM = Instant.parse("1970-01-01T00:00:01Z");
    private static final Instant MAXIMUM_END = Instant.parse("3001-01-19T00:00:00Z");

    public static StatisticsQuery parse(String start, String end, String timeZone, Clock clock) {
        if (!BUSINESS_ZONE.getId().equals(timeZone) || ((start == null) != (end == null))) {
            throw new BusinessException(ErrorCode.PARAM_INVALID);
        }
        Instant startTime;
        Instant endTime;
        if (start == null) {
            // 单次读取锚点，再按上海自然日计算两个 UTC 边界，不使用系统默认时区。
            var today = clock.instant().atZone(BUSINESS_ZONE).toLocalDate();
            startTime = today.minusDays(7).atStartOfDay(BUSINESS_ZONE).toInstant();
            endTime = today.atStartOfDay(BUSINESS_ZONE).toInstant();
        } else {
            startTime = time(start);
            endTime = time(end);
        }
        // 已确认的 CONVERT_TZ 技术范围；右端排除，避免接受原样返回而未转换的日期。
        if (!startTime.isBefore(endTime) || startTime.isBefore(MINIMUM) || endTime.isAfter(MAXIMUM_END)
                || Duration.between(startTime, endTime).compareTo(Duration.ofDays(366)) > 0) {
            throw new BusinessException(ErrorCode.PARAM_INVALID);
        }
        return new StatisticsQuery(startTime, endTime);
    }

    private static Instant time(String raw) {
        try {
            if (raw.matches(".*\\.\\d{4,}.*")) throw new BusinessException(ErrorCode.PARAM_INVALID);
            Instant value = OffsetDateTime.parse(raw).toInstant();
            if (value.getNano() % 1_000_000 != 0) throw new BusinessException(ErrorCode.PARAM_INVALID);
            return value;
        } catch (DateTimeParseException exception) {
            throw new BusinessException(ErrorCode.PARAM_INVALID);
        }
    }
}
