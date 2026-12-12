package com.shoppilot.backend.agent.sse;

import com.shoppilot.backend.common.exception.ErrorCode;
import tools.jackson.core.JacksonException;
import tools.jackson.core.StreamReadFeature;
import tools.jackson.databind.DeserializationFeature;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectReader;
import tools.jackson.databind.json.JsonMapper;

import java.nio.charset.StandardCharsets;
import java.time.DateTimeException;
import java.time.Instant;
import java.time.LocalDateTime;
import java.time.ZoneOffset;
import java.time.format.DateTimeFormatter;
import java.time.format.ResolverStyle;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.regex.Pattern;

/** 每个执行独占、顺序调用；只保存协议状态和字节计数，不累积回答或事件历史。 */
public final class EventValidator {
    private static final Pattern ID = Pattern.compile("[1-9][0-9]{0,18}");
    private static final Pattern REQUEST_ID = Pattern.compile("[0-9a-f]{8}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{12}");
    private static final Pattern UTC_MILLIS = Pattern.compile("[0-9]{4}-[0-9]{2}-[0-9]{2}T[0-9]{2}:[0-9]{2}:[0-9]{2}\\.[0-9]{3}Z");
    private static final DateTimeFormatter UTC_FORMAT = DateTimeFormatter.ofPattern("uuuu-MM-dd'T'HH:mm:ss.SSS'Z'", Locale.ROOT)
            .withResolverStyle(ResolverStyle.STRICT);
    private static final ObjectReader JSON = JsonMapper.builder().build().reader()
            .with(StreamReadFeature.STRICT_DUPLICATE_DETECTION)
            .without(StreamReadFeature.INCLUDE_SOURCE_IN_LOCATION)
            .with(DeserializationFeature.FAIL_ON_TRAILING_TOKENS);
    private static final Map<String, Set<String>> FIELDS = Map.of(
            "status", fields("stage", "message"), "delta", fields("text"), "sources", fields("items"),
            "error", fields("code", "message", "retryable"), "done", fields("status", "execution_result"));
    private static final Set<String> RESULT_FIELDS = Set.of("model_provider", "model_name", "prompt_tokens", "completion_tokens",
            "model_usage", "tool_calls", "resolved_context", "error_code", "error_message");

    /** 必须由 Java 已持有的执行上下文创建，不能从待验证事件恢复身份。 */
    public record TrustedContext(String requestId, String executionId, String conversationId) {
        public TrustedContext {
            if (requestId == null || !REQUEST_ID.matcher(requestId).matches() || !validId(executionId) || !validId(conversationId)) {
                throw new IllegalArgumentException("Invalid trusted SSE context");
            }
        }
    }

    public enum Rule { EVENT_FIELDS, EVENT_AFTER_DONE, EVENT_BINDING, EVENT_SEQUENCE, EVENT_TIMESTAMP,
        EVENT_VALUE, EVENT_ORDER, DELTA_LIMIT, DONE_RESULT, DONE_CONSISTENCY, DONE_REQUIRED }

    /** 内部协议异常，不携带 HTTP 映射、原始正文或底层解析异常链。 */
    public static final class ProtocolException extends IllegalArgumentException {
        private static final long serialVersionUID = 1L;
        private final Rule rule;
        ProtocolException() { this(null); }
        ProtocolException(Rule rule) {
            super("Invalid internal SSE event");
            this.rule = rule;
        }
        public Rule rule() { return rule; }
    }

    private final TrustedContext trusted;
    private final boolean realValidation;
    private final boolean semantic;
    private final boolean unified;
    private final boolean contextProfile;
    private long nextSeq = 1;
    private int deltaBytes;
    private boolean hasAnswer;
    private ErrorCode errorCode;
    private boolean done;
    private boolean failed;

    public EventValidator(TrustedContext trusted) {
        this(trusted, false);
    }

    public EventValidator(TrustedContext trusted, boolean realValidation) {
        this(trusted, realValidation, false);
    }

    public EventValidator(TrustedContext trusted, boolean realValidation, boolean semantic) {
        this(trusted, realValidation, semantic, false);
    }

    public EventValidator(TrustedContext trusted, boolean realValidation, boolean semantic, boolean unified) {
        this(trusted, realValidation, semantic, unified, false);
    }

    public EventValidator(TrustedContext trusted, boolean realValidation, boolean semantic, boolean unified, boolean contextProfile) {
        if (trusted == null) throw new IllegalArgumentException("Missing trusted SSE context");
        if (semantic && !realValidation) throw new IllegalArgumentException("Semantic SSE requires real validation");
        if (unified && !semantic) throw new IllegalArgumentException("Unified SSE requires semantic mode");
        this.trusted = trusted;
        this.realValidation = realValidation;
        this.semantic = semantic;
        this.unified = unified;
        this.contextProfile = contextProfile;
    }

    boolean realValidation() { return realValidation; }

    public AgentEvent validate(SseDecoder.BusinessFrame frame) {
        if (failed) throw new IllegalStateException("SSE event validator has failed");
        Rule rule = Rule.EVENT_FIELDS;
        try {
            if (done) throw new ProtocolException(Rule.EVENT_AFTER_DONE);
            if (frame == null || frame.event() == null || frame.data() == null) throw new ProtocolException();
            Set<String> expectedFields = FIELDS.get(frame.event());
            if (contextProfile && "done".equals(frame.event())) expectedFields = fields("status", "execution_result", "context_decision");
            if (expectedFields == null) throw new ProtocolException();
            JsonNode node = JSON.readTree(frame.data());
            requireFields(node, expectedFields);
            rule = Rule.EVENT_BINDING;
            AgentEvent.Header header = header(node);
            rule = "done".equals(frame.event()) ? Rule.DONE_RESULT : Rule.EVENT_VALUE;
            AgentEvent event = event(frame.event(), node, header);
            rule = Rule.EVENT_ORDER;
            if (nextSeq == 1 && !(event instanceof AgentEvent.Status || event instanceof AgentEvent.Error)) throw new ProtocolException();
            if (errorCode != null && !(event instanceof AgentEvent.Done)) throw new ProtocolException();
            if (event instanceof AgentEvent.Sources && deltaBytes != 0) throw new ProtocolException();

            int acceptedBytes = deltaBytes;
            boolean acceptedAnswer = hasAnswer;
            if (event instanceof AgentEvent.Delta delta) {
                rule = Rule.DELTA_LIMIT;
                int bytes = delta.text().getBytes(StandardCharsets.UTF_8).length;
                if (bytes > 4 * 1024 || acceptedBytes + bytes > 64 * 1024) throw new ProtocolException();
                acceptedBytes += bytes;
                // 与 Python str.strip 的空白集合一致，保留正文原样，不存储拼接文本。
                acceptedAnswer |= delta.text().codePoints().anyMatch(c -> !Character.isWhitespace(c) && !Character.isSpaceChar(c) && c != 0x85);
            }
            if (event instanceof AgentEvent.Done terminal) {
                rule = Rule.DONE_CONSISTENCY;
                if ((terminal.status().equals("SUCCEEDED") || terminal.status().equals("PARTIAL")) && !hasAnswer
                        && (!realValidation || (terminal.executionResult().toolCalls().isEmpty()
                        && !(terminal.executionResult() instanceof AgentEvent.RealExecutionResult real && real.knowledge() != null)))) {
                    throw new ProtocolException();
                }
                if (terminal.status().equals("CLARIFY_REQUIRED") && (hasAnswer || errorCode != null)) throw new ProtocolException();
                if (terminal.status().equals("SUCCEEDED") || terminal.status().equals("CLARIFY_REQUIRED")) {
                    if (errorCode != null) throw new ProtocolException();
                } else if (errorCode == null || terminal.executionResult().errorCode() != errorCode) {
                    throw new ProtocolException();
                }
            }

            // 整条事件通过结构、绑定、顺序和语义检查后，才原子推进本实例的校验状态。
            nextSeq++;
            deltaBytes = acceptedBytes;
            hasAnswer = acceptedAnswer;
            if (event instanceof AgentEvent.Error error) errorCode = error.code();
            if (event instanceof AgentEvent.Done) done = true;
            return event;
        } catch (JacksonException | IllegalArgumentException | DateTimeException exception) {
            failed = true;
            if (exception instanceof ProtocolException protocol && protocol.rule() != null) throw protocol;
            throw new ProtocolException(rule);
        }
    }

    /** 只证明存在合法协议 done，不声明 Java 已执行 Finish 或已经持久化。 */
    public void endOfInput() {
        if (failed) throw new IllegalStateException("SSE event validator has failed");
        if (!done) {
            failed = true;
            throw new ProtocolException(Rule.DONE_REQUIRED);
        }
    }

    private AgentEvent.Header header(JsonNode node) {
        String requestId = text(node, "requestId", 36);
        String executionId = text(node, "execution_id", 19);
        String conversationId = text(node, "conversation_id", 19);
        if (!trusted.requestId().equals(requestId) || !trusted.executionId().equals(executionId)
                || !trusted.conversationId().equals(conversationId)) throw new ProtocolException();
        JsonNode seq = node.get("seq");
        if (!seq.isIntegralNumber() || !seq.canConvertToLong() || seq.longValue() != nextSeq) {
            throw new ProtocolException(Rule.EVENT_SEQUENCE);
        }
        try {
            String timestamp = text(node, "timestamp", 24);
            if (!UTC_MILLIS.matcher(timestamp).matches() || timestamp.startsWith("0000")) throw new ProtocolException();
            Instant time = LocalDateTime.parse(timestamp, UTC_FORMAT).toInstant(ZoneOffset.UTC);
            return new AgentEvent.Header(trusted.requestId(), trusted.executionId(), trusted.conversationId(), nextSeq, time);
        } catch (ProtocolException | DateTimeException ignored) {
            throw new ProtocolException(Rule.EVENT_TIMESTAMP);
        }
    }

    private AgentEvent event(String name, JsonNode node, AgentEvent.Header header) {
        return switch (name) {
            case "status" -> {
                String stage = text(node, "stage", 16);
                if (!stage.equals("planning") && !stage.equals("generating")) throw new ProtocolException();
                String message = text(node, "message", 16 * 1024);
                yield new AgentEvent.Status(header, stage, realValidation ? "Internal agent progress" : message);
            }
            case "delta" -> new AgentEvent.Delta(header, text(node, "text", 4 * 1024));
            case "sources" -> {
                requireEmptyArray(node.get("items"));
                yield new AgentEvent.Sources(header, List.of());
            }
            case "error" -> {
                if (!node.get("retryable").isBoolean()) throw new ProtocolException();
                var code = ErrorCode.valueOf(text(node, "code", 64));
                String message = text(node, "message", 16 * 1024);
                yield new AgentEvent.Error(header, code,
                        realValidation ? com.shoppilot.backend.service.SimpleDialogFastPath.safeErrorMessage(code, message) : message,
                        node.get("retryable").booleanValue());
            }
            case "done" -> {
                String status = text(node, "status", 16);
                boolean clarify = contextProfile && status.equals("CLARIFY_REQUIRED");
                if (!clarify && !Set.of("SUCCEEDED", "PARTIAL", "FAILED", "INTERRUPTED").contains(status)) throw new ProtocolException();
                JsonNode decision = contextProfile ? node.get("context_decision") : null;
                boolean saleEvidence = contextProfile && status.equals("SUCCEEDED")
                        && com.shoppilot.backend.context.SalesTurnPlan.evidenceShape(decision);
                if (contextProfile && (clarify && !decision.isObject()
                        || !clarify && !saleEvidence && !decision.isNull())) throw new ProtocolException();
                var data = node.get("execution_result");
                if (realValidation && (data.has("knowledge") || data.has("fast_path"))) {
                    if (data.has("knowledge") && data.has("fast_path")) throw new ProtocolException();
                    var fields = new java.util.HashSet<>(RESULT_FIELDS);
                    if (data.has("knowledge")) fields.add("knowledge");
                    if (data.has("fast_path")) fields.add("fast_path");
                    requireFields(data, fields);
                } else requireFields(data, RESULT_FIELDS);
                AgentEvent.ExecutionResult result = realValidation
                        ? RealExecutionResultReader.read(data, status, semantic, unified) : result(data);
                if (clarify && (!result.toolCalls().isEmpty() || !(result instanceof AgentEvent.RealExecutionResult real)
                        || real.knowledge() != null || real.modelUsage().size() != 2
                        || real.modelUsage().get(0).stage() != AgentEvent.ModelStage.INTERPRET
                        || real.modelUsage().get(1).stage() != AgentEvent.ModelStage.REVIEW
                        || real.modelUsage().stream().anyMatch(call -> !"SUCCEEDED".equals(call.outcome())
                                || !"stop".equals(call.finishReason()) || !Integer.valueOf(0).equals(call.proposedToolCount())))) {
                    throw new ProtocolException();
                }
                if (status.equals("SUCCEEDED") || clarify) {
                    if (result.errorCode() != null || result.errorMessage() != null) throw new ProtocolException();
                } else if (result.errorCode() == null || result.errorMessage() == null) {
                    throw new ProtocolException();
                }
                if (saleEvidence && (result.toolCalls().size() != 1
                        || !(result instanceof AgentEvent.RealExecutionResult real) || !real.semantic() || real.knowledge() != null)) {
                    throw new ProtocolException();
                }
                yield new AgentEvent.Done(header, status, result, clarify || saleEvidence ? decision : null);
            }
            default -> throw new ProtocolException();
        };
    }

    private static AgentEvent.MockExecutionResult result(JsonNode node) {
        requireFields(node, RESULT_FIELDS);
        for (String field : List.of("model_provider", "model_name", "prompt_tokens", "completion_tokens", "resolved_context")) {
            if (!node.get(field).isNull()) throw new ProtocolException();
        }
        requireEmptyArray(node.get("model_usage"));
        requireEmptyArray(node.get("tool_calls"));
        ErrorCode code = node.get("error_code").isNull() ? null : ErrorCode.valueOf(text(node, "error_code", 64));
        String message = node.get("error_message").isNull() ? null : text(node, "error_message", 500);
        return new AgentEvent.MockExecutionResult(null, null, null, null, List.of(), List.of(), null, code, message);
    }

    static String text(JsonNode node, String field, int maxCharacters) {
        JsonNode value = node.get(field);
        if (value == null || !value.isString()) throw new ProtocolException();
        String text = value.stringValue();
        if (text.isEmpty() || text.codePointCount(0, text.length()) > maxCharacters
                || !StandardCharsets.UTF_8.newEncoder().canEncode(text)) throw new ProtocolException();
        return text;
    }

    static void requireFields(JsonNode node, Set<String> fields) {
        if (node == null || !node.isObject() || node.size() != fields.size() || fields.stream().anyMatch(field -> !node.has(field))) {
            throw new ProtocolException();
        }
    }

    private static void requireEmptyArray(JsonNode node) {
        if (!node.isArray() || !node.isEmpty()) throw new ProtocolException();
    }

    private static Set<String> fields(String... extra) {
        var fields = new HashSet<>(Set.of("requestId", "execution_id", "conversation_id", "seq", "timestamp"));
        fields.addAll(List.of(extra));
        return Set.copyOf(fields);
    }

    private static boolean validId(String value) {
        return value != null && ID.matcher(value).matches()
                && (value.length() < 19 || value.compareTo("9223372036854775807") <= 0);
    }
}
