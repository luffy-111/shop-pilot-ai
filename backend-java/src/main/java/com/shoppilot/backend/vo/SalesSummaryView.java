package com.shoppilot.backend.vo;

import com.fasterxml.jackson.annotation.JsonProperty;

import java.util.List;

public record SalesSummaryView(StatisticsIntervalView interval, String currency, String basis,
                               @JsonProperty("sales_amount") String salesAmount,
                               @JsonProperty("paid_order_count") String paidOrderCount,
                               @JsonProperty("has_data") boolean hasData, List<Daily> daily) {
    public record Daily(@JsonProperty("business_date") String businessDate,
                        @JsonProperty("sales_amount") String salesAmount,
                        @JsonProperty("paid_order_count") String paidOrderCount) { }
}
