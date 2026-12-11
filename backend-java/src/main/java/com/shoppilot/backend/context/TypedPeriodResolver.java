package com.shoppilot.backend.context;

import com.shoppilot.backend.common.exception.BusinessException;
import com.shoppilot.backend.common.exception.ErrorCode;
import com.shoppilot.backend.dto.StatisticsQuery;

import java.time.DayOfWeek;
import java.time.Instant;
import java.time.LocalDate;
import java.time.ZoneId;
import java.time.format.DateTimeFormatter;
import java.time.format.DateTimeFormatterBuilder;
import java.time.format.DateTimeParseException;
import java.time.temporal.TemporalAdjusters;

/**
 * Phase 11 Semantic Redesign M0 独立离线时间解析器。
 * <p>
 * 仅用于 M0 离线验证与共享金标向量比对，不接入当前生产 Permit / P02 / Finish 热路径。
 * 业务口径固定为上海自然日（Asia/Shanghai）、周一为一周起始日、UTC 毫秒左闭右开区间 [start, end)、
 * 起始日期不早于 1992-01-01；CUSTOM 默认关闭。
 */
public final class TypedPeriodResolver {
    public static final ZoneId BUSINESS_ZONE = StatisticsQuery.BUSINESS_ZONE;
    public static final int MIN_SHANGHAI_YEAR = 1992;
    private static final DateTimeFormatter UTC_MILLIS = new DateTimeFormatterBuilder().appendInstant(3).toFormatter();

    public enum Period {
        YESTERDAY,
        DAY_BEFORE_YESTERDAY,
        LAST_WEEK,
        LAST_MONTH,
        RECENT_7_FULL_DAYS,
        CUSTOM
    }

    public record ResolvedInterval(String startTime, String endTime, String timeZone, StatisticsQuery query) {
    }

    private TypedPeriodResolver() {
    }

    /**
     * 校验可信时间锚点：必须为 UTC 毫秒精度 ISO-8601 Z 字符串，且转换至上海时区后不早于 1992 年。
     */
    public static Instant parseValidAnchor(String anchorIso) {
        if (anchorIso == null || !anchorIso.endsWith("Z") || !anchorIso.matches("^\\d{4}-\\d{2}-\\d{2}T\\d{2}:\\d{2}:\\d{2}\\.\\d{3}Z$")) {
            throw denied();
        }
        try {
            Instant anchor = Instant.parse(anchorIso);
            if (!UTC_MILLIS.format(anchor).equals(anchorIso)) {
                throw denied();
            }
            if (anchor.atZone(BUSINESS_ZONE).getYear() < MIN_SHANGHAI_YEAR) {
                throw denied();
            }
            return anchor;
        } catch (DateTimeParseException ex) {
            throw denied();
        }
    }

    public static ResolvedInterval resolve(Period period, String anchorIso) {
        return resolve(period, anchorIso, false);
    }

    public static ResolvedInterval resolve(Period period, String anchorIso, boolean allowCustomRange) {
        if (period == null) {
            throw denied();
        }
        if (period == Period.CUSTOM) {
            // M0 默认关闭 CUSTOM，即使调用方传入 true 也须待后续专项授权实现完整自定义区间协议。
            if (!allowCustomRange) {
                throw denied();
            }
            throw denied();
        }
        Instant anchor = parseValidAnchor(anchorIso);
        LocalDate today = anchor.atZone(BUSINESS_ZONE).toLocalDate();
        LocalDate startDate;
        LocalDate endDate;
        switch (period) {
            case YESTERDAY -> {
                startDate = today.minusDays(1);
                endDate = today;
            }
            case DAY_BEFORE_YESTERDAY -> {
                startDate = today.minusDays(2);
                endDate = today.minusDays(1);
            }
            case LAST_WEEK -> {
                LocalDate thisMonday = today.with(TemporalAdjusters.previousOrSame(DayOfWeek.MONDAY));
                startDate = thisMonday.minusDays(7);
                endDate = thisMonday;
            }
            case LAST_MONTH -> {
                LocalDate firstOfMonth = today.withDayOfMonth(1);
                startDate = firstOfMonth.minusMonths(1);
                endDate = firstOfMonth;
            }
            case RECENT_7_FULL_DAYS -> {
                startDate = today.minusDays(7);
                endDate = today;
            }
            default -> throw denied();
        }
        if (startDate.getYear() < MIN_SHANGHAI_YEAR) {
            throw denied();
        }
        Instant startInstant = startDate.atStartOfDay(BUSINESS_ZONE).toInstant();
        Instant endInstant = endDate.atStartOfDay(BUSINESS_ZONE).toInstant();
        String startText = UTC_MILLIS.format(startInstant);
        String endText = UTC_MILLIS.format(endInstant);
        StatisticsQuery query = new StatisticsQuery(startInstant, endInstant);
        return new ResolvedInterval(startText, endText, BUSINESS_ZONE.getId(), query);
    }

    private static BusinessException denied() {
        return new BusinessException(ErrorCode.EXECUTION_SCOPE_DENIED);
    }
}
