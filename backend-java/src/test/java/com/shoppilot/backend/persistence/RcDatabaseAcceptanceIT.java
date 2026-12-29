package com.shoppilot.backend.persistence;

import org.junit.jupiter.api.Test;
import static org.assertj.core.api.Assertions.assertThat;

class RcDatabaseAcceptanceIT {
    @Test void independentAuditAndEmptyRuntime() throws Exception {
        var endpoint = new IntegrationEndpoint(IntegrationEndpoint.Scope.RC_DB, System.getenv());
        var contract = V004SchemaContract.load();
        endpoint.auditSchema(contract);
        var tables = contract.names(V004SchemaContract.Version.V004);
        assertThat(tables).hasSize(15);
        try (var connection = endpoint.open(); var statement = connection.createStatement()) {
            for (String table : tables) {
                try (var rows = statement.executeQuery("SELECT COUNT(*) FROM `" + table + "`")) {
                    assertThat(rows.next()).isTrue();
                    assertThat(rows.getLong(1)).as(table).isZero();
                }
            }
        }
    }
}
