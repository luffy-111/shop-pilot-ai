package com.shoppilot.backend.vo;

import com.fasterxml.jackson.annotation.JsonProperty;
import com.shoppilot.backend.entity.Order;

import java.math.RoundingMode;
import java.time.Instant;
import java.time.format.DateTimeFormatter;
import java.time.format.DateTimeFormatterBuilder;

public record OrderView(String id, @JsonProperty("order_no") String orderNo, String status,
                        @JsonProperty("order_amount") String orderAmount, @JsonProperty("paid_amount") String paidAmount,
                        @JsonProperty("ordered_at") String orderedAt, @JsonProperty("paid_at") String paidAt,
                        @JsonProperty("completed_at") String completedAt, @JsonProperty("cancelled_at") String cancelledAt,
                        @JsonProperty("created_at") String createdAt, @JsonProperty("updated_at") String updatedAt) {
    private static final DateTimeFormatter UTC = new DateTimeFormatterBuilder().appendInstant(3).toFormatter();

    public static OrderView from(Order order) {
        return new OrderView(order.id().toString(), order.orderNo(), order.status(),
                order.orderAmount().setScale(2, RoundingMode.UNNECESSARY).toPlainString(),
                order.paidAmount().setScale(2, RoundingMode.UNNECESSARY).toPlainString(),
                time(order.orderedAt()), time(order.paidAt()), time(order.completedAt()), time(order.cancelledAt()),
                time(order.createdAt()), time(order.updatedAt()));
    }

    private static String time(Instant value) {
        return value == null ? null : UTC.format(value);
    }
}
