package com.shoppilot.backend.vo;

import com.fasterxml.jackson.annotation.JsonProperty;
import com.shoppilot.backend.entity.OrderItem;

import java.math.RoundingMode;

public record OrderItemView(String id, @JsonProperty("line_no") Long lineNo,
                            @JsonProperty("product_id") String productId, @JsonProperty("product_name") String productName,
                            @JsonProperty("unit_price") String unitPrice, Long quantity,
                            @JsonProperty("line_amount") String lineAmount) {
    public static OrderItemView from(OrderItem item) {
        // 直接返回历史快照，不读取当前商品或重新计算明细金额。
        return new OrderItemView(item.id().toString(), item.lineNo(), item.productId().toString(), item.productName(),
                item.unitPrice().setScale(2, RoundingMode.UNNECESSARY).toPlainString(), item.quantity(),
                item.lineAmount().setScale(2, RoundingMode.UNNECESSARY).toPlainString());
    }
}
