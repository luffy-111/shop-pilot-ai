package com.shoppilot.backend.entity;

import java.math.BigDecimal;
import java.time.Instant;

public record OrderItem(Long id, Long merchantId, Long orderId, Long lineNo, Long productId, String productName,
                        BigDecimal unitPrice, Long quantity, BigDecimal lineAmount, Instant createdAt, Instant updatedAt) { }
