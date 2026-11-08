package com.shoppilot.backend.mapper;

import com.shoppilot.backend.dto.ProductListQuery;
import org.apache.ibatis.session.Configuration;
import org.junit.jupiter.api.Test;

import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;

class ProductMapperTests {
    @Test
    void dynamicSqlKeepsTenantAndBindsEveryExternalValue() {
        var configuration = new Configuration();
        configuration.addMapper(ProductMapper.class);
        String attack = "' OR 1=1 --";
        var query = ProductListQuery.parse("1", "20", attack, attack, "ON_SALE");
        for (String name : new String[]{"count", "findPage", "findById"}) {
            var sql = configuration.getMappedStatement(ProductMapper.class.getName() + "." + name)
                    .getBoundSql(Map.of("merchantId", 1L, "query", query, "offset", 0L, "productId", 9L));
            assertThat(sql.getSql()).contains("merchant_id = ?").doesNotContain(attack, "${");
            assertThat(sql.getParameterMappings()).anyMatch(p -> p.getProperty().equals("merchantId"));
            if (name.equals("findPage")) {
                assertThat(sql.getSql()).contains("ORDER BY created_at DESC, id DESC LIMIT ? OFFSET ?");
            }
        }
    }
}
