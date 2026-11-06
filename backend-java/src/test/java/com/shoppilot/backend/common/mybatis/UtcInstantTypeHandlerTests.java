package com.shoppilot.backend.common.mybatis;

import org.apache.ibatis.type.JdbcType;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.parallel.ResourceLock;
import org.junit.jupiter.api.parallel.Resources;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import java.sql.CallableStatement;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Types;
import java.time.Instant;
import java.time.LocalDateTime;
import java.util.TimeZone;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

@ResourceLock(Resources.TIME_ZONE)
class UtcInstantTypeHandlerTests {
    private static final Instant INSTANT = Instant.parse("2026-11-05T02:00:00.123Z");
    private static final LocalDateTime UTC_VALUE = LocalDateTime.parse("2026-11-05T02:00:00.123");
    private final UtcInstantTypeHandler handler = new UtcInstantTypeHandler();

    @ParameterizedTest
    @ValueSource(strings = {"UTC", "Asia/Shanghai", "America/New_York"})
    void bindsUtcFieldsRegardlessOfJvmTimeZone(String timeZone) throws Exception {
        TimeZone original = TimeZone.getDefault();
        try {
            TimeZone.setDefault(TimeZone.getTimeZone(timeZone));
            PreparedStatement statement = mock(PreparedStatement.class);
            handler.setNonNullParameter(statement, 1, INSTANT, JdbcType.TIMESTAMP);
            verify(statement).setObject(1, UTC_VALUE);
        } finally {
            TimeZone.setDefault(original);
        }
    }

    @ParameterizedTest
    @ValueSource(strings = {"UTC", "Asia/Shanghai", "America/New_York"})
    void restoresUtcInstantThroughEveryJdbcReadOverload(String timeZone) throws Exception {
        TimeZone original = TimeZone.getDefault();
        try {
            TimeZone.setDefault(TimeZone.getTimeZone(timeZone));
            ResultSet resultSet = mock(ResultSet.class);
            CallableStatement statement = mock(CallableStatement.class);
            when(resultSet.getObject("value", LocalDateTime.class)).thenReturn(UTC_VALUE);
            when(resultSet.getObject(1, LocalDateTime.class)).thenReturn(UTC_VALUE);
            when(statement.getObject(1, LocalDateTime.class)).thenReturn(UTC_VALUE);

            assertThat(handler.getNullableResult(resultSet, "value")).isEqualTo(INSTANT);
            assertThat(handler.getNullableResult(resultSet, 1)).isEqualTo(INSTANT);
            assertThat(handler.getNullableResult(statement, 1)).isEqualTo(INSTANT);
        } finally {
            TimeZone.setDefault(original);
        }
    }

    @Test
    void preservesSqlNullOnWriteAndAllReadOverloads() throws Exception {
        ResultSet resultSet = mock(ResultSet.class);
        CallableStatement callable = mock(CallableStatement.class);
        PreparedStatement prepared = mock(PreparedStatement.class);

        assertThat(handler.getNullableResult(resultSet, "value")).isNull();
        assertThat(handler.getNullableResult(resultSet, 1)).isNull();
        assertThat(handler.getNullableResult(callable, 1)).isNull();
        handler.setParameter(prepared, 1, null, JdbcType.TIMESTAMP);
        verify(prepared).setNull(1, Types.TIMESTAMP);
    }

    @ParameterizedTest
    @ValueSource(strings = {"2026-11-05T02:00:00.000000001Z", "2026-11-05T02:00:00.123001Z",
            "2026-11-05T02:00:00.123456789Z"})
    void rejectsSubMillisecondValuesBeforeBinding(String input) {
        PreparedStatement statement = mock(PreparedStatement.class);
        assertThatThrownBy(() -> handler.setNonNullParameter(statement, 1, Instant.parse(input), JdbcType.TIMESTAMP))
                .isInstanceOf(SQLException.class).hasMessageContaining("毫秒精度");
        verifyNoInteractions(statement);
    }

    @Test
    void rejectsUnexpectedSubMillisecondDatabaseValue() throws Exception {
        ResultSet resultSet = mock(ResultSet.class);
        when(resultSet.getObject(1, LocalDateTime.class)).thenReturn(UTC_VALUE.plusNanos(1));
        assertThatThrownBy(() -> handler.getNullableResult(resultSet, 1))
                .isInstanceOf(SQLException.class).hasMessageContaining("毫秒精度");
    }
}
