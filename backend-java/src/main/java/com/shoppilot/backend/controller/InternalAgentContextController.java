package com.shoppilot.backend.controller;

import com.shoppilot.backend.common.exception.BusinessException;
import com.shoppilot.backend.common.exception.ErrorCode;
import com.shoppilot.backend.common.response.ApiResponse;
import com.shoppilot.backend.common.web.ReadRequest;
import com.shoppilot.backend.common.web.RequestIdFilter;
import com.shoppilot.backend.dto.AgentContextRequest;
import com.shoppilot.backend.dto.TurnRequest;
import com.shoppilot.backend.context.TurnContextService;
import com.shoppilot.backend.mapper.TurnContextMapper.Scope;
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
    private TurnContextService turns;
    private tools.jackson.databind.json.JsonMapper json;

    @org.springframework.beans.factory.annotation.Autowired(required = false)
    void turnContext(TurnContextService service, tools.jackson.databind.json.JsonMapper mapper) {
        turns = service;
        json = mapper;
    }

    public InternalAgentContextController(AgentContextService contexts) { this.contexts = contexts; }

    @PostMapping(value = "/internal/v1/agent/context", consumes = MediaType.APPLICATION_JSON_VALUE,
            produces = MediaType.APPLICATION_JSON_VALUE)
    public ApiResponse<?> context(@RequestBody AgentContextRequest body,
            HttpServletRequest request, HttpServletResponse response) {
        if (!request.getParameterMap().isEmpty()) throw new BusinessException(ErrorCode.PARAM_INVALID);
        body.validatePurpose();
        String raw = singleHeader(request, "X-Execution-Grant", ErrorCode.EXECUTION_GRANT_INVALID);
        String requestId = singleHeader(request, "X-Request-ID", ErrorCode.PARAM_INVALID);
        var result = contexts.context(raw, ReadRequest.positiveId(body.executionId()),
                ReadRequest.positiveId(body.conversationId()), requestId);
        // 此前所有认证、授权及执行归属检查成功，才采用原执行 ID。
        var profiles = Collections.list(request.getHeaders("X-ShopPilot-Internal-SSE"));
        boolean contextBound = result.allowedActions().size() == 2;
        if (contextBound || !profiles.isEmpty()) {
            if (!contextBound || !profiles.equals(java.util.List.of(TurnRequest.PROFILE)) || turns == null || !turns.enabled()) {
                throw new BusinessException(ErrorCode.EXECUTION_SCOPE_DENIED);
            }
            var scope = new Scope(Long.parseLong(result.merchantId()), Long.parseLong(result.userId()), Long.parseLong(result.conversationId()));
            var data = (tools.jackson.databind.node.ObjectNode) json.valueToTree(result);
            var projection = turns.projection(scope, Long.parseLong(result.executionId()), result.requestId(), result.question());
            data.set("context_binding", json.valueToTree(projection.binding()));
            data.set("context_projection", json.valueToTree(projection.projection()));
            data.set("clarification_projection", json.valueToTree(projection.clarification()));
            data.put("projection_digest", projection.digest());
            response.setHeader("X-ShopPilot-Internal-SSE", TurnRequest.PROFILE);
            RequestIdFilter.adoptVerifiedInternalRequestId(request, response, result.requestId());
            return ApiResponse.success(data, RequestIdFilter.getRequestId(request));
        }
        RequestIdFilter.adoptVerifiedInternalRequestId(request, response, result.requestId());
        return ApiResponse.success(result, RequestIdFilter.getRequestId(request));
    }

    private static String singleHeader(HttpServletRequest request, String name, ErrorCode error) {
        var values = Collections.list(request.getHeaders(name));
        if (values.size() != 1) throw new BusinessException(error);
        return values.get(0);
    }
}
