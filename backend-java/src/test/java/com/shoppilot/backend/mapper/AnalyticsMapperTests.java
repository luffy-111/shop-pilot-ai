package com.shoppilot.backend.mapper;

import com.shoppilot.backend.dto.StatisticsQuery;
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
}
