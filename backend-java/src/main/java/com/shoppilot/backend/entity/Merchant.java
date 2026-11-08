package com.shoppilot.backend.entity;

import java.time.Instant;

public record Merchant(Long id, String merchantCode, String name, String status, Instant createdAt, Instant updatedAt) { }
