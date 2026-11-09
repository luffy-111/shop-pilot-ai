package com.shoppilot.backend.entity;

import java.time.Instant;

/** 只读消息映射；来源 JSON 在公开响应边界校验并投影，不直接序列化此对象。 */
public record ChatMessage(Long id, Long merchantId, Long conversationId, Long executionId, Long seqNo,
                          String role, String content, String status, String sourcesJson,
                          Instant createdAt, Instant updatedAt) { }
