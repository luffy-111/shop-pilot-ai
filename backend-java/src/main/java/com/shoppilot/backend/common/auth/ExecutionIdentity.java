package com.shoppilot.backend.common.auth;

import com.fasterxml.jackson.annotation.JsonIgnore;
import com.shoppilot.backend.common.exception.BusinessException;
import com.shoppilot.backend.common.exception.ErrorCode;
import com.shoppilot.backend.service.LoginSessionService;

import java.util.Objects;

/** 由认证入口捕获的执行身份；不保存原始登录 Token，不依赖请求线程。 */
public record ExecutionIdentity(Long merchantId, Long userId,
                                @JsonIgnore LoginSessionService.SessionIdentity session) {
    public ExecutionIdentity {
        if (merchantId == null || merchantId <= 0 || userId == null || userId <= 0 || session == null
                || !Objects.equals(merchantId, session.merchantId()) || !Objects.equals(userId, session.userId())
                || !"MERCHANT_ADMIN".equals(session.role()) || session.key() == null || session.value() == null
                || !session.key().matches(".+:[0-9a-f]{64}")) {
            throw new BusinessException(ErrorCode.AUTH_REQUIRED);
        }
    }

    public static ExecutionIdentity from(LoginPrincipal principal, LoginSessionService.SessionIdentity session) {
        return new ExecutionIdentity(principal.requireMerchantId(), Long.valueOf(principal.user().id()), session);
    }

    @Override
    public String toString() { return "ExecutionIdentity[登录态已脱敏]"; }
}
