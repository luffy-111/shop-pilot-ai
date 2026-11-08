package com.shoppilot.backend.mapper;

import com.shoppilot.backend.dto.StatisticsQuery;
import com.shoppilot.backend.dto.TopProductsQuery;
import org.apache.ibatis.annotations.Mapper;
import org.apache.ibatis.annotations.Options;
import org.apache.ibatis.annotations.Param;
import org.apache.ibatis.annotations.Select;

import java.math.BigDecimal;
import java.math.BigInteger;
import java.time.LocalDate;
import java.util.List;

@Mapper
public interface AnalyticsMapper {
    record DailySales(LocalDate businessDate, BigDecimal salesAmount, BigInteger paidOrderCount) { }

    @Options(timeout = 5)
    @Select("""
            SELECT DATE(CONVERT_TZ(o.paid_at, '+00:00', 'Asia/Shanghai')) AS business_date,
                   SUM(o.paid_amount) AS sales_amount, COUNT(*) AS paid_order_count
            FROM orders o
            WHERE o.merchant_id = #{merchantId} AND o.paid_at IS NOT NULL
              AND o.paid_at >= #{query.startTime,javaType=java.time.Instant,jdbcType=TIMESTAMP}
              AND o.paid_at < #{query.endTime,javaType=java.time.Instant,jdbcType=TIMESTAMP}
            GROUP BY business_date ORDER BY business_date ASC
            """)
    List<DailySales> dailySales(@Param("merchantId") Long merchantId, @Param("query") StatisticsQuery query);

    record TopProductRow(Long productId, String productName, BigDecimal quantity) { }

    @Options(timeout = 5)
    @Select("""
            SELECT t.product_id, p.name AS product_name, t.quantity
            FROM (
                SELECT oi.merchant_id, oi.product_id, SUM(oi.quantity) AS quantity
                FROM orders o
                JOIN order_item oi ON oi.merchant_id = o.merchant_id AND oi.order_id = o.id
                WHERE o.merchant_id = #{merchantId} AND oi.merchant_id = #{merchantId}
                  AND o.paid_at IS NOT NULL
                  AND o.paid_at >= #{query.range.startTime,javaType=java.time.Instant,jdbcType=TIMESTAMP}
                  AND o.paid_at < #{query.range.endTime,javaType=java.time.Instant,jdbcType=TIMESTAMP}
                GROUP BY oi.merchant_id, oi.product_id
                ORDER BY quantity DESC, oi.product_id ASC LIMIT #{query.topN}
            ) t
            LEFT JOIN product p ON p.merchant_id = t.merchant_id AND p.id = t.product_id
                               AND p.merchant_id = #{merchantId}
            ORDER BY t.quantity DESC, t.product_id ASC
            """)
    List<TopProductRow> topProducts(@Param("merchantId") Long merchantId, @Param("query") TopProductsQuery query);

    record RefundTotals(BigDecimal refundAmount, BigInteger refundCount, BigInteger refundedOrderCount) { }

    @Options(timeout = 5)
    @Select("""
            SELECT COALESCE(SUM(r.amount), 0.00) AS refund_amount,
                   COUNT(*) AS refund_count, COUNT(DISTINCT r.order_id) AS refunded_order_count
            FROM refund r
            WHERE r.merchant_id = #{merchantId} AND r.status = 'SUCCEEDED'
              AND r.succeeded_at >= #{query.startTime,javaType=java.time.Instant,jdbcType=TIMESTAMP}
              AND r.succeeded_at < #{query.endTime,javaType=java.time.Instant,jdbcType=TIMESTAMP}
            """)
    RefundTotals refundSummary(@Param("merchantId") Long merchantId, @Param("query") StatisticsQuery query);
}
