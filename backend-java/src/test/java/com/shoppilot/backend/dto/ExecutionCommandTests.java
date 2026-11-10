package com.shoppilot.backend.dto;

import com.shoppilot.backend.common.exception.BusinessException;
import com.shoppilot.backend.common.exception.ErrorCode;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import tools.jackson.databind.json.JsonMapper;

import java.time.Clock;
import java.time.Instant;
import java.time.ZoneOffset;

import static org.assertj.core.api.Assertions.*;

class ExecutionCommandTests {
    private final JsonMapper json = JsonMapper.builder().build();
    private final Clock clock = Clock.fixed(Instant.parse("2026-11-09T02:00:00Z"), ZoneOffset.UTC);

    @ParameterizedTest
    @ValueSource(strings = {"a", "A.a_b:c-9", "ABCDEFGHIJKLMNOPQRSTUVWXYZabcdefghijklmnopqrstuvwxyz0123456789._"})
    void acceptsFrozenAsciiAlphabetWithoutNormalization(String key) {
        var command = new StartExecutionCommand(1L, key, "  原文😀\n");
        command.validate(); assertThat(command.clientRequestId()).isEqualTo(key); assertThat(command.content()).isEqualTo("  原文😀\n");
    }
    @ParameterizedTest
    @ValueSource(strings = {"", " ", "a b", "a/b", "a\\b", "中文", "😀", "a\n", "a\t", "a%20", "a+1"})
    void rejectsKeysOutsideFrozenAlphabet(String key) {
        assertThatThrownBy(() -> new StartExecutionCommand(1L, key, "问题").validate()).isInstanceOf(BusinessException.class);
    }
    @Test
    void checksLengthIdsAndContentBeforeAnyWrite() {
        new StartExecutionCommand(1L, "a".repeat(64), "x").validate();
        for (var command : new StartExecutionCommand[]{new StartExecutionCommand(1L,"a".repeat(65),"x"), new StartExecutionCommand(0L,"a","x"),
                new StartExecutionCommand(null,"a","x"), new StartExecutionCommand(1L,null,"x"), new StartExecutionCommand(1L,"a",null), new StartExecutionCommand(1L,"a"," \n")}) {
            assertThatThrownBy(command::validate).isInstanceOf(BusinessException.class);
        }
    }
    @Test
    void aggregatesEveryCallAndKeepsUnknownAsNull() {
        String calls = "[{\"call_id\":\"1\",\"provider\":\"qwen\",\"model\":\"test\",\"prompt_tokens\":\"2\",\"completion_tokens\":\"3\"},{\"call_id\":\"2\",\"provider\":\"qwen\",\"model\":\"test\",\"prompt_tokens\":\"4\",\"completion_tokens\":\"5\"}]";
        var result = command("SUCCEEDED", "回答", "COMPLETE", calls, "[]", null, null).validate(json, clock);
        assertThat(result.promptTokens()).isEqualTo(6L); assertThat(result.completionTokens()).isEqualTo(8L);
        var unknown = command("SUCCEEDED", "回答", "COMPLETE", calls.replace("\"2\",\"completion_tokens\":\"3\"", "null,\"completion_tokens\":\"3\""), "[]", null, null).validate(json, clock);
        assertThat(unknown.promptTokens()).isNull(); assertThat(unknown.completionTokens()).isNull();
        assertThat(command("SUCCEEDED", "回答", "COMPLETE", "[]", "[]", null, null).validate(json, clock).promptTokens()).isNull();
    }
    @ParameterizedTest
    @ValueSource(strings = {"{}", "null", "[{}]", "[] {}", "[{\"call_id\":\"x\",\"provider\":\"qwen\",\"model\":\"t\",\"prompt_tokens\":\"-1\",\"completion_tokens\":\"0\"}]"})
    void invalidUsageFailsSafely(String usage) {
        assertThatThrownBy(() -> command("SUCCEEDED", "回答", "COMPLETE", usage, "[]", null, null).validate(json, clock))
                .isInstanceOfSatisfying(BusinessException.class, e -> assertThat(e.getErrorCode()).isEqualTo(ErrorCode.UPSTREAM_PROTOCOL_ERROR))
                .hasMessageNotContaining("call_id");
    }
    @Test
    void separatesPartialExecutionAndMessageAndSanitizesError() {
        var partial = command("PARTIAL", "可靠部分", "COMPLETE", "[]", "[]", "TOOL_CALL_FAILED", "secret exception").validate(json, clock);
        assertThat(partial.messageStatus()).isEqualTo("COMPLETE"); assertThat(partial.safeError()).isEqualTo(ErrorCode.TOOL_CALL_FAILED.getMessage());
        assertThat(command("FAILED", null, null, null, null, "MODEL_CALL_FAILED", "secret").validate(json, clock).content()).isNull();
        assertThatThrownBy(() -> command("SUCCEEDED", null, null, null, null, null, null).validate(json, clock)).isInstanceOf(BusinessException.class);
        assertThatThrownBy(() -> command("SUCCEEDED", "回答", "PARTIAL", null, null, null, null).validate(json, clock)).isInstanceOf(BusinessException.class);
    }
    @Test
    void enforcesCallBudgetsAndRejectsUnknownTool() {
        String model = "{\"call_id\":\"%d\",\"provider\":\"qwen\",\"model\":\"test\",\"prompt_tokens\":\"0\",\"completion_tokens\":\"0\"}";
        String six = java.util.stream.IntStream.range(0,6).mapToObj(model::formatted).collect(java.util.stream.Collectors.joining(",","[","]"));
        assertThat(command("SUCCEEDED","回答","COMPLETE",six,"[]",null,null).validate(json,clock).promptTokens()).isZero();
        assertThatThrownBy(() -> command("SUCCEEDED","回答","COMPLETE",six.replace("]",","+model.formatted(7)+"]"),"[]",null,null).validate(json,clock)).isInstanceOf(BusinessException.class);
        assertThatThrownBy(() -> command("SUCCEEDED","回答","COMPLETE","[]","[{\"tool_name\":\"http_request\"}]",null,null).validate(json,clock)).isInstanceOf(BusinessException.class);
    }
    @Test
    void validatesToolFactsAndDoesNotStoreUnknownFields() {
        String tool = """
                {"call_id":"%d","tool_name":"get_refund_summary",
                 "arguments":{"start_time":"2026-11-01T16:00:00.000Z","end_time":"2026-11-08T16:00:00.000Z","time_zone":"Asia/Shanghai"},
                 "result":{"interval":{"start_time":"2026-11-01T16:00:00.000Z","end_time":"2026-11-08T16:00:00.000Z","time_zone":"Asia/Shanghai","boundary":"[start,end)"},
                           "currency":"CNY","basis":"SUCCEEDED_AT","refund_amount":"12.34","refund_count":"2","refunded_order_count":"1","has_data":true},
                 "status":"SUCCEEDED","duration_ms":"5","error_code":null}
                """;
        String five = java.util.stream.IntStream.range(0,5).mapToObj(tool::formatted).collect(java.util.stream.Collectors.joining(",","[","]"));
        assertThat(command("SUCCEEDED","回答","COMPLETE","[]",five,null,null).validate(json,clock).toolCalls()).contains("12.34");
        for (String invalid : new String[]{five.replace("]",","+tool.formatted(6)+"]"),
                five.replace("\"refund_amount\":\"12.34\"", "\"refund_amount\":12.34"),
                five.replace("\"refund_count\":\"2\"", "\"refund_count\":\"-1\""),
                five.replace("\"has_data\":true", "\"has_data\":true,\"debug_prompt\":\"private\""),
                five.replace("\"boundary\":\"[start,end)\"", "\"boundary\":\"[start,end)\",\"merchant_id\":\"2\"")}) {
            assertThatThrownBy(() -> command("SUCCEEDED","回答","COMPLETE","[]",invalid,null,null).validate(json,clock))
                    .isInstanceOf(BusinessException.class).hasMessageNotContaining("private");
        }
        String mismatched = tool.formatted(1).replace("\"start_time\":\"2026-11-01T16:00:00.000Z\",\"end_time\"", "\"start_time\":\"2026-11-02T16:00:00.000Z\",\"end_time\"");
        // 仅改变结果区间，不能用另一个区间的事实冒充请求结果。
        mismatched = mismatched.replaceFirst("2026-11-02T16:00:00.000Z", "2026-11-01T16:00:00.000Z");
        String invalidResult = "[" + mismatched + "]";
        assertThatThrownBy(() -> command("SUCCEEDED","回答","COMPLETE","[]",invalidResult,null,null).validate(json,clock)).isInstanceOf(BusinessException.class);
    }
    @Test
    void tokenSumOverflowAndDuplicateCallIdsFailSafely() {
        String model = "{\"call_id\":\"%s\",\"provider\":\"qwen\",\"model\":\"test\",\"prompt_tokens\":\"9223372036854775807\",\"completion_tokens\":\"0\"}";
        for (String usage : new String[]{"["+model.formatted("a")+","+model.formatted("b")+"]", "["+model.formatted("a")+","+model.formatted("a")+"]"}) {
            assertThatThrownBy(() -> command("SUCCEEDED","回答","COMPLETE",usage,"[]",null,null).validate(json,clock)).isInstanceOf(BusinessException.class);
        }
    }
    private FinishExecutionCommand command(String status,String content,String messageStatus,String usage,String tools,String code,String error) {
        return new FinishExecutionCommand(701L,801L,status,content,messageStatus,null,null,null,usage,tools,null,code,error);
    }
}
