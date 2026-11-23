package com.shoppilot.backend.agent.sse;

import tools.jackson.core.JacksonException;
import tools.jackson.core.ObjectReadContext;
import tools.jackson.core.StreamReadFeature;
import tools.jackson.core.json.JsonFactory;

import java.nio.ByteBuffer;
import java.nio.CharBuffer;
import java.nio.charset.CharsetDecoder;
import java.nio.charset.CodingErrorAction;
import java.nio.charset.StandardCharsets;
import java.util.Arrays;
import java.util.Objects;
import java.util.function.Consumer;

/**
 * 每个上游流独占一个实例，由同一调用方顺序输入，不支持并发或回调重入。
 * 只接收冻结的双行业务帧和固定心跳，不验证业务字段、身份、序号或终态。
 */
public final class SseDecoder {
    private static final int FRAME_BYTES_LIMIT = 16 * 1024;
    private static final JsonFactory JSON = JsonFactory.builder()
            .enable(StreamReadFeature.STRICT_DUPLICATE_DETECTION)
            .disable(StreamReadFeature.INCLUDE_SOURCE_IN_LOCATION)
            .build();

    public sealed interface Frame permits BusinessFrame, Heartbeat { }

    public record BusinessFrame(String event, String data) implements Frame { }

    public enum Heartbeat implements Frame { INSTANCE }

    public enum Rule { FRAME_LIMIT, LINE_ENDING, TRUNCATED_FRAME, UTF8, FRAME_STRUCTURE, FRAME_FIELDS, JSON_SYNTAX }

    /** 只携带固定脱敏原因，不保留原始帧或底层解析异常链。 */
    public static final class DecodingException extends IllegalArgumentException {
        private final Rule rule;
        private DecodingException(Rule rule, String message) {
            super(message);
            this.rule = rule;
        }
        public Rule rule() { return rule; }
    }

    private final Consumer<? super Frame> receiver;
    private final byte[] buffer = new byte[FRAME_BYTES_LIMIT];
    private final CharsetDecoder utf8 = StandardCharsets.UTF_8.newDecoder()
            .onMalformedInput(CodingErrorAction.REPORT).onUnmappableCharacter(CodingErrorAction.REPORT);
    private final CharBuffer utf8Scratch = CharBuffer.allocate(256);
    private int validatedBytes;
    private int size;
    private int lineStart;
    private int newlineWidth;
    private boolean pendingCr;
    private boolean failed;
    private boolean ended;

    public SseDecoder(Consumer<? super Frame> receiver) {
        this.receiver = Objects.requireNonNull(receiver);
    }

    public void accept(byte[] input) {
        accept(input, 0, input.length);
    }

    /** 完整帧同步交给接收器；后续非法帧不会撤销此前已经交出的完整帧。 */
    public void accept(byte[] input, int offset, int length) {
        requireOpen();
        Objects.checkFromIndexSize(offset, length, input.length);
        try {
            for (int i = offset; i < offset + length; i++) {
                byte value = input[i];
                if (size == FRAME_BYTES_LIMIT) throw new DecodingException(Rule.FRAME_LIMIT, "SSE frame exceeds 16 KiB");
                buffer[size++] = value;
                if (pendingCr && value != '\n') throw new DecodingException(Rule.LINE_ENDING, "Bare CR is not allowed in SSE");
                if (value == '\n') {
                    int width = pendingCr ? 2 : 1;
                    pendingCr = false;
                    if (newlineWidth != 0 && newlineWidth != width) {
                        throw new DecodingException(Rule.LINE_ENDING, "Inconsistent SSE frame line endings");
                    }
                    newlineWidth = width;
                    boolean emptyLine = size - width == lineStart;
                    lineStart = size;
                    if (emptyLine) {
                        validateUtf8(true);
                        Frame frame = decodeFrame();
                        clearFrame();
                        receiver.accept(frame);
                    }
                } else {
                    pendingCr = value == '\r';
                }
            }
            if (size != 0) validateUtf8(false);
        } catch (RuntimeException exception) {
            // 接收器失败同样停止此流，禁止重新输入导致帧重放或继续消费后缀。
            failed = true;
            clearFrame();
            throw exception;
        }
    }

    /** 只检查分帧完整性；空流或没有 done 的完整流不在本层判断业务成功。 */
    public void endOfInput() {
        if (failed) throw new IllegalStateException("SSE decoder has failed");
        if (size != 0) {
            failed = true;
            clearFrame();
            throw new DecodingException(Rule.TRUNCATED_FRAME, "Incomplete SSE frame at end of input");
        }
        ended = true;
    }

    private void validateUtf8(boolean complete) {
        // 未完成的多字节序列留在原始缓冲，下一次从尚未消费的位置继续校验。
        var input = ByteBuffer.wrap(buffer, validatedBytes, size - validatedBytes);
        while (true) {
            var result = utf8.decode(input, utf8Scratch, complete);
            utf8Scratch.clear();
            if (result.isError()) throw new DecodingException(Rule.UTF8, "Invalid UTF-8 in SSE frame");
            if (result.isUnderflow()) break;
        }
        validatedBytes = input.position();
    }

    private Frame decodeFrame() {
        // 此处字节已通过增量 REPORT 校验，不会产生替换字符。
        String text = new String(buffer, 0, size, StandardCharsets.UTF_8);
        String newline = newlineWidth == 2 ? "\r\n" : "\n";
        if (text.equals(": heartbeat" + newline + newline)) return Heartbeat.INSTANCE;
        String[] lines = text.split(newline, -1);
        if (lines.length != 4 || !lines[0].startsWith("event: ") || !lines[1].startsWith("data: ")) {
            throw new DecodingException(Rule.FRAME_STRUCTURE, "Invalid SSE frame structure");
        }
        String event = lines[0].substring(7);
        String data = lines[1].substring(6);
        if (!event.matches("[a-z]+") || data.isEmpty()) {
            throw new DecodingException(Rule.FRAME_FIELDS, "Invalid SSE field format");
        }
        // 只检查单个 JSON 值的语法并保留原文；业务对象及字段白名单由后续验证器处理。
        try (var parser = JSON.createParser(ObjectReadContext.empty(), data)) {
            if (parser.nextToken() == null) throw new DecodingException(Rule.JSON_SYNTAX, "Missing SSE data JSON");
            parser.skipChildren();
            if (parser.nextToken() != null) throw new DecodingException(Rule.JSON_SYNTAX, "Multiple SSE data JSON values");
        } catch (JacksonException exception) {
            throw new DecodingException(Rule.JSON_SYNTAX, "Invalid SSE data JSON");
        }
        return new BusinessFrame(event, data);
    }

    private void requireOpen() {
        if (failed) throw new IllegalStateException("SSE decoder has failed");
        if (ended) throw new IllegalStateException("SSE decoder input has ended");
    }

    private void clearFrame() {
        Arrays.fill(buffer, 0, size, (byte) 0);
        size = 0;
        lineStart = 0;
        newlineWidth = 0;
        pendingCr = false;
        validatedBytes = 0;
        utf8.reset();
        utf8Scratch.clear();
    }
}
