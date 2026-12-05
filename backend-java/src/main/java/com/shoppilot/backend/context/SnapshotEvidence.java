package com.shoppilot.backend.context;

import com.shoppilot.backend.dto.TurnRequest;
import tools.jackson.databind.JsonNode;
import tools.jackson.core.StreamReadFeature;
import tools.jackson.databind.DeserializationFeature;
import tools.jackson.databind.json.JsonMapper;
import tools.jackson.databind.node.ArrayNode;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.HexFormat;

/** 04-C 的写入字节规则及普通 TURN 快照的稳定编码。 */
public final class SnapshotEvidence {
    private SnapshotEvidence() { }

    public static byte[] legacy(long execution, String clarification, long claimVersion, String approved,
                                byte[] dispatch, String toolEvidence, byte[] user, byte[] assistant) {
        return TurnRequest.digest(TurnRequest.PROFILE, Long.toString(execution), clarification,
                Long.toString(claimVersion), approved, hex(dispatch), hex(sha(toolEvidence)), hex(user), hex(assistant));
    }

    public static byte[] turn(JsonMapper json, long execution, long root, Long source, long userId, long assistantId, long userSeq,
                              String approved, byte[] dispatch, String toolEvidence, byte[] user, byte[] assistant) {
        return TurnRequest.digest("shoppilot.snapshot.turn-v1", TurnRequest.PROFILE, "paid-at-gross-v1", Long.toString(execution),
                Long.toString(root), source == null ? null : source.toString(), Long.toString(userId),
                Long.toString(assistantId), Long.toString(userSeq), canonical(json, approved), hex(dispatch),
                hex(sha(canonical(json, toolEvidence))), hex(user), hex(assistant));
    }

    public static String canonical(JsonMapper json, String source) {
        var out = new StringBuilder();
        appendCanonical(json, readExact(json, source), out);
        return out.toString();
    }

    static JsonNode readExact(JsonMapper json, String source) {
        return json.reader().with(DeserializationFeature.USE_BIG_DECIMAL_FOR_FLOATS,
                DeserializationFeature.FAIL_ON_TRAILING_TOKENS).with(StreamReadFeature.STRICT_DUPLICATE_DETECTION)
                .without(StreamReadFeature.INCLUDE_SOURCE_IN_LOCATION)
                .readTree(source);
    }

    /** 对象键按 Java 字符串顺序排序，数组保持顺序，数字以精确十进制消除表示差异。 */
    private static void appendCanonical(JsonMapper json, JsonNode node, StringBuilder out) {
        if (node.isObject()) {
            out.append('{');
            boolean comma = false;
            for (String field : node.propertyNames().stream().sorted().toList()) {
                if (comma) out.append(',');
                out.append(json.writeValueAsString(field)).append(':');
                appendCanonical(json, node.get(field), out);
                comma = true;
            }
            out.append('}');
        } else if (node.isArray()) {
            out.append('[');
            for (int i = 0; i < node.size(); i++) {
                if (i != 0) out.append(',');
                appendCanonical(json, node.get(i), out);
            }
            out.append(']');
        } else if (node.isNumber()) {
            out.append(node.decimalValue().stripTrailingZeros().toString());
        } else if (node.isString() || node.isBoolean() || node.isNull()) {
            out.append(json.writeValueAsString(node));
        } else {
            throw new IllegalArgumentException("快照证据不是完整 JSON");
        }
    }

    /** 维持 04-C 原始字段顺序；result 来自 V003 JSON 读回，与原 Finish 使用同一来源。 */
    public static String tool(JsonMapper json, String callId, String name, String status, String errorCode,
                              Long durationMs, String start, String end, String zone, JsonNode result) {
        var tools = json.createArrayNode();
        appendTool(tools, callId, name, status, errorCode, durationMs, start, end, zone, result);
        return tools.toString();
    }

    public static void appendTool(ArrayNode tools, String callId, String name, String status, String errorCode,
                                  Long durationMs, String start, String end, String zone, JsonNode result) {
        var item = tools.addObject().put("call_id", callId).put("tool_name", name).put("status", status)
                .put("error_code", errorCode).put("duration_ms", durationMs == null ? null : durationMs.toString());
        item.putObject("arguments").put("start_time", start).put("end_time", end).put("time_zone", zone);
        item.set("result", result);
    }

    static byte[] sha(String value) {
        try { return MessageDigest.getInstance("SHA-256").digest(value.getBytes(StandardCharsets.UTF_8)); }
        catch (NoSuchAlgorithmException failure) { throw new IllegalStateException(failure); }
    }

    static String hex(byte[] value) { return HexFormat.of().formatHex(value); }
}
