package com.shoppilot.backend.controller;

import com.shoppilot.backend.common.auth.BearerTokens;
import com.shoppilot.backend.service.LoginSessionService;
import com.shoppilot.backend.common.auth.LoginPrincipal;
import com.shoppilot.backend.common.exception.BusinessException;
import com.shoppilot.backend.common.exception.ErrorCode;
import com.shoppilot.backend.context.TurnContextService;
import com.shoppilot.backend.dto.TurnRequest;
import com.shoppilot.backend.mapper.AgentExecutionMapper;
import com.shoppilot.backend.mapper.ConversationMapper;
import com.shoppilot.backend.mapper.TurnContextMapper.Scope;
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
    private TurnContextService turns;
    private ConversationMapper conversations;
    private final AgentExecutionMapper executions;
    private final LoginSessionService sessions;
    private java.time.Clock clock;

    @org.springframework.beans.factory.annotation.Autowired(required = false)
    void turnContext(TurnContextService service, ConversationMapper mapper,
                     java.time.Clock time) {
        turns = service;
        conversations = mapper;
        clock = time;
    }

    public AgentExecutionStatusController(AgentExecutionStatusService statuses, AgentExecutionMapper executions,
                                          LoginSessionService sessions) {
        this.executions = executions;
        this.sessions = sessions;
        this.statuses = statuses;
    }

    // 在状态查询可能触发恢复之前，先验证执行所属的会话。
    private void requireVisitorExecution(HttpServletRequest request, LoginPrincipal principal, Long id) {
        if (!principal.demoMerchant()) return;
        var row = executions.findStatusByOwner(principal.requireMerchantId(), Long.valueOf(principal.user().id()), id);
        if (row == null) throw new BusinessException(ErrorCode.RESOURCE_NOT_FOUND);
        sessions.requireDemoConversation(BearerTokens.read(request), row.conversationId());
    }

    @GetMapping(value = "/api/v1/agent-executions/{execution_id}", produces = MediaType.APPLICATION_JSON_VALUE)
    public ApiResponse<ExecutionView> status(@PathVariable("execution_id") String executionId,
                                             HttpServletRequest request) throws IOException {
        ReadRequest.validate(request, Set.of());
        Long id = ReadRequest.positiveId(executionId);
        var principal = LoginPrincipal.require(request);
        requireVisitorExecution(request, principal, id);
        var result = statuses.status(principal.requireMerchantId(), Long.valueOf(principal.user().id()), id);
        if (Set.of("CLARIFY_REQUIRED", "CLARIFY_CLOSED").contains(result.status())) {
            throw new BusinessException(ErrorCode.CLIENT_PROTOCOL_UPGRADE_REQUIRED);
        }
        return ApiResponse.success(result, RequestIdFilter.getRequestId(request));
    }

    @GetMapping(value = "/api/v2/agent-executions/{execution_id}", produces = MediaType.APPLICATION_JSON_VALUE)
    public ApiResponse<?> statusV2(@PathVariable("execution_id") String executionId, HttpServletRequest request) throws IOException {
        var principal = LoginPrincipal.require(request);
        ReadRequest.validate(request, Set.of());
        if (turns == null || !turns.enabled()) throw new BusinessException(ErrorCode.AGENT_UNAVAILABLE);
        long merchant = principal.requireMerchantId(), user = Long.parseLong(principal.user().id());
        long id = ReadRequest.positiveId(executionId);
        requireVisitorExecution(request, principal, id);
        var result = statuses.readOnlyStatus(merchant, user, id);
        return statusV2Response(merchant, user, result, request);
    }

    @GetMapping(value = "/api/v2/conversations/{conversation_id}/executions/by-client-request-id/{client_request_id}",
            produces = MediaType.APPLICATION_JSON_VALUE)
    public ApiResponse<?> statusByRequest(@PathVariable("conversation_id") String conversationId,
                                         @PathVariable("client_request_id") String clientRequestId,
                                         HttpServletRequest request) throws IOException {
        var principal = LoginPrincipal.require(request);
        ReadRequest.validate(request, Set.of());
        if (turns == null || !turns.enabled()) throw new BusinessException(ErrorCode.AGENT_UNAVAILABLE);
        TurnRequest.requireRequestId(clientRequestId);
        var conversation = ReadRequest.positiveId(conversationId);
        long merchant = principal.requireMerchantId(), user = Long.parseLong(principal.user().id());
        if (principal.demoMerchant()) sessions.requireDemoConversation(BearerTokens.read(request), conversation);
        var row = executions.findClient(merchant, user, conversation, clientRequestId);
        if (row == null) throw new BusinessException(ErrorCode.RESOURCE_NOT_FOUND);
        var result = statuses.readOnlyStatus(merchant, user, row.getId());
        return statusV2Response(merchant, user, result, request);
    }

    private ApiResponse<?> statusV2Response(long merchant, long user, ExecutionView result, HttpServletRequest request) {
        long id = Long.parseLong(result.id());
        var meta = turns.publicResult(new Scope(merchant, user, Long.parseLong(result.conversationId())), id, clock.instant());
        var fields = new java.util.LinkedHashMap<String, Object>();
        fields.put("id", result.id()); fields.put("conversation_id", result.conversationId());
        fields.put("client_request_id", result.clientRequestId()); fields.put("status", result.status());
        fields.put("started_at", result.startedAt()); fields.put("deadline_at", result.deadlineAt());
        fields.put("finished_at", result.finishedAt()); fields.put("duration_ms", result.durationMs());
        fields.put("prompt_tokens", result.promptTokens()); fields.put("completion_tokens", result.completionTokens());
        fields.put("assistant_message_id", result.assistantMessageId()); fields.put("error_code", result.errorCode());
        fields.put("error_message", result.errorMessage());
        fields.put("tool_names", result.toolNames());
        fields.put("result_kind", meta.kind());
        return ApiResponse.success(fields, RequestIdFilter.getRequestId(request));
    }

    @GetMapping(value = "/api/v2/conversations/{conversation_id}/clarification", produces = MediaType.APPLICATION_JSON_VALUE)
    public ApiResponse<?> clarification(@PathVariable("conversation_id") String conversationId,
                                        HttpServletRequest request) throws IOException {
        var principal = LoginPrincipal.require(request);
        ReadRequest.validate(request, Set.of());
        if (turns == null || !turns.enabled()) throw new BusinessException(ErrorCode.AGENT_UNAVAILABLE);
        long merchant = principal.requireMerchantId(), user = Long.parseLong(principal.user().id());
        long id = ReadRequest.positiveId(conversationId);
        if (principal.demoMerchant()) sessions.requireDemoConversation(BearerTokens.read(request), id);
        if (conversations.findOwnedById(merchant, user, id) == null) throw new BusinessException(ErrorCode.RESOURCE_NOT_FOUND);
        return ApiResponse.success(turns.currentClarification(new Scope(merchant, user, id), clock.instant()), RequestIdFilter.getRequestId(request));
    }
}
