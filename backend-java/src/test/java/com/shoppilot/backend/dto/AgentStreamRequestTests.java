package com.shoppilot.backend.dto;

import com.shoppilot.backend.common.exception.BusinessException;
import com.shoppilot.backend.common.exception.ErrorCode;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import tools.jackson.databind.json.JsonMapper;

import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;
import java.util.Set;

import static org.assertj.core.api.Assertions.*;

class AgentStreamRequestTests {
    final JsonMapper json = JsonMapper.builder().build();

    @Test void serializesExactlyTheEightPythonFieldsIncludingRequiredNull() {
        var request = request("  原文😀\n");
        var data = json.readTree(request.encode(json));
        assertThat(data.propertyNames()).isEqualTo(Set.of("execution_id", "conversation_id", "user_id", "merchant_id",
                "question", "history", "resolved_context", "deadline_at"));
        assertThat(data.get("execution_id").stringValue()).isEqualTo("801");
        assertThat(data.get("conversation_id").stringValue()).isEqualTo("701");
        assertThat(data.get("user_id").stringValue()).isEqualTo("101");
        assertThat(data.get("merchant_id").stringValue()).isEqualTo("1");
        assertThat(data.get("question").stringValue()).isEqualTo("  原文😀\n");
        assertThat(data.get("history").isArray()).isTrue();
        assertThat(data.get("resolved_context").isNull()).isTrue();
        assertThat(data.get("deadline_at").stringValue()).isEqualTo("2026-11-14T02:03:00.123Z");
        assertThat(request.toString()).doesNotContain("原文", "😀");
    }

    @Test void copiesHistoryAndOmitsUnknownContextPoliciesWithoutOmittingTopLevelContext() {
        var history = new ArrayList<>(List.of(new AgentStreamRequest.HistoryMessage("USER", "历史机密")));
        var context = new AgentStreamRequest.ResolvedContext("2026-11-01T00:00:00.000Z", "2026-11-02T00:00:00.000Z",
                "Asia/Shanghai", null, null, null);
        var request = new AgentStreamRequest("801", "701", "101", "1", "问题", history, context, "2026-11-14T02:03:00.123Z");
        history.clear();
        assertThat(request.history()).hasSize(1);
        assertThatThrownBy(() -> request.history().clear()).isInstanceOf(UnsupportedOperationException.class);
        var data = json.readTree(request.encode(json));
        assertThat(data.get("resolved_context").propertyNames()).isEqualTo(Set.of("start_time", "end_time", "time_zone"));
        assertThat(request.toString() + request.history() + context).doesNotContain("历史机密", "2026-11-01");
    }

    @ParameterizedTest @ValueSource(ints = {1048575, 1048576, 1048577})
    void measuresTheActualSerializedEntityAtOneMiBBoundary(int bytes) {
        // 隔离验证实体编码层；超大 question 仍须被独立的 Start/Factory 校验拒绝。
        int structure = json.writeValueAsBytes(request("")).length;
        var request = request("a".repeat(bytes - structure));
        if (bytes <= 1048576) {
            var encoded = request.encode(json);
            assertThat(encoded).hasSize(bytes);
            assertThat(json.readTree(encoded).get("question").stringValue()).hasSize(bytes - structure);
        } else {
            assertThatThrownBy(() -> request.encode(json)).isInstanceOfSatisfying(BusinessException.class,
                    error -> assertThat(error.getErrorCode()).isEqualTo(ErrorCode.PARAM_INVALID));
        }
    }

    @Test void serializedUtf8PreservesEscapedTextAndOriginalUnicode() {
        String question = "中文😀\n\"\\\u0001";
        byte[] actual = request(question).encode(json);
        assertThat(json.readTree(actual).get("question").stringValue()).isEqualTo(question);
        assertThat(actual.length).isGreaterThan(question.getBytes(StandardCharsets.UTF_8).length);
        assertThat(actual).isEqualTo(json.writeValueAsBytes(request(question)));
    }

    static AgentStreamRequest request(String question) {
        return new AgentStreamRequest("801", "701", "101", "1", question, List.of(), null, "2026-11-14T02:03:00.123Z");
    }
}
