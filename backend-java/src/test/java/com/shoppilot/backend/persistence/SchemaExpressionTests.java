package com.shoppilot.backend.persistence;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class SchemaExpressionTests {
    @ParameterizedTest
    @ValueSource(strings = {
            "'Mixed, (OR) >= 1'", "_utf8mb4'Mixed, (OR) >= 1'", "_ascii'Mixed, (OR) >= 1'",
            "_utf8mb4\\'Mixed, (OR) >= 1\\'", "_ASCII\\'Mixed, (OR) >= 1\\'", "\\'Mixed, (OR) >= 1\\'"
    })
    void keepsTheEntireLiteralAsOneToken(String literal) {
        assertThat(SchemaExpression.tokens("`status` = " + literal))
                .containsExactly("status", "=", "'Mixed, (OR) >= 1'");
    }

    @Test
    void matchesTheRealOrdersCheckClauseAgainstV001() {
        String ddl = "status IN ('CREATED', 'PAID', 'COMPLETED', 'CANCELLED')";
        String checkClause = "(`status` in (_utf8mb4\\'CREATED\\',_utf8mb4\\'PAID\\',"
                + "_utf8mb4\\'COMPLETED\\',_utf8mb4\\'CANCELLED\\'))";

        assertThat(SchemaExpression.canonical(checkClause)).isEqualTo(SchemaExpression.canonical(ddl));
        assertThat(SchemaExpression.canonical(checkClause.replace("PAID", "paid")))
                .isNotEqualTo(SchemaExpression.canonical(ddl));
        assertThat(SchemaExpression.canonical(checkClause.replace("PAID", "PAID ")))
                .isNotEqualTo(SchemaExpression.canonical(ddl));
        assertThat(SchemaExpression.canonical("status IN ('PAID', 'CREATED', 'COMPLETED', 'CANCELLED')"))
                .isNotEqualTo(SchemaExpression.canonical(ddl));
    }

    @Test
    void matchesShowCreateTableAgainstTheOriginalReceiptCheck() {
        assertThat(SchemaExpression.canonical("(json_type(`tool_arguments`) = _utf8mb4'OBJECT')"))
                .isEqualTo(SchemaExpression.canonical("JSON_TYPE(tool_arguments) = 'OBJECT'"));
    }

    @Test
    void matchesTheRealV003ReceiptSequenceCheckReportedByMySql() {
        String ddl = "tool_seq BETWEEN 1 AND 5 AND OCTET_LENGTH(tool_call_id) > 0";
        String metadata = "((`tool_seq` between 1 and 5) and (length(`tool_call_id`) > 0))";

        assertThat(SchemaExpression.canonical(metadata)).isEqualTo(SchemaExpression.canonical(ddl));
    }

    @Test
    void normalizesByteLengthAliasesWithMixedCaseAndNestedArguments() {
        String ddl = "OcTeT_LeNgTh(CAST(approved_context AS CHAR CHARACTER SET utf8mb4)) <= 4096";
        String metadata = "(LeNgTh(cast(`approved_context` as char charset utf8mb4)) <= 4096)";

        assertThat(SchemaExpression.canonical(metadata)).isEqualTo(SchemaExpression.canonical(ddl));
    }

    @Test
    void preservesAliasNamesInsideStringLiterals() {
        assertThat(SchemaExpression.canonical("LENGTH('OCTET_LENGTH(tool_call_id)') > 0"))
                .isEqualTo(SchemaExpression.canonical("OCTET_LENGTH('OCTET_LENGTH(tool_call_id)') > 0"))
                .isNotEqualTo(SchemaExpression.canonical("LENGTH('LENGTH(tool_call_id)') > 0"));
    }

    @Test
    void preservesAliasNamesUsedAsColumnIdentifiers() {
        assertThat(SchemaExpression.canonical("LENGTH(`octet_length`) > length"))
                .isEqualTo(SchemaExpression.canonical("OCTET_LENGTH(octet_length) > `length`"))
                .isNotEqualTo(SchemaExpression.canonical("LENGTH(length) > length"))
                .isNotEqualTo(SchemaExpression.canonical("LENGTH(`octet_length`) > octet_length"));
    }

    @ParameterizedTest
    @ValueSource(strings = {
            "tool_seq BETWEEN 1 AND 5 AND CHAR_LENGTH(tool_call_id) > 0",
            "tool_seq BETWEEN 1 AND 5 AND JSON_LENGTH(tool_call_id) > 0",
            "tool_seq BETWEEN 1 AND 5 AND LENGTH(other_id) > 0",
            "tool_seq BETWEEN 1 AND 5 AND LENGTH(tool_call_id) >= 0",
            "tool_seq BETWEEN 1 AND 5 OR LENGTH(tool_call_id) > 0"
    })
    void keepsOtherCheckSemanticsDistinct(String different) {
        assertThat(SchemaExpression.canonical(different)).isNotEqualTo(
                SchemaExpression.canonical("tool_seq BETWEEN 1 AND 5 AND OCTET_LENGTH(tool_call_id) > 0"));
    }

    @ParameterizedTest
    @ValueSource(strings = {"LENGTH(tool_call_id", "OCTET_LENGTH() > 0", "LENGTH(tool_call_id, tool_seq) > 0"})
    void rejectsMalformedByteLengthCalls(String sql) {
        assertThatThrownBy(() -> SchemaExpression.canonical(sql)).isInstanceOf(IllegalArgumentException.class);
    }

    @Test
    void keepsEmbeddedQuotesBackslashesAndEmptyValues() {
        String sqlLiteral = "'Owner\\'s, C:\\\\docs'";
        String doubledQuotes = "'Owner''s, C:\\\\docs'";
        for (String literal : new String[]{sqlLiteral, doubledQuotes, metadataLiteral(sqlLiteral),
                metadataLiteral(doubledQuotes)}) {
            assertThat(SchemaExpression.tokens("value IN (" + literal + ", '')"))
                    .containsExactly("value", "in", "(", doubledQuotes, ",", "''", ")");
        }
        assertThat(SchemaExpression.tokens(metadataLiteral("''"))).containsExactly("''");
        assertThat(SchemaExpression.canonical("value = " + sqlLiteral))
                .isNotEqualTo(SchemaExpression.canonical("value = 'Owner''s, C:docs'"));
    }

    @Test
    void comparesDecodedEscapeValuesRatherThanTheirSpelling() {
        String sqlLiteral = "'line\\nend'";
        assertThat(SchemaExpression.canonical(metadataLiteral(sqlLiteral)))
                .isEqualTo(SchemaExpression.canonical("'line\nend'"))
                .isNotEqualTo(SchemaExpression.canonical("'line\\\\nend'"));
        assertThat(SchemaExpression.canonical("'\\_\\%'"))
                .isNotEqualTo(SchemaExpression.canonical("'_%'"));
    }

    @ParameterizedTest
    @ValueSource(strings = {
            "'incomplete", "'unclosed''", "'escaped-end\\'", "'trailing\\", "_utf8mb4\\'missing-end",
            "_ascii\\'mixed-end'", "_ascii'unclosed\\'", "_ascii\\'mixed-body\\x\\'"
    })
    void rejectsMalformedOrUnterminatedLiterals(String literal) {
        assertThatThrownBy(() -> SchemaExpression.tokens("status = " + literal))
                .isInstanceOf(IllegalArgumentException.class);
    }

    private static String metadataLiteral(String sqlLiteral) {
        return "_utf8mb4" + sqlLiteral.replace("\\", "\\\\").replace("'", "\\'");
    }
}
