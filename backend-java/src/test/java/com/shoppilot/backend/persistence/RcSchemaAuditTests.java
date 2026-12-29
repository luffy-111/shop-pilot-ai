package com.shoppilot.backend.persistence;

import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DriverManagerDataSource;

import java.sql.Connection;
import java.sql.ResultSet;
import java.sql.Statement;
import java.util.HashMap;
import java.util.Map;
import java.util.UUID;

import static com.shoppilot.backend.persistence.IntegrationEndpoint.*;
import static org.assertj.core.api.Assertions.*;
import static org.mockito.Mockito.*;

class RcSchemaAuditTests {
    private final String uuid = UUID.randomUUID().toString();
    private final Map<String, String> env = new HashMap<>(Map.of(
            "AUTH_TEST_ENV", "OSAKA_SSH_TEST", "AUTH_TEST_SCOPE", "RC_DB",
            "AUTH_TEST_DB_HOST", LOOPBACK, "AUTH_TEST_DB_PORT", "55823",
            "AUTH_TEST_DB_NAME", RC, "AUTH_TEST_DB_USERNAME", RC_USER,
            "AUTH_TEST_DB_PASSWORD", UUID.randomUUID().toString(), "AUTH_TEST_DB_SERVER_UUID", uuid,
            "AUTH_TEST_SCHEMA_AUDIT_USERNAME", "shop_pilot_rc_schema_audit",
            "AUTH_TEST_SCHEMA_AUDIT_PASSWORD", UUID.randomUUID().toString()));

    @ParameterizedTest
    @ValueSource(strings = {"missingUser", "missingPassword", "wrongUser", "samePassword", "wrongDatabase"})
    void refusesBeforeConnecting(String fault) {
        switch (fault) {
            case "missingUser" -> env.remove("AUTH_TEST_SCHEMA_AUDIT_USERNAME");
            case "missingPassword" -> env.remove("AUTH_TEST_SCHEMA_AUDIT_PASSWORD");
            case "wrongUser" -> env.put("AUTH_TEST_SCHEMA_AUDIT_USERNAME", RC_USER);
            case "samePassword" -> env.put("AUTH_TEST_SCHEMA_AUDIT_PASSWORD", env.get("AUTH_TEST_DB_PASSWORD"));
            case "wrongDatabase" -> env.put("AUTH_TEST_DB_NAME", AUTH);
        }
        try (var sources = mockConstruction(DriverManagerDataSource.class)) {
            assertThatIllegalStateException().isThrownBy(() ->
                    new IntegrationEndpoint(Scope.RC_DB, env).auditSchema(mock(V004SchemaContract.class)));
            assertThat(sources.constructed()).isEmpty();
        }
    }

    private Connection connection(int mismatch) throws Exception {
        var c = mock(Connection.class);
        var stmt = mock(Statement.class);
        var row = mock(ResultSet.class);
        when(c.createStatement()).thenReturn(stmt);
        when(stmt.executeQuery("SELECT DATABASE(),CURRENT_USER(),@@server_uuid,@@session.time_zone,VERSION()"))
                .thenReturn(row);
        when(row.next()).thenReturn(true);
        String[] columns = {RC, "shop_pilot_rc_schema_audit@127.0.0.1", uuid, "+00:00", "8.0.46"};
        for (int i = 1; i <= columns.length; i++) {
            when(row.getString(i)).thenReturn(i == mismatch ? "wrong" : columns[i - 1]);
        }
        return c;
    }

    @ParameterizedTest
    @ValueSource(ints = {1, 2, 3, 4, 5})
    void closesUntrustedConnectionBeforeMetadata(int column) throws Exception {
        var c = connection(column);
        var schema = mock(V004SchemaContract.class);
        try (var sources = mockConstruction(DriverManagerDataSource.class,
                (source, ctx) -> when(source.getConnection()).thenReturn(c))) {
            assertThatIllegalStateException().isThrownBy(() ->
                    new IntegrationEndpoint(Scope.RC_DB, env).auditSchema(schema));
            verify(c).close();
            verifyNoInteractions(schema);
        }
    }

    @ParameterizedTest
    @ValueSource(booleans = {true, false})
    void oneReadOnlyAuditConnectionAlwaysCloses(boolean fail) throws Exception {
        var c = connection(0);
        var schema = mock(V004SchemaContract.class);
        var endpoint = new IntegrationEndpoint(Scope.RC_DB, env);
        try (var sources = mockConstruction(DriverManagerDataSource.class, (source, ctx) -> {
            assertThat(ctx.arguments().get(0)).isEqualTo(url(RC));
            assertThat(ctx.arguments().get(1)).isEqualTo("shop_pilot_rc_schema_audit");
            assertThat(env.get("AUTH_TEST_SCHEMA_AUDIT_PASSWORD").equals(ctx.arguments().get(2))).isTrue();
            when(source.getConnection()).thenReturn(c);
        })) {
            if (fail) {
                doThrow(new AssertionError("schema mismatch")).when(schema).verifyRcTables(any(JdbcTemplate.class));
                assertThatThrownBy(() -> endpoint.auditSchema(schema)).hasMessage("schema mismatch");
            } else {
                endpoint.auditSchema(schema);
            }
            assertThat(sources.constructed()).hasSize(1);
            verify(sources.constructed().get(0)).getConnection();
            var order = inOrder(c, schema);
            order.verify(c).setReadOnly(true);
            order.verify(schema).verifyRcTables(any(JdbcTemplate.class));
            order.verify(c).close();
            assertThat(endpoint.user).isEqualTo(RC_USER);
            assertThatIllegalStateException().isThrownBy(() ->
                    endpoint.verifyIdentity(RC, RC_SCHEMA_AUDIT + "@127.0.0.1", uuid));
        }
    }
}
