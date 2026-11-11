package com.shoppilot.backend.controller;

import com.shoppilot.backend.common.exception.BusinessException;
import com.shoppilot.backend.common.exception.ErrorCode;
import com.shoppilot.backend.common.response.ApiResponse;
import com.shoppilot.backend.common.web.ReadRequest;
import com.shoppilot.backend.common.web.RequestIdFilter;
import com.shoppilot.backend.dto.AgentContextRequest;
import com.shoppilot.backend.service.AgentContextService;
import com.shoppilot.backend.vo.AgentContextView;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import org.springframework.http.MediaType;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RestController;

import java.util.Collections;

@RestController
public class InternalAgentContextController {
    private final AgentContextService contexts;

    public InternalAgentContextController(AgentContextService contexts) { this.contexts = contexts; }

    @PostMapping(value = "/internal/v1/agent/context", consumes = MediaType.APPLICATION_JSON_VALUE,
            produces = MediaType.APPLICATION_JSON_VALUE)
    public ApiResponse<AgentContextView> context(@RequestBody AgentContextRequest body,
            HttpServletRequest request, HttpServletResponse response) {
        if (!request.getParameterMap().isEmpty()) throw new BusinessException(ErrorCode.PARAM_INVALID);
        body.validatePurpose();
        String raw = singleHeader(request, "X-Execution-Grant", ErrorCode.EXECUTION_GRANT_INVALID);
        String requestId = singleHeader(request, "X-Request-ID", ErrorCode.PARAM_INVALID);
        var result = contexts.context(raw, ReadRequest.positiveId(body.executionId()),
                ReadRequest.positiveId(body.conversationId()), requestId);
        // 此前所有认证、授权及执行归属检查成功，才采用原执行 ID。
        RequestIdFilter.adoptVerifiedInternalRequestId(request, response, result.requestId());
        return ApiResponse.success(result, RequestIdFilter.getRequestId(request));
    }

    private static String singleHeader(HttpServletRequest request, String name, ErrorCode error) {
        var values = Collections.list(request.getHeaders(name));
        if (values.size() != 1) throw new BusinessException(error);
        return values.get(0);
    }
}
