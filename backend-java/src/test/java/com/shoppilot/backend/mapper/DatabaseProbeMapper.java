package com.shoppilot.backend.mapper;

import org.apache.ibatis.annotations.Mapper;
import org.apache.ibatis.annotations.Param;
import org.apache.ibatis.annotations.Select;

import java.time.Instant;
import java.time.LocalDateTime;
import java.util.List;

/** 测试专用的只读数据库探针，不会打包到应用 JAR 中。 */
@Mapper
public interface DatabaseProbeMapper {

    @Select("SELECT 1")
    int ping();

    @Select("SELECT DATABASE()")
    String currentDatabase();

    @Select("SELECT @@session.time_zone")
    String sessionTimeZone();

    @Select("SHOW TABLES")
    List<String> tableNames();

    // 仅验证真实驱动的参数绑定和 DATETIME(3) 回读，不向任何表写入。
    @Select("SELECT CAST(#{value,javaType=java.time.Instant,jdbcType=TIMESTAMP} AS DATETIME(3))")
    Instant echoUtcInstant(@Param("value") Instant value);

    @Select("SELECT CAST(#{value,javaType=java.time.Instant,jdbcType=TIMESTAMP} AS DATETIME(3))")
    LocalDateTime boundUtcDateTime(@Param("value") Instant value);

    @Select("SELECT CAST('2026-11-05 02:00:00.123' AS DATETIME(3))")
    Instant fixedUtcInstant();

    @Select("SELECT CAST(NULL AS DATETIME(3))")
    Instant nullUtcInstant();
}
