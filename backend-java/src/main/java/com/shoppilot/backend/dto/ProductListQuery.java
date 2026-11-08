package com.shoppilot.backend.dto;

import com.shoppilot.backend.common.exception.BusinessException;
import com.shoppilot.backend.common.exception.ErrorCode;

/** 已校验的查询条件；keywordPattern 只用于参数绑定，不作为 SQL 片段。 */
public record ProductListQuery(int page, int pageSize, String keywordPattern, String sku, String status) {
    public static ProductListQuery parse(String page, String pageSize, String keyword, String sku, String status) {
        int resolvedPage = bounded(page, 1, 10000);
        int resolvedSize = bounded(pageSize, 20, 100);
        if ((keyword != null && keyword.codePointCount(0, keyword.length()) > 128)
                || (sku != null && (sku.isEmpty() || sku.length() > 64 || !sku.chars().allMatch(c -> c <= 127)))
                || (status != null && !status.equals("ON_SALE") && !status.equals("OFF_SHELF"))) {
            throw new BusinessException(ErrorCode.PARAM_INVALID);
        }
        String pattern = keyword == null || keyword.isEmpty() ? null
                : "%" + keyword.replace("!", "!!").replace("%", "!%").replace("_", "!_") + "%";
        return new ProductListQuery(resolvedPage, resolvedSize, pattern, sku, status);
    }

    private static int bounded(String raw, int defaultValue, int maximum) {
        if (raw == null) return defaultValue;
        try {
            int value = Integer.parseInt(raw);
            if (value >= 1 && value <= maximum) return value;
        } catch (NumberFormatException ignored) {
            // 统一返回参数错误，不回显原始输入。
        }
        throw new BusinessException(ErrorCode.PARAM_INVALID);
    }
}
