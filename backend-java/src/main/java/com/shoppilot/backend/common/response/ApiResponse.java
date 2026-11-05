package com.shoppilot.backend.common.response;

import com.fasterxml.jackson.annotation.JsonInclude;
import com.shoppilot.backend.common.exception.ErrorCode;

import java.time.Instant;
import java.time.format.DateTimeFormatter;
import java.time.format.DateTimeFormatterBuilder;
import java.util.Objects;

/** 普通 JSON 响应；SSE、文件和 Actuator 不使用此信封。 */
@JsonInclude(JsonInclude.Include.ALWAYS)
public record ApiResponse<T>(String code, String message, T data, String timestamp, String requestId) {

    private static final DateTimeFormatter RESPONSE_TIME =
            new DateTimeFormatterBuilder().appendInstant(3).toFormatter();

    public static <T> ApiResponse<T> success(T data, String requestId) {
        return new ApiResponse<>("OK", "成功", data, now(), Objects.requireNonNull(requestId));
    }

    public static <T> ApiResponse<T> failure(ErrorCode errorCode, T data, String requestId) {
        return failure(errorCode, errorCode.getMessage(), data, requestId);
    }

    public static <T> ApiResponse<T> failure(ErrorCode errorCode, String message, T data, String requestId) {
        return new ApiResponse<>(errorCode.getCode(), message, data, now(), Objects.requireNonNull(requestId));
    }

    private static String now() {
        // 这里只格式化响应生成时刻，不确定数据库或经营统计时区。
        return RESPONSE_TIME.format(Instant.now());
    }
}
