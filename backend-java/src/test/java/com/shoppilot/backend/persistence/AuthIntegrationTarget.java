package com.shoppilot.backend.persistence;

import org.springframework.core.env.StandardEnvironment;
import org.springframework.data.redis.connection.RedisConnectionFactory;
import org.springframework.data.redis.connection.RedisStandaloneConfiguration;
import org.springframework.data.redis.connection.lettuce.LettuceClientConfiguration;
import org.springframework.data.redis.connection.lettuce.LettuceConnectionFactory;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.DynamicPropertyRegistry;

import java.io.IOException;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.SQLException;
import java.time.Duration;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Properties;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;

final class AuthIntegrationTarget {
    private static final String HOST = "192.168.82.100";
    private static final String SCHEMA = "shop_pilot_auth_test";
    private static final String URL = "jdbc:mysql://" + HOST + ":3306/" + SCHEMA
            + "?connectionTimeZone=UTC&forceConnectionTimeZoneToSession=true&connectTimeout=5000";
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

    private final Properties config = new Properties();
    private final StandardEnvironment environment = new StandardEnvironment();

    AuthIntegrationTarget() throws IOException {
        try (var stream = getClass().getResourceAsStream("/application-auth-integration.properties")) {
            if (stream == null) {
                throw new IOException("缺少专用测试配置");
            }
            config.load(stream);
        }
        assertThat(config.getProperty("spring.datasource.url")).isEqualTo(URL);
        assertThat(config.getProperty("spring.datasource.username")).isEqualTo(SCHEMA);
        assertThat(config.getProperty("spring.data.redis.host")).isEqualTo(HOST);
        assertThat(config.getProperty("spring.data.redis.port")).isEqualTo("6379");
        assertThat(config.getProperty("spring.data.redis.database")).isEqualTo("15");
    }

    Connection openDatabase() throws SQLException {
        return DriverManager.getConnection(URL, SCHEMA, requiredPassword("spring.datasource.password"));
    }

    LettuceConnectionFactory redisFactory() {
        var target = new RedisStandaloneConfiguration(HOST, 6379);
        target.setDatabase(15);
        target.setPassword(requiredPassword("spring.data.redis.password"));
        var username = environment.resolveRequiredPlaceholders(config.getProperty("spring.data.redis.username"));
        if (!username.isEmpty()) {
            target.setUsername(username);
        }
        var client = LettuceClientConfiguration.builder()
                .commandTimeout(Duration.ofSeconds(5)).shutdownTimeout(Duration.ZERO).build();
        return new LettuceConnectionFactory(target, client);
    }

    private String requiredPassword(String property) {
        String value = environment.resolveRequiredPlaceholders(config.getProperty(property));
        if (value.isEmpty()) {
            throw new IllegalStateException("缺少专用测试凭据：" + property);
        }
        return value;
    }

    static Map<String, Object> databaseEvidence(JdbcTemplate jdbc) {
        return jdbc.queryForObject("SELECT DATABASE(),CURRENT_USER(),VERSION(),@@session.time_zone",
                (row, index) -> {
                    assertThat(row.getString(1)).isEqualTo(SCHEMA);
                    assertThat(row.getString(2)).startsWith(SCHEMA + "@");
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
        assertThat(lettuce.getHostName()).isEqualTo(HOST);
        assertThat(lettuce.getPort()).isEqualTo(6379);
        assertThat(lettuce.getDatabase()).isEqualTo(15);
        try (var connection = factory.getConnection()) {
            assertThat(connection.ping()).isEqualTo("PONG");
            Object info = connection.execute("CLIENT", "INFO".getBytes(java.nio.charset.StandardCharsets.US_ASCII));
            assertThat(info).isInstanceOf(String.class);
            assertThat((String) info).containsPattern("(?:^| )db=15(?: |$)");
            return Map.of("redis_host", HOST, "redis_port", 6379, "redis_selected_db", 15,
                    "redis_keys_before", connection.serverCommands().dbSize());
        }
    }
}
