package com.shoppilot.backend.agent.sse;

import com.shoppilot.backend.common.exception.ErrorCode;
import com.shoppilot.backend.dto.BusinessToolRequests;
import com.shoppilot.backend.dto.StatisticsQuery;
import com.shoppilot.backend.service.BusinessReadOnlyToolService;
import com.shoppilot.backend.vo.StatisticsIntervalView;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

import java.nio.charset.StandardCharsets;
import java.time.Clock;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Set;

import static com.shoppilot.backend.agent.sse.EventValidator.requireFields;
import static com.shoppilot.backend.agent.sse.EventValidator.text;

/** 严格读取 Provider 报告与工具引用，独立回执验证在完整 EOF 后执行。 */
public final class RealExecutionResultReader {
    private static final Set<String> MOD_FIELDS = Set.of("model_call_id", "call_seq", "provider", "model", "finish_reason",
            "prompt_tokens", "completion_tokens", "outcome", "proposed_tool_count");
    private static final Set<String> SEMANTIC_MODEL_FIELDS = Set.of("model_call_id", "call_seq", "provider", "model",
            "finish_reason", "prompt_tokens", "completion_tokens", "outcome", "proposed_tool_count", "stage");
    private static final Set<String> TOOL_FIELDS = Set.of("tool_call_id", "tool_seq", "tool_name", "arguments", "model_call_id");
    private static final Set<String> ARG_FIELDS = Set.of("start_time", "end_time", "time_zone");
    private static final JsonMapper ARGS_JSON = JsonMapper.builder().build();

    static AgentEvent.RealExecutionResult read(JsonNode data, String status, boolean semantic) {
        return read(data, status, semantic, false);
    }

    static AgentEvent.RealExecutionResult read(JsonNode data, String status, boolean semantic, boolean unified) {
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
        var knowledge = data.has("knowledge") ? readKnowledge(data.get("knowledge"), unified) : null;
        String fastPath = data.has("fast_path") ? text(data, "fast_path", 16) : null;
        if (fastPath != null) {
            require(com.shoppilot.backend.service.SimpleDialogFastPath.Kind.fromWire(fastPath) != null
                    && "SUCCEEDED".equals(status) && knowledge == null
                    && calls.isEmpty() && tools.isEmpty()
                    && provider == null && modelName == null
                    && reportedPrompt == null && reportedCompletion == null);
        } else if (knowledge != null) {
            validateKnowledge(status, new ArrayList<>(calls.values()), tools, knowledge, semantic);
        } else if (semantic) {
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
                code != null && message != null
                        ? com.shoppilot.backend.service.SimpleDialogFastPath.safeErrorMessage(code, message)
                        : message,
                semantic, knowledge, fastPath);
    }

    private static AgentEvent.KnowledgeReport readKnowledge(JsonNode node, boolean unified) {
        boolean automatic = node.has("proof_version");
        if (automatic) {
            require(unified && integer(node.get("proof_version"), 2, 2) == 2);
            requireFields(node, Set.of("tool_call_id", "query", "quotes", "proof", "proof_version"));
        } else requireFields(node, Set.of("tool_call_id", "query", "quotes", "proof"));
        String toolId = nullableText(node, "tool_call_id", 64);
        String query = nullableText(node, "query", 1600);
        String proof = nullableText(node, "proof", 64);
        require(proof == null || proof.matches("[0-9a-f]{64}"));
        require(toolId == null || toolId.matches("[A-Za-z0-9_-]{1,64}"));
        require(query == null || (!query.isBlank() && query.codePointCount(0, query.length()) <= 800
                && query.codePoints().noneMatch(c -> c < 32 || c == 127)));
        var quotes = node.get("quotes");
        require(quotes.isArray() && quotes.size() <= 3);
        var result = new ArrayList<AgentEvent.KnowledgeQuote>();
        var ids = new HashSet<String>();
        for (var quote : quotes) {
            requireFields(quote, Set.of("document_id", "chunk_id", "index_attempt", "index_config_id", "page", "heading", "excerpt"));
            String doc = text(quote, "document_id", 19), chunk = text(quote, "chunk_id", 36);
            String config = text(quote, "index_config_id", 64), excerpt = text(quote, "excerpt", 512);
            var attempt = quote.get("index_attempt");
            require(doc.matches("[1-9][0-9]{0,18}")
                    && chunk.matches("[0-9a-f]{8}-[0-9a-f]{4}-5[0-9a-f]{3}-[89ab][0-9a-f]{3}-[0-9a-f]{12}") && ids.add(chunk)
                    && attempt.isIntegralNumber() && attempt.canConvertToLong() && attempt.asLong() >= 1 && attempt.asLong() <= 4294967295L
                    && config.matches("[A-Za-z0-9][A-Za-z0-9._-]{0,63}") && !excerpt.isBlank()
                    && excerpt.getBytes(StandardCharsets.UTF_8).length <= 512);
            Integer page = quote.get("page").isNull() ? null : integer(quote.get("page"), 1, 100);
            String heading = nullableText(quote, "heading", 320);
            require(heading == null || heading.codePointCount(0, heading.length()) <= 160);
            result.add(new AgentEvent.KnowledgeQuote(Long.parseLong(doc), chunk, attempt.asLong(), config, page, heading, excerpt));
        }
        return new AgentEvent.KnowledgeReport(toolId, query, result, proof, automatic ? 2 : 1);
    }

    public static void validateKnowledge(String status, List<AgentEvent.ModelUsage> calls, List<AgentEvent.ToolReference> tools,
                                  AgentEvent.KnowledgeReport report, boolean semantic) {
        boolean success = "SUCCEEDED".equals(status);
        if (report.proofVersion() == 2) {
            require(semantic && calls.size() >= 2 && semanticApproval(calls.get(0), AgentEvent.ModelStage.INTERPRET)
                    && semanticApproval(calls.get(1), AgentEvent.ModelStage.REVIEW));
            calls = calls.subList(2, calls.size());
        }
        require(tools.isEmpty() && calls.size() <= 2 && calls.stream().allMatch(call ->
                call.stage() == (semantic ? AgentEvent.ModelStage.AGENT : null)));
        if (success) {
            require(!calls.isEmpty() && report.toolCallId() != null && report.query() != null && report.proof() != null
                    && (report.quotes().isEmpty() || calls.size() == 2));
        } else require(report.toolCallId() == null && report.query() == null && report.quotes().isEmpty() && report.proof() == null);
        if (success || calls.size() == 2) require(knowledgeCall(calls.get(0), "tool_calls", 1));
        if (success && calls.size() == 2) require(knowledgeCall(calls.get(1), "stop", 0));
    }

    private static boolean semanticApproval(AgentEvent.ModelUsage call, AgentEvent.ModelStage stage) {
        return call.stage() == stage && knowledgeCall(call, "stop", 0);
    }

    private static boolean knowledgeCall(AgentEvent.ModelUsage call, String reason, int count) {
        return reason.equals(call.finishReason()) && "SUCCEEDED".equals(call.outcome())
                && Integer.valueOf(count).equals(call.proposedToolCount());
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
        require(Set.of("qwen", "deepseek").contains(provider));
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
        require(arguments != null && arguments.isObject());
        String callId = text(node, "tool_call_id", 64);
        int toolSeq = integer(node.get("tool_seq"), 1, 5);
        String name = text(node, "tool_name", 64);
        String modelCallId = uuid(node, "model_call_id");
        if ("get_sales_summary".equals(name)) {
            requireFields(arguments, ARG_FIELDS);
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
            return new AgentEvent.ToolReference(callId, toolSeq, name,
                    new AgentEvent.SalesArguments(start, end, timeZone), modelCallId, null);
        }
        String canonicalArgs = validateBusinessToolArgs(callId, name, arguments);
        return new AgentEvent.ToolReference(callId, toolSeq, name, null, modelCallId, canonicalArgs);
    }

    private static String validateBusinessToolArgs(String callId, String toolName, JsonNode arguments) {
        try {
            var canonical = switch (toolName) {
                case BusinessReadOnlyToolService.LIST_PRODUCTS -> {
                    requireAllowedKeys(arguments, Set.of("keyword", "status", "page", "size"));
                    var req = new BusinessToolRequests.ListProductsRequest(
                            callId, optStr(arguments, "keyword"), optStr(arguments, "status"),
                            optInt(arguments, "page"), optInt(arguments, "size"));
                    yield req.validate().canonicalArgs();
                }
                case BusinessReadOnlyToolService.GET_PRODUCT_DETAIL -> {
                    requireAllowedKeys(arguments, Set.of("product_id", "sku"));
                    var req = new BusinessToolRequests.GetProductDetailRequest(
                            callId, optStr(arguments, "product_id"), optStr(arguments, "sku"));
                    yield req.validate().canonicalArgs();
                }
                case BusinessReadOnlyToolService.LIST_ORDERS -> {
                    requireAllowedKeys(arguments, Set.of("status", "start_time", "end_time", "time_zone", "page", "size"));
                    var req = new BusinessToolRequests.ListOrdersRequest(
                            callId, optStr(arguments, "status"), optStr(arguments, "start_time"),
                            optStr(arguments, "end_time"), optStr(arguments, "time_zone"),
                            optInt(arguments, "page"), optInt(arguments, "size"));
                    yield req.validate().canonicalArgs();
                }
                case BusinessReadOnlyToolService.GET_ORDER_DETAIL -> {
                    requireAllowedKeys(arguments, Set.of("order_id", "order_no"));
                    var req = new BusinessToolRequests.GetOrderDetailRequest(
                            callId, optStr(arguments, "order_id"), optStr(arguments, "order_no"));
                    yield req.validate().canonicalArgs();
                }
                default -> throw new EventValidator.ProtocolException();
            };
            String raw = ARGS_JSON.writeValueAsString(canonical);
            require(ARGS_JSON.readTree(raw).equals(arguments));
            return raw;
        } catch (com.shoppilot.backend.common.exception.BusinessException invalid) {
            throw new EventValidator.ProtocolException();
        }
    }

    private static void requireAllowedKeys(JsonNode node, Set<String> allowed) {
        require(node != null && node.isObject() && allowed.containsAll(node.propertyNames()));
    }

    private static String optStr(JsonNode node, String field) {
        if (!node.has(field)) return null;
        var val = node.get(field);
        require(val.isString());
        return val.stringValue();
    }

    private static Integer optInt(JsonNode node, String field) {
        if (!node.has(field)) return null;
        var val = node.get(field);
        require(val.isIntegralNumber() && val.canConvertToInt());
        return val.intValue();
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
