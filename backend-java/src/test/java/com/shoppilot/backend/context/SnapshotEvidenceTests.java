package com.shoppilot.backend.context;

import org.junit.jupiter.api.Test;
import tools.jackson.databind.json.JsonMapper;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class SnapshotEvidenceTests {
    private static final JsonMapper JSON = JsonMapper.builder().build();
    private static final String APPROVED = "{\"constraints\":[],\"intent\":\"销售\"}";
    static final String RESULT = "{\"aa\":\"元\",\"z\":[null,[],\"🚀\"]}";
    private static final byte[] PERMIT = SnapshotEvidence.sha("permit");
    private static final byte[] USER = SnapshotEvidence.sha("昨天");
    private static final byte[] ASSISTANT = SnapshotEvidence.sha("¥7.25🚀");

    @Test void lengthPrefixedUtf8MatchesIndependentPythonGoldens() {
        var tool = tool(RESULT);
        assertThat(SnapshotEvidence.hex(legacy(tool, PERMIT, USER, ASSISTANT)))
                .isEqualTo("05106dfde9db1255f895ece7a8d724b786a0580abbbe302bddd18ca4541674f3");
        assertThat(SnapshotEvidence.hex(turn(null, tool)))
                .isEqualTo("0619475ec28f80e676d002fe6186dbf1b7d71ad1aa00b5f8b2078328447ffdb7");
        assertThat(turn(9L, tool)).isNotEqualTo(turn(null, tool));
    }

    @Test void checksOriginalLegacySerializationAndCanonicalTurnSerializationSeparately() {
        String original = tool(RESULT);
        String reordered = tool("{\"z\":[null, [], \"🚀\"], \"aa\": \"元\"}");
        assertThat(legacy(reordered, PERMIT, USER, ASSISTANT)).isNotEqualTo(legacy(original, PERMIT, USER, ASSISTANT));
        assertThat(turn(null, reordered)).isEqualTo(turn(null, original));
        assertThat(turn(null, tool(RESULT.replace("null,[]", "[],null")))).isNotEqualTo(turn(null, original));
        assertThat(turn(null, tool(RESULT.replace("元", "分")))).isNotEqualTo(turn(null, original));
    }

    @Test void bindsPermitAndBothMessageBodies() {
        String tool = tool(RESULT);
        byte[] expected = legacy(tool, PERMIT, USER, ASSISTANT);
        byte[] different = SnapshotEvidence.sha("other");
        assertThat(legacy(tool, different, USER, ASSISTANT)).isNotEqualTo(expected);
        assertThat(legacy(tool, PERMIT, different, ASSISTANT)).isNotEqualTo(expected);
        assertThat(legacy(tool, PERMIT, USER, different)).isNotEqualTo(expected);
        assertThat(legacy("[]", PERMIT, USER, ASSISTANT)).isNotEqualTo(expected);
    }

    @Test void recursivelyNormalizesNumericRepresentationsWithoutLosingDigitsOrTypes() {
        var input = "{\"z\":[-0.0,1e3,1.2500,9007199254740993,null,[]],\"aa\":{\"长\":\"🚀\",\"n\":0.1234567890123456789}}";
        var expected = "{\"aa\":{\"n\":0.1234567890123456789,\"长\":\"🚀\"},\"z\":[0,1E+3,1.25,9007199254740993,null,[]]}";
        assertThat(SnapshotEvidence.canonical(JSON, input)).isEqualTo(expected);
        assertThat(SnapshotEvidence.canonical(JSON, input.replace("1e3", "1000"))).isEqualTo(expected);
        assertThat(SnapshotEvidence.canonical(JSON, input.replace("1e3", "\"1000\""))).isNotEqualTo(expected);
        assertThat(SnapshotEvidence.canonical(JSON, input.replace("9007199254740993", "9007199254740992"))).isNotEqualTo(expected);
        assertThatThrownBy(() -> SnapshotEvidence.canonical(JSON, "{\"a\":1,\"a\":2}")).isInstanceOf(tools.jackson.core.JacksonException.class);
    }

    private static byte[] legacy(String tool, byte[] permit, byte[] user, byte[] assistant) {
        return SnapshotEvidence.legacy(10, "goal", 2, APPROVED, permit, tool, user, assistant);
    }

    private static byte[] turn(Long source, String tool) {
        return SnapshotEvidence.turn(JSON, 10, 10, source, 31, 32, 1, APPROVED, PERMIT, tool, USER, ASSISTANT);
    }

    private static String tool(String result) {
        return SnapshotEvidence.tool(JSON, "销售", "get_sales_summary", "SUCCEEDED", null, 22L,
                "a", "b", "Asia/Shanghai", JSON.readTree(result));
    }
}
