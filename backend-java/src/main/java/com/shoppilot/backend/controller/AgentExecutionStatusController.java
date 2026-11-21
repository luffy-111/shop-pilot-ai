package com.shoppilot.backend.controller;

import com.shoppilot.backend.common.auth.LoginPrincipal;
import com.shoppilot.backend.common.response.ApiResponse;
import com.shoppilot.backend.common.web.ReadRequest;
import com.shoppilot.backend.common.web.RequestIdFilter;
import com.shoppilot.backend.service.AgentExecutionStatusService;
import com.shoppilot.backend.vo.ExecutionView;
import jakarta.servlet.http.HttpServletRequest;
import org.springframework.http.MediaType;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.RestController;

import java.io.IOException;
import java.util.Set;

@RestController
public class AgentExecutionStatusController {
    private final AgentExecutionStatusService statuses;

    public AgentExecutionStatusController(AgentExecutionStatusService statuses) {
        this.statuses = statuses;
    }

    @GetMapping(value = "/api/v1/agent-executions/{execution_id}", produces = MediaType.APPLICATION_JSON_VALUE)
    public ApiResponse<ExecutionView> status(@PathVariable("execution_id") String executionId,
                                             HttpServletRequest request) throws IOException {
        ReadRequest.validate(request, Set.of());
        Long id = ReadRequest.positiveId(executionId);
        var principal = LoginPrincipal.require(request);
        var result = statuses.status(principal.requireMerchantId(), Long.valueOf(principal.user().id()), id);
        return ApiResponse.success(result, RequestIdFilter.getRequestId(request));
    }
}
