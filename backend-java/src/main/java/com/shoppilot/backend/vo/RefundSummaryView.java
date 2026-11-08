package com.shoppilot.backend.vo;

import com.fasterxml.jackson.annotation.JsonProperty;

public record RefundSummaryView(StatisticsIntervalView interval, String currency, String basis,
                                @JsonProperty("refund_amount") String refundAmount,
                                @JsonProperty("refund_count") String refundCount,
                                @JsonProperty("refunded_order_count") String refundedOrderCount,
                                @JsonProperty("has_data") boolean hasData) { }
