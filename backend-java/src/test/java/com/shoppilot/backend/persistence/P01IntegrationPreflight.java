package com.shoppilot.backend.persistence;

import org.springframework.data.redis.connection.RedisConnectionFactory;
import org.springframework.jdbc.core.JdbcTemplate;
import tools.jackson.databind.json.JsonMapper;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.LinkedHashMap;
import java.util.Map;

/** 该检查可由任意 P01 测试独立调用，文件仅用于保存本次结果。 */
final class P01IntegrationPreflight {
    private static final Path EVIDENCE = Path.of("target", "b1-phase2");

    private P01IntegrationPreflight() { }

    static Map<String, Object> verify(JdbcTemplate jdbc, RedisConnectionFactory redis) {
        var evidence = new LinkedHashMap<>(AuthIntegrationTarget.databaseEvidence(jdbc));
        var version = LegacySchema.verify(jdbc);
        evidence.putAll(AuthIntegrationTarget.redisEvidence(redis));
        evidence.put("schema_version", version.name());
        evidence.put("schema", Map.of("tables", 10, "columns", 123, "execution_columns", 23));
        evidence.put("execution_source", "VARCHAR(32) NULL DEFAULT NULL");

        Map<String, Long> counts = new LinkedHashMap<>();
        for (String table : ExecutionFixture.TABLES.stream().sorted().toList()) {
            counts.put(table, jdbc.queryForObject("SELECT COUNT(*) FROM " + table, Long.class));
        }
        evidence.put("rows_before", counts);
        return evidence;
    }

    static void writeEvidence(String filename, Map<String, Object> evidence) throws IOException {
        Files.createDirectories(EVIDENCE);
        var output = JsonMapper.builder().build().writeValueAsString(evidence);
        Files.writeString(EVIDENCE.resolve(filename), output, StandardCharsets.UTF_8);
    }
}
