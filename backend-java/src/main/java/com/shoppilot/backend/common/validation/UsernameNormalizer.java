package com.shoppilot.backend.common.validation;

import java.util.Locale;

public final class UsernameNormalizer {
    public static final String PATTERN = "^[A-Za-z0-9]+(?:[._-][A-Za-z0-9]+)*$";

    private UsernameNormalizer() {
    }

    /** 只接收已通过原始输入校验的用户名，不进行空白修正。 */
    public static String normalize(String validatedUsername) {
        return validatedUsername.toLowerCase(Locale.ROOT);
    }
}
