package com.shoppilot.backend.agent.sse;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Arrays;

import static org.assertj.core.api.Assertions.*;

class SseDecoderTests {
    private static final int FRAME_LIMIT = 16 * 1024;
    private static final String DATA = "{\"text\":\"中文😀\\n下一行\",\"seq\":1}";

    @ParameterizedTest
    @ValueSource(strings = {"\n", "\r\n"})
    void preservesBusinessFrameAndFixedHeartbeat(String newline) {
        var frames = new ArrayList<SseDecoder.Frame>();
        var decoder = new SseDecoder(frames::add);
        decoder.accept(bytes(business("delta", DATA, newline) + ": heartbeat" + newline + newline));
        decoder.endOfInput();

        assertThat(frames).containsExactly(new SseDecoder.BusinessFrame("delta", DATA), SseDecoder.Heartbeat.INSTANCE);
    }

    @Test
    void preservesRawJsonWithoutBusinessSchemaIdentityOrEventValidation() {
        String data = "{ \"text\" : \"\\u4e2d\\ud83d\\ude00\", \"unknown\" : true }";
        var frames = new ArrayList<SseDecoder.Frame>();
        var decoder = new SseDecoder(frames::add);
        decoder.accept(bytes(business("future", data, "\n")));
        decoder.endOfInput();
        assertThat(frames).containsExactly(new SseDecoder.BusinessFrame("future", data));
    }

    @ParameterizedTest
    @ValueSource(strings = {"\n", "\r\n"})
    void acceptsEveryPossibleTwoChunkBoundary(String newline) {
        byte[] input = bytes(business("delta", DATA, newline) + ": heartbeat" + newline + newline
                + business("done", "{}", newline));
        for (int split = 0; split <= input.length; split++) {
            var frames = new ArrayList<SseDecoder.Frame>();
            var decoder = new SseDecoder(frames::add);
            decoder.accept(input, 0, split);
            decoder.accept(input, split, input.length - split);
            decoder.endOfInput();
            assertThat(frames).as("分块位置 %s", split).containsExactly(new SseDecoder.BusinessFrame("delta", DATA),
                    SseDecoder.Heartbeat.INSTANCE, new SseDecoder.BusinessFrame("done", "{}"));
        }
    }

    @Test
    void acceptsSingleByteChunksIncludingChineseEmojiAndCrLfSeparators() {
        byte[] input = bytes(business("delta", DATA, "\r\n") + ": heartbeat\n\n");
        var frames = new ArrayList<SseDecoder.Frame>();
        var decoder = new SseDecoder(frames::add);
        for (int i = 0; i < input.length; i++) {
            decoder.accept(input, i, 1);
        }
        decoder.endOfInput();
        assertThat(frames).containsExactly(new SseDecoder.BusinessFrame("delta", DATA), SseDecoder.Heartbeat.INSTANCE);
    }

    @Test
    void emitsOnlyAfterTheCompleteBlankLineAndHonorsArraySlice() {
        byte[] frame = bytes(business("status", "{}", "\r\n"));
        byte[] wrapped = bytes("ignored" + new String(frame, StandardCharsets.UTF_8) + "ignored");
        var frames = new ArrayList<SseDecoder.Frame>();
        var decoder = new SseDecoder(frames::add);
        decoder.accept(wrapped, 7, frame.length - 1);
        assertThat(frames).isEmpty();
        decoder.accept(wrapped, 7 + frame.length - 1, 1);
        assertThat(frames).containsExactly(new SseDecoder.BusinessFrame("status", "{}"));
        decoder.endOfInput();
    }

    @ParameterizedTest
    @ValueSource(strings = {"\n", "\r\n"})
    void countsAllUtf8FramingBytesAtExactlySixteenKib(String newline) {
        String frame = sizedFrame(newline, FRAME_LIMIT);
        assertThat(bytes(frame)).hasSize(FRAME_LIMIT);
        assertThat(frame.length()).isLessThan(FRAME_LIMIT);
        var frames = new ArrayList<SseDecoder.Frame>();
        var decoder = new SseDecoder(frames::add);
        decoder.accept(bytes(frame));
        decoder.endOfInput();
        String data = frame.substring(("event: delta" + newline + "data: ").length(), frame.length() - 2 * newline.length());
        assertThat(frames).containsExactly(new SseDecoder.BusinessFrame("delta", data));
    }

    @Test
    void limitsEachFrameRatherThanTheWholeNetworkChunkAndDoesNotRetainHistory() {
        byte[] frame = bytes(sizedFrame("\n", FRAME_LIMIT));
        byte[] chunk = new byte[frame.length * 3];
        for (int i = 0; i < 3; i++) {
            System.arraycopy(frame, 0, chunk, i * frame.length, frame.length);
        }
        int[] count = {0};
        var decoder = new SseDecoder(ignored -> count[0]++);
        decoder.accept(chunk);
        decoder.endOfInput();
        assertThat(count[0]).isEqualTo(3);
    }

    @ParameterizedTest
    @ValueSource(strings = {"\n", "\r\n"})
    void rejectsOneByteOverLimitWithoutTruncationOrOutput(String newline) {
        rejects(bytes(sizedFrame(newline, FRAME_LIMIT + 1)));
    }

    @Test
    void rejectsUnterminatedOversizedFrameBeforeEof() {
        var frames = new ArrayList<SseDecoder.Frame>();
        var decoder = new SseDecoder(frames::add);
        byte[] prefix = bytes("event: delta\ndata: \"" + "a".repeat(FRAME_LIMIT));
        decoder.accept(prefix, 0, FRAME_LIMIT);
        assertThatThrownBy(() -> decoder.accept(prefix, FRAME_LIMIT, 1))
                .isInstanceOf(SseDecoder.DecodingException.class);
        assertThat(frames).isEmpty();
        assertStopped(decoder);
    }

    @ParameterizedTest
    @ValueSource(strings = {
            "\ufeffevent: delta\ndata: {}\n\n",
            "event: delta\rdata: {}\n\n",
            "event: delta\ndata: {}\rX\n\n",
            "event: delta\ndata: {\ndata: }\n\n",
            "event: delta\nevent: delta\ndata: {}\n\n",
            "event: delta\ndata: {}\ndata: {}\n\n",
            "event: delta\nid: 1\ndata: {}\n\n",
            "event: delta\nretry: 1\ndata: {}\n\n",
            "event: delta\nunknown: x\ndata: {}\n\n",
            "data: {}\n\n",
            "event: delta\n\n",
            "data: {}\nevent: delta\n\n",
            "event:delta\ndata: {}\n\n",
            "event: delta\ndata:{}\n\n",
            "event:  delta\ndata: {}\n\n",
            "event: delta \ndata: {}\n\n",
            "event: \ndata: {}\n\n",
            "event: delta\ndata: \n\n",
            "event: delta\n data: {}\n\n",
            "event: delta\ndata: {\n\"text\":\"x\"}\n\n",
            "event: delta\ndata: {\"text\":\"x\ny\"}\n\n",
            "event: delta\r\ndata: {}\n\n",
            "event: delta\ndata: {}\r\n\r\n",
            "\n", "\r\n", ": heartbeat \n\n", ":heartbeat\n\n", ": other\n\n",
            ": heartbeat\ndata: {}\n\n", ": heartbeat\n: heartbeat\n\n"
    })
    void rejectsInputsOutsideTheFrozenFieldGrammar(String input) {
        rejects(bytes(input));
    }

    @ParameterizedTest
    @ValueSource(strings = {"not-json", "{", "{} {}", "{\"x\":}", "{\"x\":1,}", "{\"x\":NaN}",
            "{\"x\":1,\"x\":2}", "{\"text\":\"unescaped\tcontrol\"}"})
    void rejectsInvalidSingleLineJsonWithoutLeakingItsContent(String data) {
        rejects(bytes(business("delta", data, "\n")));
    }

    @Test
    void rejectsMalformedUtf8WithoutReplacementCharacters() {
        byte[][] invalid = {
                {(byte) 0xff}, {(byte) 0xc0, (byte) 0xaf}, {(byte) 0x80},
                {(byte) 0xed, (byte) 0xa0, (byte) 0x80},
                {(byte) 0xf4, (byte) 0x90, (byte) 0x80, (byte) 0x80},
                {(byte) 0xe4, (byte) 0xb8}
        };
        for (byte[] sequence : invalid) {
            rejects(join(bytes("event: delta\ndata: {\"text\":\""), sequence, bytes("\"}\n\n")));
        }
    }

    @Test
    void rejectsInvalidUtf8AsSoonAsItIsKnownWithoutWaitingForTheFrameDelimiter() {
        var frames = new ArrayList<SseDecoder.Frame>();
        var decoder = new SseDecoder(frames::add);
        decoder.accept(bytes(business("delta", DATA, "\n")));
        decoder.accept(bytes("event: delta\ndata: {\"text\":\""));
        decoder.accept(new byte[]{(byte) 0xf0});
        assertThatThrownBy(() -> decoder.accept(new byte[]{'x'})).isInstanceOf(SseDecoder.DecodingException.class);
        assertThat(frames).containsExactly(new SseDecoder.BusinessFrame("delta", DATA));
        assertStopped(decoder);
    }

    @ParameterizedTest
    @ValueSource(strings = {"event: delta", "event: delta\n", "event: delta\ndata: {}",
            "event: delta\ndata: {}\n", ": heartbeat\n", "event: delta\r", ": heartbeat\r\n\r"})
    void eofRejectsIncompleteFrameAndPermanentlyStopsDecoder(String input) {
        var frames = new ArrayList<SseDecoder.Frame>();
        var decoder = new SseDecoder(frames::add);
        decoder.accept(bytes(input));
        assertThatThrownBy(decoder::endOfInput).isInstanceOf(SseDecoder.DecodingException.class);
        assertThat(frames).isEmpty();
        assertStopped(decoder);
    }

    @Test
    void eofRejectsTruncatedUtf8EvenAcrossChunks() {
        var frames = new ArrayList<SseDecoder.Frame>();
        var decoder = new SseDecoder(frames::add);
        decoder.accept(bytes("event: delta\ndata: {\"text\":\""));
        decoder.accept(new byte[]{(byte) 0xf0});
        decoder.accept(new byte[]{(byte) 0x9f});
        assertThatThrownBy(decoder::endOfInput).isInstanceOf(SseDecoder.DecodingException.class);
        assertThat(frames).isEmpty();
        assertStopped(decoder);
    }

    @Test
    void preservesEarlierCompleteFramesButNeverEmitsTheInvalidFrameOrItsSuffix() {
        var frames = new ArrayList<SseDecoder.Frame>();
        var decoder = new SseDecoder(frames::add);
        String valid = business("delta", DATA, "\n");
        assertThatThrownBy(() -> decoder.accept(bytes(valid + "event: delta\nwrong: secret\n\n" + valid)))
                .isInstanceOf(SseDecoder.DecodingException.class).hasMessageNotContaining("secret");
        assertThat(frames).containsExactly(new SseDecoder.BusinessFrame("delta", DATA));
        assertStopped(decoder);
    }

    @Test
    void consumerFailureStopsParsingRatherThanReplayingOrConsumingLaterFrames() {
        int[] count = {0};
        var failure = new IllegalStateException("受控接收器失败");
        var decoder = new SseDecoder(frame -> { count[0]++; throw failure; });
        assertThatThrownBy(() -> decoder.accept(bytes(": heartbeat\n\n: heartbeat\n\n"))).isSameAs(failure);
        assertThat(count[0]).isEqualTo(1);
        assertStopped(decoder);
    }

    @Test
    void cleanEofIsIdempotentButDoesNotAllowFurtherInput() {
        var decoder = new SseDecoder(ignored -> fail("不应产生帧"));
        decoder.accept(new byte[0]);
        decoder.endOfInput();
        decoder.endOfInput();
        assertThatThrownBy(() -> decoder.accept(bytes(": heartbeat\n\n"))).isInstanceOf(IllegalStateException.class);
    }

    @Test
    void failureIsLocalToTheDecoderAndExceptionDoesNotRetainPayloadOrCause() {
        String sensitive = "private-question-and-grant";
        var decoder = new SseDecoder(ignored -> fail("非法帧不得输出"));
        assertThatThrownBy(() -> decoder.accept(bytes(business("delta", "{\"secret\":\"" + sensitive + "\",}", "\n"))))
                .isInstanceOf(SseDecoder.DecodingException.class)
                .hasMessageNotContaining(sensitive).hasNoCause();
        var frames = new ArrayList<SseDecoder.Frame>();
        var independent = new SseDecoder(frames::add);
        independent.accept(bytes(": heartbeat\n\n"));
        independent.endOfInput();
        assertThat(frames).containsExactly(SseDecoder.Heartbeat.INSTANCE);
    }

    private static void rejects(byte[] invalid) {
        var frames = new ArrayList<SseDecoder.Frame>();
        var decoder = new SseDecoder(frames::add);
        assertThatThrownBy(() -> decoder.accept(join(invalid, bytes(": heartbeat\n\n"))))
                .isInstanceOf(SseDecoder.DecodingException.class).hasNoCause();
        assertThat(frames).isEmpty();
        assertStopped(decoder);
    }

    private static void assertStopped(SseDecoder decoder) {
        assertThatThrownBy(() -> decoder.accept(bytes(": heartbeat\n\n"))).isInstanceOf(IllegalStateException.class);
        assertThatThrownBy(decoder::endOfInput).isInstanceOf(IllegalStateException.class);
    }

    private static String sizedFrame(String newline, int size) {
        String base = business("delta", "{\"text\":\"中😀\"}", newline);
        int padding = size - bytes(base).length;
        return business("delta", "{\"text\":\"中😀" + "a".repeat(padding) + "\"}", newline);
    }

    private static String business(String event, String data, String newline) {
        return "event: " + event + newline + "data: " + data + newline + newline;
    }

    private static byte[] bytes(String value) {
        return value.getBytes(StandardCharsets.UTF_8);
    }

    private static byte[] join(byte[]... parts) {
        int length = Arrays.stream(parts).mapToInt(part -> part.length).sum();
        byte[] result = new byte[length];
        int offset = 0;
        for (byte[] part : parts) {
            System.arraycopy(part, 0, result, offset, part.length);
            offset += part.length;
        }
        return result;
    }
}
