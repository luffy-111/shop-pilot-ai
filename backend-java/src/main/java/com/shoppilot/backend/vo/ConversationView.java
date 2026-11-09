package com.shoppilot.backend.vo;

import com.fasterxml.jackson.annotation.JsonProperty;
import com.shoppilot.backend.entity.Conversation;

import java.time.format.DateTimeFormatter;
import java.time.format.DateTimeFormatterBuilder;

public record ConversationView(String id, String title, @JsonProperty("created_at") String createdAt,
                               @JsonProperty("updated_at") String updatedAt) {
    private static final DateTimeFormatter UTC = new DateTimeFormatterBuilder().appendInstant(3).toFormatter();

    public static ConversationView from(Conversation conversation) {
        return new ConversationView(conversation.getId().toString(), conversation.getTitle(),
                UTC.format(conversation.getCreatedAt()), UTC.format(conversation.getUpdatedAt()));
    }
}
