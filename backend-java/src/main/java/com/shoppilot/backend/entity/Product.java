package com.shoppilot.backend.entity;

import java.math.BigDecimal;
import java.time.Instant;

public record Product(Long id, Long merchantId, String sku, String name, BigDecimal price, String status,
                      Instant createdAt, Instant updatedAt) { }
