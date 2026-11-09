package com.shoppilot.backend.dto;

import com.shoppilot.backend.common.exception.BusinessException;
import com.shoppilot.backend.common.exception.ErrorCode;

public record ConversationListQuery(int page, int pageSize) {
    public static ConversationListQuery parse(String page, String pageSize) {
        return new ConversationListQuery(bounded(page, 1, 10000), bounded(pageSize, 20, 100));
    }

    public long offset() {
        return (page - 1L) * pageSize;
    }

    private static int bounded(String raw, int defaultValue, int maximum) {
        if (raw == null) return defaultValue;
        try {
            int value = Integer.parseInt(raw);
            if (value >= 1 && value <= maximum) return value;
        } catch (NumberFormatException ignored) {
            // 沿用既有列表解析，不修正或回显非法输入。
        }
        throw new BusinessException(ErrorCode.PARAM_INVALID);
    }
}
