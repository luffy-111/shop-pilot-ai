package com.shoppilot.backend.mapper;

import com.shoppilot.backend.dto.OrderListQuery;
import org.apache.ibatis.session.Configuration;
import org.junit.jupiter.api.Test;

import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;

class OrderMapperTests {
    @Test
    void everyQueryBindsTenantAndNeverJoinsCurrentProducts() {
        var config = new Configuration();
        config.addMapper(OrderMapper.class);
        String attack = "' OR 1=1 --";
        var query = OrderListQuery.parse(null, null, attack, "PAID", "2026-11-01T00:00:00Z", "2026-11-02T00:00:00Z");
        for (String method : new String[]{"count", "findPage", "findById", "findItems", "findRefunds"}) {
            var bound = config.getMappedStatement(OrderMapper.class.getName() + "." + method)
                    .getBoundSql(Map.of("merchantId", 1L, "orderId", 5L, "query", query, "offset", 0));
            String sql = bound.getSql();
            assertThat(sql).contains("merchant_id = ?").doesNotContain("${", attack, "JOIN", "FOR UPDATE");
            assertThat(bound.getParameterMappings()).anyMatch(p -> p.getProperty().equals("merchantId"));
            if (method.equals("count") || method.equals("findPage")) {
                assertThat(sql).contains("order_no = ?", "status = ?", "ordered_at >= ?", "ordered_at < ?");
                assertThat(sql).contains("CAST(order_no AS BINARY) = CAST(? AS BINARY)");
            } else {
                assertThat(bound.getParameterMappings()).anyMatch(p -> p.getProperty().equals("orderId"));
            }
            if (method.equals("findPage")) assertThat(sql).contains("ORDER BY created_at DESC, id DESC LIMIT ? OFFSET ?");
            if (method.equals("findItems")) assertThat(sql).contains("ORDER BY line_no ASC").doesNotContain("FROM product");
            if (method.equals("findRefunds")) assertThat(sql).contains("ORDER BY requested_at ASC, id ASC").doesNotContain("status =");
        }
    }

    @Test
    void omittedFiltersDoNotRemoveTenantPredicate() {
        var config = new Configuration();
        config.addMapper(OrderMapper.class);
        var query = OrderListQuery.parse(null, null, null, null, null, null);
        for (String method : new String[]{"count", "findPage"}) {
            var sql = config.getMappedStatement(OrderMapper.class.getName() + "." + method)
                    .getBoundSql(Map.of("merchantId", 1L, "query", query, "offset", 0)).getSql();
            assertThat(sql).contains("WHERE merchant_id = ?").doesNotContain("AND order_no", "AND status", "AND ordered_at");
        }
    }
}
