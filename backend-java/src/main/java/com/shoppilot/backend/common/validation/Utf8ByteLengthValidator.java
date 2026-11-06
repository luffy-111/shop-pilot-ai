package com.shoppilot.backend.common.validation;

import jakarta.validation.ConstraintValidator;
import jakarta.validation.ConstraintValidatorContext;

import java.nio.charset.StandardCharsets;

public class Utf8ByteLengthValidator implements ConstraintValidator<Utf8ByteLength, String> {
    @Override
    public boolean isValid(String value, ConstraintValidatorContext context) {
        // 空值由必填约束处理；禁止无效代理字符被编码器替换后参与密码匹配。
        return value == null || (StandardCharsets.UTF_8.newEncoder().canEncode(value)
                && value.getBytes(StandardCharsets.UTF_8).length <= 72);
    }
}
