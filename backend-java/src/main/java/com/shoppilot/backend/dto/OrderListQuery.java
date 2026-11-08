package com.shoppilot.backend.dto;

import com.shoppilot.backend.common.exception.BusinessException;
import com.shoppilot.backend.common.exception.ErrorCode;

import java.time.Instant;
import java.time.OffsetDateTime;
import java.time.format.DateTimeParseException;
import java.util.Set;

public record OrderListQuery(int page, int pageSize, String orderNo, String status,
                             Instant orderedStart, Instant orderedEnd) {
    private static final Set<String> STATUSES = Set.of("CREATED", "PAID", "COMPLETED", "CANCELLED");

    public static OrderListQuery parse(String page, String pageSize, String orderNo, String status,
                                       String start, String end) {
        int resolvedPage = bounded(page, 1, 10000);
        int resolvedSize = bounded(pageSize, 20, 100);
        if ((orderNo != null && (orderNo.isEmpty() || orderNo.length() > 64 || !orderNo.chars().allMatch(c -> c <= 127)))
                || (status != null && !STATUSES.contains(status)) || ((start == null) != (end == null))) {
            throw new BusinessException(ErrorCode.PARAM_INVALID);
        }
        Instant orderedStart = start == null ? null : time(start);
        Instant orderedEnd = end == null ? null : time(end);
        if (orderedStart != null && !orderedStart.isBefore(orderedEnd)) {
            throw new BusinessException(ErrorCode.PARAM_INVALID);
        }
        return new OrderListQuery(resolvedPage, resolvedSize, orderNo, status, orderedStart, orderedEnd);
    }

    private static int bounded(String raw, int defaultValue, int maximum) {
        if (raw == null) return defaultValue;
        try {
            int value = Integer.parseInt(raw);
            if (value >= 1 && value <= maximum) return value;
        } catch (NumberFormatException ignored) {
            // 不修正或回显非法参数。
        }
        throw new BusinessException(ErrorCode.PARAM_INVALID);
    }

    private static Instant time(String raw) {
        try {
            // 外部小数秒最多三位，不能通过截断或去掉尾零修正更高精度的输入。
            if (raw.matches(".*\\.\\d{4,}.*")) throw new BusinessException(ErrorCode.PARAM_INVALID);
            Instant value = OffsetDateTime.parse(raw).toInstant();
            if (value.getNano() % 1_000_000 != 0) throw new BusinessException(ErrorCode.PARAM_INVALID);
            return value;
        } catch (DateTimeParseException exception) {
            throw new BusinessException(ErrorCode.PARAM_INVALID);
        }
    }
}
