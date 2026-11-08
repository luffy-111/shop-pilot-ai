package com.shoppilot.backend.vo;

import com.fasterxml.jackson.annotation.JsonProperty;

import java.util.List;

public record TopProductsView(StatisticsIntervalView interval, String basis,
                              @JsonProperty("top_n") int topN, @JsonProperty("has_data") boolean hasData,
                              List<Item> items) {
    public record Item(int rank, @JsonProperty("product_id") String productId,
                       @JsonProperty("product_name") String productName, String quantity) { }
}
