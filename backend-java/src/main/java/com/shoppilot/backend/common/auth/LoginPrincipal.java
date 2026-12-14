package com.shoppilot.backend.common.auth;

import com.shoppilot.backend.common.exception.BusinessException;
import com.shoppilot.backend.common.exception.ErrorCode;
import com.shoppilot.backend.vo.UserView;
import jakarta.servlet.http.HttpServletRequest;

/** 仅包含数据库核验后的展示身份，不包含密码、Token 或可变的线程上下文。 */
public record LoginPrincipal(UserView user, boolean demoMerchant) {
    public LoginPrincipal(UserView user) { this(user, false); }
    private static final String ATTRIBUTE = LoginPrincipal.class.getName();

    public Long requireMerchantId() {
        if (!"MERCHANT_ADMIN".equals(user.role()) || user.merchantId() == null) {
            throw new BusinessException(ErrorCode.MERCHANT_SCOPE_REQUIRED);
        }
        return Long.valueOf(user.merchantId());
    }

    public static LoginPrincipal require(HttpServletRequest request) {
        if (request.getAttribute(ATTRIBUTE) instanceof LoginPrincipal principal) {
            return principal;
        }
        throw new BusinessException(ErrorCode.AUTH_REQUIRED);
    }

    static void bind(HttpServletRequest request, LoginPrincipal principal) {
        request.setAttribute(ATTRIBUTE, principal);
    }

    static void clear(HttpServletRequest request) {
        request.removeAttribute(ATTRIBUTE);
    }
}
