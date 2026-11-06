package com.shoppilot.backend.common.mybatis;

import org.apache.ibatis.type.BaseTypeHandler;
import org.apache.ibatis.type.JdbcType;
import org.apache.ibatis.type.MappedJdbcTypes;
import org.apache.ibatis.type.MappedTypes;

import java.sql.CallableStatement;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.time.Instant;
import java.time.LocalDateTime;
import java.time.ZoneOffset;

/** 将业务 Instant 与约定存储 UTC 的 DATETIME(3) 进行显式转换。 */
@MappedTypes(Instant.class)
// DATETIME 在 JDBC 中使用 TIMESTAMP 类型码，不代表改变 MySQL 的实际列类型。
@MappedJdbcTypes(value = JdbcType.TIMESTAMP, includeNullJdbcType = true)
public final class UtcInstantTypeHandler extends BaseTypeHandler<Instant> {

    @Override
    public void setNonNullParameter(PreparedStatement statement, int index, Instant value, JdbcType jdbcType)
            throws SQLException {
        requireMillisecondPrecision(value.getNano());
        // JDBC 边界使用不带时区的 UTC 字面值，不经过 JVM 默认时区或 Timestamp。
        statement.setObject(index, LocalDateTime.ofInstant(value, ZoneOffset.UTC));
    }

    @Override
    public Instant getNullableResult(ResultSet resultSet, String columnName) throws SQLException {
        return asInstant(resultSet.getObject(columnName, LocalDateTime.class));
    }

    @Override
    public Instant getNullableResult(ResultSet resultSet, int columnIndex) throws SQLException {
        return asInstant(resultSet.getObject(columnIndex, LocalDateTime.class));
    }

    @Override
    public Instant getNullableResult(CallableStatement statement, int columnIndex) throws SQLException {
        return asInstant(statement.getObject(columnIndex, LocalDateTime.class));
    }

    private static Instant asInstant(LocalDateTime value) throws SQLException {
        if (value == null) {
            return null;
        }
        requireMillisecondPrecision(value.getNano());
        // 数据库值按项目约定解释为 UTC，不能按本机时区恢复。
        return value.toInstant(ZoneOffset.UTC);
    }

    private static void requireMillisecondPrecision(int nanos) throws SQLException {
        if (nanos % 1_000_000 != 0) {
            throw new SQLException("时间精度不能超过 DATETIME(3) 的毫秒精度");
        }
    }
}
