package com.shoppilot.backend.persistence;

import com.shoppilot.backend.mapper.DatabaseProbeMapper;
import com.zaxxer.hikari.HikariDataSource;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.web.server.LocalServerPort;
import org.springframework.test.context.ActiveProfiles;

import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.sql.Connection;
import java.sql.ResultSet;
import java.sql.Statement;
import java.time.Duration;
import java.util.Map;
import java.util.Set;

import static org.assertj.core.api.Assertions.assertThat;

@org.springframework.test.context.ContextConfiguration(initializers = IntegrationEndpoint.Database.class)
@ActiveProfiles("integration")
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT, properties = {
        "spring.datasource.hikari.maximum-pool-size=2",
        "spring.datasource.hikari.minimum-idle=0"
})
class MySqlConnectionIT {
    private static final Map<String, Integer> EXPECTED_TABLES = Map.of(
            "merchant", 6, "sys_user", 10, "product", 8, "orders", 12, "order_item", 11,
            "refund", 12, "conversation", 7, "agent_execution", 23, "chat_message", 11,
            "knowledge_document", 23);

    @Autowired DatabaseProbeMapper probeMapper;
    @Autowired HikariDataSource dataSource;
    @LocalServerPort int port;

    @Test
    void connectsThroughMyBatisToShopPilotAndAllTenTables() throws Exception {
        assertThat(dataSource.getJdbcUrl()).startsWith(IntegrationEndpoint.url(IntegrationEndpoint.RC));
        assertThat(probeMapper.ping()).isEqualTo(1);
        assertThat(probeMapper.currentDatabase()).isEqualTo(IntegrationEndpoint.RC);
        assertThat(probeMapper.sessionTimeZone()).isEqualTo("+00:00");
        assertThat(probeMapper.tableNames()).filteredOn(name -> !LegacySchema.isAdditiveTable(name))
                .containsExactlyInAnyOrderElementsOf(EXPECTED_TABLES.keySet());

        try (Connection connection = dataSource.getConnection(); Statement statement = connection.createStatement()) {
            statement.setQueryTimeout(5);
            for (Map.Entry<String, Integer> table : EXPECTED_TABLES.entrySet()) {
                // 表名仅来自固定白名单，查询只读取列信息，不获取业务数据行。
                try (ResultSet rows = statement.executeQuery("SELECT * FROM `" + table.getKey() + "` LIMIT 0")) {
                    assertThat(rows.getMetaData().getColumnCount()).as(table.getKey()).isEqualTo(table.getValue());
                    assertThat(rows.next()).isFalse();
                }
            }
        }
    }

    @Test
    void initializesDistinctAndReplacementPhysicalConnectionsInUtc() throws Exception {
        Set<Long> originalIds;
        try (Connection first = dataSource.getConnection(); Connection second = dataSource.getConnection()) {
            long firstId = connectionIdAndCheckUtc(first);
            long secondId = connectionIdAndCheckUtc(second);
            assertThat(firstId).isNotEqualTo(secondId);
            originalIds = Set.of(firstId, secondId);
        }

        dataSource.getHikariPoolMXBean().softEvictConnections();
        try (Connection replacement = dataSource.getConnection()) {
            assertThat(connectionIdAndCheckUtc(replacement)).isNotIn(originalIds);
        }
    }

    @Test
    void startsHttpServerWithHealthyDatabase() throws Exception {
        HttpRequest request = HttpRequest.newBuilder(URI.create("http://localhost:" + port + "/actuator/health"))
                .timeout(Duration.ofSeconds(10)).GET().build();
        HttpResponse<String> response = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(5))
                .build().send(request, HttpResponse.BodyHandlers.ofString());
        assertThat(response.statusCode()).isEqualTo(200);
        assertThat(response.body()).contains("\"status\":\"UP\"");
    }

    private long connectionIdAndCheckUtc(Connection connection) throws Exception {
        try (Statement statement = connection.createStatement()) {
            statement.setQueryTimeout(5);
            try (ResultSet row = statement.executeQuery("SELECT CONNECTION_ID(), @@session.time_zone, DATABASE()")) {
                assertThat(row.next()).isTrue();
                assertThat(row.getString(2)).isEqualTo("+00:00");
                assertThat(row.getString(3)).isEqualTo(IntegrationEndpoint.RC);
                return row.getLong(1);
            }
        }
    }
}
