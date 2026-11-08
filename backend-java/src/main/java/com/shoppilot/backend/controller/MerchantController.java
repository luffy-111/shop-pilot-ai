package com.shoppilot.backend.controller;

import com.shoppilot.backend.common.auth.LoginPrincipal;
import com.shoppilot.backend.common.response.ApiResponse;
import com.shoppilot.backend.common.web.ReadRequest;
import com.shoppilot.backend.common.web.RequestIdFilter;
import com.shoppilot.backend.service.MerchantService;
import com.shoppilot.backend.vo.MerchantView;
import jakarta.servlet.http.HttpServletRequest;
import org.springframework.http.MediaType;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RestController;

import java.io.IOException;
import java.util.Set;

@RestController
public class MerchantController {
    private final MerchantService merchants;

    public MerchantController(MerchantService merchants) {
        this.merchants = merchants;
    }

    @GetMapping(value = "/api/v1/merchants/me", produces = MediaType.APPLICATION_JSON_VALUE)
    public ApiResponse<MerchantView> me(HttpServletRequest request) throws IOException {
        ReadRequest.validate(request, Set.of());
        return ApiResponse.success(merchants.current(LoginPrincipal.require(request).requireMerchantId()),
                RequestIdFilter.getRequestId(request));
    }
}
