package com.shoppilot.backend.vo;

import com.fasterxml.jackson.annotation.JsonProperty;
import com.shoppilot.backend.entity.Product;

import java.math.RoundingMode;
import java.time.format.DateTimeFormatter;
import java.time.format.DateTimeFormatterBuilder;

public record ProductView(String id, String sku, String name, String price, String status,
                          @JsonProperty("created_at") String createdAt, @JsonProperty("updated_at") String updatedAt) {
    private static final DateTimeFormatter UTC = new DateTimeFormatterBuilder().appendInstant(3).toFormatter();

    public static ProductView from(Product product) {
        // 只格式化既有 DECIMAL(12,2) 快照；不重新计算或静默舍入价格。
        return new ProductView(product.id().toString(), product.sku(), product.name(),
                product.price().setScale(2, RoundingMode.UNNECESSARY).toPlainString(), product.status(),
                UTC.format(product.createdAt()), UTC.format(product.updatedAt()));
    }
}
