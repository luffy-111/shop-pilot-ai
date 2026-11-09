package com.shoppilot.backend.vo;

import com.fasterxml.jackson.annotation.JsonInclude;
import com.fasterxml.jackson.annotation.JsonProperty;

import java.util.List;

@JsonInclude(JsonInclude.Include.ALWAYS)
public record MessageHistoryView(List<MessageView> items, @JsonProperty("page_size") int pageSize,
                                 @JsonProperty("has_more") boolean hasMore,
                                 @JsonProperty("next_before_seq_no") String nextBeforeSeqNo) { }
