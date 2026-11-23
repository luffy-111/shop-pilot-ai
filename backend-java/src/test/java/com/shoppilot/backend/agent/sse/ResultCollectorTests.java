package com.shoppilot.backend.agent.sse;

import com.shoppilot.backend.common.exception.ErrorCode;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import tools.jackson.databind.json.JsonMapper;

import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.*;

class ResultCollectorTests {
    private static final JsonMapper JSON = JsonMapper.builder().build();
    private static final String REQUEST_ID = "abcdefab-abcd-abcd-abcd-abcdefabcdef";
    private static final String TIME = "2026-11-11T02:00:00.123Z";

    @ParameterizedTest
    @ValueSource(booleans = {true, false})
    void collectsApprovedSuccessOrderWithOptionalSources(boolean includeSources) {
        var flow = new Flow();
        flow.status("planning", "规划说明不属于回答");
        assertThat(flow.collector.lastStatus().orElseThrow().stage()).isEqualTo("planning");
        assertThat(flow.collector.partialAnswer()).isEmpty();
        flow.status("generating", "生成说明不属于回答");
        if (includeSources) flow.send("sources", Map.of("items", List.of()));
        flow.delta("  中文😀\n");
        flow.delta("第二段 e\u0301\r\n");
        flow.done("SUCCEEDED", null, null);

        assertThat(flow.collector.doneReceived()).isTrue();
        assertThat(flow.collector.result()).isEmpty();
        var result = flow.finish();
        assertThat(result.status()).isEqualTo(ResultCollector.TerminalStatus.SUCCEEDED);
        assertThat(result.answer().orElseThrow().text()).isEqualTo("  中文😀\n第二段 e\u0301\r\n");
        assertThat(result.sources().isPresent()).isEqualTo(includeSources);
        result.sources().ifPresent(sources -> assertThat(sources.items()).isEmpty());
        assertThat(result.error()).isEmpty();
        assertThat(result.done().header()).isEqualTo(new AgentEvent.Header(REQUEST_ID, "801", "701",
                includeSources ? 6 : 5, Instant.parse(TIME)));
        assertThat(flow.collector.lastStatus().orElseThrow().stage()).isEqualTo("generating");
        assertThat(flow.collector.result()).containsSame(result);
        assertMockMetadata(result.done().executionResult());
    }

    @Test
    void singleDeltaProvidesTraceableCandidateWithoutClaimingCompletion() {
        var flow = new Flow();
        flow.status("planning", "计划");
        flow.delta("原文😀");
        var answer = flow.collector.partialAnswer().orElseThrow();
        assertThat(answer.text()).isEqualTo("原文😀");
        assertThat(answer.firstDelta()).isEqualTo(new AgentEvent.Header(REQUEST_ID, "801", "701", 2, Instant.parse(TIME)));
        assertThat(answer.lastDelta()).isEqualTo(answer.firstDelta());
        assertThat(answer.deltaCount()).isEqualTo(1);
        assertThat(flow.collector.doneReceived()).isFalse();
        assertThat(flow.collector.result()).isEmpty();
    }

    @Test
    void statusMayInterleaveAndDoesNotEnterAnswerOrDeltaProvenance() {
        var flow = new Flow();
        flow.status("planning", "不要拼接一");
        flow.delta("先");
        flow.status("generating", "不要拼接二");
        flow.delta("后");
        flow.done("SUCCEEDED", null, null);
        var answer = flow.finish().answer().orElseThrow();
        assertThat(answer.text()).isEqualTo("先后");
        assertThat(answer.firstDelta().seq()).isEqualTo(2);
        assertThat(answer.lastDelta().seq()).isEqualTo(4);
        assertThat(answer.deltaCount()).isEqualTo(2);
    }

    @ParameterizedTest
    @ValueSource(strings = {"PARTIAL", "INTERRUPTED", "FAILED"})
    void preservesNonSuccessStatusAnswerAndDistinctErrorMessages(String status) {
        var flow = new Flow();
        flow.status("planning", "计划");
        flow.delta("已经验证的部分😀");
        flow.error("AGENT_EXECUTION_FAILED", "流内错误提示", true);
        flow.done(status, "AGENT_EXECUTION_FAILED", "终帧错误提示可以不同");
        var result = flow.finish();
        assertThat(result.status().name()).isEqualTo(status);
        assertThat(result.answer().orElseThrow().text()).isEqualTo("已经验证的部分😀");
        assertThat(result.error().orElseThrow().code()).isEqualTo(ErrorCode.AGENT_EXECUTION_FAILED);
        assertThat(result.error().orElseThrow().message()).isEqualTo("流内错误提示");
        assertThat(result.error().orElseThrow().retryable()).isTrue();
        assertThat(result.done().executionResult().errorCode()).isEqualTo(ErrorCode.AGENT_EXECUTION_FAILED);
        assertThat(result.done().executionResult().errorMessage()).isEqualTo("终帧错误提示可以不同");
        assertMockMetadata(result.done().executionResult());
    }

    @ParameterizedTest
    @ValueSource(strings = {"FAILED", "INTERRUPTED"})
    void immediateFailureDoesNotInventStatusAnswerOrAssistantMessage(String status) {
        var flow = new Flow();
        flow.error("AGENT_TIMEOUT", "没有回答", false);
        flow.done(status, "AGENT_TIMEOUT", "期限耗尽");
        var result = flow.finish();
        assertThat(result.status().name()).isEqualTo(status);
        assertThat(result.answer()).isEmpty();
        assertThat(result.sources()).isEmpty();
        assertThat(flow.collector.lastStatus()).isEmpty();
        assertThat(flow.collector.partialAnswer()).isEmpty();
        assertThat(result.done().executionResult().errorCode()).isEqualTo(ErrorCode.AGENT_TIMEOUT);
    }

    @ParameterizedTest
    @ValueSource(strings = {" \r\n\t", "\u00a0\u0085\u202f\u3000", "\u001c\u001f"})
    void whitespaceOnlyDeltaDoesNotCreateAnAssistantCandidate(String whitespace) {
        var flow = new Flow();
        flow.status("planning", "计划");
        flow.delta(whitespace);
        assertThat(flow.collector.partialAnswer()).isEmpty();
        flow.error("AGENT_EXECUTION_FAILED", "未生成有效回答", false);
        flow.done("INTERRUPTED", "AGENT_EXECUTION_FAILED", "中断");
        assertThat(flow.finish().answer()).isEmpty();
    }

    @Test
    void laterEffectiveDeltaRetainsAllEarlierWhitespaceExactly() {
        var flow = new Flow();
        flow.status("planning", "计划");
        flow.delta("\u00a0\u0085\u202f\u3000");
        flow.delta("\u001c\u001f\t\r\n");
        flow.delta("正文😀 ");
        flow.done("SUCCEEDED", null, null);
        var answer = flow.finish().answer().orElseThrow();
        assertThat(answer.text()).isEqualTo("\u00a0\u0085\u202f\u3000\u001c\u001f\t\r\n正文😀 ");
        assertThat(answer.firstDelta().seq()).isEqualTo(2);
        assertThat(answer.lastDelta().seq()).isEqualTo(4);
        assertThat(answer.deltaCount()).isEqualTo(3);
    }

    @Test
    void acceptsFullFrozenTextBudgetWithoutTruncationOrNormalization() {
        var flow = new Flow();
        flow.status("generating", "生成");
        for (int i = 0; i < 16; i++) flow.delta("😀".repeat(1024));
        flow.done("SUCCEEDED", null, null);
        var answer = flow.finish().answer().orElseThrow();
        assertThat(answer.text()).isEqualTo("😀".repeat(16384));
        assertThat(answer.text().getBytes(StandardCharsets.UTF_8)).hasSize(65536);
        assertThat(answer.deltaCount()).isEqualTo(16);
    }

    @Test
    void oldCandidateSnapshotDoesNotChangeWhenMoreDeltasArrive() {
        var flow = new Flow();
        flow.status("planning", "计划");
        flow.delta("第一段");
        var first = flow.collector.partialAnswer().orElseThrow();
        flow.delta("第二段");
        assertThat(first.text()).isEqualTo("第一段");
        assertThat(first.deltaCount()).isEqualTo(1);
        assertThat(first.lastDelta().seq()).isEqualTo(2);
        assertThat(flow.collector.partialAnswer().orElseThrow().text()).isEqualTo("第一段第二段");
    }

    @Test
    void completedResultIsImmutableAndCompletionIsIdempotent() {
        var flow = new Flow();
        flow.status("planning", "计划");
        flow.send("sources", Map.of("items", List.of()));
        flow.delta("固定回答😀");
        AgentEvent done = flow.done("SUCCEEDED", null, null);
        var result = flow.finish();
        assertThat(flow.collector.endOfInput()).isSameAs(result);
        assertThat(flow.collector.result()).containsSame(result);
        assertThat(result.done()).isSameAs(done);
        assertThat(flow.collector.partialAnswer()).isEqualTo(result.answer());
        assertThatThrownBy(() -> result.sources().orElseThrow().items().add(null)).isInstanceOf(UnsupportedOperationException.class);
        assertThatThrownBy(() -> result.done().executionResult().modelUsage().add(null)).isInstanceOf(UnsupportedOperationException.class);
        assertThatThrownBy(() -> result.done().executionResult().toolCalls().add(null)).isInstanceOf(UnsupportedOperationException.class);
        assertThatThrownBy(() -> flow.collector.accept(done)).isInstanceOf(IllegalStateException.class).hasNoCause();
        assertThat(result.answer().orElseThrow().text()).isEqualTo("固定回答😀");
    }

    @Test
    void duplicateDoneBeforeCompletionCannotProduceAResult() {
        var flow = new Flow();
        flow.status("planning", "计划");
        flow.delta("已接受");
        AgentEvent done = flow.done("SUCCEEDED", null, null);
        assertThatThrownBy(() -> flow.collector.accept(done)).isInstanceOf(IllegalStateException.class);
        assertThatThrownBy(flow.collector::endOfInput).isInstanceOf(IllegalStateException.class);
        assertThat(flow.collector.result()).isEmpty();
        assertThat(flow.collector.partialAnswer().orElseThrow().text()).isEqualTo("已接受");
    }

    @ParameterizedTest
    @ValueSource(booleans = {true, false})
    void duplicateOrReplayedValidatedEventDoesNotAppendAgain(boolean consecutive) {
        var flow = new Flow();
        flow.status("planning", "计划");
        AgentEvent first = flow.delta("第一段");
        if (!consecutive) flow.delta("第二段");
        assertThatThrownBy(() -> flow.collector.accept(first)).isInstanceOf(IllegalStateException.class).hasNoCause();
        assertThat(flow.collector.partialAnswer().orElseThrow().text()).isEqualTo(consecutive ? "第一段" : "第一段第二段");
        assertThatThrownBy(() -> flow.collector.accept(first)).isInstanceOf(IllegalStateException.class);
        assertThatThrownBy(flow.collector::endOfInput).isInstanceOf(IllegalStateException.class);
    }

    @Test
    void omittedValidatedEventIsALocalDeliveryFailureNotAnInvitationToReorder() {
        var flow = new Flow();
        flow.status("planning", "计划");
        flow.validate("delta", Map.of("text", "被调用方遗漏"));
        AgentEvent later = flow.validate("delta", Map.of("text", "不能只接受后缀"));
        assertThatThrownBy(() -> flow.collector.accept(later)).isInstanceOf(IllegalStateException.class);
        assertThat(flow.collector.partialAnswer()).isEmpty();
        assertThat(flow.collector.result()).isEmpty();
    }

    @ParameterizedTest
    @ValueSource(booleans = {true, false})
    void eofWithoutDoneCannotProduceResultAndRetainsOnlyValidPartialText(boolean hasDelta) {
        var flow = new Flow();
        flow.status("planning", "计划");
        if (hasDelta) flow.delta("中断前有效😀");
        assertThatThrownBy(flow::finish).isInstanceOf(EventValidator.ProtocolException.class).hasNoCause();
        assertThat(flow.collector.doneReceived()).isFalse();
        assertThat(flow.collector.result()).isEmpty();
        assertThat(flow.collector.partialAnswer().map(ResultCollector.Answer::text))
                .isEqualTo(hasDelta ? java.util.Optional.of("中断前有效😀") : java.util.Optional.empty());
        assertThatThrownBy(flow.collector::endOfInput).isInstanceOf(IllegalStateException.class);
    }

    @Test
    void completelyEmptyStreamCannotBeCompleted() {
        var flow = new Flow();
        assertThatThrownBy(flow::finish).isInstanceOf(EventValidator.ProtocolException.class);
        assertThat(flow.collector.result()).isEmpty();
        assertThat(flow.collector.partialAnswer()).isEmpty();
    }

    @Test
    void errorWithoutDoneDoesNotCompleteOrBecomeAnswerText() {
        var flow = new Flow();
        flow.error("INTERNAL_ERROR", "错误提示不能作为回答", false);
        assertThat(flow.collector.error().orElseThrow().message()).isEqualTo("错误提示不能作为回答");
        assertThatThrownBy(flow::finish).isInstanceOf(EventValidator.ProtocolException.class);
        assertThat(flow.collector.partialAnswer()).isEmpty();
        assertThat(flow.collector.result()).isEmpty();
    }

    @ParameterizedTest
    @ValueSource(strings = {"text", "identity", "seq", "extra", "sources", "done"})
    void rejectedEventsNeverReachCollectorOrPolluteTheAcceptedPrefix(String invalidKind) {
        var flow = new Flow();
        flow.status("planning", "计划");
        flow.delta("可信前缀😀");
        var invalid = base(3);
        String event = "delta";
        invalid.put("text", "非法后缀");
        switch (invalidKind) {
            case "text" -> invalid.put("text", 123);
            case "identity" -> invalid.put("execution_id", "802");
            case "seq" -> invalid.put("seq", 2);
            case "extra" -> invalid.put("question", "不能污染");
            case "sources" -> { event = "sources"; invalid.remove("text"); invalid.put("items", List.of()); }
            case "done" -> { event = "done"; invalid.remove("text"); invalid.put("status", "SUCCEEDED"); invalid.put("execution_result", Map.of()); }
            default -> throw new AssertionError();
        }
        var frame = new SseDecoder.BusinessFrame(event, JSON.writeValueAsString(invalid));
        assertThatThrownBy(() -> flow.collector.accept(flow.validator.validate(frame))).isInstanceOf(EventValidator.ProtocolException.class);
        assertThat(flow.collector.partialAnswer().orElseThrow().text()).isEqualTo("可信前缀😀");
        assertThat(flow.collector.partialAnswer().orElseThrow().deltaCount()).isEqualTo(1);
        assertThatThrownBy(flow.collector::endOfInput).isInstanceOf(IllegalStateException.class);
        assertThat(flow.collector.result()).isEmpty();
    }

    @Test
    void errorAfterValidDeltaButIllegalFollowingDeltaCannotPolluteAnswer() {
        var flow = new Flow();
        flow.status("planning", "计划");
        flow.delta("有效内容");
        flow.error("AGENT_EXECUTION_FAILED", "脱敏提示", false);
        assertThatThrownBy(() -> flow.delta("错误后的非法回答")).isInstanceOf(EventValidator.ProtocolException.class);
        assertThat(flow.collector.partialAnswer().orElseThrow().text()).isEqualTo("有效内容");
        assertThat(flow.collector.error().orElseThrow().code()).isEqualTo(ErrorCode.AGENT_EXECUTION_FAILED);
        assertThat(flow.collector.result()).isEmpty();
    }

    @Test
    void legalDoneNotForwardedToCollectorCannotBeReplacedByEof() {
        var flow = new Flow();
        flow.status("planning", "计划");
        flow.delta("正文");
        flow.validate("done", Map.of("status", "SUCCEEDED", "execution_result", metadata(null, null)));
        assertThatThrownBy(flow.collector::endOfInput).isInstanceOf(IllegalStateException.class);
        assertThat(flow.collector.result()).isEmpty();
    }

    @Test
    void laterProtocolFailurePreventsCompletionEvenIfCollectorHasReceivedDone() {
        var flow = new Flow();
        flow.status("planning", "计划");
        flow.delta("正文");
        flow.done("SUCCEEDED", null, null);
        assertThatThrownBy(() -> flow.delta("done后的非法帧")).isInstanceOf(EventValidator.ProtocolException.class);
        assertThatThrownBy(flow.collector::endOfInput).isInstanceOf(IllegalStateException.class);
        assertThat(flow.collector.result()).isEmpty();
        assertThat(flow.collector.partialAnswer().orElseThrow().text()).isEqualTo("正文");
    }

    @Test
    void nullInputStopsCollectionWithoutDestroyingEarlierCandidate() {
        var flow = new Flow();
        flow.status("planning", "计划");
        flow.delta("保留");
        assertThatThrownBy(() -> flow.collector.accept(null)).isInstanceOf(IllegalStateException.class).hasNoCause();
        assertThat(flow.collector.partialAnswer().orElseThrow().text()).isEqualTo("保留");
        assertThatThrownBy(flow.collector::endOfInput).isInstanceOf(IllegalStateException.class);
        assertThatThrownBy(() -> new ResultCollector(null)).isInstanceOf(IllegalArgumentException.class).hasNoCause();
    }

    @Test
    void decoderValidatorCollectorPipelineHandlesEveryByteAndHeartbeats() {
        var flow = new Flow();
        var decoder = flow.decoder();
        String stream = ": heartbeat\r\n\r\n" + wire("status", baseWith(1, "stage", "planning", "message", "说明"))
                + wire("sources", baseWith(2, "items", List.of())) + wire("delta", baseWith(3, "text", "中文😀\n"))
                + ": heartbeat\n\n" + wire("delta", baseWith(4, "text", "e\u0301🧑‍💻"))
                + wire("done", baseWith(5, "status", "SUCCEEDED", "execution_result", metadata(null, null)));
        byte[] bytes = stream.getBytes(StandardCharsets.UTF_8);
        for (int i = 0; i < bytes.length; i++) decoder.accept(bytes, i, 1);
        decoder.endOfInput();
        var result = flow.collector.endOfInput();
        assertThat(result.answer().orElseThrow().text()).isEqualTo("中文😀\ne\u0301🧑‍💻");
        assertThat(result.answer().orElseThrow().deltaCount()).isEqualTo(2);
        assertThat(result.done().header().seq()).isEqualTo(5);
    }

    @Test
    void incompleteWireFrameCannotBeMistakenForCollectedDone() {
        var flow = new Flow();
        var decoder = flow.decoder();
        String prefix = wire("status", baseWith(1, "stage", "planning", "message", "说明"))
                + wire("delta", baseWith(2, "text", "已验证片段😀"));
        String done = wire("done", baseWith(3, "status", "SUCCEEDED", "execution_result", metadata(null, null)));
        decoder.accept((prefix + done.substring(0, done.length() - 1)).getBytes(StandardCharsets.UTF_8));
        assertThatThrownBy(decoder::endOfInput).isInstanceOf(SseDecoder.DecodingException.class);
        assertThat(flow.collector.doneReceived()).isFalse();
        assertThat(flow.collector.result()).isEmpty();
        assertThat(flow.collector.partialAnswer().orElseThrow().text()).isEqualTo("已验证片段😀");
    }

    @Test
    void repeatedSourcesBeforeDeltaRetainOnlyTheLatestValidatedSnapshot() {
        var flow = new Flow();
        flow.status("planning", "计划");
        flow.send("sources", Map.of("items", List.of()));
        AgentEvent latest = flow.send("sources", Map.of("items", List.of()));
        flow.delta("正文");
        flow.done("SUCCEEDED", null, null);
        var result = flow.finish();
        assertThat(result.sources().orElseThrow()).isSameAs(latest);
        assertThat(result.sources().orElseThrow().header().seq()).isEqualTo(3);
        assertThat(result.answer().orElseThrow().text()).isEqualTo("正文");
    }

    @Test
    void decoderFailureStopsTheWholeSuffixAndKeepsOnlyEarlierValidatedDeltas() {
        var flow = new Flow();
        var decoder = flow.decoder();
        String input = wire("status", baseWith(1, "stage", "planning", "message", "说明"))
                + wire("delta", baseWith(2, "text", "可信前缀😀"))
                + wire("sources", baseWith(3, "items", List.of()))
                + wire("delta", baseWith(4, "text", "不得进入回答的后缀"))
                + wire("done", baseWith(5, "status", "SUCCEEDED", "execution_result", metadata(null, null)));
        assertThatThrownBy(() -> decoder.accept(input.getBytes(StandardCharsets.UTF_8))).isInstanceOf(EventValidator.ProtocolException.class);
        assertThatThrownBy(decoder::endOfInput).isInstanceOf(IllegalStateException.class);
        assertThatThrownBy(flow.collector::endOfInput).isInstanceOf(IllegalStateException.class);
        assertThat(flow.collector.partialAnswer().orElseThrow().text()).isEqualTo("可信前缀😀");
        assertThat(flow.collector.partialAnswer().orElseThrow().deltaCount()).isEqualTo(1);
        assertThat(flow.collector.result()).isEmpty();
        assertThat(flow.collector.doneReceived()).isFalse();
    }

    @Test
    void independentCollectorsDoNotShareAnswerOrCompletionState() {
        var first = new Flow();
        var second = new Flow();
        first.status("planning", "一");
        second.error("INTERNAL_ERROR", "二", false);
        first.delta("仅第一条");
        second.done("FAILED", "INTERNAL_ERROR", "二");
        assertThat(second.finish().answer()).isEmpty();
        assertThat(first.collector.partialAnswer().orElseThrow().text()).isEqualTo("仅第一条");
        assertThat(first.collector.doneReceived()).isFalse();
    }

    @Test
    void diagnosticsDoNotPrintAnswerStatusOrErrorMessages() {
        String sensitive = "private-question-answer-grant-service-key";
        var flow = new Flow();
        flow.status("planning", sensitive);
        flow.delta(sensitive);
        flow.error("INTERNAL_ERROR", sensitive, false);
        flow.done("PARTIAL", "INTERNAL_ERROR", sensitive);
        var result = flow.finish();
        assertThat(flow.collector.toString()).doesNotContain(sensitive);
        assertThat(result.toString()).doesNotContain(sensitive);
        assertThat(result.answer().orElseThrow().toString()).doesNotContain(sensitive);
        assertThatThrownBy(() -> flow.collector.accept(null)).isInstanceOf(IllegalStateException.class)
                .hasNoCause().hasMessageNotContaining(sensitive);
    }

    private static void assertMockMetadata(AgentEvent.ExecutionResult value) {
        assertThat(value).isInstanceOf(AgentEvent.MockExecutionResult.class);
        assertThat(value.modelProvider()).isNull();
        assertThat(value.modelName()).isNull();
        assertThat(value.promptTokens()).isNull();
        assertThat(value.completionTokens()).isNull();
        assertThat(value.modelUsage()).isEmpty();
        assertThat(value.toolCalls()).isEmpty();
        assertThat(value.resolvedContext()).isNull();
    }

    private static Map<String, Object> base(long seq) {
        var value = new LinkedHashMap<String, Object>();
        value.put("requestId", REQUEST_ID);
        value.put("execution_id", "801");
        value.put("conversation_id", "701");
        value.put("seq", seq);
        value.put("timestamp", TIME);
        return value;
    }

    private static Map<String, Object> baseWith(long seq, Object... fields) {
        var value = base(seq);
        for (int i = 0; i < fields.length; i += 2) value.put((String) fields[i], fields[i + 1]);
        return value;
    }

    private static Map<String, Object> metadata(String code, String message) {
        var value = new LinkedHashMap<String, Object>();
        value.put("model_provider", null);
        value.put("model_name", null);
        value.put("prompt_tokens", null);
        value.put("completion_tokens", null);
        value.put("model_usage", List.of());
        value.put("tool_calls", List.of());
        value.put("resolved_context", null);
        value.put("error_code", code);
        value.put("error_message", message);
        return value;
    }

    private static String wire(String event, Map<String, Object> value) {
        return "event: " + event + "\ndata: " + JSON.writeValueAsString(value) + "\n\n";
    }

    // 夹具只通过真实 Validator 创建 AgentEvent，Collector 不接触帧或 JSON。
    private static final class Flow {
        final EventValidator validator = new EventValidator(new EventValidator.TrustedContext(REQUEST_ID, "801", "701"));
        final ResultCollector collector = new ResultCollector(validator);
        long nextSeq = 1;

        AgentEvent validate(String event, Map<String, Object> fields) {
            var value = base(nextSeq);
            value.putAll(fields);
            AgentEvent accepted = validator.validate(new SseDecoder.BusinessFrame(event, JSON.writeValueAsString(value)));
            nextSeq++;
            return accepted;
        }

        AgentEvent send(String event, Map<String, Object> fields) {
            AgentEvent accepted = validate(event, fields);
            collector.accept(accepted);
            return accepted;
        }

        void status(String stage, String message) { send("status", Map.of("stage", stage, "message", message)); }
        AgentEvent delta(String text) { return send("delta", Map.of("text", text)); }
        void error(String code, String message, boolean retryable) {
            send("error", Map.of("code", code, "message", message, "retryable", retryable));
        }
        AgentEvent done(String status, String code, String message) {
            return send("done", Map.of("status", status, "execution_result", metadata(code, message)));
        }
        ResultCollector.Result finish() { return collector.endOfInput(); }
        SseDecoder decoder() {
            return new SseDecoder(frame -> {
                if (frame instanceof SseDecoder.BusinessFrame business) collector.accept(validator.validate(business));
            });
        }
    }
}
