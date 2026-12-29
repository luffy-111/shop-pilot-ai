package com.shoppilot.backend.persistence;

import org.springframework.data.redis.connection.RedisConnectionFactory;
import org.springframework.data.redis.connection.lettuce.LettuceConnectionFactory;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.DynamicPropertyRegistry;

import java.sql.Connection;
import java.sql.SQLException;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;

final class AuthIntegrationTarget {
    private static final String PYTHON_TO_JAVA_TEST_KEY = UUID.randomUUID().toString();
    private static final String JAVA_TO_PYTHON_TEST_KEY = UUID.randomUUID().toString();

    static void isolateSpringApplication(DynamicPropertyRegistry registry) {
        registry.add("execution.service.incoming-key", () -> PYTHON_TO_JAVA_TEST_KEY);
        registry.add("execution.service.outgoing-key", () -> JAVA_TO_PYTHON_TEST_KEY);
        registry.add("execution.agent.base-url", () -> "http://agent.test.invalid");
        registry.add("execution.agent.worker-mode", () -> "mock");
        registry.add("execution.agent.semantic-mode", () -> "rules");
        registry.add("execution.agent.runtime.enabled", () -> false);
        registry.add("execution.recovery.enabled", () -> false);
        registry.add("knowledge.index.enabled", () -> false);
        registry.add("knowledge.retrieval.enabled", () -> false);
        registry.add("knowledge.answer.enabled", () -> false);
    }

    static void exportServiceKeys(Map<String, String> environment) {
        environment.put("PYTHON_TO_JAVA_SERVICE_KEY", PYTHON_TO_JAVA_TEST_KEY);
        environment.put("JAVA_TO_PYTHON_SERVICE_KEY", JAVA_TO_PYTHON_TEST_KEY);
    }

    private final IntegrationEndpoint endpoint =
            new IntegrationEndpoint(IntegrationEndpoint.Scope.RC, System.getenv());

    Connection openDatabase() throws SQLException {
        return endpoint.open();
    }

    LettuceConnectionFactory redisFactory() {
        return endpoint.redisFactory();
    }

    static Map<String, Object> databaseEvidence(JdbcTemplate jdbc) {
        return jdbc.queryForObject("SELECT DATABASE(),CURRENT_USER(),VERSION(),@@session.time_zone",
                (row, index) -> {
                    assertThat(row.getString(1)).isEqualTo(IntegrationEndpoint.RC);
                    assertThat(row.getString(2)).isEqualTo(IntegrationEndpoint.RC_USER + "@127.0.0.1");
                    assertThat(row.getString(3)).startsWith("8.0.");
                    assertThat(row.getString(4)).isEqualTo("+00:00");
                    Map<String, Object> evidence = new LinkedHashMap<>();
                    evidence.put("database", row.getString(1));
                    evidence.put("current_user", row.getString(2));
                    evidence.put("mysql_version", row.getString(3));
                    evidence.put("session_time_zone", row.getString(4));
                    return evidence;
                });
    }

    static Map<String, Object> redisEvidence(RedisConnectionFactory factory) {
        assertThat(factory).isInstanceOf(LettuceConnectionFactory.class);
        var lettuce = (LettuceConnectionFactory) factory;
        assertThat(lettuce.getHostName()).isEqualTo(IntegrationEndpoint.LOOPBACK);
        assertThat(lettuce.getPort()).isEqualTo(IntegrationEndpoint.REDIS_PORT);
        assertThat(lettuce.getDatabase()).isEqualTo(15);
        try (var connection = factory.getConnection()) {
            var scope = IntegrationEndpoint.Scope.valueOf(System.getenv("AUTH_TEST_SCOPE"));
            new IntegrationEndpoint(scope, System.getenv()).verifyRedis(connection);
            assertThat(connection.ping()).isEqualTo("PONG");
            Object info = connection.execute("CLIENT", "INFO".getBytes(java.nio.charset.StandardCharsets.US_ASCII));
            assertThat(info).isInstanceOf(String.class);
            assertThat((String) info).containsPattern("(?:^| )db=15(?: |$)");
            return Map.of("redis_host", IntegrationEndpoint.LOOPBACK, "redis_port", IntegrationEndpoint.REDIS_PORT, "redis_selected_db", 15,
                    "redis_keys_before", connection.serverCommands().dbSize());
        }
    }
}
