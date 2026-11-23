package com.shoppilot.backend.agent.sse;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import tools.jackson.databind.json.JsonMapper;
import tools.jackson.databind.node.ArrayNode;
import tools.jackson.databind.node.ObjectNode;

import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.*;

class EventValidatorTests {
    private static final JsonMapper JSON = JsonMapper.builder().build();
    private static final String REQUEST_ID = "abcdefab-abcd-abcd-abcd-abcdefabcdef";
    private static final String TIME = "2026-11-11T02:00:00.123Z";

    @Test
    void realSharedDoneValidatesProviderSnapshotAndToolReferenceWithoutDeltas() {
        var terminal = B33WireFixture.done();
        var real = realValidator(terminal);
        var result = (AgentEvent.Done) real.validate(new SseDecoder.BusinessFrame("done", terminal.toString()));
        real.endOfInput();
        var report = (AgentEvent.RealExecutionResult) result.executionResult();
        assertThat(report.modelName()).isEqualTo("qwen-serving-version");
        assertThat(report.modelUsage()).hasSize(2);
        assertThat(report.modelUsage().get(0).promptTokens()).isZero();
        assertThat(report.modelUsage().get(1).promptTokens()).isNull();
        assertThat(report.promptTokens()).isNull();
        assertThat(report.completionTokens()).isNull();
        assertThat(report.toolCalls()).singleElement().satisfies(tool -> {
            assertThat(tool.modelCallId()).isEqualTo(report.modelUsage().get(0).modelCallId());
            assertThat(tool.toolSeq()).isEqualTo(1);
        });
        assertThatThrownBy(() -> real.validate(new SseDecoder.BusinessFrame("done", terminal.toString())))
                .isInstanceOf(EventValidator.ProtocolException.class);
    }

    @ParameterizedTest
    @ValueSource(strings = {"negative", "number", "overflow", "sum-overflow", "total", "unknown-model", "finish",
            "model-id", "model-seq", "tool-id", "seq", "missing", "model-ref", "result", "drift", "execution", "request"})
    void realDoneRejectsInvalidReportsAndReferenceStructures(String fault) {
        var terminal = B33WireFixture.done();
        var real = realValidator(terminal);
        var result = (ObjectNode) terminal.get("execution_result");
        var calls = (ArrayNode) result.get("model_usage");
        var tools = (ArrayNode) result.get("tool_calls");
        var call = (ObjectNode) calls.get(0);
        var followup = (ObjectNode) calls.get(1);
        var tool = (ObjectNode) tools.get(0);
        switch (fault) {
            case "negative" -> call.put("prompt_tokens", "-1");
            case "number" -> call.put("prompt_tokens", 0);
            case "overflow" -> call.put("prompt_tokens", "9223372036854775808");
            case "sum-overflow" -> call.put("completion_tokens", Long.toString(Long.MAX_VALUE));
            case "total" -> result.put("completion_tokens", "5");
            case "unknown-model" -> followup.putNull("model");
            case "finish" -> followup.put("outcome", "FAILED");
            case "model-id" -> followup.put("model_call_id", call.get("model_call_id").stringValue());
            case "model-seq" -> followup.put("call_seq", 3);
            case "tool-id" -> tools.add(tool.deepCopy().put("tool_seq", 2));
            case "seq" -> tool.put("tool_seq", 2);
            case "missing" -> tools.remove(0);
            case "model-ref" -> tool.put("model_call_id", followup.get("model_call_id").stringValue());
            case "result" -> tool.putObject("result").put("sales_amount", "999.00");
            case "drift" -> ((ObjectNode) tool.get("arguments")).put("end_time", "2026-11-04T00:00:00+08:00");
            case "execution" -> terminal.put("execution_id", "802");
            case "request" -> terminal.put("requestId", REQUEST_ID);
            default -> throw new AssertionError();
        }
        assertThatThrownBy(() -> real.validate(new SseDecoder.BusinessFrame("done", terminal.toString())))
                .isInstanceOf(EventValidator.ProtocolException.class);
    }

    @Test
    void realStatusFrameUsesActualEscapedUtf8WireBytes() {
        var done = B33WireFixture.done();
        var status = B33WireFixture.status(done).put("message", "\"\n财😀");
        int padding = 16384 - B33WireFixture.wire("status", status).getBytes(StandardCharsets.UTF_8).length;
        var accepted = new ArrayList<SseDecoder.Frame>();
        var decoder = new SseDecoder(accepted::add);
        status.put("message", status.get("message").stringValue() + "x".repeat(padding));
        byte[] exact = B33WireFixture.wire("status", status).getBytes(StandardCharsets.UTF_8);
        assertThat(exact).hasSize(16384);
        decoder.accept(exact);
        decoder.endOfInput();
        assertThat(accepted).hasSize(1);
        status.put("message", status.get("message").stringValue() + "x");
        byte[] tooLong = B33WireFixture.wire("status", status).getBytes(StandardCharsets.UTF_8);
        assertThat(tooLong).hasSize(16385);
        assertThatThrownBy(() -> new SseDecoder(accepted::add).accept(tooLong))
                .isInstanceOf(SseDecoder.DecodingException.class);
    }

    private static EventValidator realValidator(ObjectNode terminal) {
        var context = new EventValidator.TrustedContext(terminal.get("requestId").stringValue(), "801", "701");
        var real = new EventValidator(context, true);
        real.validate(new SseDecoder.BusinessFrame("status", B33WireFixture.status(terminal).toString()));
        return real;
    }

    @ParameterizedTest
    @ValueSource(booleans = {true, false})
    void approvedSuccessOrderAllowsOptionalSourcesAndMultipleDeltas(boolean includeSources) {
        var validator = validator();
        var first = (AgentEvent.Status) validator.validate(frame("status", payload("status", 1)));
        var generating = payload("status", 2);
        generating.put("stage", "generating");
        validator.validate(frame("status", generating));
        long seq = 3;
        if (includeSources) {
            var sources = (AgentEvent.Sources) validator.validate(frame("sources", payload("sources", seq++)));
            assertThat(sources.items()).isEmpty();
            assertThatThrownBy(() -> sources.items().add(null)).isInstanceOf(UnsupportedOperationException.class);
        }
        String text = "  中文😀\n";
        var delta = payload("delta", seq++);
        delta.put("text", text);
        var accepted = (AgentEvent.Delta) validator.validate(frame("delta", delta));
        validator.validate(frame("delta", payload("delta", seq++)));
        var done = (AgentEvent.Done) validator.validate(frame("done", payload("done", seq)));
        validator.endOfInput();

        assertThat(first.stage()).isEqualTo("planning");
        assertThat(first.header()).isEqualTo(new AgentEvent.Header(REQUEST_ID, "801", "701", 1, Instant.parse(TIME)));
        assertThat(accepted.text()).isEqualTo(text);
        assertThat(done.status()).isEqualTo("SUCCEEDED");
        var result = done.executionResult();
        assertThat(result.modelProvider()).isNull();
        assertThat(result.modelName()).isNull();
        assertThat(result.promptTokens()).isNull();
        assertThat(result.completionTokens()).isNull();
        assertThat(result.modelUsage()).isEmpty();
        assertThat(result.toolCalls()).isEmpty();
        assertThat(result.resolvedContext()).isNull();
        assertThat(result.errorCode()).isNull();
        assertThat(result.errorMessage()).isNull();
        assertThatThrownBy(() -> result.modelUsage().add(null)).isInstanceOf(UnsupportedOperationException.class);
        assertThatThrownBy(() -> result.toolCalls().add(null)).isInstanceOf(UnsupportedOperationException.class);
    }

    @ParameterizedTest
    @ValueSource(strings = {"requestId", "execution_id", "conversation_id"})
    void rejectsMismatchedMissingOrNonStringIdentityWithoutReplacingTrustedContext(String field) {
        Object mismatch = field.equals("requestId") ? "11111111-1111-1111-1111-111111111111" : "802";
        for (Object value : new Object[]{mismatch, null, 801, true, List.of(), Map.of()}) {
            var payload = payload("status", 1);
            payload.put(field, value);
            rejects(validator(), frame("status", payload));
        }
        var missing = payload("status", 1);
        missing.remove(field);
        rejects(validator(), frame("status", missing));
    }

    @ParameterizedTest
    @ValueSource(strings = {"0", "01", "+801", " 801", "801 ", "-1", "８０１", "9223372036854775808"})
    void rejectsNonCanonicalOrOutOfRangeIdEvenInTrustedContext(String id) {
        assertThatThrownBy(() -> new EventValidator(new EventValidator.TrustedContext(REQUEST_ID, id, "701")))
                .isInstanceOf(IllegalArgumentException.class).hasNoCause();
        assertThatThrownBy(() -> new EventValidator(new EventValidator.TrustedContext(REQUEST_ID, "801", id)))
                .isInstanceOf(IllegalArgumentException.class).hasNoCause();
        var value = payload("status", 1);
        value.put("execution_id", id);
        rejects(validator(), frame("status", value));
    }

    @ParameterizedTest
    @ValueSource(strings = {"ABCDEFAB-ABCD-ABCD-ABCD-ABCDEFABCDEF", "abcdefab-abcd-abcd-abcd-abcdefabcde",
            "abcdefab-abcd-abcd-abcd-abcdefabcdef ", "1-1-1-1-1"})
    void uuidIsNotNormalizedOrComparedIgnoringCase(String id) {
        assertThatThrownBy(() -> new EventValidator.TrustedContext(id, "801", "701"))
                .isInstanceOf(IllegalArgumentException.class).hasNoCause();
        var value = payload("status", 1);
        value.put("requestId", id);
        rejects(validator(), frame("status", value));
    }

    @Test
    void preservesMaximumCanonicalIdsAndKeepsExecutionInstancesIndependent() {
        String id = "9223372036854775807";
        var max = new EventValidator(new EventValidator.TrustedContext(REQUEST_ID, id, id));
        var value = payload("status", 1);
        value.put("execution_id", id);
        value.put("conversation_id", id);
        assertThat(max.validate(frame("status", value)).header().executionId()).isEqualTo(id);
        assertThat(validator().validate(frame("status", payload("status", 1))).header().seq()).isEqualTo(1);
    }

    @Test
    void rejectsNullTrustedContextAndMissingTrustedIdentity() {
        assertThatThrownBy(() -> new EventValidator(null)).isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> new EventValidator.TrustedContext(null, "801", "701")).isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> new EventValidator.TrustedContext(REQUEST_ID, null, "701")).isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> new EventValidator.TrustedContext(REQUEST_ID, "801", null)).isInstanceOf(IllegalArgumentException.class);
    }

    @ParameterizedTest
    @ValueSource(strings = {"2", "0", "-1", "1.0", "1e0", "\"1\"", "null", "true", "[]", "{}", "9223372036854775808"})
    void sequenceMustBeAnExactPositiveIntegralJsonNumberStartingAtOne(String seq) {
        String data = JSON.writeValueAsString(payload("status", 1)).replace("\"seq\":1", "\"seq\":" + seq);
        rejects(validator(), new SseDecoder.BusinessFrame("status", data));
    }

    @ParameterizedTest
    @ValueSource(longs = {1, 2, 4})
    void rejectsReversedDuplicateAndSkippedSequence(long seq) {
        var validator = validator();
        validator.validate(frame("status", payload("status", 1)));
        validator.validate(frame("status", payload("status", 2)));
        rejects(validator, frame("delta", payload("delta", seq)));
    }

    @Test
    void heartbeatsStayOutsideValidatorAndDoNotConsumeSequence() {
        var validator = validator();
        var accepted = new ArrayList<AgentEvent>();
        var decoder = new SseDecoder(frame -> {
            if (frame instanceof SseDecoder.BusinessFrame business) accepted.add(validator.validate(business));
        });
        String stream = ": heartbeat\n\n" + wire("status", payload("status", 1)) + ": heartbeat\r\n\r\n"
                + wire("delta", payload("delta", 2)) + wire("done", payload("done", 3)) + ": heartbeat\n\n";
        byte[] bytes = stream.getBytes(StandardCharsets.UTF_8);
        for (int i = 0; i < bytes.length; i++) decoder.accept(bytes, i, 1);
        decoder.endOfInput();
        validator.endOfInput();
        assertThat(accepted).extracting(event -> event.header().seq()).containsExactly(1L, 2L, 3L);
    }

    @ParameterizedTest
    @ValueSource(strings = {"2026-02-30T02:00:00.123Z", "2025-02-29T02:00:00.123Z", "0000-01-01T00:00:00.000Z",
            "2026-11-11T24:00:00.123Z", "2026-11-11T02:00:60.123Z", "2026-11-11T02:00:00Z",
            "2026-11-11T02:00:00.12Z", "2026-11-11T02:00:00.1234Z", "2026-11-11T02:00:00.123+00:00",
            "2026-11-11T10:00:00.123+08:00", "2026-11-11T02:00:00.123z", "2026-11-11 02:00:00.123Z"})
    void rejectsInvalidUtcDatesOffsetsAndPrecisionWithoutRepair(String timestamp) {
        var value = payload("status", 1);
        value.put("timestamp", timestamp);
        rejects(validator(), frame("status", value));
    }

    @Test
    void acceptsRealLeapDayWithoutInventingTimestampOrderingOrLocalClockPolicy() {
        var validator = validator();
        var value = payload("status", 1);
        value.put("timestamp", "2024-02-29T23:59:59.999Z");
        assertThat(validator.validate(frame("status", value)).header().timestamp())
                .isEqualTo(Instant.parse("2024-02-29T23:59:59.999Z"));
        value = payload("status", 2);
        value.put("timestamp", "0001-01-01T00:00:00.000Z");
        assertThat(validator.validate(frame("status", value)).header().timestamp())
                .isEqualTo(Instant.parse("0001-01-01T00:00:00.000Z"));
    }

    @ParameterizedTest
    @ValueSource(strings = {"status", "delta", "sources", "error", "done"})
    void everyFieldIsRequiredAndUnknownFieldsAreForbidden(String event) {
        var valid = payload(event, 4);
        for (String key : valid.keySet()) {
            var incomplete = new LinkedHashMap<>(valid);
            incomplete.remove(key);
            rejects(prepared(event), frame(event, incomplete));
        }
        for (String key : new String[]{"merchant_id", "user_id", "id", "event", "retry", "grant", "persisted", "answer"}) {
            var extra = new LinkedHashMap<>(valid);
            extra.put(key, "forbidden");
            rejects(prepared(event), frame(event, extra));
        }
    }

    @Test
    void rejectsWrongJsonTypesWithoutCoercionForEachField() {
        Map<String, Object[]> invalid = new LinkedHashMap<>();
        invalid.put("status.stage", new Object[]{null, 1, true, List.of(), Map.of(), "accepted", "persisting", "tool_running", "Planning"});
        invalid.put("status.message", new Object[]{null, 1, true, List.of(), Map.of(), ""});
        invalid.put("delta.text", new Object[]{null, 1, true, List.of(), Map.of(), ""});
        invalid.put("sources.items", new Object[]{null, "[]", Map.of(), false, List.of("fake"), List.of(Map.of("document_id", "1"))});
        invalid.put("error.code", new Object[]{null, 1, true, List.of(), Map.of(), "OK", "BACKPRESSURE_TIMEOUT", "internal_error"});
        invalid.put("error.message", new Object[]{null, 1, true, List.of(), Map.of(), ""});
        invalid.put("error.retryable", new Object[]{null, 0, 1, "true", "false", List.of(), Map.of()});
        invalid.put("done.status", new Object[]{null, 1, true, List.of(), Map.of(), "RUNNING", "succeeded"});
        invalid.put("done.execution_result", new Object[]{null, "{}", List.of(), true});
        for (var entry : invalid.entrySet()) {
            String[] field = entry.getKey().split("\\.");
            for (Object bad : entry.getValue()) {
                var value = payload(field[0], 4);
                value.put(field[1], bad);
                rejects(prepared(field[0]), frame(field[0], value));
            }
        }
        for (Object bad : new Object[]{null, 1, true, List.of(), Map.of()}) {
            var value = payload("status", 1);
            value.put("timestamp", bad);
            rejects(validator(), frame("status", value));
        }
    }

    @ParameterizedTest
    @ValueSource(strings = {"model_provider", "model_name", "prompt_tokens", "completion_tokens", "model_usage",
            "tool_calls", "resolved_context", "error_code", "error_message"})
    void doneResultRequiresAllNineFieldsAndRejectsWrongMockValues(String field) {
        var missing = result(null, null);
        missing.remove(field);
        rejectsDoneResult(missing);
        Object[] wrong = switch (field) {
            case "model_usage", "tool_calls" -> new Object[]{null, "[]", Map.of(), List.of(Map.of("fake", true))};
            case "error_code", "error_message" -> new Object[]{true, 1, List.of(), Map.of()};
            default -> new Object[]{"0", 0, false, List.of(), Map.of()};
        };
        for (Object bad : wrong) {
            var changed = result(null, null);
            changed.put(field, bad);
            rejectsDoneResult(changed);
        }
    }

    @ParameterizedTest
    @ValueSource(strings = {"persisted", "assistant_message_id", "duration_ms", "answer", "sources", "debug_prompt"})
    void doneResultCannotClaimPersistenceOrContainExtraFacts(String field) {
        var changed = result(null, null);
        changed.put(field, "untrusted");
        rejectsDoneResult(changed);
    }

    @Test
    void allFrozenErrorCodesAreAcceptedIndependentlyOfTheirHttpStatuses() {
        String codes = "PARAM_INVALID AUTH_REQUIRED LOGIN_FAILED SERVICE_AUTH_FAILED ACCOUNT_DISABLED MERCHANT_SCOPE_REQUIRED "
                + "EXECUTION_GRANT_INVALID EXECUTION_SCOPE_DENIED RESOURCE_NOT_FOUND FILE_NOT_FOUND METHOD_NOT_ALLOWED NOT_ACCEPTABLE "
                + "EXECUTION_ALREADY_EXISTS REQUEST_CONTENT_CONFLICT CONVERSATION_BUSY EXECUTION_ALREADY_RUNNING INDEX_ALREADY_RUNNING "
                + "DOCUMENT_STATE_CONFLICT INDEX_ATTEMPT_CONFLICT INDEX_ATTEMPT_EXHAUSTED INDEX_PREVIOUS_ATTEMPT_UNCERTAIN "
                + "DOCUMENT_FILE_MISSING STATISTICS_POLICY_UNCONFIRMED FILE_TOO_LARGE REQUEST_MEDIA_TYPE_UNSUPPORTED FILE_TYPE_UNSUPPORTED "
                + "DOCUMENT_NO_TEXT DOCUMENT_INVALID RATE_LIMITED INTERNAL_ERROR PERSISTENCE_FAILED AGENT_EXECUTION_FAILED MODEL_CALL_FAILED "
                + "TOOL_CALL_FAILED UPSTREAM_PROTOCOL_ERROR EMBEDDING_FAILED INDEX_FAILED AGENT_UNAVAILABLE MODEL_UNAVAILABLE MILVUS_UNAVAILABLE "
                + "AUTH_STATE_UNAVAILABLE INDEX_CONFIG_UNAVAILABLE DATA_SERVICE_UNAVAILABLE AGENT_TIMEOUT MODEL_TIMEOUT TOOL_TIMEOUT INDEX_TIMEOUT";
        assertThat(codes.split(" ")).hasSize(47);
        for (String code : codes.split(" ")) {
            var validator = validator();
            var error = (AgentEvent.Error) validator.validate(error(1, code, true));
            var done = (AgentEvent.Done) validator.validate(done(2, "FAILED", code, "终帧提示可以不同"));
            assertThat(error.code().name()).isEqualTo(code);
            assertThat(error.retryable()).isTrue();
            assertThat(done.executionResult().errorCode()).isEqualTo(error.code());
            validator.endOfInput();
        }
    }

    @ParameterizedTest
    @ValueSource(strings = {"SUCCEEDED", "PARTIAL", "FAILED", "INTERRUPTED"})
    void validatesAllFourDoneStatusesAndTheirErrorRelationship(String status) {
        var validator = validator();
        validator.validate(frame("status", payload("status", 1)));
        validator.validate(frame("delta", payload("delta", 2)));
        String code = status.equals("SUCCEEDED") ? null : "INTERNAL_ERROR";
        long seq = 3;
        if (code != null) validator.validate(error(seq++, code, false));
        var done = (AgentEvent.Done) validator.validate(done(seq, status, code, code == null ? null : "失败"));
        assertThat(done.status()).isEqualTo(status);
        validator.endOfInput();
    }

    @ParameterizedTest
    @ValueSource(strings = {"PARTIAL", "FAILED", "INTERRUPTED"})
    void nonSuccessRequiresPriorMatchingErrorAndNonNullErrorFields(String status) {
        var noError = prepared("done");
        rejects(noError, done(4, status, "INTERNAL_ERROR", "失败"));
        var mismatch = prepared("done");
        mismatch.validate(error(4, "INTERNAL_ERROR", false));
        rejects(mismatch, done(5, status, "AGENT_TIMEOUT", "超时"));
        for (String field : new String[]{"error_code", "error_message"}) {
            var validator = prepared("done");
            validator.validate(error(4, "INTERNAL_ERROR", false));
            var value = result("INTERNAL_ERROR", "失败");
            value.put(field, null);
            var payload = payload("done", 5);
            payload.put("status", status);
            payload.put("execution_result", value);
            rejects(validator, frame("done", payload));
        }
    }

    @Test
    void successfulDoneCannotCarryErrorFieldsOrFollowAnError() {
        rejects(prepared("done"), done(4, "SUCCEEDED", "INTERNAL_ERROR", "不可信"));
        var validator = prepared("done");
        validator.validate(error(4, "INTERNAL_ERROR", false));
        rejects(validator, done(5, "SUCCEEDED", null, null));
    }

    @ParameterizedTest
    @ValueSource(strings = {"SUCCEEDED", "PARTIAL"})
    void successAndPartialRequireEffectivePreviouslyValidatedDelta(String status) {
        for (String whitespace : new String[]{null, " \r\n\t", "\u00a0\u0085\u202f\u3000", "\u001c\u001f"}) {
            var validator = validator();
            validator.validate(frame("status", payload("status", 1)));
            long seq = 2;
            if (whitespace != null) {
                var value = payload("delta", seq++);
                value.put("text", whitespace);
                validator.validate(frame("delta", value));
            }
            if (status.equals("PARTIAL")) validator.validate(error(seq++, "INTERNAL_ERROR", false));
            rejects(validator, done(seq, status, status.equals("PARTIAL") ? "INTERNAL_ERROR" : null,
                    status.equals("PARTIAL") ? "失败" : null));
        }
    }

    @ParameterizedTest
    @ValueSource(strings = {"FAILED", "INTERRUPTED"})
    void immediateFailureMayHaveNoAnswerAndNeedsNoInventedPlanningEvent(String status) {
        var validator = validator();
        validator.validate(error(1, "AGENT_EXECUTION_FAILED", false));
        validator.validate(done(2, status, "AGENT_EXECUTION_FAILED", "失败"));
        validator.endOfInput();
    }

    @ParameterizedTest
    @ValueSource(strings = {"回答", " \n"})
    void evenEmptySourcesAreRejectedAfterTheFirstDelta(String text) {
        var validator = validator();
        validator.validate(frame("status", payload("status", 1)));
        var value = payload("delta", 2);
        value.put("text", text);
        validator.validate(frame("delta", value));
        rejects(validator, frame("sources", payload("sources", 3)));
    }

    @Test
    void statusEventsMayInterleaveAsAlreadyAllowedByApiAndPythonEncoder() {
        var validator = validator();
        validator.validate(frame("status", payload("status", 1)));
        validator.validate(frame("sources", payload("sources", 2)));
        validator.validate(frame("delta", payload("delta", 3)));
        var generating = payload("status", 4);
        generating.put("stage", "generating");
        validator.validate(frame("status", generating));
        validator.validate(frame("delta", payload("delta", 5)));
        validator.validate(frame("done", payload("done", 6)));
        validator.endOfInput();
    }

    @ParameterizedTest
    @ValueSource(strings = {"delta", "sources", "done"})
    void firstEventMustBeStatusOrImmediateError(String event) {
        rejects(validator(), frame(event, payload(event, 1)));
    }

    @ParameterizedTest
    @ValueSource(strings = {"status", "delta", "sources", "error", "done"})
    void errorAllowsOnlyMatchingNonSuccessDoneAndDoneAllowsNoMoreBusinessEvents(String event) {
        var afterError = prepared("done");
        afterError.validate(error(4, "INTERNAL_ERROR", false));
        rejects(afterError, frame(event, payload(event, 5)));
        var afterDone = prepared("done");
        AgentEvent completed = afterDone.validate(frame("done", payload("done", 4)));
        afterDone.endOfInput();
        rejects(afterDone, frame(event, payload(event, 5)));
        assertThat(((AgentEvent.Done) completed).status()).isEqualTo("SUCCEEDED");
    }

    @Test
    void enforcesDeltaUtf8AndCumulativeLimitsWithoutRetainingAnswer() {
        for (String text : new String[]{"x".repeat(4097), "中".repeat(1366), "😀".repeat(1025)}) {
            var value = payload("delta", 4);
            value.put("text", text);
            rejects(prepared("delta"), frame("delta", value));
        }
        var validator = validator();
        validator.validate(frame("status", payload("status", 1)));
        for (int i = 0; i < 16; i++) {
            var value = payload("delta", i + 2);
            value.put("text", "😀".repeat(1024));
            assertThat(((AgentEvent.Delta) validator.validate(frame("delta", value))).text()).isEqualTo("😀".repeat(1024));
        }
        rejects(validator, frame("delta", payload("delta", 18)));
    }

    @Test
    void messageLimitsUseUnicodeCodePointsAndDoNotTrim() {
        var validator = prepared("done");
        validator.validate(error(4, "INTERNAL_ERROR", false));
        var accepted = (AgentEvent.Done) validator.validate(done(5, "PARTIAL", "INTERNAL_ERROR", "😀".repeat(500)));
        assertThat(accepted.executionResult().errorMessage()).isEqualTo("😀".repeat(500));
        var tooLong = prepared("done");
        tooLong.validate(error(4, "INTERNAL_ERROR", false));
        rejects(tooLong, done(5, "PARTIAL", "INTERNAL_ERROR", "😀".repeat(501)));
        var status = payload("status", 1);
        status.put("message", "x".repeat(16385));
        rejects(validator(), frame("status", status));
    }

    @ParameterizedTest
    @ValueSource(strings = {"{}", "[]", "null", "true", "\"text\"", "{", "{} {}"})
    void rejectsMalformedOrNonObjectJson(String data) {
        rejects(validator(), new SseDecoder.BusinessFrame("status", data));
    }

    @Test
    void duplicateFieldsAndUnpairedEscapedSurrogatesAreRejectedEvenWithoutDecoder() {
        String first = JSON.writeValueAsString(payload("status", 1));
        rejects(validator(), new SseDecoder.BusinessFrame("status", first.replace("\"seq\":1", "\"seq\":1,\"seq\":1")));
        var done = payload("done", 4);
        String nested = JSON.writeValueAsString(done).replace("\"model_provider\":null", "\"model_provider\":null,\"model_provider\":null");
        rejects(prepared("done"), new SseDecoder.BusinessFrame("done", nested));
        for (String event : new String[]{"status", "delta", "error"}) {
            String data = JSON.writeValueAsString(payload(event, 4));
            String field = event.equals("delta") ? "text" : "message";
            data = data.replace("\"" + field + "\":\"回答\"", "\"" + field + "\":\"\\ud800\"");
            rejects(prepared(event), new SseDecoder.BusinessFrame(event, data));
        }
    }

    @ParameterizedTest
    @ValueSource(strings = {"heartbeat", "STATUS", "unknown", "", "done\nevent: delta"})
    void rejectsUnknownBusinessEventNames(String event) {
        rejects(validator(), frame(event, payload("status", 1)));
    }

    @Test
    void missingDoneAtEofPoisonsValidatorRatherThanFabricatingCompletion() {
        var validator = prepared("done");
        assertThatThrownBy(validator::endOfInput).isInstanceOf(EventValidator.ProtocolException.class).hasNoCause();
        assertStopped(validator);
        var empty = validator();
        assertThatThrownBy(empty::endOfInput).isInstanceOf(EventValidator.ProtocolException.class);
        assertStopped(empty);
    }

    @Test
    void illegalEventDoesNotAlterPreviouslyReturnedValuesOrAllowRecovery() {
        var validator = validator();
        var sourcePayload = payload("status", 1);
        var accepted = (AgentEvent.Status) validator.validate(frame("status", sourcePayload));
        sourcePayload.put("message", "modified");
        var delta = (AgentEvent.Delta) validator.validate(frame("delta", payload("delta", 2)));
        rejects(validator, frame("delta", payload("delta", 2)));
        assertThat(accepted.message()).isEqualTo("回答");
        assertThat(delta.text()).isEqualTo("回答");
        assertThat(delta.header().seq()).isEqualTo(2);
        assertThat(validator().validate(frame("status", payload("status", 1))).header().seq()).isEqualTo(1);
    }

    @Test
    void decoderPipelineStopsAtInvalidBusinessEventAndDoesNotConsumeItsSuffix() {
        var validator = validator();
        var accepted = new ArrayList<AgentEvent>();
        var decoder = new SseDecoder(frame -> {
            if (frame instanceof SseDecoder.BusinessFrame business) accepted.add(validator.validate(business));
        });
        String input = wire("status", payload("status", 1)) + wire("delta", payload("delta", 2))
                + wire("sources", payload("sources", 3)) + wire("done", payload("done", 4));
        assertThatThrownBy(() -> decoder.accept(input.getBytes(StandardCharsets.UTF_8))).isInstanceOf(EventValidator.ProtocolException.class);
        assertThat(accepted).hasSize(2);
        assertThat(((AgentEvent.Delta) accepted.get(1)).text()).isEqualTo("回答");
        assertStopped(validator);
        assertThatThrownBy(() -> decoder.accept(wire("done", payload("done", 4)).getBytes(StandardCharsets.UTF_8)))
                .isInstanceOf(IllegalStateException.class);
    }

    @Test
    void protocolExceptionsAndEventDiagnosticsDoNotExposePayloadOrParserCause() {
        String secret = "private-question-grant-service-key";
        var value = payload("status", 1);
        value.put("message", secret);
        var accepted = validator().validate(frame("status", value));
        assertThat(accepted.toString()).doesNotContain(secret);
        String invalid = JSON.writeValueAsString(value).replace("\"seq\":1", "\"seq\":\"" + secret + "\"");
        assertThatThrownBy(() -> validator().validate(new SseDecoder.BusinessFrame("status", invalid)))
                .isInstanceOf(EventValidator.ProtocolException.class).hasNoCause().hasMessageNotContaining(secret);
        assertThatThrownBy(() -> validator().validate(new SseDecoder.BusinessFrame("status", "{\"" + secret + "\":")))
                .isInstanceOf(EventValidator.ProtocolException.class).hasNoCause().hasMessageNotContaining(secret);
    }

    private static EventValidator validator() {
        return new EventValidator(new EventValidator.TrustedContext(REQUEST_ID, "801", "701"));
    }

    private static EventValidator prepared(String nextEvent) {
        var validator = validator();
        validator.validate(frame("status", payload("status", 1)));
        validator.validate(frame("sources", payload("sources", 2)));
        String third = nextEvent.equals("sources") ? "status" : "delta";
        validator.validate(frame(third, payload(third, 3)));
        return validator;
    }

    private static Map<String, Object> payload(String event, long seq) {
        var value = new LinkedHashMap<String, Object>();
        value.put("requestId", REQUEST_ID);
        value.put("execution_id", "801");
        value.put("conversation_id", "701");
        value.put("seq", seq);
        value.put("timestamp", TIME);
        switch (event) {
            case "status" -> { value.put("stage", "planning"); value.put("message", "回答"); }
            case "delta" -> value.put("text", "回答");
            case "sources" -> value.put("items", List.of());
            case "error" -> { value.put("code", "INTERNAL_ERROR"); value.put("message", "回答"); value.put("retryable", false); }
            case "done" -> { value.put("status", "SUCCEEDED"); value.put("execution_result", result(null, null)); }
            default -> throw new IllegalArgumentException("测试夹具事件类型错误");
        }
        return value;
    }

    private static Map<String, Object> result(String code, String message) {
        var value = new LinkedHashMap<String, Object>();
        for (String field : new String[]{"model_provider", "model_name", "prompt_tokens", "completion_tokens", "resolved_context"}) value.put(field, null);
        value.put("model_usage", List.of());
        value.put("tool_calls", List.of());
        value.put("error_code", code);
        value.put("error_message", message);
        return value;
    }

    private static SseDecoder.BusinessFrame frame(String event, Map<String, Object> value) {
        return new SseDecoder.BusinessFrame(event, JSON.writeValueAsString(value));
    }

    private static SseDecoder.BusinessFrame error(long seq, String code, boolean retryable) {
        var value = payload("error", seq);
        value.put("code", code);
        value.put("retryable", retryable);
        return frame("error", value);
    }

    private static SseDecoder.BusinessFrame done(long seq, String status, String code, String message) {
        var value = payload("done", seq);
        value.put("status", status);
        value.put("execution_result", result(code, message));
        return frame("done", value);
    }

    private static void rejectsDoneResult(Map<String, Object> result) {
        var value = payload("done", 4);
        value.put("execution_result", result);
        rejects(prepared("done"), frame("done", value));
    }

    private static void rejects(EventValidator validator, SseDecoder.BusinessFrame frame) {
        assertThatThrownBy(() -> validator.validate(frame)).isInstanceOf(EventValidator.ProtocolException.class).hasNoCause();
        assertStopped(validator);
    }

    private static void assertStopped(EventValidator validator) {
        assertThatThrownBy(() -> validator.validate(frame("status", payload("status", 1)))).isInstanceOf(IllegalStateException.class);
        assertThatThrownBy(validator::endOfInput).isInstanceOf(IllegalStateException.class);
    }

    private static String wire(String event, Map<String, Object> value) {
        return "event: " + event + "\ndata: " + JSON.writeValueAsString(value) + "\n\n";
    }
}
