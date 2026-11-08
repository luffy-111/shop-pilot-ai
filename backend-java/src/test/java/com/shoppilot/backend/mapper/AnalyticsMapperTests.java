package com.shoppilot.backend.mapper;

import com.shoppilot.backend.dto.StatisticsQuery;
import com.shoppilot.backend.dto.TopProductsQuery;
import org.apache.ibatis.session.Configuration;
import org.junit.jupiter.api.Test;

import java.time.Instant;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;

class AnalyticsMapperTests {
    @Test
    void bindsTenantAndUtcRangeWithoutJoinsOrStatusAndUsesFiveSecondTimeout() {
        var configuration = new Configuration();
        configuration.addMapper(AnalyticsMapper.class);
        var statement = configuration.getMappedStatement(AnalyticsMapper.class.getName() + ".dailySales");
        var query = new StatisticsQuery(Instant.parse("2026-11-01T00:00:00Z"), Instant.parse("2026-11-08T00:00:00Z"));
        var bound = statement.getBoundSql(Map.of("merchantId", 42L, "query", query));
        assertThat(statement.getTimeout()).isEqualTo(5);
        assertThat(bound.getSql()).contains("FROM orders o", "o.merchant_id = ?", "o.paid_at IS NOT NULL",
                "o.paid_at >= ?", "o.paid_at < ?", "SUM(o.paid_amount)", "COUNT(*)",
                "DATE(CONVERT_TZ(o.paid_at, '+00:00', 'Asia/Shanghai'))", "GROUP BY business_date")
                .doesNotContain("${", "JOIN", "refund", "order_item", "status", "paid_amount >", "SUM(DISTINCT", "created_at", "ordered_at", "FOR UPDATE");
        assertThat(bound.getParameterMappings()).extracting("property")
                .containsExactly("merchantId", "query.startTime", "query.endTime");
    }

    @Test
    void topProductsBindsAllTenantScopesAndLimitBeforeCurrentNameLookup() {
        var configuration = new Configuration();
        configuration.addMapper(AnalyticsMapper.class);
        var statement = configuration.getMappedStatement(AnalyticsMapper.class.getName() + ".topProducts");
        var range = new StatisticsQuery(Instant.parse("2026-11-01T00:00:00Z"), Instant.parse("2026-11-08T00:00:00Z"));
        var bound = statement.getBoundSql(Map.of("merchantId", 42L, "query", new TopProductsQuery(range, 50)));
        assertThat(statement.getTimeout()).isEqualTo(5);
        String sql = bound.getSql();
        assertThat(sql).contains("o.merchant_id = ?", "oi.merchant_id = ?", "p.merchant_id = ?",
                "oi.merchant_id = o.merchant_id AND oi.order_id = o.id", "p.merchant_id = t.merchant_id AND p.id = t.product_id",
                "o.paid_at IS NOT NULL", "o.paid_at >= ?", "o.paid_at < ?", "SUM(oi.quantity)",
                "GROUP BY oi.merchant_id, oi.product_id", "ORDER BY quantity DESC, oi.product_id ASC LIMIT ?",
                "LEFT JOIN product p", "p.name AS product_name", "ORDER BY t.quantity DESC, t.product_id ASC")
                .doesNotContain("${", "refund", "status", "paid_amount", "SUM(DISTINCT", "oi.product_name", "FOR UPDATE");
        assertThat(sql.indexOf("LIMIT ?")).isLessThan(sql.indexOf("LEFT JOIN product p"));
        assertThat(bound.getParameterMappings()).extracting("property").containsExactly("merchantId", "merchantId",
                "query.range.startTime", "query.range.endTime", "query.topN", "merchantId");
    }
    @Test
    void refundSummaryBindsTenantAndSuccessRangeInOneUngroupedAggregate() {
        var configuration = new Configuration();
        configuration.addMapper(AnalyticsMapper.class);
        var statement = configuration.getMappedStatement(AnalyticsMapper.class.getName() + ".refundSummary");
        var query = new StatisticsQuery(Instant.parse("2026-11-01T00:00:00Z"), Instant.parse("2026-11-08T00:00:00Z"));
        var bound = statement.getBoundSql(Map.of("merchantId", 42L, "query", query));
        assertThat(statement.getTimeout()).isEqualTo(5);
        assertThat(bound.getSql()).contains("FROM refund r", "r.merchant_id = ?", "r.status = 'SUCCEEDED'",
                "r.succeeded_at >= ?", "r.succeeded_at < ?", "COALESCE(SUM(r.amount), 0.00)",
                "COUNT(*) AS refund_count", "COUNT(DISTINCT r.order_id) AS refunded_order_count")
                .doesNotContain("${", "JOIN", "GROUP BY", "SUM(DISTINCT", "paid_at", "created_at", "CONVERT_TZ", "FOR UPDATE");
        assertThat(bound.getParameterMappings()).extracting("property")
                .containsExactly("merchantId", "query.startTime", "query.endTime");
    }
}
