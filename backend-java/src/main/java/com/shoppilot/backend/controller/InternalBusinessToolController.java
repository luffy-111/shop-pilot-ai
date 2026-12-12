package com.shoppilot.backend.controller;

import com.shoppilot.backend.common.auth.InternalServiceAuthFilter;
import com.shoppilot.backend.common.exception.BusinessException;
import com.shoppilot.backend.common.exception.ErrorCode;
import com.shoppilot.backend.common.response.ApiResponse;
import com.shoppilot.backend.common.web.RequestIdFilter;
import com.shoppilot.backend.dto.BusinessToolRequests.GetOrderDetailRequest;
import com.shoppilot.backend.dto.BusinessToolRequests.GetProductDetailRequest;
import com.shoppilot.backend.dto.BusinessToolRequests.ListOrdersRequest;
import com.shoppilot.backend.dto.BusinessToolRequests.ListProductsRequest;
import com.shoppilot.backend.service.BusinessReadOnlyToolService;
import com.shoppilot.backend.service.ExecutionGrantService;
import com.shoppilot.backend.vo.BusinessToolViews.OrderDetailToolView;
import com.shoppilot.backend.vo.BusinessToolViews.OrderListToolView;
import com.shoppilot.backend.vo.BusinessToolViews.ProductDetailToolView;
import com.shoppilot.backend.vo.BusinessToolViews.ProductListToolView;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import org.springframework.http.MediaType;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RestController;
import tools.jackson.core.JacksonException;
import tools.jackson.core.StreamReadFeature;
import tools.jackson.databind.DeserializationFeature;
import tools.jackson.databind.ObjectReader;
import tools.jackson.databind.json.JsonMapper;

import java.io.IOException;
import java.util.Collections;

/**
 * 内部商品与订单只读业务工具入口；复用服务密钥认证过滤器与执行 Grant 绑定校验。
 */
@RestController
public class InternalBusinessToolController {
    private final ExecutionGrantService grants;
    private final BusinessReadOnlyToolService tools;
    private final ObjectReader listProductsReader;
    private final ObjectReader productDetailReader;
    private final ObjectReader listOrdersReader;
    private final ObjectReader orderDetailReader;

    public InternalBusinessToolController(ExecutionGrantService grants, BusinessReadOnlyToolService tools, JsonMapper json) {
        this.grants = grants;
        this.tools = tools;
        this.listProductsReader = strictReader(json, ListProductsRequest.class);
        this.productDetailReader = strictReader(json, GetProductDetailRequest.class);
        this.listOrdersReader = strictReader(json, ListOrdersRequest.class);
        this.orderDetailReader = strictReader(json, GetOrderDetailRequest.class);
    }

    @PostMapping(value = InternalServiceAuthFilter.PRODUCTS_LIST_PATH, consumes = MediaType.APPLICATION_JSON_VALUE,
            produces = MediaType.APPLICATION_JSON_VALUE)
    public ApiResponse<ProductListToolView> listProducts(HttpServletRequest request, HttpServletResponse response) throws IOException {
        InternalServiceAuthFilter.requireToolAuthentication(request);
        if (request.getQueryString() != null) throw new BusinessException(ErrorCode.PARAM_INVALID);
        String rawGrant = singleHeader(request, "X-Execution-Grant", ErrorCode.EXECUTION_GRANT_INVALID);
        String requestId = singleHeader(request, RequestIdFilter.HEADER_NAME, ErrorCode.PARAM_INVALID);
        var body = read(request, listProductsReader, ListProductsRequest.class).validate();
        var authorized = grants.verifyTool(rawGrant, requestId, "products.read");
        RequestIdFilter.adoptVerifiedInternalRequestId(request, response, authorized.requestId());
        var result = tools.listProducts(authorized, rawGrant, body);
        return ApiResponse.success(result, RequestIdFilter.getRequestId(request));
    }

    @PostMapping(value = InternalServiceAuthFilter.PRODUCTS_DETAIL_PATH, consumes = MediaType.APPLICATION_JSON_VALUE,
            produces = MediaType.APPLICATION_JSON_VALUE)
    public ApiResponse<ProductDetailToolView> productDetail(HttpServletRequest request, HttpServletResponse response) throws IOException {
        InternalServiceAuthFilter.requireToolAuthentication(request);
        if (request.getQueryString() != null) throw new BusinessException(ErrorCode.PARAM_INVALID);
        String rawGrant = singleHeader(request, "X-Execution-Grant", ErrorCode.EXECUTION_GRANT_INVALID);
        String requestId = singleHeader(request, RequestIdFilter.HEADER_NAME, ErrorCode.PARAM_INVALID);
        var body = read(request, productDetailReader, GetProductDetailRequest.class).validate();
        var authorized = grants.verifyTool(rawGrant, requestId, "products.read");
        RequestIdFilter.adoptVerifiedInternalRequestId(request, response, authorized.requestId());
        var result = tools.getProductDetail(authorized, rawGrant, body);
        return ApiResponse.success(result, RequestIdFilter.getRequestId(request));
    }

    @PostMapping(value = InternalServiceAuthFilter.ORDERS_LIST_PATH, consumes = MediaType.APPLICATION_JSON_VALUE,
            produces = MediaType.APPLICATION_JSON_VALUE)
    public ApiResponse<OrderListToolView> listOrders(HttpServletRequest request, HttpServletResponse response) throws IOException {
        InternalServiceAuthFilter.requireToolAuthentication(request);
        if (request.getQueryString() != null) throw new BusinessException(ErrorCode.PARAM_INVALID);
        String rawGrant = singleHeader(request, "X-Execution-Grant", ErrorCode.EXECUTION_GRANT_INVALID);
        String requestId = singleHeader(request, RequestIdFilter.HEADER_NAME, ErrorCode.PARAM_INVALID);
        var body = read(request, listOrdersReader, ListOrdersRequest.class).validate();
        var authorized = grants.verifyTool(rawGrant, requestId, "orders.read");
        RequestIdFilter.adoptVerifiedInternalRequestId(request, response, authorized.requestId());
        var result = tools.listOrders(authorized, rawGrant, body);
        return ApiResponse.success(result, RequestIdFilter.getRequestId(request));
    }

    @PostMapping(value = InternalServiceAuthFilter.ORDERS_DETAIL_PATH, consumes = MediaType.APPLICATION_JSON_VALUE,
            produces = MediaType.APPLICATION_JSON_VALUE)
    public ApiResponse<OrderDetailToolView> orderDetail(HttpServletRequest request, HttpServletResponse response) throws IOException {
        InternalServiceAuthFilter.requireToolAuthentication(request);
        if (request.getQueryString() != null) throw new BusinessException(ErrorCode.PARAM_INVALID);
        String rawGrant = singleHeader(request, "X-Execution-Grant", ErrorCode.EXECUTION_GRANT_INVALID);
        String requestId = singleHeader(request, RequestIdFilter.HEADER_NAME, ErrorCode.PARAM_INVALID);
        var body = read(request, orderDetailReader, GetOrderDetailRequest.class).validate();
        var authorized = grants.verifyTool(rawGrant, requestId, "orders.read");
        RequestIdFilter.adoptVerifiedInternalRequestId(request, response, authorized.requestId());
        var result = tools.getOrderDetail(authorized, rawGrant, body);
        return ApiResponse.success(result, RequestIdFilter.getRequestId(request));
    }

    private static ObjectReader strictReader(JsonMapper json, Class<?> type) {
        return json.readerFor(type)
                .with(StreamReadFeature.STRICT_DUPLICATE_DETECTION)
                .without(StreamReadFeature.INCLUDE_SOURCE_IN_LOCATION)
                .with(DeserializationFeature.FAIL_ON_UNKNOWN_PROPERTIES, DeserializationFeature.FAIL_ON_TRAILING_TOKENS);
    }

    private static <T> T read(HttpServletRequest request, ObjectReader reader, Class<T> type) throws IOException {
        T body;
        try {
            body = reader.readValue(request.getInputStream());
        } catch (JacksonException invalidJson) {
            throw new BusinessException(ErrorCode.PARAM_INVALID);
        }
        if (body == null) throw new BusinessException(ErrorCode.PARAM_INVALID);
        return body;
    }

    private static String singleHeader(HttpServletRequest request, String name, ErrorCode error) {
        var values = Collections.list(request.getHeaders(name));
        if (values.size() != 1) throw new BusinessException(error);
        return values.get(0);
    }
}
