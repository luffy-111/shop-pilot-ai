package com.shoppilot.backend.common.auth;

import com.shoppilot.backend.common.exception.BusinessException;
import com.shoppilot.backend.common.exception.ErrorCode;
import com.shoppilot.backend.common.web.ApiErrorWriter;
import com.shoppilot.backend.service.LoginAuthenticationService;
import jakarta.servlet.FilterChain;
import jakarta.servlet.ServletException;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import org.springframework.core.Ordered;
import org.springframework.core.annotation.Order;
import org.springframework.stereotype.Component;
import org.springframework.web.filter.OncePerRequestFilter;

import java.io.IOException;

@Component
@Order(Ordered.HIGHEST_PRECEDENCE + 1)
public class LoginAuthFilter extends OncePerRequestFilter {
    private final LoginAuthenticationService authentication;
    private final ApiErrorWriter errors;
    @org.springframework.beans.factory.annotation.Autowired
    private com.shoppilot.backend.service.DemoPolicy demo;

    public LoginAuthFilter(LoginAuthenticationService authentication, ApiErrorWriter errors) {
        this.authentication = authentication;
        this.errors = errors;
    }

    @Override
    protected boolean shouldNotFilter(HttpServletRequest request) {
        String path = path(request);
        // 内部接口使用独立服务认证，不能用用户 Bearer 冒充服务；此批不实现内部接口。
        return !(path.equals("/api/v1") || path.startsWith("/api/v1/") || path.startsWith("/api/v2/"))
                || path.equals("/api/v1/auth/login");
    }

    @Override
    protected void doFilterInternal(HttpServletRequest request, HttpServletResponse response, FilterChain chain)
            throws ServletException, IOException {
        LoginPrincipal.clear(request);
        try {
            try {
                String token = BearerTokens.read(request);
                // 已确认幂等退出：只校验凭据格式，由 Controller 校验空请求后执行可靠删除。
                if (!(path(request).equals("/api/v1/auth/logout") && request.getMethod().equals("POST"))) {
                    LoginPrincipal principal = authentication.authenticate(token);
                    if (!path(request).equals("/api/v1/users/me") && !path(request).equals("/api/v1/auth/logout")
                            && !principal.user().role().equals("MERCHANT_ADMIN")) {
                        throw new BusinessException(ErrorCode.MERCHANT_SCOPE_REQUIRED);
                    }
                    if (demo == null && principal.demoMerchant()) throw new BusinessException(ErrorCode.EXECUTION_SCOPE_DENIED);
                    if (demo != null) demo.authorize(principal, request.getMethod(), path(request));
                    LoginPrincipal.bind(request, principal);
                }
            } catch (BusinessException exception) {
                errors.write(request, response, exception.getErrorCode(), exception.getData());
                return;
            } catch (RuntimeException exception) {
                errors.write(request, response, ErrorCode.INTERNAL_ERROR, null);
                return;
            }
            chain.doFilter(request, response);
        } finally {
            // 请求级属性不依赖线程池线程；异常结束同样清理。异步业务须显式传递所需身份。
            LoginPrincipal.clear(request);
        }
    }

    private static String path(HttpServletRequest request) {
        return request.getRequestURI().substring(request.getContextPath().length());
    }
}
