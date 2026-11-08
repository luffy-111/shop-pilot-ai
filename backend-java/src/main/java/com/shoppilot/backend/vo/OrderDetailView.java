package com.shoppilot.backend.vo;

import java.util.List;

public record OrderDetailView(OrderView order, List<OrderItemView> items, List<RefundView> refunds) { }
