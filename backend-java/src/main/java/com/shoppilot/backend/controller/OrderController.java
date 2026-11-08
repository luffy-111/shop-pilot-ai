package com.shoppilot.backend.controller;

import com.shoppilot.backend.common.auth.LoginPrincipal;
import com.shoppilot.backend.common.response.ApiResponse;
import com.shoppilot.backend.common.web.ReadRequest;
import com.shoppilot.backend.common.web.RequestIdFilter;
import com.shoppilot.backend.dto.OrderListQuery;
import com.shoppilot.backend.service.OrderService;
import com.shoppilot.backend.vo.OrderDetailView;
import com.shoppilot.backend.vo.OrderView;
import com.shoppilot.backend.vo.PageView;
import jakarta.servlet.http.HttpServletRequest;
import org.springframework.http.MediaType;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.RestController;

import java.io.IOException;
import java.util.Set;

@RestController
public class OrderController {
    private final OrderService orders;

    public OrderController(OrderService orders) {
        this.orders = orders;
    }

    @GetMapping(value = "/api/v1/orders", produces = MediaType.APPLICATION_JSON_VALUE)
    public ApiResponse<PageView<OrderView>> list(HttpServletRequest request) throws IOException {
        ReadRequest.validate(request, Set.of("page", "page_size", "order_no", "status", "ordered_start", "ordered_end"));
        var query = OrderListQuery.parse(request.getParameter("page"), request.getParameter("page_size"),
                request.getParameter("order_no"), request.getParameter("status"),
                request.getParameter("ordered_start"), request.getParameter("ordered_end"));
        return ApiResponse.success(orders.list(LoginPrincipal.require(request).requireMerchantId(), query), RequestIdFilter.getRequestId(request));
    }

    @GetMapping(value = "/api/v1/orders/{order_id}", produces = MediaType.APPLICATION_JSON_VALUE)
    public ApiResponse<OrderDetailView> detail(@PathVariable("order_id") String orderId, HttpServletRequest request) throws IOException {
        ReadRequest.validate(request, Set.of());
        return ApiResponse.success(orders.detail(LoginPrincipal.require(request).requireMerchantId(), ReadRequest.positiveId(orderId)),
                RequestIdFilter.getRequestId(request));
    }
}
