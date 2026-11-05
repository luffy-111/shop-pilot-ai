package com.shoppilot.backend.common.response;

/** 仅包含字段名和安全提示，不回显用户提交的值。 */
public record FieldViolation(String field, String reason) {
}
