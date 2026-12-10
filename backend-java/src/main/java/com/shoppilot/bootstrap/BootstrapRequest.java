package com.shoppilot.bootstrap;

import com.shoppilot.backend.common.validation.UsernameNormalizer;

import java.nio.charset.StandardCharsets;
import java.util.regex.Pattern;

/**
 * 一次性商家与管理员初始化输入参数；toString 严格脱敏，禁止暴露明文密码。
 */
public record BootstrapRequest(
        String merchantCode,
        String merchantName,
        String username,
        String displayName,
        String rawPassword
) {
    public static final int MERCHANT_CODE_MIN_LENGTH = 2;
    public static final int MERCHANT_CODE_MAX_LENGTH = 32;
    public static final int MERCHANT_NAME_MAX_LENGTH = 100;
    public static final int USERNAME_MIN_LENGTH = 4;
    public static final int USERNAME_MAX_LENGTH = 32;
    public static final int DISPLAY_NAME_MAX_LENGTH = 64;
    public static final int PASSWORD_MIN_LENGTH = 12;
    public static final int PASSWORD_MAX_UTF8_BYTES = 72;

    private static final Pattern MERCHANT_CODE_PATTERN =
            Pattern.compile("^[A-Za-z0-9]+(?:[._-][A-Za-z0-9]+)*$");
    private static final Pattern USERNAME_PATTERN =
            Pattern.compile(UsernameNormalizer.PATTERN);

    /**
     * 严格校验全部输入参数；不做 trim、大小写修正、Unicode 归一化或密码截断。
     *
     * @return 经 UsernameNormalizer 规范化后的小写用户名
     */
    public String validateAndNormalizeUsername() {
        validateMerchantCode(merchantCode);
        validateTextField("merchantName", merchantName, MERCHANT_NAME_MAX_LENGTH);
        validateUsername(username);
        validateTextField("displayName", displayName, DISPLAY_NAME_MAX_LENGTH);
        validatePassword(rawPassword);
        return UsernameNormalizer.normalize(username);
    }

    private static void validateMerchantCode(String value) {
        if (value == null || value.isEmpty()) {
            throw new BootstrapException(BootstrapErrorCode.VALIDATION_FAILED, "merchantCode 不能为空");
        }
        if (value.length() < MERCHANT_CODE_MIN_LENGTH || value.length() > MERCHANT_CODE_MAX_LENGTH) {
            throw new BootstrapException(BootstrapErrorCode.VALIDATION_FAILED,
                    "merchantCode 长度必须为 2~32 个 ASCII 字符");
        }
        if (!MERCHANT_CODE_PATTERN.matcher(value).matches()) {
            throw new BootstrapException(BootstrapErrorCode.VALIDATION_FAILED,
                    "merchantCode 格式不合法（仅允许 ASCII 字母数字及非连续的 . _ -，且首尾必须为字母或数字）");
        }
    }

    private static void validateUsername(String value) {
        if (value == null || value.isEmpty()) {
            throw new BootstrapException(BootstrapErrorCode.VALIDATION_FAILED, "username 不能为空");
        }
        if (value.length() < USERNAME_MIN_LENGTH || value.length() > USERNAME_MAX_LENGTH) {
            throw new BootstrapException(BootstrapErrorCode.VALIDATION_FAILED,
                    "username 长度必须为 4~32 个 ASCII 字符");
        }
        if (!USERNAME_PATTERN.matcher(value).matches()) {
            throw new BootstrapException(BootstrapErrorCode.VALIDATION_FAILED,
                    "username 格式不合法（仅允许 ASCII 字母数字及非连续的 . _ -，且首尾必须为字母或数字）");
        }
    }

    private static void validateTextField(String fieldName, String value, int maxLength) {
        if (value == null || value.isEmpty()) {
            throw new BootstrapException(BootstrapErrorCode.VALIDATION_FAILED, fieldName + " 不能为空");
        }
        if (value.length() > maxLength) {
            throw new BootstrapException(BootstrapErrorCode.VALIDATION_FAILED,
                    fieldName + " 长度不能超过 " + maxLength + " 个字符");
        }
        if (Character.isWhitespace(value.charAt(0)) || Character.isWhitespace(value.charAt(value.length() - 1))) {
            throw new BootstrapException(BootstrapErrorCode.VALIDATION_FAILED,
                    fieldName + " 不能包含首尾空白字符");
        }
        if (value.isBlank()) {
            throw new BootstrapException(BootstrapErrorCode.VALIDATION_FAILED, fieldName + " 不能为空白");
        }
        for (int i = 0; i < value.length(); i++) {
            if (Character.isISOControl(value.charAt(i))) {
                throw new BootstrapException(BootstrapErrorCode.VALIDATION_FAILED,
                        fieldName + " 不能包含控制字符");
            }
        }
    }

    private static void validatePassword(String value) {
        if (value == null || value.isEmpty()) {
            throw new BootstrapException(BootstrapErrorCode.VALIDATION_FAILED, "管理员初始密码不能为空");
        }
        if (value.length() < PASSWORD_MIN_LENGTH) {
            throw new BootstrapException(BootstrapErrorCode.VALIDATION_FAILED,
                    "管理员初始密码长度不能少于 " + PASSWORD_MIN_LENGTH + " 个字符");
        }
        for (int i = 0; i < value.length(); i++) {
            char ch = value.charAt(i);
            if (ch == '\r' || ch == '\n' || ch == '\0') {
                throw new BootstrapException(BootstrapErrorCode.VALIDATION_FAILED,
                        "管理员初始密码不能包含换行符或空字符");
            }
        }
        if (!StandardCharsets.UTF_8.newEncoder().canEncode(value)) {
            throw new BootstrapException(BootstrapErrorCode.VALIDATION_FAILED,
                    "管理员初始密码必须是有效 UTF-8 文本");
        }
        if (value.getBytes(StandardCharsets.UTF_8).length > PASSWORD_MAX_UTF8_BYTES) {
            throw new BootstrapException(BootstrapErrorCode.VALIDATION_FAILED,
                    "管理员初始密码最多 72 个 UTF-8 字节（禁止截断）");
        }
    }

    @Override
    public String toString() {
        return "BootstrapRequest[merchantCode=" + merchantCode
                + ", merchantName=" + merchantName
                + ", username=" + username
                + ", displayName=" + displayName
                + ", rawPassword=[已脱敏]]";
    }
}
