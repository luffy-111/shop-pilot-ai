package com.shoppilot.backend.vo;

import com.fasterxml.jackson.annotation.JsonInclude;
import com.fasterxml.jackson.annotation.JsonProperty;
import com.shoppilot.backend.common.exception.BusinessException;
import com.shoppilot.backend.common.exception.ErrorCode;
import com.shoppilot.backend.mapper.AgentExecutionMapper.StatusRow;

import java.time.Instant;
import java.time.format.DateTimeFormatter;
import java.time.format.DateTimeFormatterBuilder;
import java.util.List;

@JsonInclude(JsonInclude.Include.ALWAYS)
public record ExecutionView(String id, @JsonProperty("conversation_id") String conversationId,
                            @JsonProperty("client_request_id") String clientRequestId, String status,
                            @JsonProperty("started_at") String startedAt, @JsonProperty("deadline_at") String deadlineAt,
                            @JsonProperty("finished_at") String finishedAt, @JsonProperty("duration_ms") String durationMs,
                            @JsonProperty("prompt_tokens") String promptTokens, @JsonProperty("completion_tokens") String completionTokens,
                            @JsonProperty("assistant_message_id") String assistantMessageId,
                            @JsonProperty("error_code") String errorCode, @JsonProperty("error_message") String errorMessage,
                            @JsonProperty("tool_names") List<String> toolNames) {
    private static final DateTimeFormatter UTC = new DateTimeFormatterBuilder().appendInstant(3).toFormatter();

    public ExecutionView {
        toolNames = List.copyOf(toolNames);
    }

    public static ExecutionView from(StatusRow row, List<String> toolNames) {
        var code = publicError(row.errorCode());
        return new ExecutionView(row.id().toString(), row.conversationId().toString(), row.clientRequestId(), row.status(),
                UTC.format(row.startedAt()), UTC.format(row.deadlineAt()), time(row.finishedAt()), decimal(row.durationMs()),
                decimal(row.promptTokens()), decimal(row.completionTokens()), decimal(row.assistantMessageId()),
                code == null ? null : code.getCode(), code == null || row.errorMessage() == null ? null : code.getMessage(),
                toolNames);
    }

    private static ErrorCode publicError(String value) {
        if (value == null) return null;
        try {
            // 公开提示只使用稳定错误码的脱敏文案，避免将异常或旧记录中的原始内容带出。
            return ErrorCode.valueOf(value);
        } catch (IllegalArgumentException exception) {
            throw new BusinessException(ErrorCode.INTERNAL_ERROR);
        }
    }

    private static String time(Instant value) {
        return value == null ? null : UTC.format(value);
    }

    private static String decimal(Long value) {
        return value == null ? null : value.toString();
    }
}
