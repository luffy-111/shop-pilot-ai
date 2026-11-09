package com.shoppilot.backend.vo;

import com.fasterxml.jackson.annotation.JsonInclude;
import com.fasterxml.jackson.annotation.JsonProperty;
import com.shoppilot.backend.entity.ChatMessage;
import tools.jackson.databind.json.JsonMapper;

import java.time.format.DateTimeFormatter;
import java.time.format.DateTimeFormatterBuilder;
import java.util.List;

@JsonInclude(JsonInclude.Include.ALWAYS)
public record MessageView(String id, @JsonProperty("execution_id") String executionId,
                          @JsonProperty("seq_no") String seqNo, String role, String content,
                          String status, List<SourceView> sources, @JsonProperty("created_at") String createdAt) {
    private static final DateTimeFormatter UTC = new DateTimeFormatterBuilder().appendInstant(3).toFormatter();

    public static MessageView from(ChatMessage message, JsonMapper json) {
        return new MessageView(message.id().toString(), message.executionId().toString(), message.seqNo().toString(),
                message.role(), message.content(), message.status(), SourceView.readSnapshot(message.sourcesJson(), json),
                UTC.format(message.createdAt()));
    }
}
