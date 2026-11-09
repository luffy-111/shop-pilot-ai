package com.shoppilot.backend.dto;

import com.shoppilot.backend.common.exception.BusinessException;
import com.shoppilot.backend.common.exception.ErrorCode;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class ConversationListQueryTests {
    @Test
    void defaultsAndIndependentOmissionsUseConfirmedValues() {
        assertThat(ConversationListQuery.parse(null, null)).isEqualTo(new ConversationListQuery(1, 20));
        assertThat(ConversationListQuery.parse("2", null)).isEqualTo(new ConversationListQuery(2, 20));
        assertThat(ConversationListQuery.parse(null, "50")).isEqualTo(new ConversationListQuery(1, 50));
    }

    @Test
    void minimumMaximumAndLongOffsetArePreserved() {
        assertThat(ConversationListQuery.parse("1", "1").offset()).isZero();
        var maximum = ConversationListQuery.parse("10000", "100");
        assertThat(maximum.page()).isEqualTo(10000);
        assertThat(maximum.pageSize()).isEqualTo(100);
        assertThat(maximum.offset()).isEqualTo(999900L);
    }

    @ParameterizedTest
    @ValueSource(strings = {"01", "+1", "0001", "１"})
    void retainsExistingIntegerParsingWithoutAddingLexicalRestrictions(String value) {
        assertThat(ConversationListQuery.parse(value, value)).isEqualTo(new ConversationListQuery(1, 1));
    }

    @ParameterizedTest
    @ValueSource(strings = {"0", "-1", "10001", "", " ", "\t", " 1", "1 ", "abc", "1.0", "1e2", "2147483648", "-2147483649"})
    void rejectsInvalidPageWithoutCorrection(String value) {
        invalid(value, null);
    }

    @ParameterizedTest
    @ValueSource(strings = {"0", "-1", "101", "", " ", "\t", " 1", "1 ", "abc", "1.0", "1e2", "2147483648", "-2147483649"})
    void rejectsInvalidPageSizeWithoutCorrection(String value) {
        invalid(null, value);
    }

    private void invalid(String page, String size) {
        assertThatThrownBy(() -> ConversationListQuery.parse(page, size)).isInstanceOfSatisfying(BusinessException.class,
                failure -> assertThat(failure.getErrorCode()).isEqualTo(ErrorCode.PARAM_INVALID));
    }
}
