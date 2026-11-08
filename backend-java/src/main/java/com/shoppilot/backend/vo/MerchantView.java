package com.shoppilot.backend.vo;

import com.fasterxml.jackson.annotation.JsonProperty;
import com.shoppilot.backend.entity.Merchant;

import java.time.format.DateTimeFormatter;
import java.time.format.DateTimeFormatterBuilder;

public record MerchantView(String id, @JsonProperty("merchant_code") String merchantCode, String name, String status,
                           @JsonProperty("created_at") String createdAt, @JsonProperty("updated_at") String updatedAt) {
    private static final DateTimeFormatter UTC = new DateTimeFormatterBuilder().appendInstant(3).toFormatter();

    public static MerchantView from(Merchant merchant) {
        return new MerchantView(merchant.id().toString(), merchant.merchantCode(), merchant.name(), merchant.status(),
                UTC.format(merchant.createdAt()), UTC.format(merchant.updatedAt()));
    }
}
