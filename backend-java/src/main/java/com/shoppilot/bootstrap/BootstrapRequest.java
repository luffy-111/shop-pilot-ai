package com.shoppilot.bootstrap;

import com.shoppilot.backend.common.validation.UsernameNormalizer;

import java.nio.charset.StandardCharsets;
import java.util.regex.Pattern;

/**
 * 生产一次性双管理员初始化输入参数（Merchant + MERCHANT_ADMIN + SYSTEM_ADMIN）；
 * toString 严格脱敏，禁止暴露任何明文密码。
 */
public record BootstrapRequest(
        String merchantCode,
        String merchantName,
        String merchantAdminUsername,
        String merchantAdminDisplayName,
        String merchantAdminRawPassword,
        String systemAdminUsername,
        String systemAdminDisplayName,
        String systemAdminRawPassword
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

    public record NormalizedUsernames(String merchantAdminUsername, String systemAdminUsername) {
    }

    /**
     * 严格校验全部输入参数；不做 trim、大小写修正、Unicode 归一化或密码截断。
     * 同时强制两个管理员的规范化用户名互不相同、初始密码互不相同。
     */
    public NormalizedUsernames validateAndNormalizeUsernames() {
        validateMerchantCode(merchantCode);
        validateTextField("merchantName", merchantName, MERCHANT_NAME_MAX_LENGTH);
        validateUsername("username", merchantAdminUsername);
        validateTextField("displayName", merchantAdminDisplayName, DISPLAY_NAME_MAX_LENGTH);
        validatePassword("商户管理员初始密码", merchantAdminRawPassword);
        validateUsername("systemAdminUsername", systemAdminUsername);
        validateTextField("systemAdminDisplayName", systemAdminDisplayName, DISPLAY_NAME_MAX_LENGTH);
        validatePassword("平台超级管理员初始密码", systemAdminRawPassword);

        String normalizedMerchantAdmin = UsernameNormalizer.normalize(merchantAdminUsername);
        String normalizedSystemAdmin = UsernameNormalizer.normalize(systemAdminUsername);
        if (normalizedMerchantAdmin.equals(normalizedSystemAdmin)) {
            throw new BootstrapException(BootstrapErrorCode.VALIDATION_FAILED,
                    "商户管理员用户名与平台超级管理员用户名不能相同（忽略大小写）");
        }
        if (merchantAdminRawPassword.equals(systemAdminRawPassword)) {
            throw new BootstrapException(BootstrapErrorCode.VALIDATION_FAILED,
                    "商户管理员与平台超级管理员必须使用不同的初始密码");
        }
        return new NormalizedUsernames(normalizedMerchantAdmin, normalizedSystemAdmin);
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

    private static void validateUsername(String fieldName, String value) {
        if (value == null || value.isEmpty()) {
            throw new BootstrapException(BootstrapErrorCode.VALIDATION_FAILED, fieldName + " 不能为空");
        }
        if (value.length() < USERNAME_MIN_LENGTH || value.length() > USERNAME_MAX_LENGTH) {
            throw new BootstrapException(BootstrapErrorCode.VALIDATION_FAILED,
                    fieldName + " 长度必须为 4~32 个 ASCII 字符");
        }
        if (!USERNAME_PATTERN.matcher(value).matches()) {
            throw new BootstrapException(BootstrapErrorCode.VALIDATION_FAILED,
                    fieldName + " 格式不合法（仅允许 ASCII 字母数字及非连续的 . _ -，且首尾必须为字母或数字）");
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

    private static void validatePassword(String label, String value) {
        if (value == null || value.isEmpty()) {
            throw new BootstrapException(BootstrapErrorCode.VALIDATION_FAILED, label + "不能为空");
        }
        if (value.length() < PASSWORD_MIN_LENGTH) {
            throw new BootstrapException(BootstrapErrorCode.VALIDATION_FAILED,
                    label + "长度不能少于 " + PASSWORD_MIN_LENGTH + " 个字符");
        }
        for (int i = 0; i < value.length(); i++) {
            char ch = value.charAt(i);
            if (ch == '\r' || ch == '\n' || ch == '\0') {
                throw new BootstrapException(BootstrapErrorCode.VALIDATION_FAILED,
                        label + "不能包含换行符或空字符");
            }
        }
        if (!StandardCharsets.UTF_8.newEncoder().canEncode(value)) {
            throw new BootstrapException(BootstrapErrorCode.VALIDATION_FAILED,
                    label + "必须是有效 UTF-8 文本");
        }
        if (value.getBytes(StandardCharsets.UTF_8).length > PASSWORD_MAX_UTF8_BYTES) {
            throw new BootstrapException(BootstrapErrorCode.VALIDATION_FAILED,
                    label + "最多 72 个 UTF-8 字节（禁止截断）");
        }
    }

    @Override
    public String toString() {
        return "BootstrapRequest[merchantCode=" + merchantCode
                + ", merchantName=" + merchantName
                + ", merchantAdminUsername=" + merchantAdminUsername
                + ", merchantAdminDisplayName=" + merchantAdminDisplayName
                + ", merchantAdminRawPassword=[已脱敏]"
                + ", systemAdminUsername=" + systemAdminUsername
                + ", systemAdminDisplayName=" + systemAdminDisplayName
                + ", systemAdminRawPassword=[已脱敏]]";
    }
}
