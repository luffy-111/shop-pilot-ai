package com.shoppilot.backend.mapper;

import org.apache.ibatis.annotations.Arg;
import org.apache.ibatis.annotations.ConstructorArgs;
import org.apache.ibatis.annotations.Insert;
import org.apache.ibatis.annotations.Mapper;
import org.apache.ibatis.annotations.Options;
import org.apache.ibatis.annotations.Param;
import org.apache.ibatis.annotations.Select;
import org.apache.ibatis.annotations.Update;

import java.time.Instant;

/** 调用方必须先按商家和用户核验并锁定所属会话及执行。 */
@Mapper
public interface AgentToolReceiptMapper {
    @Options(timeout = 5)
    @Select("""
            SELECT id FROM agent_tool_receipt WHERE execution_id = #{executionId} AND tool_call_id = #{callId}
            """)
    Long findCallId(@Param("executionId") Long executionId, @Param("callId") byte[] callId);

    @Options(timeout = 5)
    @ConstructorArgs({
            @Arg(column = "id", javaType = Long.class, id = true),
            @Arg(column = "tool_seq", javaType = Integer.class),
            @Arg(column = "tool_name", javaType = String.class),
            @Arg(column = "tool_arguments", javaType = String.class),
            @Arg(column = "tool_result", javaType = String.class),
            @Arg(column = "tool_status", javaType = String.class),
            @Arg(column = "error_code", javaType = String.class),
            @Arg(column = "created_at", javaType = Instant.class),
            @Arg(column = "completed_at", javaType = Instant.class),
            @Arg(column = "duration_ms", javaType = Long.class)
    })
    @Select("""
            SELECT id, tool_seq, tool_name, tool_arguments, tool_result, tool_status, error_code,
                   created_at, completed_at, duration_ms
            FROM agent_tool_receipt WHERE execution_id = #{executionId} AND tool_call_id = #{callId} FOR UPDATE
            """)
    Receipt lockCall(@Param("executionId") Long executionId, @Param("callId") byte[] callId);

    @Options(timeout = 5)
    @Select("""
            SELECT COALESCE(MAX(tool_seq), 0) FROM agent_tool_receipt WHERE execution_id = #{executionId}
            """)
    int lastSequence(@Param("executionId") Long executionId);

    @Options(timeout = 5)
    @Insert("""
            INSERT INTO agent_tool_receipt (execution_id, tool_call_id, tool_seq, tool_name, tool_arguments, tool_status, created_at)
            VALUES (#{executionId}, #{callId}, #{sequence}, 'get_sales_summary', #{arguments}, 'PENDING', #{now})
            """)
    int insertPending(@Param("executionId") Long executionId, @Param("callId") byte[] callId,
                      @Param("sequence") int sequence, @Param("arguments") String arguments, @Param("now") Instant now);

    @Options(timeout = 5)
    @Update("""
            UPDATE agent_tool_receipt SET tool_status = #{status}, tool_result = #{result,jdbcType=VARCHAR},
                error_code = #{errorCode,jdbcType=VARCHAR}, completed_at = #{completedAt}, duration_ms = #{durationMs}
            WHERE execution_id = #{executionId} AND tool_call_id = #{callId} AND id = #{id} AND tool_status = 'PENDING'
            """)
    int complete(@Param("executionId") Long executionId, @Param("callId") byte[] callId, @Param("id") Long id,
                 @Param("status") String status, @Param("result") String result, @Param("errorCode") String errorCode,
                 @Param("completedAt") Instant completedAt, @Param("durationMs") long durationMs);

    record Receipt(Long id, Integer sequence, String name, String arguments, String result, String status,
                   String errorCode, Instant createdAt, Instant completedAt, Long durationMs) { }
}
