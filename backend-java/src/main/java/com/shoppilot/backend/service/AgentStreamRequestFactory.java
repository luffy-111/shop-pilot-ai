package com.shoppilot.backend.service;

import com.shoppilot.backend.common.auth.ExecutionIdentity;
import com.shoppilot.backend.common.exception.BusinessException;
import com.shoppilot.backend.common.exception.ErrorCode;
import com.shoppilot.backend.dto.AgentStreamRequest;
import com.shoppilot.backend.dto.StartExecutionCommand;
import com.shoppilot.backend.context.TurnContextService;
import com.shoppilot.backend.mapper.TurnContextMapper.Scope;
import com.shoppilot.backend.mapper.AgentExecutionMapper;
import com.shoppilot.backend.mapper.ChatMessageMapper;
import org.springframework.dao.DataAccessException;
import org.springframework.stereotype.Service;
import tools.jackson.databind.json.JsonMapper;

import java.nio.CharBuffer;
import java.nio.charset.CharacterCodingException;
import java.nio.charset.StandardCharsets;
import java.time.format.DateTimeFormatter;
import java.time.format.DateTimeFormatterBuilder;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Objects;

/** 仅使用 Java 捕获的执行身份和数据库消息装配 J01；不进行 HTTP、Grant 或结束执行操作。 */
@Service
public class AgentStreamRequestFactory {
    private static final DateTimeFormatter TIME = new DateTimeFormatterBuilder().appendInstant(3).toFormatter();
    private static final int ITEM_BYTES = 32 * 1024, HISTORY_BYTES = 128 * 1024, HISTORY_ROUNDS = 10;
    private final AgentExecutionMapper executions;
    private final ChatMessageMapper messages;
    private final JsonMapper json;
    private TurnContextService turns;

    @org.springframework.beans.factory.annotation.Autowired(required = false)
    void turnContext(TurnContextService service) { turns = service; }

    public AgentStreamRequestFactory(AgentExecutionMapper executions, ChatMessageMapper messages, JsonMapper json) {
        this.executions = executions; this.messages = messages; this.json = json;
    }

    public PreparedRequest create(ExecutionIdentity identity, AgentFinishService.ExecutionScope scope) {
        if (identity == null || scope == null) throw new IllegalArgumentException("Missing Java execution context");
        try {
            var row = executions.findOwned(identity.merchantId(), identity.userId(), scope.conversationId(), scope.executionId());
            if (row == null) throw new BusinessException(ErrorCode.RESOURCE_NOT_FOUND);
            if (!Objects.equals(identity.merchantId(), row.getMerchantId()) || !Objects.equals(identity.userId(), row.getUserId())
                    || !Objects.equals(scope.conversationId(), row.getConversationId()) || !Objects.equals(scope.executionId(), row.getId())
                    || !scope.requestId().equals(row.getRequestId()) || !"CHAT_API".equals(row.getExecutionSource())
                    || !"RUNNING".equals(row.getStatus()) || row.getDeadlineAt() == null || row.getDeadlineAt().getNano() % 1_000_000 != 0) {
                throw new BusinessException(ErrorCode.EXECUTION_SCOPE_DENIED);
            }
            // 消息没有独立 user_id；用户归属由上述 execution 三元组及数据库复合外键确定。
            var user = messages.findRole(identity.merchantId(), scope.conversationId(), scope.executionId(), "USER");
            if (user == null || !"USER".equals(user.role()) || !"COMPLETE".equals(user.status()) || user.content() == null
                    || !Objects.equals(identity.merchantId(), user.merchantId()) || !Objects.equals(scope.conversationId(), user.conversationId())
                    || !Objects.equals(scope.executionId(), user.executionId()) || user.seqNo() == null || user.seqNo() <= 0) {
                throw new BusinessException(ErrorCode.EXECUTION_SCOPE_DENIED);
            }
            StartExecutionCommand.validateQuestion(user.content());
            var owned = new Scope(identity.merchantId(), identity.userId(), scope.conversationId());
            if (turns != null && turns.hasBinding(owned, scope.executionId())) {
                var projection = turns.projection(owned, scope.executionId(), scope.requestId(), user.content());
                var request = new AgentStreamRequest(scope.executionId().toString(), scope.conversationId().toString(),
                        identity.userId().toString(), identity.merchantId().toString(), user.content(), List.of(),
                        null, TIME.format(row.getDeadlineAt()));
                var body = json.readTree(request.encode(json)).deepCopy();
                var wire = (tools.jackson.databind.node.ObjectNode) body;
                wire.remove("history");
                wire.remove("resolved_context");
                wire.set("context_binding", json.valueToTree(projection.binding()));
                return new PreparedRequest(scope.requestId(), request, json.writeValueAsBytes(wire), true);
            }
            var history = history(messages.findHistoryRounds(identity.merchantId(), identity.userId(), scope.conversationId(),
                    scope.executionId(), user.seqNo(), ITEM_BYTES, HISTORY_ROUNDS));
            // 当前 Mock 阶段没有 Java 可信工具上下文，不继承未经事实核验的历史 JSON。
            var request = new AgentStreamRequest(scope.executionId().toString(), scope.conversationId().toString(),
                    identity.userId().toString(), identity.merchantId().toString(), user.content(), history, null, TIME.format(row.getDeadlineAt()));
            return new PreparedRequest(scope.requestId(), request, request.encode(json), false);
        } catch (DataAccessException exception) {
            throw new BusinessException(ErrorCode.DATA_SERVICE_UNAVAILABLE);
        }
    }

    private static List<AgentStreamRequest.HistoryMessage> history(List<ChatMessageMapper.HistoryRound> candidates) {
        var selected = new ArrayList<ChatMessageMapper.HistoryRound>();
        int total = 0;
        for (var round : candidates) {
            if (selected.size() == HISTORY_ROUNDS) break;
            int question = contentBytes(round.userContent()), answer = contentBytes(round.assistantContent());
            if (question > ITEM_BYTES || answer > ITEM_BYTES) continue;
            if (question + answer > HISTORY_BYTES - total) break;
            selected.add(round); total += question + answer;
        }
        Collections.reverse(selected);
        var result = new ArrayList<AgentStreamRequest.HistoryMessage>();
        for (var round : selected) {
            result.add(new AgentStreamRequest.HistoryMessage("USER", round.userContent()));
            result.add(new AgentStreamRequest.HistoryMessage("ASSISTANT", round.assistantContent()));
        }
        return result;
    }

    private static int contentBytes(String content) {
        if (content == null) throw new BusinessException(ErrorCode.INTERNAL_ERROR);
        try {
            return StandardCharsets.UTF_8.newEncoder().encode(CharBuffer.wrap(content)).remaining();
        } catch (CharacterCodingException exception) {
            throw new BusinessException(ErrorCode.PARAM_INVALID);
        }
    }

    /** 保存同一 Jackson 配置编码的字节；后续发送只取副本，不更换配置重新序列化。 */
    public static final class PreparedRequest {
        private final String requestId;
        private final AgentStreamRequest request;
        private final byte[] body;
        private final boolean context;
        private PreparedRequest(String requestId, AgentStreamRequest request, byte[] body, boolean context) {
            this.requestId = requestId; this.request = request; this.body = body; this.context = context;
        }
        public boolean context() { return context; }
        public String requestId() { return requestId; }
        public AgentStreamRequest request() { return request; }
        public byte[] body() { return body.clone(); }
        @Override public String toString() { return "PreparedRequest[requestId=" + requestId + ", bytes=" + body.length + "]"; }
    }
}
