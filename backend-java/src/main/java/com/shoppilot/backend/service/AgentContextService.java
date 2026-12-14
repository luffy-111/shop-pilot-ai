package com.shoppilot.backend.service;

import com.shoppilot.backend.common.exception.BusinessException;
import com.shoppilot.backend.common.exception.ErrorCode;
import com.shoppilot.backend.mapper.ChatMessageMapper;
import com.shoppilot.backend.mapper.ConversationMapper;
import com.shoppilot.backend.vo.AgentContextView;
import org.springframework.dao.DataAccessException;
import org.springframework.stereotype.Service;

import java.time.Clock;
import java.time.format.DateTimeFormatter;
import java.time.format.DateTimeFormatterBuilder;
import java.util.Objects;

@Service
public class AgentContextService {
    @org.springframework.beans.factory.annotation.Autowired
    private DemoPolicy demo;
    private static final DateTimeFormatter TIME = new DateTimeFormatterBuilder().appendInstant(3).toFormatter();
    private final ExecutionGrantService grants;
    private final ConversationMapper conversations;
    private final ChatMessageMapper messages;
    private final Clock clock;

    public AgentContextService(ExecutionGrantService grants, ConversationMapper conversations, ChatMessageMapper messages, Clock clock) {
        this.grants = grants; this.conversations = conversations; this.messages = messages; this.clock = clock;
    }

    public AgentContextView context(String rawGrant, Long executionId, Long conversationId, String requestId) {
        var verified = grants.verifyContext(rawGrant, executionId, conversationId, requestId);
        try {
            var conversation = conversations.findOwnedById(verified.merchantId(), verified.userId(), conversationId);
            if (conversation == null || !Objects.equals(conversation.getId(), conversationId)
                    || !Objects.equals(conversation.getMerchantId(), verified.merchantId())
                    || !Objects.equals(conversation.getUserId(), verified.userId())) {
                throw new BusinessException(ErrorCode.EXECUTION_GRANT_INVALID);
            }
            // 只读取当前执行的 USER，不使用“最新会话消息”查询。
            var question = messages.findRole(verified.merchantId(), conversationId, executionId, "USER");
            if (question == null || !"USER".equals(question.role()) || question.content() == null
                    || !Objects.equals(question.merchantId(), verified.merchantId())
                    || !Objects.equals(question.conversationId(), conversationId)
                    || !Objects.equals(question.executionId(), executionId)) {
                throw new BusinessException(ErrorCode.INTERNAL_ERROR);
            }
            var now = clock.instant();
            if (!now.isBefore(verified.deadlineAt()) || !now.isBefore(verified.grantExpiresAt())) {
                throw new BusinessException(ErrorCode.EXECUTION_GRANT_INVALID);
            }
            return new AgentContextView("CHAT", verified.merchantId().toString(), verified.userId().toString(),
                    executionId.toString(), conversationId.toString(), verified.requestId(), question.content(),
                    verified.allowedActions(), TIME.format(verified.deadlineAt()), TIME.format(verified.grantExpiresAt()),
                    TIME.format(now), null, null,
                    demo == null ? null : demo.limits(verified.merchantId(), verified.userId(), executionId));
        } catch (DataAccessException exception) {
            throw new BusinessException(ErrorCode.DATA_SERVICE_UNAVAILABLE);
        }
    }
}
