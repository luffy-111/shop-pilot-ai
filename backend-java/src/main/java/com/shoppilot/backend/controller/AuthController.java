package com.shoppilot.backend.controller;

import com.shoppilot.backend.common.exception.BusinessException;
import com.shoppilot.backend.common.auth.BearerTokens;
import com.shoppilot.backend.common.exception.ErrorCode;
import com.shoppilot.backend.common.response.ApiResponse;
import com.shoppilot.backend.common.web.RequestIdFilter;
import com.shoppilot.backend.dto.LoginRequest;
import com.shoppilot.backend.service.AuthService;
import com.shoppilot.backend.service.LoginSessionService;
import com.shoppilot.backend.vo.LoginResponse;
import com.shoppilot.backend.vo.LogoutResponse;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.validation.Valid;
import org.springframework.http.MediaType;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

@RestController
@RequestMapping("/api/v1/auth")
public class AuthController {
    private final AuthService auth;
    private final LoginSessionService sessions;

    public AuthController(AuthService auth, LoginSessionService sessions) {
        this.auth = auth;
        this.sessions = sessions;
    }

    @PostMapping(value = "/logout", produces = MediaType.APPLICATION_JSON_VALUE)
    public ApiResponse<LogoutResponse> logout(HttpServletRequest request) throws java.io.IOException {
        if (!request.getParameterMap().isEmpty() || request.getInputStream().read() != -1) {
            throw new BusinessException(ErrorCode.PARAM_INVALID);
        }
        sessions.logout(BearerTokens.read(request));
        return ApiResponse.success(new LogoutResponse(true), RequestIdFilter.getRequestId(request));
    }

    @PostMapping(value = "/login", consumes = MediaType.APPLICATION_JSON_VALUE, produces = MediaType.APPLICATION_JSON_VALUE)
    public ApiResponse<LoginResponse> login(@Valid @RequestBody LoginRequest request, HttpServletRequest servletRequest) {
        if (!servletRequest.getParameterMap().isEmpty()) {
            throw new BusinessException(ErrorCode.PARAM_INVALID);
        }
        return ApiResponse.success(auth.login(request), RequestIdFilter.getRequestId(servletRequest));
    }
}
