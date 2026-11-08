package com.shoppilot.backend.entity;

import java.math.BigDecimal;
import java.time.Instant;

public record Refund(Long id, Long merchantId, Long orderId, String refundNo, String status, BigDecimal amount,
                     String reason, String failureReason, Instant requestedAt, Instant succeededAt,
                     Instant createdAt, Instant updatedAt) { }
