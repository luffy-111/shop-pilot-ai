package com.shoppilot.backend.persistence;

import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class V004SchemaContractTests {
    private final V004SchemaContract contract = V004SchemaContract.load();

    @Test
    void extractsAllNewColumnsConstraintsAndTriggersFromTheMigrations() {
        assertThat(contract.additions()).containsOnlyKeys(
                "session_clarification", "execution_turn_binding",
                "clarification_transition", "execution_context_snapshot");
        assertCounts("session_clarification", 25, 9, 8, 5);
        assertCounts("execution_turn_binding", 24, 5, 6, 5);
        assertCounts("clarification_transition", 12, 2, 3, 2);
        assertCounts("execution_context_snapshot", 18, 3, 6, 2);
        assertThat(contract.allowedStatuses()).containsExactly(
                "RUNNING", "SUCCEEDED", "PARTIAL", "FAILED", "INTERRUPTED",
                "CLARIFY_REQUIRED", "CLARIFY_CLOSED");
        assertThat(contract.triggers()).containsOnlyKeys(
                "trg_clarification_transition_immutable", "trg_execution_context_snapshot_immutable");
        assertThat(contract.triggers().get("trg_clarification_transition_immutable").body())
                .containsExactly("signal", "sqlstate", "'45000'", "set", "message_text", "=",
                        "'Clarification transition is immutable'");
        assertThat(contract.triggers().get("trg_execution_context_snapshot_immutable").body())
                .containsExactly("signal", "sqlstate", "'45000'", "set", "message_text", "=",
                        "'Execution context snapshot is immutable'");
    }

    @Test
    void recognizesOnlyCompleteVersionedTableInventories() {
        var tables = new ArrayList<>(contract.coreNames());
        assertThat(tables).hasSize(10);
        assertThat(contract.version(tables)).isEqualTo(V004SchemaContract.Version.V002);
        tables.add("agent_tool_receipt");
        assertThat(contract.version(tables)).isEqualTo(V004SchemaContract.Version.V003);
        tables.add("session_clarification");
        assertThatThrownBy(() -> contract.version(tables)).isInstanceOf(AssertionError.class);
        tables.addAll(List.of("execution_turn_binding", "clarification_transition", "execution_context_snapshot"));
        assertThat(contract.version(tables)).isEqualTo(V004SchemaContract.Version.V004);
        tables.remove("sys_user");
        tables.add("unknown_table");
        assertThatThrownBy(() -> contract.version(tables)).isInstanceOf(AssertionError.class);
    }

    @Test
    void ignoresServerFormattingButPreservesCheckSemantics() {
        String canonical = "status IN ('OPEN', 'CLAIMED') AND version >= 1 OR id IS NULL";
        String mysql = "(((\u0060status\u0060 in (_ascii'OPEN',_ascii'CLAIMED')) "
                + "and (\u0060version\u0060 >= 1)) or (\u0060id\u0060 is null))";
        assertThat(SchemaExpression.canonical(mysql)).isEqualTo(SchemaExpression.canonical(canonical));
        assertThat(SchemaExpression.canonical(canonical))
                .isNotEqualTo(SchemaExpression.canonical(
                        "status IN ('OPEN','CLAIMED') AND (version >= 1 OR id IS NULL)"))
                .isNotEqualTo(SchemaExpression.canonical(
                        "status IN ('open','CLAIMED') AND version >= 1 OR id IS NULL"));
        assertThat(SchemaExpression.canonical("OCTET_LENGTH(CAST(context AS CHAR CHARACTER SET utf8mb4)) <= 4096"))
                .isEqualTo(SchemaExpression.canonical(
                        "(octet_length(cast(\u0060context\u0060 as char charset utf8mb4)) <= 4096)"));
    }

    private void assertCounts(String name, int columns, int indexes, int foreignKeys, int checks) {
        var table = contract.additions().get(name);
        assertThat(table.columns()).hasSize(columns);
        assertThat(table.indexes()).hasSize(indexes);
        assertThat(table.foreignKeys()).hasSize(foreignKeys);
        assertThat(table.checks()).hasSize(checks);
    }
}
