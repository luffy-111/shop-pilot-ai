package com.shoppilot.backend.common.web;

import com.shoppilot.backend.common.exception.BusinessException;
import com.shoppilot.backend.common.exception.ErrorCode;
import jakarta.servlet.http.HttpServletRequest;

import java.io.IOException;
import java.util.Set;

public final class ReadRequest {
    private ReadRequest() { }

    public static void validate(HttpServletRequest request, Set<String> allowedQuery) throws IOException {
        if (request.getInputStream().read() != -1 || request.getParameterMap().entrySet().stream()
                .anyMatch(entry -> !allowedQuery.contains(entry.getKey()) || entry.getValue().length != 1)) {
            throw new BusinessException(ErrorCode.PARAM_INVALID);
        }
    }

    public static Long positiveId(String value) {
        if (value == null || !value.matches("[1-9][0-9]{0,18}")) {
            throw new BusinessException(ErrorCode.PARAM_INVALID);
        }
        try {
            return Long.valueOf(value);
        } catch (NumberFormatException exception) {
            throw new BusinessException(ErrorCode.PARAM_INVALID);
        }
    }
}
