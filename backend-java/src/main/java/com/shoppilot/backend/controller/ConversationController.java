package com.shoppilot.backend.controller;

import com.shoppilot.backend.common.auth.BearerTokens;
import com.shoppilot.backend.service.LoginSessionService;
import com.shoppilot.backend.common.auth.LoginPrincipal;
import com.shoppilot.backend.common.exception.BusinessException;
import com.shoppilot.backend.common.exception.ErrorCode;
import com.shoppilot.backend.common.response.ApiResponse;
import com.shoppilot.backend.common.web.RequestIdFilter;
import com.shoppilot.backend.common.web.ReadRequest;
import com.shoppilot.backend.dto.ConversationListQuery;
import com.shoppilot.backend.dto.CreateConversationRequest;
import com.shoppilot.backend.dto.MessageListQuery;
import com.shoppilot.backend.service.ConversationService;
import com.shoppilot.backend.vo.ConversationView;
import com.shoppilot.backend.vo.PageView;
import com.shoppilot.backend.vo.MessageHistoryView;
import jakarta.servlet.http.HttpServletRequest;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.ResponseStatus;
import org.springframework.web.bind.annotation.RestController;

import java.io.IOException;
import java.util.Set;

@RestController
public class ConversationController {
    private final ConversationService conversations;

    private final LoginSessionService sessions;

    public ConversationController(ConversationService conversations, LoginSessionService sessions) {
        this.sessions = sessions;
        this.conversations = conversations;
    }

    @GetMapping(value = "/api/v1/conversations/{conversation_id}/messages", produces = MediaType.APPLICATION_JSON_VALUE)
    public ApiResponse<MessageHistoryView> messages(@PathVariable("conversation_id") String conversationId,
            @RequestParam(name = "page_size", required = false) String pageSize,
            @RequestParam(name = "before_seq_no", required = false) String beforeSeqNo, HttpServletRequest request) throws IOException {
        ReadRequest.validate(request, Set.of("page_size", "before_seq_no"));
        Long id = ReadRequest.positiveId(conversationId);
        var query = MessageListQuery.parse(pageSize, beforeSeqNo);
        var principal = LoginPrincipal.require(request);
        if (principal.demoMerchant()) sessions.requireDemoConversation(BearerTokens.read(request), id);
        var result = conversations.messages(principal.requireMerchantId(), Long.valueOf(principal.user().id()), id, query);
        return ApiResponse.success(result, RequestIdFilter.getRequestId(request));
    }

    @GetMapping(value = "/api/v1/conversations", produces = MediaType.APPLICATION_JSON_VALUE)
    public ApiResponse<PageView<ConversationView>> list(@RequestParam(required = false) String page,
            @RequestParam(name = "page_size", required = false) String pageSize, HttpServletRequest request) throws IOException {
        ReadRequest.validate(request, Set.of("page", "page_size"));
        var query = ConversationListQuery.parse(page, pageSize);
        var principal = LoginPrincipal.require(request);
        var merchant = principal.requireMerchantId();
        var user = Long.valueOf(principal.user().id());
        var result = principal.demoMerchant()
                ? conversations.listVisitor(merchant, user, query, sessions.demoConversations(BearerTokens.read(request)))
                : conversations.list(merchant, user, query);
        return ApiResponse.success(result, RequestIdFilter.getRequestId(request));
    }

    @ResponseStatus(HttpStatus.CREATED)
    @PostMapping(value = "/api/v1/conversations", consumes = MediaType.APPLICATION_JSON_VALUE, produces = MediaType.APPLICATION_JSON_VALUE)
    public ApiResponse<ConversationView> create(@RequestBody CreateConversationRequest request, HttpServletRequest servletRequest) {
        if (!servletRequest.getParameterMap().isEmpty()) throw new BusinessException(ErrorCode.PARAM_INVALID);
        var principal = LoginPrincipal.require(servletRequest);
        var result = conversations.create(principal.requireMerchantId(), Long.valueOf(principal.user().id()), request);
        if (principal.demoMerchant()) sessions.bindDemoConversation(BearerTokens.read(servletRequest), result.id());
        return ApiResponse.success(result, RequestIdFilter.getRequestId(servletRequest));
    }
}
