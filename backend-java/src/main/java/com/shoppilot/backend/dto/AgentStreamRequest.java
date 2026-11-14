package com.shoppilot.backend.dto;

import com.fasterxml.jackson.annotation.JsonInclude;
import com.fasterxml.jackson.annotation.JsonProperty;
import com.shoppilot.backend.common.exception.BusinessException;
import com.shoppilot.backend.common.exception.ErrorCode;
import tools.jackson.core.JacksonException;
import tools.jackson.databind.json.JsonMapper;

import java.util.List;

/** J01 的八字段实体；requestId 和 Grant 只属于请求头，不进入此对象。 */
@JsonInclude(JsonInclude.Include.ALWAYS)
public record AgentStreamRequest(@JsonProperty("execution_id") String executionId,
        @JsonProperty("conversation_id") String conversationId, @JsonProperty("user_id") String userId,
        @JsonProperty("merchant_id") String merchantId, String question, List<HistoryMessage> history,
        @JsonProperty("resolved_context") ResolvedContext resolvedContext, @JsonProperty("deadline_at") String deadlineAt) {
    public AgentStreamRequest {
        history = List.copyOf(history);
    }

    /** 返回本次实际编码的实体；调用方应保留该字节数组，发送时不得另行序列化。 */
    public byte[] encode(JsonMapper json) {
        byte[] encoded;
        try {
            encoded = json.writeValueAsBytes(this);
        } catch (JacksonException exception) {
            throw new BusinessException(ErrorCode.INTERNAL_ERROR);
        }
        if (encoded.length > 1024 * 1024) throw new BusinessException(ErrorCode.PARAM_INVALID);
        return encoded;
    }

    public record HistoryMessage(String role, String content) {
        @Override public String toString() { return "HistoryMessage[role=" + role + ", 正文已脱敏]"; }
    }

    public record ResolvedContext(@JsonProperty("start_time") String startTime, @JsonProperty("end_time") String endTime,
            @JsonProperty("time_zone") String timeZone,
            @JsonProperty("sales_basis") @JsonInclude(JsonInclude.Include.NON_NULL) String salesBasis,
            @JsonProperty("product_basis") @JsonInclude(JsonInclude.Include.NON_NULL) String productBasis,
            @JsonProperty("refund_basis") @JsonInclude(JsonInclude.Include.NON_NULL) String refundBasis) {
        @Override public String toString() { return "ResolvedContext[上下文已脱敏]"; }
    }

    @Override public String toString() { return "AgentStreamRequest[请求正文已脱敏]"; }
}
