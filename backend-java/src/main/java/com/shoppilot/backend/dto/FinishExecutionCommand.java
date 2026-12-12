package com.shoppilot.backend.dto;

import com.shoppilot.backend.common.exception.BusinessException;
import com.shoppilot.backend.common.exception.ErrorCode;
import com.shoppilot.backend.config.ExecutionConfig;
import com.shoppilot.backend.vo.SourceView;
import tools.jackson.databind.DeserializationFeature;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

import java.math.BigInteger;
import java.time.Clock;
import java.util.HashSet;
import java.util.List;
import java.util.Set;

/** 服务端结束结果；先验证和归一化 JSON，再进入写事务。 */
public record FinishExecutionCommand(Long conversationId, Long executionId, String status, String content,
        String messageStatus, String sourcesJson, String modelProvider, String modelName,
        String modelUsageJson, String toolCallsJson, String resolvedContextJson,
        String errorCode, String errorMessage) {
    public static final Set<String> TOOLS = Set.of(
            "get_sales_summary", "get_top_products", "get_refund_summary",
            "list_products", "get_product_detail", "list_orders", "get_order_detail");
    private static final Set<String> CATALOG_TOOLS = Set.of(
            "list_products", "get_product_detail", "list_orders", "get_order_detail");
    private static final Set<String> MODEL_FIELDS = Set.of("call_id", "provider", "model", "prompt_tokens", "completion_tokens");
    private static final Set<String> TOOL_FIELDS = Set.of("call_id", "tool_name", "arguments", "result", "status", "duration_ms", "error_code");

    public Validated validate(JsonMapper json, Clock clock) {
        try {
            require(conversationId != null && conversationId > 0 && executionId != null && executionId > 0);
            require(status != null && Set.of("SUCCEEDED", "PARTIAL", "FAILED", "INTERRUPTED").contains(status));
            boolean text = content != null && !content.isBlank();
            require(!Set.of("SUCCEEDED", "PARTIAL").contains(status) || text);
            if (text) {
                require(Set.of("COMPLETE", "PARTIAL").contains(messageStatus));
                require(!"SUCCEEDED".equals(status) || "COMPLETE".equals(messageStatus));
                require(content.getBytes(java.nio.charset.StandardCharsets.UTF_8).length <= 16777215);
            }
            require(modelProvider == null || (!modelProvider.isEmpty() && modelProvider.codePointCount(0, modelProvider.length()) <= 64));
            require(modelName == null || (!modelName.isEmpty() && modelName.codePointCount(0, modelName.length()) <= 128));
            List<SourceView> sources = SourceView.readSnapshot(sourcesJson, json);
            require(text || sources == null || sources.isEmpty());
            JsonNode models = array(modelUsageJson, json, ExecutionConfig.MAX_MODEL_CALLS);
            BigInteger prompt = BigInteger.ZERO, completion = BigInteger.ZERO;
            boolean known = models != null && !models.isEmpty();
            Set<String> modelIds = new HashSet<>();
            if (models != null) for (JsonNode model : models) {
                exact(model, MODEL_FIELDS); require(modelIds.add(text(model, "call_id", 64)));
                text(model, "provider", 64); text(model, "model", 128);
                Long p = count(model.get("prompt_tokens")), c = count(model.get("completion_tokens"));
                if (p == null || c == null) known = false;
                else { prompt = prompt.add(BigInteger.valueOf(p)); completion = completion.add(BigInteger.valueOf(c)); }
            }
            JsonNode tools = array(toolCallsJson, json, ExecutionConfig.MAX_TOOL_CALLS);
            Set<String> toolIds = new HashSet<>();
            if (tools != null) for (JsonNode tool : tools) {
                exact(tool, TOOL_FIELDS); require(toolIds.add(text(tool, "call_id", 64)));
                String name = text(tool, "tool_name", 64); require(TOOLS.contains(name));
                String toolStatus = text(tool, "status", 16); require(Set.of("SUCCEEDED", "FAILED").contains(toolStatus));
                count(tool.get("duration_ms"));
                JsonNode args = tool.get("arguments");
                JsonNode result = tool.get("result");
                if (CATALOG_TOOLS.contains(name)) {
                    validateCatalogTool(name, toolStatus, args, result, tool.get("error_code"));
                    continue;
                }
                allowed(args, Set.of("start_time", "end_time", "time_zone", "top_n"));
                range(args, clock);
                if (args.has("top_n")) {
                    require(name.equals("get_top_products") && args.get("top_n").isIntegralNumber()
                            && args.get("top_n").canConvertToInt() && args.get("top_n").asInt() >= 1 && args.get("top_n").asInt() <= 50);
                }
                if (toolStatus.equals("FAILED")) { require(result.isNull()); stableError(tool.get("error_code")); }
                else {
                    require(tool.get("error_code").isNull());
                    Set<String> fields = switch (name) {
                        case "get_sales_summary" -> Set.of("interval", "currency", "basis", "sales_amount", "paid_order_count", "has_data", "daily");
                        case "get_top_products" -> Set.of("interval", "basis", "top_n", "has_data", "items");
                        default -> Set.of("interval", "currency", "basis", "refund_amount", "refund_count", "refunded_order_count", "has_data");
                    };
                    exact(result, fields);
                    exact(result.get("interval"), Set.of("start_time", "end_time", "time_zone", "boundary"));
                    require("[start,end)".equals(text(result.get("interval"), "boundary", 32)));
                    range(result.get("interval"), clock);
                    for (String field : List.of("start_time", "end_time", "time_zone")) {
                        require(result.get("interval").get(field).equals(args.get(field)));
                    }
                    require(result.get("has_data").isBoolean());
                    String basis = name.equals("get_sales_summary") ? "PAID_AT_GROSS" : name.equals("get_top_products") ? "PAID_AT_GROSS_QUANTITY" : "SUCCEEDED_AT";
                    require(basis.equals(text(result, "basis", 64)));
                    if (result.has("currency")) require("CNY".equals(text(result, "currency", 3)));
                    for (String field : List.of("sales_amount", "refund_amount")) if (result.has(field)) amount(result.get(field));
                    for (String field : List.of("paid_order_count", "refund_count", "refunded_order_count")) if (result.has(field)) require(count(result.get(field)) != null);
                    if (result.has("top_n")) {
                        JsonNode top = result.get("top_n");
                        require(top.isIntegralNumber() && top.canConvertToInt() && top.asInt() >= 1 && top.asInt() <= 50);
                        require(top.asInt() == (args.has("top_n") ? args.get("top_n").asInt() : 10));
                        require(result.get("items").isArray() && result.get("items").size() <= top.asInt());
                    }
                    if (result.has("daily")) rows(result.get("daily"), Set.of("business_date", "sales_amount", "paid_order_count"));
                    if (result.has("items")) rows(result.get("items"), Set.of("rank", "product_id", "product_name", "quantity"));
                }
            }
            JsonNode context = resolvedContextJson == null ? null : read(resolvedContextJson, json);
            if (context != null) {
                allowed(context, Set.of("start_time", "end_time", "time_zone", "sales_basis", "product_basis", "refund_basis"));
                range(context, clock);
                String[][] bases = {{"sales_basis", "PAID_AT_GROSS"}, {"product_basis", "PAID_AT_GROSS_QUANTITY"}, {"refund_basis", "SUCCEEDED_AT"}};
                for (String[] basis : bases) if (context.has(basis[0])) require(basis[1].equals(text(context, basis[0], 64)));
            }
            String safeError = null;
            if ("SUCCEEDED".equals(status)) require(errorCode == null && errorMessage == null);
            else {
                require(errorCode != null);
                safeError = com.shoppilot.backend.service.SimpleDialogFastPath.safeErrorMessage(
                        ErrorCode.valueOf(errorCode), errorMessage);
            }
            return new Validated(text ? content : null, text ? messageStatus : null,
                    sources == null ? null : json.writeValueAsString(sources), sources,
                    known ? prompt.longValueExact() : null, known ? completion.longValueExact() : null,
                    models == null ? null : models.toString(), tools == null ? null : tools.toString(),
                    context == null ? null : context.toString(), safeError);
        } catch (RuntimeException exception) {
            // 不回显上游 JSON、正文、凭据或解析异常。
            throw new BusinessException(ErrorCode.UPSTREAM_PROTOCOL_ERROR);
        }
    }

    /** 复核商品/订单只读业务工具的已提交回执结构，防止损坏或篡改回执进入渲染与持久化。 */
    public static void validateCatalogToolReceipt(String name, JsonNode args, JsonNode result) {
        validateCatalogTool(name, "SUCCEEDED", args, result, tools.jackson.databind.node.NullNode.instance);
    }

    private static void validateCatalogTool(String name, String toolStatus, JsonNode args, JsonNode result, JsonNode errorCode) {
        require(args != null && args.isObject());
        if ("FAILED".equals(toolStatus)) {
            require(result.isNull());
            stableError(errorCode);
            return;
        }
        require(errorCode.isNull() && result != null && result.isObject());
        switch (name) {
            case "list_products" -> {
                allowed(args, Set.of("keyword", "status", "page", "size"));
                exact(result, Set.of("items", "page", "size", "total", "has_data"));
                require(result.get("items").isArray() && result.get("items").size() <= BusinessToolRequests.MAX_SIZE);
                require(result.get("page").isIntegralNumber() && result.get("page").canConvertToInt() && result.get("page").asInt() >= 1);
                require(result.get("size").isIntegralNumber() && result.get("size").canConvertToInt()
                        && result.get("size").asInt() >= 1 && result.get("size").asInt() <= BusinessToolRequests.MAX_SIZE);
                require(result.get("has_data").isBoolean() && count(result.get("total")) != null);
                require(result.get("has_data").asBoolean() == !"0".equals(result.get("total").asString()));
            }
            case "get_product_detail" -> {
                allowed(args, Set.of("product_id", "sku"));
                exact(result, Set.of("found", "product"));
                require(result.get("found").isBoolean());
                require(result.get("found").asBoolean() != result.get("product").isNull());
            }
            case "list_orders" -> {
                allowed(args, Set.of("status", "start_time", "end_time", "time_zone", "page", "size"));
                exact(result, Set.of("items", "page", "size", "total", "has_data"));
                require(result.get("items").isArray() && result.get("items").size() <= BusinessToolRequests.MAX_SIZE);
                require(result.get("page").isIntegralNumber() && result.get("page").canConvertToInt() && result.get("page").asInt() >= 1);
                require(result.get("size").isIntegralNumber() && result.get("size").canConvertToInt()
                        && result.get("size").asInt() >= 1 && result.get("size").asInt() <= BusinessToolRequests.MAX_SIZE);
                require(result.get("has_data").isBoolean() && count(result.get("total")) != null);
                require(result.get("has_data").asBoolean() == !"0".equals(result.get("total").asString()));
            }
            case "get_order_detail" -> {
                allowed(args, Set.of("order_id", "order_no"));
                exact(result, Set.of("found", "order", "items", "items_total", "items_truncated", "refunds"));
                require(result.get("found").isBoolean() && result.get("items").isArray() && result.get("refunds").isArray());
                require(result.get("items_total").isIntegralNumber() && result.get("items_total").canConvertToInt() && result.get("items_total").asInt() >= 0);
                require(result.get("items_truncated").isBoolean());
                require(result.get("found").asBoolean() != result.get("order").isNull());
            }
            default -> throw new IllegalArgumentException();
        }
    }

    private static JsonNode read(String raw, JsonMapper json) {
        return json.reader().with(DeserializationFeature.FAIL_ON_TRAILING_TOKENS).readTree(raw);
    }
    private static JsonNode array(String raw, JsonMapper json, int maximum) {
        if (raw == null) return null;
        JsonNode result = read(raw, json); require(result != null && result.isArray() && result.size() <= maximum); return result;
    }
    private static void allowed(JsonNode node, Set<String> fields) {
        require(node != null && node.isObject() && fields.containsAll(node.propertyNames()));
    }
    private static void exact(JsonNode node, Set<String> fields) {
        allowed(node, fields); require(node.propertyNames().equals(fields));
    }
    private static String text(JsonNode node, String field, int maximum) {
        JsonNode value = node.get(field); require(value != null && value.isString() && !value.asString().isEmpty());
        String result = value.asString(); require(result.codePointCount(0, result.length()) <= maximum); return result;
    }
    private static Long count(JsonNode value) {
        require(value != null);
        if (value.isNull()) return null;
        require(value.isString() && value.asString().matches("0|[1-9][0-9]{0,18}")); return Long.valueOf(value.asString());
    }
    private static void stableError(JsonNode value) { ErrorCode.valueOf(value.asString()); }
    private static void range(JsonNode node, Clock clock) {
        String start = text(node, "start_time", 24), end = text(node, "end_time", 24);
        require(start.matches("\\d{4}-\\d{2}-\\d{2}T\\d{2}:\\d{2}:\\d{2}\\.\\d{3}Z") && end.matches("\\d{4}-\\d{2}-\\d{2}T\\d{2}:\\d{2}:\\d{2}\\.\\d{3}Z"));
        StatisticsQuery.parse(start, end, text(node, "time_zone", 64), clock);
    }
    private static void rows(JsonNode rows, Set<String> fields) {
        require(rows != null && rows.isArray());
        for (JsonNode row : rows) {
            exact(row, fields);
            for (String field : fields) {
                JsonNode value = row.get(field);
                if (field.equals("rank")) require(value.isIntegralNumber() && value.canConvertToInt() && value.asInt() > 0);
                else require(value.isString());
                if (field.equals("sales_amount")) amount(value);
                if (field.equals("paid_order_count")) require(count(value) != null);
                if (field.equals("quantity")) require(value.asString().matches("[1-9][0-9]*"));
                if (field.equals("product_id")) require(count(value) != null && count(value) > 0);
                if (field.equals("business_date")) java.time.LocalDate.parse(value.asString());
            }
        }
    }
    private static void amount(JsonNode value) {
        require(value != null && value.isString() && value.asString().matches("(?:0|[1-9][0-9]*)\\.[0-9]{2}"));
    }
    private static void require(boolean condition) { if (!condition) throw new IllegalArgumentException(); }

    public record Validated(String content, String messageStatus, String sourcesJson, List<SourceView> sources,
            Long promptTokens, Long completionTokens, String modelUsage, String toolCalls, String resolvedContext, String safeError) {
        @Override public String toString() { return "Validated[内容已脱敏]"; }
    }
    @Override public String toString() { return "FinishExecutionCommand[内容已脱敏]"; }
}
