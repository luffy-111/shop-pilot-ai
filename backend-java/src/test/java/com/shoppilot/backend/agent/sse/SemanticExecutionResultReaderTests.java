package com.shoppilot.backend.agent.sse;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import tools.jackson.databind.node.ArrayNode;
import tools.jackson.databind.node.ObjectNode;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class SemanticExecutionResultReaderTests {
    @Test
    void stagesAreDecodedThroughTheNegotiatedValidator() {
        var report = validate(semanticDone(), true);
        assertThat(report.semantic()).isTrue();
        assertThat(report.modelUsage()).extracting(AgentEvent.ModelUsage::stage).containsExactly(
                AgentEvent.ModelStage.INTERPRET, AgentEvent.ModelStage.REVIEW,
                AgentEvent.ModelStage.AGENT, AgentEvent.ModelStage.AGENT);
        assertThat(report.toolCalls()).singleElement().satisfies(tool ->
                assertThat(tool.modelCallId()).isEqualTo(report.modelUsage().get(2).modelCallId()));
    }

    @ParameterizedTest
    @ValueSource(strings = {"no-interpret", "no-review", "wrong-order", "repeat-stage", "illegal-stage", "missing-stage",
            "duplicate-id", "duplicate-seq", "skip-seq", "budget", "semantic-tool", "wrong-agent", "unknown-call",
            "no-stop", "after-stop", "forged-count", "inconsistent-total", "negative", "overflow"})
    void rejectsAdversarialStagedDone(String attack) {
        var frame = semanticDone();
        var result = (ObjectNode) frame.get("execution_result");
        var calls = (ArrayNode) result.get("model_usage");
        var interpret = (ObjectNode) calls.get(0);
        var review = (ObjectNode) calls.get(1);
        var invoke = (ObjectNode) calls.get(2);
        var stop = (ObjectNode) calls.get(3);
        var tool = (ObjectNode) result.get("tool_calls").get(0);
        switch (attack) {
            case "no-interpret" -> removeAndRenumber(calls, 0);
            case "no-review" -> removeAndRenumber(calls, 1);
            case "wrong-order" -> { interpret.put("stage", "REVIEW"); review.put("stage", "INTERPRET"); }
            case "repeat-stage" -> review.put("stage", "INTERPRET");
            case "illegal-stage" -> interpret.put("stage", "classify");
            case "missing-stage" -> interpret.remove("stage");
            case "duplicate-id" -> review.put("model_call_id", interpret.get("model_call_id").stringValue());
            case "duplicate-seq" -> review.put("call_seq", 1);
            case "skip-seq" -> stop.put("call_seq", 5);
            case "budget" -> {
                for (int i = 5; i <= 7; i++) calls.add(stop.deepCopy().put("call_seq", i));
            }
            case "semantic-tool" -> {
                interpret.put("finish_reason", "tool_calls").put("proposed_tool_count", 1);
                tool.put("model_call_id", interpret.get("model_call_id").stringValue());
            }
            case "wrong-agent" -> tool.put("model_call_id", stop.get("model_call_id").stringValue());
            case "unknown-call" -> tool.put("model_call_id", "11111111-1111-4111-8111-111111111111");
            case "no-stop" -> calls.remove(3);
            case "after-stop" -> calls.add(stop.deepCopy().put("call_seq", 5)
                    .put("model_call_id", "77777777-7777-4777-8777-777777777777"));
            case "forged-count" -> invoke.put("proposed_tool_count", 2);
            case "inconsistent-total" -> result.put("completion_tokens", "123");
            case "negative" -> interpret.put("prompt_tokens", "-1");
            case "overflow" -> review.put("prompt_tokens", "9223372036854775808");
            default -> throw new AssertionError(attack);
        }
        assertThatThrownBy(() -> validate(frame, true)).isInstanceOf(EventValidator.ProtocolException.class);
    }

    @Test
    void terminalFramesCannotSwitchProfiles() {
        assertThat(validate(B33WireFixture.done(), false).semantic()).isFalse();
        assertThatThrownBy(() -> validate(B33WireFixture.done(), true)).isInstanceOf(EventValidator.ProtocolException.class);
        assertThatThrownBy(() -> validate(semanticDone(), false)).isInstanceOf(EventValidator.ProtocolException.class);
    }

    @Test
    void acceptsClarificationOnlyForContextProfileAndWithTwoToolFreeStages() {
        var frame = semanticDone().put("status", "CLARIFY_REQUIRED");
        frame.putObject("context_decision").put("reason", "MISSING_TIME");
        var result = (ObjectNode) frame.get("execution_result");
        var usage = (ArrayNode) result.get("model_usage");
        usage.remove(3);
        usage.remove(2);
        result.putNull("prompt_tokens").putNull("completion_tokens");
        for (var call : usage) ((ObjectNode) call).putNull("prompt_tokens").putNull("completion_tokens");
        ((ArrayNode) result.get("tool_calls")).removeAll();
        assertThat(validateContext(frame).contextDecision().get("reason").stringValue()).isEqualTo("MISSING_TIME");
        assertThatThrownBy(() -> validate(frame, true)).isInstanceOf(EventValidator.ProtocolException.class);
        ((ObjectNode) usage.get(1)).put("proposed_tool_count", 1);
        assertThatThrownBy(() -> validateContext(frame)).isInstanceOf(EventValidator.ProtocolException.class);
    }

    private static AgentEvent.Done validateContext(ObjectNode frame) {
        var context = new EventValidator.TrustedContext(frame.get("requestId").stringValue(), "801", "701");
        var validator = new EventValidator(context, true, true, false, true);
        var status = B33WireFixture.status(frame);
        status.remove("context_decision");
        validator.validate(new SseDecoder.BusinessFrame("status", status.toString()));
        var done = (AgentEvent.Done) validator.validate(new SseDecoder.BusinessFrame("done", frame.toString()));
        validator.endOfInput();
        return done;
    }

    @Test
    void failedReviewPreservesActualUnknownFinishReason() {
        var frame = semanticDone();
        var result = (ObjectNode) frame.get("execution_result");
        var calls = (ArrayNode) result.get("model_usage");
        calls.remove(3);
        calls.remove(2);
        ((ArrayNode) result.get("tool_calls")).removeAll();
        ((ObjectNode) calls.get(1)).put("outcome", "INTERRUPTED").putNull("finish_reason")
                .putNull("proposed_tool_count");
        result.put("error_code", "AGENT_TIMEOUT").put("error_message", "safe");
        var parsed = RealExecutionResultReader.read(result, "TIMED_OUT", true);
        assertThat(parsed.modelUsage()).hasSize(2);
        assertThat(parsed.modelUsage().get(1).finishReason()).isNull();
        assertThat(parsed.modelUsage().get(1).outcome()).isEqualTo("INTERRUPTED");
    }

    private static void removeAndRenumber(ArrayNode calls, int index) {
        calls.remove(index);
        for (int i = 0; i < calls.size(); i++) ((ObjectNode) calls.get(i)).put("call_seq", i + 1);
    }

    private static ObjectNode semanticDone() {
        var frame = B33WireFixture.done();
        var calls = (ArrayNode) frame.get("execution_result").get("model_usage");
        var tool = (ObjectNode) calls.get(0);
        var stop = (ObjectNode) calls.get(1);
        var first = stop.deepCopy().put("stage", "INTERPRET").put("call_seq", 1)
                .put("model_call_id", "44444444-4444-4444-8444-444444444444");
        var second = stop.deepCopy().put("stage", "REVIEW").put("call_seq", 2)
                .put("model_call_id", "55555555-5555-4555-8555-555555555555");
        tool.put("stage", "AGENT").put("call_seq", 3);
        stop.put("stage", "AGENT").put("call_seq", 4);
        calls.removeAll().add(first).add(second).add(tool).add(stop);
        return frame;
    }

    private static AgentEvent.RealExecutionResult validate(ObjectNode frame, boolean semantic) {
        var context = new EventValidator.TrustedContext(frame.get("requestId").stringValue(), "801", "701");
        var validator = new EventValidator(context, true, semantic);
        validator.validate(new SseDecoder.BusinessFrame("status", B33WireFixture.status(frame).toString()));
        var done = (AgentEvent.Done) validator.validate(new SseDecoder.BusinessFrame("done", frame.toString()));
        validator.endOfInput();
        return (AgentEvent.RealExecutionResult) done.executionResult();
    }
}
