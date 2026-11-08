package com.shoppilot.backend.common.auth;

import com.shoppilot.backend.common.exception.BusinessException;
import com.shoppilot.backend.common.exception.ErrorCode;
import jakarta.servlet.http.HttpServletRequest;

import java.util.Base64;
import java.util.Collections;
import java.util.regex.Pattern;

public final class BearerTokens {
    private static final Pattern HEADER = Pattern.compile("(?i:Bearer) +([A-Za-z0-9_-]{43})");

    private BearerTokens() { }

    public static String read(HttpServletRequest request) {
        var headers = Collections.list(request.getHeaders("Authorization"));
        if (headers.size() != 1) {
            throw new BusinessException(ErrorCode.AUTH_REQUIRED);
        }
        var match = HEADER.matcher(headers.get(0));
        if (!match.matches()) {
            throw new BusinessException(ErrorCode.AUTH_REQUIRED);
        }
        String token = match.group(1);
        // 仅接受现有 32 字节随机值的规范 URL-safe 编码，不修正或截断凭据。
        if (!Base64.getUrlEncoder().withoutPadding().encodeToString(Base64.getUrlDecoder().decode(token)).equals(token)) {
            throw new BusinessException(ErrorCode.AUTH_REQUIRED);
        }
        return token;
    }
}
