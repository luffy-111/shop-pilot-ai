package com.shoppilot.backend.dto;

import com.shoppilot.backend.common.exception.BusinessException;
import com.shoppilot.backend.common.exception.ErrorCode;
import com.shoppilot.backend.common.response.FieldViolation;
import com.shoppilot.backend.common.response.ValidationErrorData;
import com.shoppilot.backend.common.web.StrictStringDeserializer;
import tools.jackson.databind.annotation.JsonDeserialize;

import java.util.List;

public record CreateConversationRequest(@JsonDeserialize(using = StrictStringDeserializer.class) String title) {
    public String normalizedTitle() {
        if (title == null) return null;
        String normalized = title.strip();
        int length = normalized.codePointCount(0, normalized.length());
        if (length < 1 || length > 200) {
            throw new BusinessException(ErrorCode.PARAM_INVALID,
                    new ValidationErrorData(List.of(new FieldViolation("title", "标题去除首尾空白后必须为 1～200 个 Unicode 码点"))));
        }
        return normalized;
    }
}
