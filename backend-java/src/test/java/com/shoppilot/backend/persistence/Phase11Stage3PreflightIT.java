package com.shoppilot.backend.persistence;

import org.junit.jupiter.api.Test;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.SingleConnectionDataSource;
import tools.jackson.databind.json.JsonMapper;

import java.util.LinkedHashMap;
import java.util.Set;
import java.util.TreeMap;

import static org.assertj.core.api.Assertions.assertThat;

/** 只读检查专用环境，不启动 HTTP 服务、Worker 或模型。 */
class Phase11Stage3PreflightIT {
    @Test void dedicatedBaselineIsQuiescent() throws Exception {
        var target = new AuthIntegrationTarget();
        try (var connection = target.openDatabase()) {
            var jdbc = new JdbcTemplate(new SingleConnectionDataSource(connection, true));
            jdbc.setQueryTimeout(5);
            var evidence = new LinkedHashMap<>(AuthIntegrationTarget.databaseEvidence(jdbc));
            assertThat(jdbc.queryForObject("SELECT @@server_uuid", String.class))
                    .isEqualTo("9ca7fd2e-d98e-11f1-852c-9ea753048977");
            assertThat(jdbc.queryForObject("SELECT IS_FREE_LOCK('shoppilot-auth-integration')", Integer.class))
                    .as("专用库联验互斥锁空闲").isEqualTo(1);
            assertThat(jdbc.queryForObject("""
                    SELECT COUNT(*) FROM information_schema.PROCESSLIST
                    WHERE DB='shop_pilot_auth_test' AND ID<>CONNECTION_ID() AND COMMAND<>'Sleep'
                    """, Long.class)).isZero();
            V004SchemaContract.load().verifyV004(jdbc);
            var tables = new java.util.TreeSet<>(ExecutionFixture.TABLES);
            tables.addAll(Set.of("agent_tool_receipt", "execution_turn_binding", "session_clarification",
                    "clarification_transition", "execution_context_snapshot"));
            var counts = new TreeMap<String, Long>();
            for (String table : tables) {
                counts.put(table, jdbc.queryForObject("SELECT COUNT(*) FROM " + table, Long.class));
            }
            assertThat(counts).hasSize(15);
            assertThat(counts.values()).allMatch(count -> count == 0L);
            evidence.put("mysql_before", counts);
            var redis = target.redisFactory();
            try {
                redis.afterPropertiesSet();
                redis.start();
                var redisEvidence = AuthIntegrationTarget.redisEvidence(redis);
                assertThat(redisEvidence).containsEntry("redis_keys_before", 0L);
                evidence.putAll(redisEvidence);
            } finally {
                redis.destroy();
            }
            System.out.println("Stage 3 preflight " + JsonMapper.builder().build().writeValueAsString(evidence));
        }
    }
}
