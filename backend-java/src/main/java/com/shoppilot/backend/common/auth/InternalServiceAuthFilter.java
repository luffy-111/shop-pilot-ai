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
    private final InternalServiceAuthenticator authentication;
    private final ApiErrorWriter errors;

    public InternalServiceAuthFilter(InternalServiceAuthenticator authentication, ApiErrorWriter errors) {
        this.authentication = authentication;
        this.errors = errors;
    }

    @Override
    protected boolean shouldNotFilter(HttpServletRequest request) {
        String path = request.getRequestURI().substring(request.getContextPath().length());
        return !"POST".equals(request.getMethod()) || !"/internal/v1/agent/context".equals(path);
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
        chain.doFilter(request, response);
    }
}
