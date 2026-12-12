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
import java.util.List;

/** 调用方必须先按商家和用户核验并锁定所属会话及执行。 */
@Mapper
public interface AgentToolReceiptMapper {
    /** 只读投影，不传输逐日结果。LEFT JOIN 保留无回执但归属已确认的执行。 */
    @Options(timeout = 5)
    @ConstructorArgs({
            @Arg(column = "execution_id", javaType = Long.class),
            @Arg(column = "receipt_id", javaType = Long.class),
            @Arg(column = "tool_call_id", javaType = byte[].class),
            @Arg(column = "tool_seq", javaType = Integer.class),
            @Arg(column = "tool_name", javaType = String.class),
            @Arg(column = "tool_arguments", javaType = String.class),
            @Arg(column = "tool_status", javaType = String.class),
            @Arg(column = "sales_fact", javaType = String.class)
    })
    @Select("""
            SELECT /*+ MAX_EXECUTION_TIME(${queryBudgetMs}) */ e.id AS execution_id,
                r.id AS receipt_id, r.tool_call_id, r.tool_seq, r.tool_name, r.tool_arguments, r.tool_status,
                CASE
                    WHEN r.tool_status = 'SUCCEEDED' AND r.tool_name = 'get_sales_summary' THEN JSON_OBJECT(
                        'interval', JSON_EXTRACT(r.tool_result, '$.interval'),
                        'currency', JSON_EXTRACT(r.tool_result, '$.currency'),
                        'basis', JSON_EXTRACT(r.tool_result, '$.basis'),
                        'sales_amount', JSON_EXTRACT(r.tool_result, '$.sales_amount'),
                        'paid_order_count', JSON_EXTRACT(r.tool_result, '$.paid_order_count'),
                        'has_data', JSON_EXTRACT(r.tool_result, '$.has_data'))
                    WHEN r.tool_status = 'SUCCEEDED' THEN CAST(r.tool_result AS CHAR)
                END AS sales_fact
            FROM agent_execution e
            JOIN conversation c ON c.id = e.conversation_id AND c.merchant_id = e.merchant_id AND c.user_id = e.user_id
            LEFT JOIN agent_tool_receipt r ON r.execution_id = e.id
            WHERE e.id = #{executionId} AND e.conversation_id = #{conversationId} AND e.request_id = #{requestId}
                AND e.merchant_id = #{merchantId} AND e.user_id = #{userId}
                AND e.execution_source = 'CHAT_API' AND e.status = 'RUNNING' AND e.deadline_at = #{deadline}
            ORDER BY r.tool_seq
            LIMIT 6
            """)
    List<EvidenceRow> readEvidence(@Param("merchantId") Long merchantId, @Param("userId") Long userId,
            @Param("conversationId") Long conversationId, @Param("executionId") Long executionId,
            @Param("requestId") String requestId, @Param("deadline") Instant deadline,
            @Param("queryBudgetMs") long queryBudgetMs);

    record EvidenceRow(Long executionId, Long receiptId, byte[] callId, Integer toolSeq, String toolName,
                       String arguments, String status, String salesFact) { }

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
            FROM agent_tool_receipt WHERE execution_id = #{executionId} AND tool_call_id = #{callId}
            """)
    Receipt readCall(@Param("executionId") Long executionId, @Param("callId") byte[] callId);

    @Options(timeout = 5)
    @Select("""
            SELECT COALESCE(MAX(tool_seq), 0) FROM agent_tool_receipt WHERE execution_id = #{executionId}
            """)
    int lastSequence(@Param("executionId") Long executionId);

    @Options(timeout = 5)
    @Select("""
            SELECT r.tool_name
            FROM agent_tool_receipt r
            JOIN agent_execution e ON e.id = r.execution_id
            WHERE e.id = #{id} AND e.merchant_id = #{merchantId} AND e.user_id = #{userId}
              AND r.completed_at IS NOT NULL
            ORDER BY r.tool_seq
            """)
    List<String> findCompletedNamesByOwner(@Param("merchantId") Long merchantId, @Param("userId") Long userId,
                                           @Param("id") Long id);

    @Options(timeout = 5)
    @Insert("""
            INSERT INTO agent_tool_receipt (execution_id, tool_call_id, tool_seq, tool_name, tool_arguments, tool_status, created_at)
            VALUES (#{executionId}, #{callId}, #{sequence}, 'get_sales_summary', #{arguments}, 'PENDING', #{now})
            """)
    int insertPending(@Param("executionId") Long executionId, @Param("callId") byte[] callId,
                      @Param("sequence") int sequence, @Param("arguments") String arguments, @Param("now") Instant now);

    @Options(timeout = 5)
    @Insert("""
            INSERT INTO agent_tool_receipt (execution_id, tool_call_id, tool_seq, tool_name, tool_arguments, tool_status, created_at)
            VALUES (#{executionId}, #{callId}, #{sequence}, #{toolName}, #{arguments}, 'PENDING', #{now})
            """)
    int insertPendingTool(@Param("executionId") Long executionId, @Param("callId") byte[] callId,
                          @Param("sequence") int sequence, @Param("toolName") String toolName,
                          @Param("arguments") String arguments, @Param("now") Instant now);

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
