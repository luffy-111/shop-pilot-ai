package com.shoppilot.backend.dto;

import com.shoppilot.backend.common.exception.BusinessException;
import com.shoppilot.backend.common.exception.ErrorCode;

import java.time.Clock;

public record TopProductsQuery(StatisticsQuery range, int topN) {
    public static TopProductsQuery parse(String start, String end, String timeZone, String topN, Clock clock) {
        int limit = 10;
        if (topN != null) {
            try {
                if (!topN.matches("[0-9]+")) throw new NumberFormatException();
                limit = Integer.parseInt(topN);
                if (limit < 1 || limit > 50) throw new NumberFormatException();
            } catch (NumberFormatException exception) {
                throw new BusinessException(ErrorCode.PARAM_INVALID);
            }
        }
        // 组合现有区间解析器，保留 V09 已验收的全部时间规则和单次锚点。
        return new TopProductsQuery(StatisticsQuery.parse(start, end, timeZone, clock), limit);
    }
}
