package com.shoppilot.backend.persistence;

import org.springframework.jdbc.core.JdbcTemplate;

import java.util.Set;
import java.util.stream.Collectors;

/** 历史夹具按核心表范围验收，扩展表按各自迁移契约验收。 */
final class LegacySchema {
    static final String RECEIPT_TABLE = "agent_tool_receipt";
    private static final Set<String> ADDITIVE_TABLES = Set.of(RECEIPT_TABLE,
            "session_clarification", "execution_turn_binding", "clarification_transition",
            "execution_context_snapshot");
    private static final String ORIGINAL = " AND TABLE_NAME NOT IN (" + ADDITIVE_TABLES.stream()
            .sorted().map(name -> "'" + name + "'").collect(Collectors.joining(",")) + ")";
    private static final String TABLES = " FROM information_schema.TABLES WHERE TABLE_SCHEMA=DATABASE()"
            + " AND TABLE_TYPE='BASE TABLE'" + ORIGINAL;
    static final String BASE_TABLES = "SELECT TABLE_NAME" + TABLES;
    static final String TABLE_COUNT = "SELECT COUNT(*)" + TABLES;
    static final String COLUMN_COUNT = "SELECT COUNT(*) FROM information_schema.COLUMNS WHERE TABLE_SCHEMA=DATABASE()" + ORIGINAL;
    static final String CONSTRAINT_COUNT = "SELECT COUNT(*) FROM information_schema.TABLE_CONSTRAINTS"
            + " WHERE CONSTRAINT_SCHEMA=DATABASE() AND CONSTRAINT_TYPE=?" + ORIGINAL;

    static V004SchemaContract.Version verify(JdbcTemplate jdbc) {
        return V004SchemaContract.load().verifyHistorical(jdbc);
    }

    static boolean isAdditiveTable(String name) {
        return ADDITIVE_TABLES.contains(name);
    }

    private LegacySchema() { }
}
