package com.shoppilot.backend.agent.sse;

import com.shoppilot.backend.common.exception.ErrorCode;
import com.shoppilot.backend.dto.StatisticsQuery;
import com.shoppilot.backend.vo.StatisticsIntervalView;
import tools.jackson.databind.JsonNode;

import java.time.Clock;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.HashMap;
import java.util.HashSet;
import java.util.Set;

import static com.shoppilot.backend.agent.sse.EventValidator.requireFields;
import static com.shoppilot.backend.agent.sse.EventValidator.text;

/** 严格读取 Provider 报告与工具引用，独立回执验证在完整 EOF 后执行。 */
final class RealExecutionResultReader {
    private static final Set<String> MOD_FIELDS = Set.of("model_call_id", "call_seq", "provider", "model", "finish_reason",
            "prompt_tokens", "completion_tokens", "outcome", "proposed_tool_count");
    private static final Set<String> SEMANTIC_MODEL_FIELDS = Set.of("model_call_id", "call_seq", "provider", "model",
            "finish_reason", "prompt_tokens", "completion_tokens", "outcome", "proposed_tool_count", "stage");
    private static final Set<String> TOOL_FIELDS = Set.of("tool_call_id", "tool_seq", "tool_name", "arguments", "model_call_id");
    private static final Set<String> ARG_FIELDS = Set.of("start_time", "end_time", "time_zone");

    static AgentEvent.RealExecutionResult read(JsonNode data, String status, boolean semantic) {
        require(!"PARTIAL".equals(status) && data.get("resolved_context").isNull());
        var models = data.get("model_usage");
        var refs = data.get("tool_calls");
        require(models.isArray() && models.size() <= 6 && refs.isArray() && refs.size() <= 5);
        var calls = new LinkedHashMap<String, AgentEvent.ModelUsage>();
        AgentEvent.ModelUsage actual = null;
        long prompt = 0, completion = 0;
        boolean known = !models.isEmpty();
        for (JsonNode node : models) {
            var call = model(node, semantic);
            require(call.callSeq() == calls.size() + 1 && calls.putIfAbsent(call.modelCallId(), call) == null);
            if (call.model() != null) actual = call;
            known &= call.promptTokens() != null && call.completionTokens() != null;
            prompt = add(prompt, call.promptTokens());
            completion = add(completion, call.completionTokens());
        }
        String provider = nullableText(data, "model_provider", 64);
        String modelName = nullableText(data, "model_name", 128);
        require(actual == null ? provider == null && modelName == null
                : actual.provider().equals(provider) && actual.model().equals(modelName));
        Long reportedPrompt = count(data, "prompt_tokens");
        Long reportedCompletion = count(data, "completion_tokens");
        require(known ? reportedPrompt != null && reportedPrompt == prompt
                && reportedCompletion != null && reportedCompletion == completion
                : reportedPrompt == null && reportedCompletion == null);

        var tools = new ArrayList<AgentEvent.ToolReference>();
        var ids = new HashSet<String>();
        var mentions = new HashMap<String, Integer>();
        int modelSeq = 0;
        for (JsonNode node : refs) {
            var tool = reference(node);
            var call = calls.get(tool.modelCallId());
            require(tool.toolSeq() == tools.size() + 1 && ids.add(tool.toolCallId()) && call != null
                    && "tool_calls".equals(call.finishReason()) && "SUCCEEDED".equals(call.outcome())
                    && (!semantic || call.stage() == AgentEvent.ModelStage.AGENT)
                    && call.callSeq() >= modelSeq);
            modelSeq = call.callSeq();
            tools.add(tool);
            require(mentions.merge(call.modelCallId(), 1, Integer::sum) <= call.proposedToolCount());
        }
        if (semantic) {
            SemanticModelHistory.validate(status, new ArrayList<>(calls.values()), tools);
        } else if ("SUCCEEDED".equals(status)) {
            require(!calls.isEmpty());
            for (var call : calls.values()) {
                String expected = call.callSeq() == calls.size() ? "stop" : "tool_calls";
                require("SUCCEEDED".equals(call.outcome()) && expected.equals(call.finishReason())
                        && call.proposedToolCount().equals(mentions.getOrDefault(call.modelCallId(), 0)));
            }
        }
        String error = nullableText(data, "error_code", 64);
        ErrorCode code = error == null ? null : ErrorCode.valueOf(error);
        String message = nullableText(data, "error_message", 500);
        return new AgentEvent.RealExecutionResult(provider, modelName,
                reportedPrompt == null ? null : reportedPrompt.toString(),
                reportedCompletion == null ? null : reportedCompletion.toString(),
                new ArrayList<>(calls.values()), tools, null, code,
                code != null && message != null ? code.getMessage() : message, semantic);
    }

    private static AgentEvent.ModelUsage model(JsonNode node, boolean semantic) {
        requireFields(node, semantic ? SEMANTIC_MODEL_FIELDS : MOD_FIELDS);
        AgentEvent.ModelStage stage = null;
        if (semantic) {
            String value = text(node, "stage", 16);
            require(Set.of("INTERPRET", "REVIEW", "AGENT").contains(value));
            stage = AgentEvent.ModelStage.valueOf(value);
        }
        String id = uuid(node, "model_call_id");
        int seq = integer(node.get("call_seq"), 1, 6);
        String provider = text(node, "provider", 64);
        require("qwen".equals(provider));
        String model = nullableText(node, "model", 128);
        require(model == null || (!model.isBlank() && model.codePoints().allMatch(RealExecutionResultReader::printable)));
        String reason = nullableText(node, "finish_reason", 16);
        require(reason == null || Set.of("stop", "tool_calls", "length", "content_filter").contains(reason));
        String outcome = text(node, "outcome", 16);
        require(Set.of("SUCCEEDED", "FAILED", "INTERRUPTED").contains(outcome));
        JsonNode count = node.get("proposed_tool_count");
        Integer proposals = count.isNull() ? null : integer(count, 0, 64);
        if ("SUCCEEDED".equals(outcome)) {
            require(model != null && proposals != null && (("stop".equals(reason) && proposals == 0)
                    || ("tool_calls".equals(reason) && proposals > 0)));
        }
        return new AgentEvent.ModelUsage(id, seq, provider, model, reason, count(node, "prompt_tokens"),
                count(node, "completion_tokens"), outcome, proposals, stage);
    }

    private static AgentEvent.ToolReference reference(JsonNode node) {
        requireFields(node, TOOL_FIELDS);
        var arguments = node.get("arguments");
        requireFields(arguments, ARG_FIELDS);
        String name = text(node, "tool_name", 64);
        require("get_sales_summary".equals(name));
        String start = text(arguments, "start_time", 24);
        String end = text(arguments, "end_time", 24);
        String timeZone = text(arguments, "time_zone", 32);
        // 仅允许显式端点；复用原 P02 统计区间并要求 UTC 毫秒规范形式。
        StatisticsIntervalView canonical;
        try {
            canonical = StatisticsIntervalView.from(StatisticsQuery.parse(start, end, timeZone, Clock.systemUTC()));
        } catch (com.shoppilot.backend.common.exception.BusinessException invalid) {
            throw new EventValidator.ProtocolException();
        }
        require(start.equals(canonical.startTime()) && end.equals(canonical.endTime()));
        return new AgentEvent.ToolReference(text(node, "tool_call_id", 64), integer(node.get("tool_seq"), 1, 5),
                name, new AgentEvent.SalesArguments(start, end, timeZone), uuid(node, "model_call_id"));
    }

    private static boolean printable(int codePoint) {
        return codePoint == ' ' || switch (Character.getType(codePoint)) {
            case Character.CONTROL, Character.FORMAT, Character.SURROGATE, Character.UNASSIGNED, Character.PRIVATE_USE,
                 Character.SPACE_SEPARATOR, Character.LINE_SEPARATOR, Character.PARAGRAPH_SEPARATOR -> false;
            default -> true;
        };
    }

    private static String uuid(JsonNode node, String field) {
        String value = text(node, field, 36);
        require(value.matches("[0-9a-f]{8}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{12}"));
        return value;
    }

    private static String nullableText(JsonNode node, String field, int max) {
        return node.get(field).isNull() ? null : text(node, field, max);
    }

    private static Long count(JsonNode node, String field) {
        String value = nullableText(node, field, 19);
        if (value == null) return null;
        require(value.matches("0|[1-9][0-9]{0,18}"));
        return Long.parseLong(value);
    }

    private static int integer(JsonNode node, int minimum, int maximum) {
        require(node.isIntegralNumber() && node.canConvertToInt() && node.intValue() >= minimum && node.intValue() <= maximum);
        return node.intValue();
    }

    private static long add(long total, Long value) {
        if (value == null) return total;
        require(Long.MAX_VALUE - total >= value);
        return total + value;
    }

    private static void require(boolean condition) {
        if (!condition) throw new EventValidator.ProtocolException();
    }
}
