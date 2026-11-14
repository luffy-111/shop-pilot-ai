package com.shoppilot.backend.agent.client;

import com.shoppilot.backend.common.exception.ErrorCode;
import org.springframework.stereotype.Component;
import tools.jackson.core.StreamReadFeature;
import tools.jackson.databind.DeserializationFeature;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectReader;
import tools.jackson.databind.json.JsonMapper;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.net.http.HttpHeaders;
import java.net.http.HttpResponse;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.time.LocalDateTime;
import java.time.format.DateTimeFormatter;
import java.time.format.ResolverStyle;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionStage;
import java.util.concurrent.Flow;
import java.util.regex.Pattern;

/** 仅返回可信的状态、错误码和追踪 ID；不保留远端正文或异常链。 */
@Component
public final class AgentStreamErrorReader {
    private static final int MAX_BYTES = 32 * 1024;
    private static final Pattern UUID = Pattern.compile("[0-9a-f]{8}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{12}");
    private static final Pattern TIME = Pattern.compile("[0-9]{4}-[0-9]{2}-[0-9]{2}T[0-9]{2}:[0-9]{2}:[0-9]{2}\\.[0-9]{3}Z");
    private static final DateTimeFormatter UTC = DateTimeFormatter.ofPattern("uuuu-MM-dd'T'HH:mm:ss.SSS'Z'", Locale.ROOT).withResolverStyle(ResolverStyle.STRICT);
    private static final Map<Integer, Set<String>> CODES = Map.ofEntries(
            Map.entry(400, Set.of("PARAM_INVALID")), Map.entry(401, Set.of("SERVICE_AUTH_FAILED")),
            Map.entry(403, Set.of("EXECUTION_GRANT_INVALID", "EXECUTION_SCOPE_DENIED", "ACCOUNT_DISABLED")),
            Map.entry(404, Set.of("RESOURCE_NOT_FOUND")), Map.entry(405, Set.of("METHOD_NOT_ALLOWED")),
            Map.entry(406, Set.of("NOT_ACCEPTABLE")), Map.entry(409, Set.of("EXECUTION_ALREADY_RUNNING")),
            Map.entry(413, Set.of("FILE_TOO_LARGE")), Map.entry(415, Set.of("REQUEST_MEDIA_TYPE_UNSUPPORTED")),
            Map.entry(429, Set.of("RATE_LIMITED")), Map.entry(500, Set.of("INTERNAL_ERROR")),
            Map.entry(502, Set.of("UPSTREAM_PROTOCOL_ERROR")), Map.entry(503, Set.of("AUTH_STATE_UNAVAILABLE", "DATA_SERVICE_UNAVAILABLE")),
            Map.entry(504, Set.of("AGENT_TIMEOUT")));
    private final ObjectReader json;

    public AgentStreamErrorReader(JsonMapper json) {
        this.json = json.reader().with(StreamReadFeature.STRICT_DUPLICATE_DETECTION)
                .without(StreamReadFeature.INCLUDE_SOURCE_IN_LOCATION).with(DeserializationFeature.FAIL_ON_TRAILING_TOKENS);
    }

    public record Rejection(int httpStatus, ErrorCode code, String requestId) { }

    public Rejection read(int status, HttpHeaders headers, byte[] bytes) {
        try {
            validateHeaders(status, headers);
            if (bytes.length > MAX_BYTES) throw new InvalidEnvelope();
            String text = StandardCharsets.UTF_8.newDecoder().decode(ByteBuffer.wrap(bytes)).toString();
            JsonNode node = json.readTree(text);
            if (node == null || !node.isObject() || node.size() != 5
                    || !node.propertyNames().containsAll(Set.of("code", "message", "data", "timestamp", "requestId"))) throw new InvalidEnvelope();
            String code = string(node, "code"), id = string(node, "requestId"), time = string(node, "timestamp");
            string(node, "message");
            if (!(node.get("data").isNull() || node.get("data").isObject()) || !CODES.get(status).contains(code)
                    || !id.equals(requestId(headers)) || !TIME.matcher(time).matches()) throw new InvalidEnvelope();
            LocalDateTime.parse(time, UTC);
            return new Rejection(status, ErrorCode.valueOf(code), id);
        } catch (Exception exception) {
            throw new InvalidEnvelope();
        }
    }

    static void validateHeaders(int status, HttpHeaders headers) {
        if (!CODES.containsKey(status) || !mediaType(headers, "application/json")) throw new InvalidEnvelope();
        requestId(headers);
    }

    static String requestId(HttpHeaders headers) {
        var values = headers.allValues("X-Request-ID");
        if (values.size() != 1 || !UUID.matcher(values.get(0)).matches()) throw new InvalidEnvelope();
        return values.get(0);
    }

    static boolean mediaType(HttpHeaders headers, String expected) {
        var values = headers.allValues("Content-Type");
        if (values.size() != 1) return false;
        String[] parts = values.get(0).split(";", -1);
        if (!parts[0].strip().equalsIgnoreCase(expected) || parts.length > 2) return false;
        if (parts.length == 1) return true;
        return parts[1].strip().matches("(?i)charset\\s*=\\s*(utf-8|\"utf-8\")");
    }

    private static String string(JsonNode node, String field) {
        var value = node.get(field);
        if (value == null || !value.isString()) throw new InvalidEnvelope();
        String text = value.stringValue();
        if (!StandardCharsets.UTF_8.newEncoder().canEncode(text)) throw new InvalidEnvelope();
        return text;
    }

    public static final class InvalidEnvelope extends RuntimeException {
        public InvalidEnvelope() { super("Invalid agent error envelope", null, false, false); }
    }

    static final class ReadInterrupted extends RuntimeException {
        ReadInterrupted() { super("Agent error response interrupted", null, false, false); }
    }

    /** 一次性取走正文，避免完成的 Future 长期保存远端 message/data。 */
    static final class ErrorBytes {
        private byte[] bytes;
        ErrorBytes(byte[] bytes) { this.bytes = bytes; }
        synchronized byte[] take() { byte[] value = bytes; bytes = null; return value; }
    }

    /** 在头校验前不申请正文；每块最多复制到限制加一个探测字节，不信任 Content-Length。 */
    static final class BoundedBody implements HttpResponse.BodySubscriber<ErrorBytes>, AutoCloseable {
        private final CompletableFuture<ErrorBytes> result = new CompletableFuture<>();
        private ByteArrayOutputStream buffer = new ByteArrayOutputStream();
        private Flow.Subscription subscription;
        private boolean started;
        private volatile boolean closed, subscriptionCancelled, closeFailed;
        private int received;
        @Override public CompletionStage<ErrorBytes> getBody() { return result; }
        @Override public synchronized void onSubscribe(Flow.Subscription value) {
            if (subscription != null || closed) {
                try { value.cancel(); subscriptionCancelled = true; }
                catch (RuntimeException ignored) { closeFailed = true; }
                return;
            }
            subscription = value;
            if (started) value.request(1);
        }
        synchronized void start() { if (!started && !closed) { started = true; if (subscription != null) subscription.request(1); } }
        @Override public synchronized void onNext(List<ByteBuffer> values) {
            if (closed || result.isDone()) return;
            for (ByteBuffer value : values) {
                int count = Math.min(value.remaining(), MAX_BYTES + 1 - received);
                byte[] chunk = new byte[count]; value.get(chunk); buffer.writeBytes(chunk); received += count;
                if (received > MAX_BYTES) {
                    result.completeExceptionally(new InvalidEnvelope()); buffer = null;
                    try { close(); } catch (IOException ignored) { /* 关闭状态由 Call 单独核实。 */ }
                    return;
                }
            }
            subscription.request(1);
        }
        @Override public synchronized void onComplete() {
            if (!result.isDone()) { result.complete(new ErrorBytes(buffer.toByteArray())); buffer = null; }
        }
        @Override public synchronized void onError(Throwable ignored) {
            result.completeExceptionally(new ReadInterrupted()); buffer = null;
        }
        synchronized int receivedBytes() { return received; }
        boolean cleanupConfirmed() { return closed && subscriptionCancelled && !closeFailed; }
        @Override public synchronized void close() throws IOException {
            if (closed) { if (closeFailed) throw new IOException("Agent response cleanup unconfirmed"); return; }
            closed = true;
            try { if (subscription != null) { subscription.cancel(); subscriptionCancelled = true; } }
            catch (RuntimeException ignored) { closeFailed = true; throw new IOException("Agent response cleanup unconfirmed"); }
            finally { buffer = null; if (!result.isDone()) result.completeExceptionally(new ReadInterrupted()); }
        }
    }
}
