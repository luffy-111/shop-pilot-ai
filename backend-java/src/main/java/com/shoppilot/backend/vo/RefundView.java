package com.shoppilot.backend.vo;

import com.fasterxml.jackson.annotation.JsonProperty;
import com.shoppilot.backend.entity.Refund;

import java.math.RoundingMode;
import java.time.format.DateTimeFormatter;
import java.time.format.DateTimeFormatterBuilder;

public record RefundView(String id, @JsonProperty("refund_no") String refundNo, String status, String amount,
                         String reason, @JsonProperty("failure_reason") String failureReason,
                         @JsonProperty("requested_at") String requestedAt, @JsonProperty("succeeded_at") String succeededAt) {
    private static final DateTimeFormatter UTC = new DateTimeFormatterBuilder().appendInstant(3).toFormatter();

    public static RefundView from(Refund refund) {
        return new RefundView(refund.id().toString(), refund.refundNo(), refund.status(),
                refund.amount().setScale(2, RoundingMode.UNNECESSARY).toPlainString(), refund.reason(), refund.failureReason(),
                UTC.format(refund.requestedAt()), refund.succeededAt() == null ? null : UTC.format(refund.succeededAt()));
    }
}
