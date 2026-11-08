package com.shoppilot.backend.controller;

import com.shoppilot.backend.common.auth.LoginPrincipal;
import com.shoppilot.backend.common.exception.BusinessException;
import com.shoppilot.backend.common.exception.ErrorCode;
import com.shoppilot.backend.common.response.ApiResponse;
import com.shoppilot.backend.common.web.RequestIdFilter;
import com.shoppilot.backend.vo.UserView;
import jakarta.servlet.http.HttpServletRequest;
import org.springframework.http.MediaType;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RestController;

@RestController
public class UserController {
    @GetMapping(value = "/api/v1/users/me", produces = MediaType.APPLICATION_JSON_VALUE)
    public ApiResponse<UserView> me(HttpServletRequest request) throws java.io.IOException {
        if (!request.getParameterMap().isEmpty() || request.getInputStream().read() != -1) {
            throw new BusinessException(ErrorCode.PARAM_INVALID);
        }
        return ApiResponse.success(LoginPrincipal.require(request).user(), RequestIdFilter.getRequestId(request));
    }
}
