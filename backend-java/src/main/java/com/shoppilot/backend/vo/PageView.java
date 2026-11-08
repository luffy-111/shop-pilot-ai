package com.shoppilot.backend.vo;

import com.fasterxml.jackson.annotation.JsonProperty;

import java.util.List;

public record PageView<T>(List<T> items, int page, @JsonProperty("page_size") int pageSize, String total) { }
