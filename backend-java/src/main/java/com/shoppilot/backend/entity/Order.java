package com.shoppilot.backend.entity;

import java.math.BigDecimal;
import java.time.Instant;

public record Order(Long id, Long merchantId, String orderNo, String status, BigDecimal orderAmount,
                    BigDecimal paidAmount, Instant orderedAt, Instant paidAt, Instant completedAt,
                    Instant cancelledAt, Instant createdAt, Instant updatedAt) { }
