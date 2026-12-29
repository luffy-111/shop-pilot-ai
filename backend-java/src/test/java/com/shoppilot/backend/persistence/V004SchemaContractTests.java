package com.shoppilot.backend.persistence;

import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class V004SchemaContractTests {
    private final V004SchemaContract contract = V004SchemaContract.load();

    @Test
    void acceptsOnlyApprovedKnowledgeServerBuilds() {
        for (String version : List.of("8.0.46", "8.0.46-0ubuntu0.24.04.6")) {
            KnowledgeIngestionHttpIT.requireCompatibleVersion(version);
        }
        for (String version : List.of("8.0.45", "8.0.47", "8.1.0", "8.0.46-MariaDB",
                "8.0.46-debian", "8.0.460", "8.0.46-0ubuntu0.24.04.6x", "8.0.46 ", "8.0.46\n")) {
            assertThatThrownBy(() -> KnowledgeIngestionHttpIT.requireCompatibleVersion(version))
                    .isInstanceOf(AssertionError.class);
        }
    }

    @Test
    void salesSubsetAloneIsNotAnRcDatabase() {
        var sales = new ArrayList<>(contract.coreNames());
        sales.add("agent_tool_receipt");
        assertThat(sales).containsExactlyInAnyOrder("merchant", "sys_user", "product", "orders",
                "order_item", "refund", "conversation", "agent_execution", "chat_message",
                "knowledge_document", "agent_tool_receipt");
        assertThat(sales.stream().mapToInt(t -> contract.definition(t).columns().size()).sum()).isEqualTo(135);
        assertThatThrownBy(() -> contract.requireRcVersion(contract.version(sales))).isInstanceOf(AssertionError.class);
        var all = new ArrayList<>(sales);
        all.addAll(contract.additions().keySet());
        assertThat(all).hasSize(15);
        assertThat(all.stream().mapToInt(t -> contract.definition(t).columns().size()).sum()).isEqualTo(214);
        contract.requireRcVersion(contract.version(all));
        for (String name : all) {
            var incomplete = new ArrayList<>(all);
            incomplete.remove(name);
            assertThatThrownBy(() -> contract.requireRcVersion(contract.version(incomplete)))
                    .isInstanceOf(AssertionError.class);
        }
    }

    @Test
    void rejectsMissingOrChangedColumnsInEveryRcTable() {
        var tables = new ArrayList<>(contract.coreNames());
        tables.add("agent_tool_receipt");
        tables.addAll(contract.additions().keySet());
        for (String name : tables) {
            var columns = new ArrayList<>(contract.definition(name).columns());
            contract.verifyColumns(name, columns);
            var first = columns.remove(0);
            assertThatThrownBy(() -> contract.verifyColumns(name, columns)).isInstanceOf(AssertionError.class);
            columns.add(0, new V004SchemaContract.Column(first.name(), "wrong_type", first.nullable(),
                    first.defaultValue(), first.charset(), first.collation(), first.extra(), first.generated()));
            assertThatThrownBy(() -> contract.verifyColumns(name, columns)).isInstanceOf(AssertionError.class);
        }
    }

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
