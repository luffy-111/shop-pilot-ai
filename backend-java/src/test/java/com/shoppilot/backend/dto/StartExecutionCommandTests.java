package com.shoppilot.backend.dto;

import com.shoppilot.backend.common.exception.BusinessException;
import com.shoppilot.backend.common.exception.ErrorCode;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.Arguments;
import org.junit.jupiter.params.provider.MethodSource;

import java.util.stream.Stream;

import static org.assertj.core.api.Assertions.*;

class StartExecutionCommandTests {
    static Stream<Arguments> questions() {
        return Stream.of(
                Arguments.of("ASCII 16383", "a".repeat(16383), true),
                Arguments.of("ASCII 16384", "a".repeat(16384), true),
                Arguments.of("ASCII 16385", "a".repeat(16385), false),
                Arguments.of("中文边界", "中".repeat(5461) + "a", true),
                Arguments.of("中文超限", "中".repeat(5461) + "ab", false),
                Arguments.of("Emoji 边界", "😀".repeat(4096), true),
                Arguments.of("Emoji 超限", "😀".repeat(4096) + "a", false),
                Arguments.of("混合原文", "  中e\u0301😀\n", true),
                Arguments.of("空字符串", "", false),
                Arguments.of("空白", " \n\t", false),
                Arguments.of("空值", null, false),
                Arguments.of("孤立高代理", "a\uD800", false),
                Arguments.of("孤立低代理", "\uDC00a", false),
                Arguments.of("错误代理顺序", "\uDC00\uD800", false),
                Arguments.of("相邻高代理", "\uD800\uD800", false));
    }

    @ParameterizedTest(name = "{0}")
    @MethodSource("questions")
    void enforcesStrictUtf8WithoutChangingQuestion(String label, String text, boolean accepted) {
        var command = new StartExecutionCommand(701L, "request-1", text);
        if (accepted) {
            assertThatCode(command::validate).doesNotThrowAnyException();
            assertThat(command.content()).isSameAs(text);
        } else {
            assertThatThrownBy(command::validate).isInstanceOfSatisfying(BusinessException.class,
                    error -> assertThat(error.getErrorCode()).isEqualTo(ErrorCode.PARAM_INVALID));
        }
        assertThat(command.toString()).isEqualTo("StartExecutionCommand[正文已脱敏]");
    }
}
