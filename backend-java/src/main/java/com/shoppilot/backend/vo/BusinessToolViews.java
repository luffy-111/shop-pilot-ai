package com.shoppilot.backend.vo;

import com.fasterxml.jackson.annotation.JsonProperty;

import java.util.List;

/**
 * Batch 02 只读业务工具返回视图；严禁返回客户 PII 或数据库中不存在的库存/成本字段。
 */
public final class BusinessToolViews {
    public static final int MAX_DETAIL_ITEMS = 50;
    public static final int MAX_DETAIL_REFUNDS = 20;

    private BusinessToolViews() { }

    public record ProductSummary(
            String id,
            String sku,
            String name,
            String price,
            String currency,
            String status
    ) {
        public static ProductSummary from(ProductView view) {
            return new ProductSummary(view.id(), view.sku(), view.name(), view.price(), "CNY", view.status());
        }
    }

    public record ProductListToolView(
            List<ProductSummary> items,
            int page,
            int size,
            String total,
            @JsonProperty("has_data") boolean hasData
    ) {
        public ProductListToolView {
            items = List.copyOf(items);
        }
    }

    public record ProductDetail(
            String id,
            String sku,
            String name,
            String price,
            String currency,
            String status,
            @JsonProperty("created_at") String createdAt,
            @JsonProperty("updated_at") String updatedAt
    ) {
        public static ProductDetail from(ProductView view) {
            return new ProductDetail(
                    view.id(), view.sku(), view.name(), view.price(), "CNY", view.status(),
                    view.createdAt(), view.updatedAt()
            );
        }
    }

    public record ProductDetailToolView(
            boolean found,
            ProductDetail product
    ) { }

    public record OrderSummary(
            String id,
            @JsonProperty("order_no") String orderNo,
            String status,
            @JsonProperty("order_amount") String orderAmount,
            @JsonProperty("paid_amount") String paidAmount,
            String currency,
            @JsonProperty("ordered_at") String orderedAt,
            @JsonProperty("paid_at") String paidAt
    ) {
        public static OrderSummary from(OrderView view) {
            return new OrderSummary(
                    view.id(), view.orderNo(), view.status(), view.orderAmount(), view.paidAmount(),
                    "CNY", view.orderedAt(), view.paidAt()
            );
        }
    }

    public record OrderListToolView(
            List<OrderSummary> items,
            int page,
            int size,
            String total,
            @JsonProperty("has_data") boolean hasData
    ) {
        public OrderListToolView {
            items = List.copyOf(items);
        }
    }

    public record OrderDetailHeader(
            String id,
            @JsonProperty("order_no") String orderNo,
            String status,
            @JsonProperty("order_amount") String orderAmount,
            @JsonProperty("paid_amount") String paidAmount,
            String currency,
            @JsonProperty("ordered_at") String orderedAt,
            @JsonProperty("paid_at") String paidAt,
            @JsonProperty("completed_at") String completedAt,
            @JsonProperty("cancelled_at") String cancelledAt
    ) {
        public static OrderDetailHeader from(OrderView view) {
            return new OrderDetailHeader(
                    view.id(), view.orderNo(), view.status(), view.orderAmount(), view.paidAmount(), "CNY",
                    view.orderedAt(), view.paidAt(), view.completedAt(), view.cancelledAt()
            );
        }
    }

    public record OrderDetailLine(
            @JsonProperty("line_no") long lineNo,
            @JsonProperty("product_id") String productId,
            @JsonProperty("product_name") String productName,
            @JsonProperty("unit_price") String unitPrice,
            long quantity,
            @JsonProperty("line_amount") String lineAmount
    ) {
        public static OrderDetailLine from(OrderItemView view) {
            return new OrderDetailLine(
                    view.lineNo(), view.productId(), view.productName(),
                    view.unitPrice(), view.quantity(), view.lineAmount()
            );
        }
    }

    public record OrderDetailRefund(
            @JsonProperty("refund_no") String refundNo,
            String status,
            String amount,
            @JsonProperty("requested_at") String requestedAt,
            @JsonProperty("succeeded_at") String succeededAt
    ) {
        public static OrderDetailRefund from(RefundView view) {
            return new OrderDetailRefund(
                    view.refundNo(), view.status(), view.amount(), view.requestedAt(), view.succeededAt()
            );
        }
    }

    public record OrderDetailToolView(
            boolean found,
            OrderDetailHeader order,
            List<OrderDetailLine> items,
            @JsonProperty("items_total") int itemsTotal,
            @JsonProperty("items_truncated") boolean itemsTruncated,
            List<OrderDetailRefund> refunds
    ) {
        public OrderDetailToolView {
            items = List.copyOf(items);
            refunds = List.copyOf(refunds);
        }

        public static OrderDetailToolView notFound() {
            return new OrderDetailToolView(false, null, List.of(), 0, false, List.of());
        }

        public static OrderDetailToolView from(OrderDetailView detail) {
            int totalItems = detail.items().size();
            boolean truncated = totalItems > MAX_DETAIL_ITEMS;
            var boundedItems = detail.items().stream().limit(MAX_DETAIL_ITEMS).map(OrderDetailLine::from).toList();
            var boundedRefunds = detail.refunds().stream().limit(MAX_DETAIL_REFUNDS).map(OrderDetailRefund::from).toList();
            return new OrderDetailToolView(
                    true, OrderDetailHeader.from(detail.order()), boundedItems, totalItems, truncated, boundedRefunds
            );
        }
    }
}
