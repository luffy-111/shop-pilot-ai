package com.shoppilot.backend.dto;

import com.shoppilot.backend.common.exception.BusinessException;
import com.shoppilot.backend.common.exception.ErrorCode;
import com.shoppilot.backend.common.web.ReadRequest;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class MessageListQueryTests {
    @Test
    void defaultAndBoundarySizesFetchOneExtraWithoutCountOrOffset() {
        assertThat(MessageListQuery.parse(null, null)).isEqualTo(new MessageListQuery(20, null));
        assertThat(MessageListQuery.parse(null, null).fetchLimit()).isEqualTo(21);
        assertThat(MessageListQuery.parse("1", "1").fetchLimit()).isEqualTo(2);
        assertThat(MessageListQuery.parse("100", "9223372036854775807").fetchLimit()).isEqualTo(101);
        assertThat(MessageListQuery.parse("100", "9223372036854775807").beforeSeqNo()).isEqualTo(Long.MAX_VALUE);
        assertThat(MessageListQuery.parse("+020", null).pageSize()).isEqualTo(20);
    }

    @ParameterizedTest
    @ValueSource(strings = {"0", "-1", "101", "", " ", "\t", " 1", "1 ", "abc", "1.0", "1e2", "2147483648", "-2147483649"})
    void invalidPageSizeIsRejectedWithoutCorrection(String value) {
        assertThatThrownBy(() -> MessageListQuery.parse(value, null)).isInstanceOfSatisfying(BusinessException.class,
                failure -> assertThat(failure.getErrorCode()).isEqualTo(ErrorCode.PARAM_INVALID));
    }

    @ParameterizedTest
    @ValueSource(strings = {"0", "-1", "+1", "01", "", " ", " 1", "1 ", "1.0", "1e2", "abc", "１", "9223372036854775808"})
    void cursorAndConversationIdRequireCanonicalSignedLongPositiveIntegers(String value) {
        assertThatThrownBy(() -> MessageListQuery.parse(null, value)).isInstanceOfSatisfying(BusinessException.class,
                failure -> assertThat(failure.getErrorCode()).isEqualTo(ErrorCode.PARAM_INVALID));
        assertThatThrownBy(() -> ReadRequest.positiveId(value)).isInstanceOf(BusinessException.class);
    }

    @Test
    void cursorIsAnExclusiveBoundaryAndDoesNotRequireAnExistingMessage() {
        assertThat(MessageListQuery.parse("20", "46").beforeSeqNo()).isEqualTo(46L);
        assertThat(ReadRequest.positiveId("9223372036854775807")).isEqualTo(Long.MAX_VALUE);
    }
}
