package com.shoppilot.backend.controller;

import com.shoppilot.backend.common.auth.LoginPrincipal;
import com.shoppilot.backend.common.response.ApiResponse;
import com.shoppilot.backend.common.web.ReadRequest;
import com.shoppilot.backend.common.web.RequestIdFilter;
import com.shoppilot.backend.dto.ProductListQuery;
import com.shoppilot.backend.service.ProductService;
import com.shoppilot.backend.vo.PageView;
import com.shoppilot.backend.vo.ProductView;
import jakarta.servlet.http.HttpServletRequest;
import org.springframework.http.MediaType;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.RestController;

import java.io.IOException;
import java.util.Set;

@RestController
public class ProductController {
    private final ProductService products;

    public ProductController(ProductService products) {
        this.products = products;
    }

    @GetMapping(value = "/api/v1/products", produces = MediaType.APPLICATION_JSON_VALUE)
    public ApiResponse<PageView<ProductView>> list(HttpServletRequest request) throws IOException {
        ReadRequest.validate(request, Set.of("page", "page_size", "keyword", "sku", "status"));
        var query = ProductListQuery.parse(request.getParameter("page"), request.getParameter("page_size"),
                request.getParameter("keyword"), request.getParameter("sku"), request.getParameter("status"));
        return ApiResponse.success(products.list(LoginPrincipal.require(request).requireMerchantId(), query),
                RequestIdFilter.getRequestId(request));
    }

    @GetMapping(value = "/api/v1/products/{product_id}", produces = MediaType.APPLICATION_JSON_VALUE)
    public ApiResponse<ProductView> detail(@PathVariable("product_id") String productId, HttpServletRequest request) throws IOException {
        ReadRequest.validate(request, Set.of());
        return ApiResponse.success(products.detail(LoginPrincipal.require(request).requireMerchantId(), ReadRequest.positiveId(productId)),
                RequestIdFilter.getRequestId(request));
    }
}
