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

/**
 * 跨 Worker 模型调用防重与派发审计持久层。调用方须先持有 agent_execution 行锁。
 */
@Mapper
public interface AgentModelDispatchMapper {

    @Options(timeout = 5)
    @Select("""
            SELECT COALESCE(MAX(call_seq), 0)
            FROM agent_model_dispatch
            WHERE execution_id = #{executionId} AND stage <> 'EMBEDDING'
            """)
    int lastCallSeq(@Param("executionId") Long executionId);

    @Options(timeout = 5)
    @Select("""
            SELECT COUNT(*)
            FROM agent_model_dispatch
            WHERE execution_id = #{executionId} AND stage <> 'EMBEDDING'
            """)
    int countClaims(@Param("executionId") Long executionId);

    @Options(timeout = 5)
    @Select("""
            SELECT COALESCE(MAX(transport_dispatch_seq), 0)
            FROM agent_model_dispatch
            WHERE execution_id = #{executionId} AND stage <> 'EMBEDDING'
            """)
    int lastTransportSeq(@Param("executionId") Long executionId);

    @Options(timeout = 5)
    @Select("""
            SELECT COUNT(*)
            FROM agent_model_dispatch
            WHERE execution_id = #{executionId}
              AND dispatch_status IN ('DISPATCHED', 'BILLING_UNKNOWN')
            """)
    int countBlockingDispatches(@Param("executionId") Long executionId);

    @Options(timeout = 5)
    @Select("""
            SELECT id
            FROM agent_model_dispatch
            WHERE execution_id = #{executionId} AND call_seq = #{callSeq}
            """)
    Long findIdBySeq(@Param("executionId") Long executionId, @Param("callSeq") int callSeq);

    @Options(timeout = 5)
    @ConstructorArgs({
            @Arg(column = "id", javaType = Long.class, id = true),
            @Arg(column = "execution_id", javaType = Long.class),
            @Arg(column = "call_seq", javaType = Integer.class),
            @Arg(column = "stage", javaType = String.class),
            @Arg(column = "claim_token", javaType = String.class),
            @Arg(column = "dispatch_status", javaType = String.class),
            @Arg(column = "transport_dispatched", javaType = Boolean.class),
            @Arg(column = "transport_dispatch_seq", javaType = Integer.class),
            @Arg(column = "usage_verified", javaType = Boolean.class),
            @Arg(column = "billing_unknown", javaType = Boolean.class),
            @Arg(column = "prompt_tokens", javaType = Integer.class),
            @Arg(column = "completion_tokens", javaType = Integer.class),
            @Arg(column = "error_code", javaType = String.class),
            @Arg(column = "claimed_at", javaType = Instant.class),
            @Arg(column = "updated_at", javaType = Instant.class)
    })
    @Select("""
            SELECT id, execution_id, call_seq, stage, claim_token, dispatch_status,
                   transport_dispatched, transport_dispatch_seq, usage_verified, billing_unknown,
                   prompt_tokens, completion_tokens, error_code, claimed_at, updated_at
            FROM agent_model_dispatch
            WHERE execution_id = #{executionId} AND call_seq = #{callSeq}
            FOR UPDATE
            """)
    DispatchRow lockBySeq(@Param("executionId") Long executionId, @Param("callSeq") int callSeq);

    @Options(timeout = 5)
    @ConstructorArgs({
            @Arg(column = "id", javaType = Long.class, id = true),
            @Arg(column = "execution_id", javaType = Long.class),
            @Arg(column = "call_seq", javaType = Integer.class),
            @Arg(column = "stage", javaType = String.class),
            @Arg(column = "claim_token", javaType = String.class),
            @Arg(column = "dispatch_status", javaType = String.class),
            @Arg(column = "transport_dispatched", javaType = Boolean.class),
            @Arg(column = "transport_dispatch_seq", javaType = Integer.class),
            @Arg(column = "usage_verified", javaType = Boolean.class),
            @Arg(column = "billing_unknown", javaType = Boolean.class),
            @Arg(column = "prompt_tokens", javaType = Integer.class),
            @Arg(column = "completion_tokens", javaType = Integer.class),
            @Arg(column = "error_code", javaType = String.class),
            @Arg(column = "claimed_at", javaType = Instant.class),
            @Arg(column = "updated_at", javaType = Instant.class)
    })
    @Select("""
            SELECT id, execution_id, call_seq, stage, claim_token, dispatch_status,
                   transport_dispatched, transport_dispatch_seq, usage_verified, billing_unknown,
                   prompt_tokens, completion_tokens, error_code, claimed_at, updated_at
            FROM agent_model_dispatch
            WHERE execution_id = #{executionId}
            ORDER BY call_seq ASC
            """)
    List<DispatchRow> findByExecution(@Param("executionId") Long executionId);

    @Options(timeout = 5)
    @Insert("""
            INSERT INTO agent_model_dispatch (
                execution_id, call_seq, stage, claim_token, dispatch_status,
                transport_dispatched, transport_dispatch_seq, usage_verified, billing_unknown,
                claimed_at, updated_at
            ) VALUES (
                #{executionId}, #{callSeq}, #{stage}, #{claimToken}, 'NOT_DISPATCHED',
                0, NULL, 0, 0,
                #{now}, #{now}
            )
            """)
    int insertClaim(@Param("executionId") Long executionId,
                    @Param("callSeq") int callSeq,
                    @Param("stage") String stage,
                    @Param("claimToken") String claimToken,
                    @Param("now") Instant now);

    @Options(timeout = 5)
    @Update("""
            UPDATE agent_model_dispatch
            SET dispatch_status = 'SUPPRESSED', updated_at = #{now}
            WHERE execution_id = #{executionId} AND call_seq = #{callSeq}
              AND claim_token = #{claimToken} AND dispatch_status = 'NOT_DISPATCHED'
            """)
    int suppress(@Param("executionId") Long executionId, @Param("callSeq") int callSeq,
                 @Param("claimToken") String claimToken, @Param("now") Instant now);

    @Options(timeout = 5)
    @Update("""
            UPDATE agent_model_dispatch
            SET dispatch_status = 'DISPATCHED',
                transport_dispatched = 1,
                transport_dispatch_seq = #{transportSeq},
                updated_at = #{now}
            WHERE execution_id = #{executionId}
              AND call_seq = #{callSeq}
              AND claim_token = #{claimToken}
              AND dispatch_status = 'NOT_DISPATCHED'
            """)
    int markDispatched(@Param("executionId") Long executionId,
                       @Param("callSeq") int callSeq,
                       @Param("claimToken") String claimToken,
                       @Param("transportSeq") int transportSeq,
                       @Param("now") Instant now);

    @Options(timeout = 5)
    @Update("""
            UPDATE agent_model_dispatch
            SET dispatch_status = 'USAGE_VERIFIED',
                usage_verified = 1,
                billing_unknown = 0,
                prompt_tokens = #{promptTokens},
                completion_tokens = #{completionTokens},
                error_code = NULL,
                updated_at = #{now}
            WHERE execution_id = #{executionId}
              AND call_seq = #{callSeq}
              AND claim_token = #{claimToken}
              AND dispatch_status = 'DISPATCHED'
            """)
    int markUsageVerified(@Param("executionId") Long executionId,
                          @Param("callSeq") int callSeq,
                          @Param("claimToken") String claimToken,
                          @Param("promptTokens") int promptTokens,
                          @Param("completionTokens") int completionTokens,
                          @Param("now") Instant now);

    @Options(timeout = 5)
    @Update("""
            UPDATE agent_model_dispatch
            SET dispatch_status = 'BILLING_UNKNOWN',
                usage_verified = 0,
                billing_unknown = 1,
                prompt_tokens = #{promptTokens,jdbcType=INTEGER},
                completion_tokens = #{completionTokens,jdbcType=INTEGER},
                error_code = #{errorCode,jdbcType=VARCHAR},
                updated_at = #{now}
            WHERE execution_id = #{executionId}
              AND call_seq = #{callSeq}
              AND claim_token = #{claimToken}
              AND dispatch_status = 'DISPATCHED'
            """)
    int markBillingUnknown(@Param("executionId") Long executionId,
                           @Param("callSeq") int callSeq,
                           @Param("claimToken") String claimToken,
                           @Param("promptTokens") Integer promptTokens,
                           @Param("completionTokens") Integer completionTokens,
                           @Param("errorCode") String errorCode,
                           @Param("now") Instant now);

    @Options(timeout = 5)
    @Update("""
            UPDATE agent_model_dispatch
            SET error_code = #{errorCode,jdbcType=VARCHAR},
                updated_at = #{now}
            WHERE execution_id = #{executionId}
              AND call_seq = #{callSeq}
              AND claim_token = #{claimToken}
              AND dispatch_status = 'NOT_DISPATCHED'
            """)
    int markNotDispatchedError(@Param("executionId") Long executionId,
                               @Param("callSeq") int callSeq,
                               @Param("claimToken") String claimToken,
                               @Param("errorCode") String errorCode,
                               @Param("now") Instant now);

    record DispatchRow(
            Long id,
            Long executionId,
            Integer callSeq,
            String stage,
            String claimToken,
            String dispatchStatus,
            Boolean transportDispatched,
            Integer transportDispatchSeq,
            Boolean usageVerified,
            Boolean billingUnknown,
            Integer promptTokens,
            Integer completionTokens,
            String errorCode,
            Instant claimedAt,
            Instant updatedAt
    ) { }
}
