package com.shoppilot.backend.mapper;

import com.shoppilot.backend.dto.StatisticsQuery;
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
}
