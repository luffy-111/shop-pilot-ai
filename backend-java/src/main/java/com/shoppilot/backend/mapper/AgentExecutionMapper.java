package com.shoppilot.backend.mapper;

import com.shoppilot.backend.entity.AgentExecution;
import org.apache.ibatis.annotations.*;

import java.time.Instant;
import java.util.List;

@Mapper
public interface AgentExecutionMapper {
    String COLUMNS = "id, merchant_id, user_id, conversation_id, client_request_id, request_id, status, started_at, deadline_at, finished_at, duration_ms, model_provider, model_name, prompt_tokens, completion_tokens, model_usage, tool_calls, resolved_context, error_code, error_message, created_at, updated_at, execution_source";
    String OWNER = "merchant_id = #{merchantId} AND user_id = #{userId} AND conversation_id = #{conversationId}";
    String CHAT_SOURCE = "CAST(execution_source AS BINARY) = CAST('CHAT_API' AS BINARY)";

    @Options(timeout = 5)
    @Select("""
            SELECT e.id, e.conversation_id, e.client_request_id, e.status, e.started_at, e.deadline_at,
                   e.finished_at, e.duration_ms, e.prompt_tokens, e.completion_tokens,
                   m.id AS assistant_message_id, e.error_code, e.error_message, e.execution_source
            FROM agent_execution e
            JOIN conversation c ON c.id = e.conversation_id AND c.merchant_id = e.merchant_id AND c.user_id = e.user_id
            LEFT JOIN chat_message m ON m.execution_id = e.id AND m.merchant_id = c.merchant_id
                AND m.conversation_id = c.id AND m.role = 'ASSISTANT'
            WHERE e.id = #{id} AND c.merchant_id = #{merchantId} AND c.user_id = #{userId}
            """)
    StatusRow findStatusByOwner(@Param("merchantId") Long merchantId, @Param("userId") Long userId, @Param("id") Long id);

    @Options(timeout = 5)
    @Select("SELECT " + COLUMNS + " FROM agent_execution WHERE " + OWNER + " AND id = #{id}")
    @Results(id = "execution", value = {
            @Result(column = "id", property = "id", id = true),
            @Result(column = "merchant_id", property = "merchantId"),
            @Result(column = "user_id", property = "userId"),
            @Result(column = "conversation_id", property = "conversationId"),
            @Result(column = "client_request_id", property = "clientRequestId"),
            @Result(column = "request_id", property = "requestId"),
            @Result(column = "status", property = "status"),
            @Result(column = "started_at", property = "startedAt"),
            @Result(column = "deadline_at", property = "deadlineAt"),
            @Result(column = "finished_at", property = "finishedAt"),
            @Result(column = "duration_ms", property = "durationMs"),
            @Result(column = "model_provider", property = "modelProvider"),
            @Result(column = "model_name", property = "modelName"),
            @Result(column = "prompt_tokens", property = "promptTokens"),
            @Result(column = "completion_tokens", property = "completionTokens"),
            @Result(column = "model_usage", property = "modelUsage"),
            @Result(column = "tool_calls", property = "toolCalls"),
            @Result(column = "resolved_context", property = "resolvedContext"),
            @Result(column = "error_code", property = "errorCode"),
            @Result(column = "error_message", property = "errorMessage"),
            @Result(column = "created_at", property = "createdAt"),
            @Result(column = "updated_at", property = "updatedAt"),
            @Result(column = "execution_source", property = "executionSource")
    })
    AgentExecution findOwned(@Param("merchantId") Long merchantId, @Param("userId") Long userId,
                             @Param("conversationId") Long conversationId, @Param("id") Long id);

    @Options(timeout = 5)
    @ResultMap("execution")
    @Select("SELECT " + COLUMNS + " FROM agent_execution WHERE " + OWNER + " AND id = #{id} FOR UPDATE")
    AgentExecution lockOwned(@Param("merchantId") Long merchantId, @Param("userId") Long userId,
                             @Param("conversationId") Long conversationId, @Param("id") Long id);

    @Options(timeout = 5)
    @ResultMap("execution")
    @Select("SELECT " + COLUMNS + " FROM agent_execution WHERE " + OWNER + " AND client_request_id = #{clientRequestId}")
    AgentExecution findClient(@Param("merchantId") Long merchantId, @Param("userId") Long userId,
                              @Param("conversationId") Long conversationId, @Param("clientRequestId") String clientRequestId);

    @Options(timeout = 5)
    @ResultMap("execution")
    @Select("SELECT " + COLUMNS + " FROM agent_execution WHERE " + OWNER + " AND status = 'RUNNING' ORDER BY id")
    List<AgentExecution> running(@Param("merchantId") Long merchantId, @Param("userId") Long userId,
                                @Param("conversationId") Long conversationId);

    @Options(useGeneratedKeys = true, keyProperty = "id", timeout = 5)
    @Insert("""
            INSERT INTO agent_execution (merchant_id, user_id, conversation_id, client_request_id, request_id,
                                         status, started_at, deadline_at, execution_source)
            VALUES (#{merchantId}, #{userId}, #{conversationId}, #{clientRequestId}, #{requestId},
                    'RUNNING', #{startedAt}, #{deadlineAt}, 'CHAT_API')
            """)
    int insert(AgentExecution execution);

    @Options(timeout = 5)
    @Update("""
            UPDATE agent_execution SET status = #{status}, finished_at = #{finishedAt}, duration_ms = #{durationMs,jdbcType=BIGINT},
                model_provider = #{modelProvider,jdbcType=VARCHAR}, model_name = #{modelName,jdbcType=VARCHAR},
                prompt_tokens = #{promptTokens,jdbcType=BIGINT}, completion_tokens = #{completionTokens,jdbcType=BIGINT},
                model_usage = #{modelUsage,jdbcType=VARCHAR}, tool_calls = #{toolCalls,jdbcType=VARCHAR},
                resolved_context = #{resolvedContext,jdbcType=VARCHAR}, error_code = #{errorCode,jdbcType=VARCHAR},
                error_message = #{errorMessage,jdbcType=VARCHAR}
            WHERE merchant_id = #{merchantId} AND user_id = #{userId} AND conversation_id = #{conversationId}
                AND id = #{id} AND status = 'RUNNING'
                AND CAST(execution_source AS BINARY) = CAST('CHAT_API' AS BINARY)
                AND deadline_at > #{finishedAt}
            """)
    int finish(AgentExecution execution);

    // 内部失败协调只用它定位会话锁；所有归属及执行条件必须在锁后重新核验。
    @Options(timeout = 5)
    @Select("SELECT merchant_id AS merchantId, user_id AS userId, conversation_id AS conversationId FROM agent_execution WHERE id = #{id}")
    FailureOwner findFailureOwner(@Param("id") Long id);

    @Options(timeout = 5)
    @Update("""
            UPDATE agent_execution SET status = 'INTERRUPTED', finished_at = #{finishedAt}, duration_ms = NULL,
                error_code = #{errorCode}, error_message = #{errorMessage}
            WHERE merchant_id = #{merchantId} AND user_id = #{userId} AND conversation_id = #{conversationId}
                AND id = #{id} AND status = 'RUNNING'
                AND CAST(request_id AS BINARY) = CAST(#{requestId} AS BINARY)
                AND CAST(execution_source AS BINARY) = CAST('CHAT_API' AS BINARY)
                AND #{errorCode} IN ('AGENT_TIMEOUT', 'AGENT_EXECUTION_FAILED')
            """)
    int convergeFailure(AgentExecution execution);

    // 授权失败补偿不接收模型结果；不能因正常结束的截止条件而丢失补偿。
    @Options(timeout = 5)
    @Update("""
            UPDATE agent_execution SET status = 'FAILED', finished_at = #{finishedAt},
                error_code = 'AUTH_STATE_UNAVAILABLE', error_message = #{errorMessage}
            WHERE merchant_id = #{merchantId} AND user_id = #{userId} AND conversation_id = #{conversationId}
                AND id = #{id} AND status = 'RUNNING'
                AND CAST(execution_source AS BINARY) = CAST('CHAT_API' AS BINARY)
            """)
    int failGrant(AgentExecution execution);

    @Options(timeout = 5)
    @Update("""
            UPDATE agent_execution SET status = 'INTERRUPTED', finished_at = #{now}, duration_ms = NULL,
                error_code = 'AGENT_TIMEOUT', error_message = 'Agent 执行超时'
            WHERE merchant_id = #{merchantId} AND user_id = #{userId} AND conversation_id = #{conversationId}
                AND id = #{id} AND status = 'RUNNING' AND deadline_at <= #{now}
                AND CAST(execution_source AS BINARY) = CAST('CHAT_API' AS BINARY)
            """)
    int interrupt(@Param("merchantId") Long merchantId, @Param("userId") Long userId,
                  @Param("conversationId") Long conversationId, @Param("id") Long id, @Param("now") Instant now);

    @Options(timeout = 5)
    @Select("""
            <script>
            SELECT id, merchant_id, user_id, conversation_id, deadline_at FROM agent_execution
            WHERE status = 'RUNNING' AND deadline_at &lt;= #{nowUtc}
                AND CAST(execution_source AS BINARY) = CAST('CHAT_API' AS BINARY)
            <if test="afterDeadline != null">
                AND (deadline_at &gt; #{afterDeadline} OR (deadline_at = #{afterDeadline} AND id &gt; #{afterId}))
            </if>
            ORDER BY deadline_at, id LIMIT #{limit}
            </script>
            """)
    List<Candidate> expired(@Param("limit") int limit, @Param("afterDeadline") Instant afterDeadline,
                            @Param("afterId") Long afterId, @Param("nowUtc") Instant nowUtc);

    @Options(timeout = 5)
    @Select("""
            <script>
            SELECT e.id, e.merchant_id, e.user_id, e.conversation_id, e.deadline_at
            FROM agent_execution e JOIN demo_reservation r
              ON r.execution_id=e.id AND r.merchant_id=e.merchant_id AND r.user_id=e.user_id
            WHERE e.merchant_id=#{merchant} AND e.user_id=#{user}
              AND e.status='RUNNING' AND e.deadline_at &lt;= #{nowUtc}
              AND CAST(e.execution_source AS BINARY) = CAST('CHAT_API' AS BINARY)
            <if test="after != null">
              AND (e.deadline_at &gt; #{after.deadlineAt} OR (e.deadline_at = #{after.deadlineAt} AND e.id &gt; #{after.id}))
            </if>
            ORDER BY e.deadline_at, e.id LIMIT #{limit}
            </script>
            """)
    List<Candidate> expiredDemo(@Param("merchant") long merchant, @Param("user") long user,
                                @Param("limit") int limit, @Param("nowUtc") Instant nowUtc, @Param("after") Candidate after);

    @Options(timeout = 5)
    @Select("""
            SELECT COUNT(*) FROM information_schema.COLUMNS WHERE TABLE_SCHEMA = DATABASE()
              AND TABLE_NAME = 'agent_execution' AND COLUMN_NAME = 'execution_source'
              AND DATA_TYPE = 'varchar' AND CHARACTER_MAXIMUM_LENGTH = 32
              AND IS_NULLABLE = 'YES' AND COLUMN_DEFAULT IS NULL
            """)
    int sourceColumnPresent();

    record Candidate(Long id, Long merchantId, Long userId, Long conversationId, Instant deadlineAt) { }
    record FailureOwner(Long merchantId, Long userId, Long conversationId) { }
    record StatusRow(Long id, Long conversationId, String clientRequestId, String status, Instant startedAt,
                     Instant deadlineAt, Instant finishedAt, Long durationMs, Long promptTokens, Long completionTokens,
                     Long assistantMessageId, String errorCode, String errorMessage, String executionSource) { }
}
