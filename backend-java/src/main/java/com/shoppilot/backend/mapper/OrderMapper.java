package com.shoppilot.backend.mapper;

import com.shoppilot.backend.dto.OrderListQuery;
import com.shoppilot.backend.entity.Order;
import com.shoppilot.backend.entity.OrderItem;
import com.shoppilot.backend.entity.Refund;
import org.apache.ibatis.annotations.Mapper;
import org.apache.ibatis.annotations.Param;
import org.apache.ibatis.annotations.Select;

import java.util.List;

@Mapper
public interface OrderMapper {
    String ORDER_COLUMNS = "id, merchant_id, order_no, status, order_amount, paid_amount, ordered_at, paid_at, "
            + "completed_at, cancelled_at, created_at, updated_at";
    String FILTER = """
            WHERE merchant_id = #{merchantId}
            <if test="query.orderNo != null">
              AND order_no = #{query.orderNo}
              AND CAST(order_no AS BINARY) = CAST(#{query.orderNo} AS BINARY)
            </if>
            <if test="query.status != null">AND status = #{query.status}</if>
            <if test="query.orderedStart != null">
              AND ordered_at &gt;= #{query.orderedStart,javaType=java.time.Instant,jdbcType=TIMESTAMP}
              AND ordered_at &lt; #{query.orderedEnd,javaType=java.time.Instant,jdbcType=TIMESTAMP}
            </if>
            """;

    @Select({"<script>SELECT COUNT(*) FROM orders", FILTER, "</script>"})
    long count(@Param("merchantId") Long merchantId, @Param("query") OrderListQuery query);

    @Select({"<script>SELECT", ORDER_COLUMNS, "FROM orders", FILTER,
            "ORDER BY created_at DESC, id DESC LIMIT #{query.pageSize} OFFSET #{offset}</script>"})
    List<Order> findPage(@Param("merchantId") Long merchantId, @Param("query") OrderListQuery query, @Param("offset") long offset);

    @Select({"SELECT", ORDER_COLUMNS, "FROM orders WHERE merchant_id = #{merchantId} AND id = #{orderId}"})
    Order findById(@Param("merchantId") Long merchantId, @Param("orderId") Long orderId);

    @Select({"SELECT", ORDER_COLUMNS, "FROM orders WHERE merchant_id = #{merchantId} AND order_no = #{orderNo}"
            + " AND CAST(order_no AS BINARY) = CAST(#{orderNo} AS BINARY)"})
    Order findByOrderNo(@Param("merchantId") Long merchantId, @Param("orderNo") String orderNo);

    @Select("""
            SELECT id, merchant_id, order_id, line_no, product_id, product_name, unit_price, quantity, line_amount,
                   created_at, updated_at FROM order_item
            WHERE merchant_id = #{merchantId} AND order_id = #{orderId} ORDER BY line_no ASC
            """)
    List<OrderItem> findItems(@Param("merchantId") Long merchantId, @Param("orderId") Long orderId);

    @Select("""
            SELECT id, merchant_id, order_id, refund_no, status, amount, reason, failure_reason, requested_at,
                   succeeded_at, created_at, updated_at FROM refund
            WHERE merchant_id = #{merchantId} AND order_id = #{orderId} ORDER BY requested_at ASC, id ASC
            """)
    List<Refund> findRefunds(@Param("merchantId") Long merchantId, @Param("orderId") Long orderId);
}
