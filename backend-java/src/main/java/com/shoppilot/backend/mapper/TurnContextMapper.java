package com.shoppilot.backend.mapper;

import java.time.Instant;
import java.util.List;
import org.apache.ibatis.annotations.Insert;
import org.apache.ibatis.annotations.Mapper;
import org.apache.ibatis.annotations.Options;
import org.apache.ibatis.annotations.Param;
import org.apache.ibatis.annotations.Select;
import org.apache.ibatis.annotations.Update;

/** 所有锁定读和写入都依赖调用方已经取得会话锁。 */
@Mapper
public interface TurnContextMapper {
    String OWNED = "merchant_id = #{scope.merchantId} AND user_id = #{scope.userId} AND conversation_id = #{scope.conversationId}";
    String STATE_COLUMNS = "id, status, version, origin_execution_id, step_no, invalid_answer_count, expires_at, "
            + "claimed_by_execution_id, missing_slots, confirmed_context, origin_user_message_id, asked_by_execution_id, clarification_message_id";
    String BINDING_COLUMNS = """
            SELECT execution_id, action, user_message_id, user_seq, turn_time_anchor, request_fingerprint, history_projection,
                   projection_digest, clarification_id, submitted_version, claim_version, dispatch_capability, dispatch_attempt_id,
                   dispatch_digest, dispatch_authorized_at, result_kind
            FROM execution_turn_binding WHERE execution_id = #{executionId} AND
            """;

    record Scope(long merchantId, long userId, long conversationId) { }
    record ClarificationRow(String id, String status, long version, long originExecutionId, int stepNo,
                            int invalidAnswerCount, Instant expiresAt, Long claimedByExecutionId,
                            String missingSlots, String confirmedContext, long originUserMessageId,
                            long askedByExecutionId, long clarificationMessageId) { }
    record BindingRow(long executionId, String action, long userMessageId, long userSeq, Instant turnTimeAnchor,
                      byte[] requestFingerprint, String historyProjection, byte[] projectionDigest,
                      String clarificationId, Long submittedVersion, Long claimVersion, String dispatchCapability,
                      String dispatchAttemptId, byte[] dispatchDigest, Instant dispatchAuthorizedAt, String resultKind) { }

    @Options(timeout = 5)
    @Select("SELECT " + STATE_COLUMNS + " FROM session_clarification WHERE active_conversation_id = #{scope.conversationId}"
            + " AND " + OWNED)
    ClarificationRow active(@Param("scope") Scope scope);

    @Options(timeout = 5)
    @Select("SELECT " + STATE_COLUMNS + " FROM session_clarification WHERE id = #{id} AND " + OWNED + " FOR UPDATE")
    ClarificationRow lockClarification(@Param("scope") Scope scope, @Param("id") String id);

    @Options(timeout = 5)
    @Select(BINDING_COLUMNS + OWNED + " FOR UPDATE")
    BindingRow lockBinding(@Param("scope") Scope scope, @Param("executionId") long executionId);

    @Options(timeout = 5)
    @Select(BINDING_COLUMNS + OWNED)
    BindingRow readBinding(@Param("scope") Scope scope, @Param("executionId") long executionId);

    @Options(timeout = 5)
    @Select("SELECT " + STATE_COLUMNS + " FROM session_clarification WHERE id = #{id} AND " + OWNED)
    ClarificationRow readClarification(@Param("scope") Scope scope, @Param("id") String id);

    @Options(timeout = 5)
    @Select("""
            SELECT s.id, s.status, s.version, s.origin_execution_id, s.step_no, s.invalid_answer_count, s.expires_at,
                   s.claimed_by_execution_id, s.missing_slots, s.confirmed_context, s.origin_user_message_id,
                   s.asked_by_execution_id, s.clarification_message_id
            FROM clarification_transition t JOIN session_clarification s
                ON s.id = t.clarification_id AND s.version = t.to_version
            WHERE t.execution_id = #{executionId} AND s.status = 'OPEN' AND s.expires_at > #{now}
              AND t.merchant_id = #{scope.merchantId} AND t.user_id = #{scope.userId}
              AND t.conversation_id = #{scope.conversationId}
            """)
    ClarificationRow currentResultClarification(@Param("scope") Scope scope, @Param("executionId") long executionId,
                                                  @Param("now") Instant now);

    record OpenRecord(String id, long originExecutionId, long originUserMessageId, long askedByExecutionId,
                      long clarificationMessageId, String parentClarificationId, int stepNo, int invalidAnswerCount,
                      String missingSlots, String confirmedContext, Instant expiresAt) { }

    @Options(timeout = 5)
    @Insert("""
            INSERT INTO session_clarification (id, merchant_id, user_id, conversation_id, origin_execution_id,
                origin_user_message_id, asked_by_execution_id, clarification_message_id, parent_clarification_id, step_no,
                invalid_answer_count, missing_slots, confirmed_context, status, version, created_at, updated_at, expires_at)
            VALUES (#{row.id}, #{scope.merchantId}, #{scope.userId}, #{scope.conversationId}, #{row.originExecutionId},
                #{row.originUserMessageId}, #{row.askedByExecutionId}, #{row.clarificationMessageId},
                #{row.parentClarificationId,jdbcType=VARCHAR}, #{row.stepNo}, #{row.invalidAnswerCount},
                #{row.missingSlots}, #{row.confirmedContext}, 'OPEN', 1, #{now}, #{now}, #{row.expiresAt})
            """)
    int insertOpen(@Param("scope") Scope scope, @Param("row") OpenRecord row, @Param("now") Instant now);

    record BindingRecord(long executionId, long userMessageId, long userSeq, String action, Instant turnTimeAnchor,
                         byte[] requestFingerprint, String historyProjection, byte[] projectionDigest,
                         String clarificationId, Long submittedVersion, Long claimVersion) { }

    @Options(timeout = 5)
    @Insert("""
            INSERT INTO execution_turn_binding (execution_id, merchant_id, user_id, conversation_id, user_message_id,
                user_seq, protocol_version, action, turn_time_anchor, request_fingerprint, history_projection,
                projection_digest, clarification_id, submitted_version, claim_version)
            VALUES (#{row.executionId}, #{scope.merchantId}, #{scope.userId}, #{scope.conversationId}, #{row.userMessageId},
                #{row.userSeq}, 'p11-context-v1', #{row.action}, #{row.turnTimeAnchor}, #{row.requestFingerprint},
                #{row.historyProjection}, #{row.projectionDigest}, #{row.clarificationId,jdbcType=VARCHAR},
                #{row.submittedVersion,jdbcType=BIGINT}, #{row.claimVersion,jdbcType=BIGINT})
            """)
    int insertBinding(@Param("scope") Scope scope, @Param("row") BindingRecord row);

    record TransitionWrite(String id, String expectedStatus, long expectedVersion, Long expectedClaimant, String nextStatus,
                           int invalidAnswerCount, Long claimant, Long consumer, String closeReason) { }

    @Options(timeout = 5)
    @Update("""
            UPDATE session_clarification SET status = #{next.nextStatus}, version = version + 1, updated_at = #{now},
                invalid_answer_count = #{next.invalidAnswerCount}, claimed_by_execution_id = #{next.claimant,jdbcType=BIGINT},
                claimed_at = CASE WHEN #{next.nextStatus} = 'CLAIMED' THEN #{now} ELSE NULL END,
                consumed_by_execution_id = #{next.consumer,jdbcType=BIGINT},
                consumed_at = CASE WHEN #{next.nextStatus} = 'CONSUMED' THEN #{now} ELSE NULL END,
                closed_at = CASE WHEN #{next.nextStatus} IN ('OPEN','CLAIMED') THEN NULL ELSE #{now} END,
                close_reason = #{next.closeReason,jdbcType=VARCHAR}
            WHERE id = #{next.id} AND status = #{next.expectedStatus} AND version = #{next.expectedVersion}
              AND claimed_by_execution_id <=> #{next.expectedClaimant,jdbcType=BIGINT}
              AND version < 9223372036854775807
              AND #{next.invalidAnswerCount} BETWEEN invalid_answer_count AND invalid_answer_count + 1
              AND (#{next.nextStatus} <> 'CONSUMED' OR #{next.consumer,jdbcType=BIGINT} = claimed_by_execution_id)
              AND (#{next.nextStatus} NOT IN ('OPEN', 'CLAIMED') OR expires_at > #{now})
              AND (#{next.nextStatus} <> 'OPEN' OR (
                  EXISTS (SELECT 1 FROM execution_turn_binding b WHERE b.execution_id = #{next.expectedClaimant,jdbcType=BIGINT}
                      AND b.merchant_id = #{scope.merchantId} AND b.user_id = #{scope.userId}
                      AND b.conversation_id = #{scope.conversationId} AND b.clarification_id = #{next.id}
                      AND b.claim_version = #{next.expectedVersion} AND b.dispatch_attempt_id IS NULL)
                  AND NOT EXISTS (SELECT 1 FROM agent_tool_receipt r
                      WHERE r.execution_id = #{next.expectedClaimant,jdbcType=BIGINT})
              ))
              AND (
                  (status = 'OPEN' AND #{next.nextStatus} IN ('CLAIMED','CANCELLED','SUPERSEDED','EXPIRED'))
                  OR (status = 'CLAIMED' AND #{next.nextStatus} IN ('OPEN','CONSUMED','CANCELLED','EXPIRED'))
              )
            AND
            """ + OWNED)
    int transition(@Param("scope") Scope scope, @Param("next") TransitionWrite next, @Param("now") Instant now);

    record Audit(String id, long fromVersion, long toVersion, String fromStatus, String toStatus,
                 Long executionId, Long messageId, String reason, Instant occurredAt) { }

    @Options(timeout = 5)
    @Insert("""
            INSERT INTO clarification_transition (clarification_id, merchant_id, user_id, conversation_id, from_version,
                to_version, from_status, to_status, execution_id, message_id, reason, occurred_at)
            VALUES (#{audit.id}, #{scope.merchantId}, #{scope.userId}, #{scope.conversationId}, #{audit.fromVersion},
                #{audit.toVersion}, #{audit.fromStatus,jdbcType=VARCHAR}, #{audit.toStatus}, #{audit.executionId,jdbcType=BIGINT},
                #{audit.messageId,jdbcType=BIGINT}, #{audit.reason}, #{audit.occurredAt})
            """)
    int appendTransition(@Param("scope") Scope scope, @Param("audit") Audit audit);

    @Options(timeout = 5)
    @Select("""
            SELECT clarification_id AS id, from_version, to_version, from_status, to_status, execution_id, message_id,
                   reason, occurred_at FROM clarification_transition
            WHERE clarification_id = #{id} AND to_version = #{version} AND
            """ + OWNED + " FOR UPDATE")
    Audit lockTransition(@Param("scope") Scope scope, @Param("id") String id, @Param("version") long version);

    @Options(timeout = 5)
    @Select("""
            SELECT clarification_id AS id, from_version, to_version, from_status, to_status, execution_id,
                   message_id, reason, occurred_at FROM clarification_transition
            WHERE clarification_id = #{id} AND to_version = #{version} AND
            """ + OWNED)
    Audit readTransition(@Param("scope") Scope scope, @Param("id") String id, @Param("version") long version);

    @Options(timeout = 5)
    @Update("""
            UPDATE execution_turn_binding SET dispatch_capability = #{capability}, dispatch_attempt_id = #{attemptId},
                dispatch_digest = #{digest}, dispatch_authorized_at = #{now}
            WHERE execution_id = #{executionId} AND dispatch_attempt_id IS NULL AND result_kind IS NULL AND
            """ + OWNED)
    int markDispatch(@Param("scope") Scope scope, @Param("executionId") long executionId,
            @Param("capability") String capability, @Param("attemptId") String attemptId,
            @Param("digest") byte[] digest, @Param("now") Instant now);

    record TopicResult(String relation, String effect, Long rootExecutionId, Long sourceExecutionId, String resultKind) { }

    @Options(timeout = 5)
    @Update("""
            UPDATE execution_turn_binding SET accepted_relation = #{result.relation}, history_effect = #{result.effect},
                topic_root_execution_id = #{result.rootExecutionId,jdbcType=BIGINT},
                source_execution_id = #{result.sourceExecutionId,jdbcType=BIGINT}, result_kind = #{result.resultKind}
            WHERE execution_id = #{executionId} AND result_kind IS NULL AND
            """ + OWNED)
    int sealTopic(@Param("scope") Scope scope, @Param("executionId") long executionId, @Param("result") TopicResult result);

    @Options(timeout = 5)
    @Select("SELECT accepted_relation AS relation, history_effect AS effect, topic_root_execution_id AS root_execution_id,"
            + " source_execution_id, result_kind FROM execution_turn_binding WHERE execution_id = #{executionId} AND " + OWNED)
    TopicResult readTopic(@Param("scope") Scope scope, @Param("executionId") long executionId);

    record HistoryRow(long executionId, Long userSeq, String status, String executionSource, String historyEffect,
                      Long snapshotExecutionId) { }

    @Options(timeout = 5)
    @Select("""
            SELECT e.id AS execution_id, u.seq_no AS user_seq, e.status, e.execution_source, b.history_effect,
                   s.execution_id AS snapshot_execution_id
            FROM agent_execution e
            LEFT JOIN chat_message u ON e.id = u.execution_id AND e.merchant_id = u.merchant_id
                AND e.conversation_id = u.conversation_id AND u.role = 'USER' AND u.status = 'COMPLETE'
            LEFT JOIN execution_turn_binding b ON b.execution_id = e.id AND b.merchant_id = e.merchant_id
                AND b.user_id = e.user_id AND b.conversation_id = e.conversation_id AND b.user_message_id = u.id
            LEFT JOIN execution_context_snapshot s ON s.execution_id = b.execution_id
            WHERE e.merchant_id = #{scope.merchantId} AND e.user_id = #{scope.userId}
              AND e.conversation_id = #{scope.conversationId} AND e.id < #{beforeExecutionId}
            ORDER BY e.id DESC LIMIT #{limit}
            """)
    List<HistoryRow> history(@Param("scope") Scope scope, @Param("beforeExecutionId") long beforeExecutionId,
                             @Param("limit") int limit);

    record Snapshot(long executionId, long topicRootExecutionId, long sourceUserMessageId,
                    long sourceAssistantMessageId, long sourceUserSeq, Long inheritedFromExecutionId,
                    String clarificationId, int contextSchemaVersion, String semanticContractVersion,
                    String policyVersion, String approvedContext, byte[] evidenceDigest, byte[] sourceUserDigest,
                    byte[] sourceAssistantDigest, Instant createdAt) { }

    @Options(timeout = 5)
    @Insert("""
            INSERT INTO execution_context_snapshot (execution_id, merchant_id, user_id, conversation_id,
                topic_root_execution_id, source_user_message_id, source_assistant_message_id, source_user_seq,
                inherited_from_execution_id, clarification_id, context_schema_version, semantic_contract_version,
                policy_version, approved_context, evidence_digest, source_user_digest, source_assistant_digest, created_at)
            VALUES (#{row.executionId}, #{scope.merchantId}, #{scope.userId}, #{scope.conversationId},
                #{row.topicRootExecutionId}, #{row.sourceUserMessageId}, #{row.sourceAssistantMessageId}, #{row.sourceUserSeq},
                #{row.inheritedFromExecutionId,jdbcType=BIGINT}, #{row.clarificationId,jdbcType=VARCHAR},
                #{row.contextSchemaVersion}, #{row.semanticContractVersion}, #{row.policyVersion}, #{row.approvedContext},
                #{row.evidenceDigest}, #{row.sourceUserDigest}, #{row.sourceAssistantDigest}, #{row.createdAt})
            """)
    int appendSnapshot(@Param("scope") Scope scope, @Param("row") Snapshot row);

    @Options(timeout = 5)
    @Select("""
            SELECT execution_id, topic_root_execution_id, source_user_message_id, source_assistant_message_id, source_user_seq,
                   inherited_from_execution_id, clarification_id, context_schema_version, semantic_contract_version,
                   policy_version, approved_context, evidence_digest, source_user_digest, source_assistant_digest, created_at
            FROM execution_context_snapshot WHERE execution_id = #{executionId} AND
            """ + OWNED)
    Snapshot readSnapshot(@Param("scope") Scope scope, @Param("executionId") long executionId);

    @Options(timeout = 5)
    @Select("""
            SELECT execution_id, topic_root_execution_id, source_user_message_id, source_assistant_message_id, source_user_seq,
                   inherited_from_execution_id, clarification_id, context_schema_version, semantic_contract_version,
                   policy_version, approved_context, evidence_digest, source_user_digest, source_assistant_digest, created_at
            FROM execution_context_snapshot WHERE execution_id = #{executionId} AND
            """ + OWNED + " FOR UPDATE")
    Snapshot lockSnapshot(@Param("scope") Scope scope, @Param("executionId") long executionId);
}
