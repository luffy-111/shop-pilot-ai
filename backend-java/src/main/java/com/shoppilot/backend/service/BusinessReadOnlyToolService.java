package com.shoppilot.backend.service;

import com.shoppilot.backend.dto.BusinessToolRequests.ValidatedListOrders;
import com.shoppilot.backend.dto.BusinessToolRequests.ValidatedListProducts;
import com.shoppilot.backend.dto.BusinessToolRequests.ValidatedOrderDetail;
import com.shoppilot.backend.dto.BusinessToolRequests.ValidatedProductDetail;
import com.shoppilot.backend.service.ExecutionGrantService.AuthorizedExecution;
import com.shoppilot.backend.vo.BusinessToolViews.OrderDetailToolView;
import com.shoppilot.backend.vo.BusinessToolViews.OrderListToolView;
import com.shoppilot.backend.vo.BusinessToolViews.OrderSummary;
import com.shoppilot.backend.vo.BusinessToolViews.ProductDetail;
import com.shoppilot.backend.vo.BusinessToolViews.ProductDetailToolView;
import com.shoppilot.backend.vo.BusinessToolViews.ProductListToolView;
import com.shoppilot.backend.vo.BusinessToolViews.ProductSummary;
import org.springframework.stereotype.Service;
import tools.jackson.databind.json.JsonMapper;

/**
 * 商品与订单只读业务工具服务：全部复用 InternalToolReceiptExecutor（P02 + V003 回执）与既有只读 Service，
 * 商家身份严格来源于服务端已验证的 AuthorizedExecution。
 */
@Service
public class BusinessReadOnlyToolService {
    public static final String LIST_PRODUCTS = "list_products";
    public static final String GET_PRODUCT_DETAIL = "get_product_detail";
    public static final String LIST_ORDERS = "list_orders";
    public static final String GET_ORDER_DETAIL = "get_order_detail";

    private final InternalToolReceiptExecutor executor;
    private final ProductService products;
    private final OrderService orders;
    private final JsonMapper json;

    public BusinessReadOnlyToolService(
            InternalToolReceiptExecutor executor,
            ProductService products,
            OrderService orders,
            JsonMapper json
    ) {
        this.executor = executor;
        this.products = products;
        this.orders = orders;
        this.json = json;
    }

    public ProductListToolView listProducts(AuthorizedExecution scope, String rawGrant, ValidatedListProducts request) {
        String arguments = json.writeValueAsString(request.canonicalArgs());
        return executor.execute(
                scope, rawGrant, LIST_PRODUCTS, "products.read", request.toolCallId(), arguments, null,
                () -> {
                    var page = products.list(scope.identity().merchantId(), request.query());
                    var items = page.items().stream().map(ProductSummary::from).toList();
                    boolean hasData = !"0".equals(page.total());
                    return new ProductListToolView(items, page.page(), page.pageSize(), page.total(), hasData);
                },
                ProductListToolView.class
        );
    }

    public ProductDetailToolView getProductDetail(AuthorizedExecution scope, String rawGrant, ValidatedProductDetail request) {
        String arguments = json.writeValueAsString(request.canonicalArgs());
        return executor.execute(
                scope, rawGrant, GET_PRODUCT_DETAIL, "products.read", request.toolCallId(), arguments, null,
                () -> {
                    Long merchantId = scope.identity().merchantId();
                    var found = request.productId() != null
                            ? products.findDetailById(merchantId, request.productId())
                            : products.findDetailBySku(merchantId, request.sku());
                    return found.map(view -> new ProductDetailToolView(true, ProductDetail.from(view)))
                            .orElseGet(() -> new ProductDetailToolView(false, null));
                },
                ProductDetailToolView.class
        );
    }

    public OrderListToolView listOrders(AuthorizedExecution scope, String rawGrant, ValidatedListOrders request) {
        String arguments = json.writeValueAsString(request.canonicalArgs());
        return executor.execute(
                scope, rawGrant, LIST_ORDERS, "orders.read", request.toolCallId(), arguments, null,
                () -> {
                    var page = orders.list(scope.identity().merchantId(), request.query());
                    var items = page.items().stream().map(OrderSummary::from).toList();
                    boolean hasData = !"0".equals(page.total());
                    return new OrderListToolView(items, page.page(), page.pageSize(), page.total(), hasData);
                },
                OrderListToolView.class
        );
    }

    public OrderDetailToolView getOrderDetail(AuthorizedExecution scope, String rawGrant, ValidatedOrderDetail request) {
        String arguments = json.writeValueAsString(request.canonicalArgs());
        return executor.execute(
                scope, rawGrant, GET_ORDER_DETAIL, "orders.read", request.toolCallId(), arguments, null,
                () -> {
                    Long merchantId = scope.identity().merchantId();
                    var found = request.orderId() != null
                            ? orders.findDetailById(merchantId, request.orderId())
                            : orders.findDetailByOrderNo(merchantId, request.orderNo());
                    return found.map(OrderDetailToolView::from).orElseGet(OrderDetailToolView::notFound);
                },
                OrderDetailToolView.class
        );
    }
}
