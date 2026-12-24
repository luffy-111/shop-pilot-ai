package com.shoppilot.backend.controller;

import com.shoppilot.backend.common.auth.LoginPrincipal;
import com.shoppilot.backend.common.response.ApiResponse;
import com.shoppilot.backend.common.web.ReadRequest;
import com.shoppilot.backend.common.web.RequestIdFilter;
import com.shoppilot.backend.service.DemoQuotaService;
import com.shoppilot.backend.vo.DemoQuotaView;
import jakarta.servlet.http.HttpServletRequest;
import org.springframework.http.MediaType;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RestController;

import java.io.IOException;
import java.util.Set;

/** Demo 当日共享提问额度只读查询入口。 */
@RestController
public class DemoQuotaController {
    private final DemoQuotaService quota;

    public DemoQuotaController(DemoQuotaService quota) {
        this.quota = quota;
    }

    @GetMapping(value = "/api/v1/demo/quota", produces = MediaType.APPLICATION_JSON_VALUE)
    public ApiResponse<DemoQuotaView> current(HttpServletRequest request) throws IOException {
        ReadRequest.validate(request, Set.of());
        return ApiResponse.success(quota.current(LoginPrincipal.require(request)), RequestIdFilter.getRequestId(request));
    }
}
