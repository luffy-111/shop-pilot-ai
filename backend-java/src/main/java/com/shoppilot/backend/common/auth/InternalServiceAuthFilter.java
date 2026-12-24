package com.shoppilot.backend.common.auth;

import com.shoppilot.backend.common.exception.BusinessException;
import com.shoppilot.backend.common.exception.ErrorCode;
import com.shoppilot.backend.common.web.ApiErrorWriter;
import jakarta.servlet.FilterChain;
import jakarta.servlet.ServletException;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import org.springframework.core.Ordered;
import org.springframework.core.annotation.Order;
import org.springframework.stereotype.Component;
import org.springframework.web.filter.OncePerRequestFilter;

import java.io.IOException;
import java.util.Collections;

@Component
@Order(Ordered.HIGHEST_PRECEDENCE + 2)
public class InternalServiceAuthFilter extends OncePerRequestFilter {
    public static final String SALES_SUMMARY_PATH = "/internal/v1/tools/sales-summary";
    public static final String SALES_PERMIT_PATH = SALES_SUMMARY_PATH + "/permit";
    public static final String PRODUCTS_LIST_PATH = "/internal/v1/tools/products/list";
    public static final String PRODUCTS_DETAIL_PATH = "/internal/v1/tools/products/detail";
    public static final String ORDERS_LIST_PATH = "/internal/v1/tools/orders/list";
    public static final String ORDERS_DETAIL_PATH = "/internal/v1/tools/orders/detail";
    public static final String MODEL_DISPATCH_CLAIM_PATH = "/internal/v1/agent/model-dispatches/claim";
    public static final String MODEL_DISPATCH_DISPATCH_PATH = "/internal/v1/agent/model-dispatches/dispatch";
    public static final String MODEL_DISPATCH_COMPLETE_PATH = "/internal/v1/agent/model-dispatches/complete";
    private static final String SALES_AUTHENTICATED = InternalServiceAuthFilter.class.getName() + ".salesAuthenticated";

    private static boolean isToolPath(String path) {
        return SALES_SUMMARY_PATH.equals(path) || SALES_PERMIT_PATH.equals(path)
                || PRODUCTS_LIST_PATH.equals(path) || PRODUCTS_DETAIL_PATH.equals(path)
                || ORDERS_LIST_PATH.equals(path) || ORDERS_DETAIL_PATH.equals(path)
                || MODEL_DISPATCH_CLAIM_PATH.equals(path) || MODEL_DISPATCH_DISPATCH_PATH.equals(path)
                || MODEL_DISPATCH_COMPLETE_PATH.equals(path);
    }

    private final InternalServiceAuthenticator authentication;
    private final ApiErrorWriter errors;

    public InternalServiceAuthFilter(InternalServiceAuthenticator authentication, ApiErrorWriter errors) {
        this.authentication = authentication;
        this.errors = errors;
    }

    @Override
    protected boolean shouldNotFilter(HttpServletRequest request) {
        String path = request.getRequestURI().substring(request.getContextPath().length());
        return !"POST".equals(request.getMethod())
                || !("/internal/v1/agent/context".equals(path) || isToolPath(path));
    }

    @Override
    protected void doFilterInternal(HttpServletRequest request, HttpServletResponse response, FilterChain chain)
            throws ServletException, IOException {
        try {
            var keys = Collections.list(request.getHeaders("X-Service-Key"));
            if (keys.size() != 1) throw new BusinessException(ErrorCode.SERVICE_AUTH_FAILED);
            authentication.verifyIncoming(keys.get(0));
        } catch (BusinessException exception) {
            errors.write(request, response, exception.getErrorCode(), null);
            return;
        }
        String path = request.getRequestURI().substring(request.getContextPath().length());
        if (!isToolPath(path)) {
            chain.doFilter(request, response);
            return;
        }
        request.setAttribute(SALES_AUTHENTICATED, Boolean.TRUE);
        try {
            chain.doFilter(request, response);
        } finally {
            request.removeAttribute(SALES_AUTHENTICATED);
        }
    }

    public static void requireSalesAuthentication(HttpServletRequest request) {
        // 即使 MVC 将不同的 URI 表达映射到同一入口，也必须持有过滤器的认证证明。
        if (!Boolean.TRUE.equals(request.getAttribute(SALES_AUTHENTICATED))) {
            throw new BusinessException(ErrorCode.SERVICE_AUTH_FAILED);
        }
    }

    /** 通用内部工具认证断言，复用与销售统计完全一致的服务密钥认证标记。 */
    public static void requireToolAuthentication(HttpServletRequest request) {
        requireSalesAuthentication(request);
    }
}
