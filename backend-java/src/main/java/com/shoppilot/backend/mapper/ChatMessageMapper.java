package com.shoppilot.backend.mapper;

import com.shoppilot.backend.entity.ChatMessage;
import org.apache.ibatis.annotations.*;

import java.util.List;

@Mapper
public interface ChatMessageMapper {
    @Options(timeout = 5)
    @Insert("""
            INSERT INTO chat_message (merchant_id, conversation_id, execution_id, seq_no, role, content, status, sources)
            VALUES (#{merchantId}, #{conversationId}, #{executionId}, #{seqNo}, #{role}, #{content}, #{status}, #{sourcesJson,jdbcType=VARCHAR})
            """)
    int insert(ChatMessage message);

    @Options(timeout = 5)
    @Select("""
            SELECT id, merchant_id, conversation_id, execution_id, seq_no, role, content, status,
                   sources AS sources_json, created_at, updated_at FROM chat_message
            WHERE merchant_id = #{merchantId} AND conversation_id = #{conversationId}
              AND execution_id = #{executionId} AND role = #{role}
            """)
    ChatMessage findRole(@Param("merchantId") Long merchantId, @Param("conversationId") Long conversationId,
                         @Param("executionId") Long executionId, @Param("role") String role);

    @Options(timeout = 5)
    @Select("""
            SELECT id, merchant_id, conversation_id, execution_id, seq_no, role, content, status,
                   sources AS sources_json, created_at, updated_at FROM chat_message
            WHERE merchant_id = #{merchantId} AND conversation_id = #{conversationId}
              AND execution_id = #{executionId} AND role = #{role}
            FOR UPDATE
            """)
    ChatMessage lockRole(@Param("merchantId") Long merchantId, @Param("conversationId") Long conversationId,
                         @Param("executionId") Long executionId, @Param("role") String role);

    /** 先读取真实相邻消息，保留中断、缺口和非 CHAT_API 轮次的可见性。 */
    @Options(timeout = 5)
    @Select("""
            SELECT m.id, m.merchant_id, m.conversation_id, m.execution_id, m.seq_no, m.role, m.content, m.status,
                   m.sources AS sources_json, m.created_at, m.updated_at
            FROM chat_message m JOIN conversation c ON c.id = m.conversation_id AND c.merchant_id = m.merchant_id
            WHERE c.merchant_id = #{merchantId} AND c.user_id = #{userId} AND c.id = #{conversationId}
              AND m.seq_no IN (#{beforeSeq} - 1, #{beforeSeq} - 2)
            ORDER BY m.seq_no DESC LIMIT 2
            """)
    List<ChatMessage> precedingTurn(@Param("merchantId") long merchantId, @Param("userId") long userId,
                                    @Param("conversationId") long conversationId, @Param("beforeSeq") long beforeSeq);

    @Options(timeout = 5)
    @Select("""
            <script>
            SELECT id, original_filename FROM knowledge_document
            WHERE merchant_id = #{merchantId} AND index_status = 'READY' AND id IN
            <foreach collection="ids" item="id" open="(" separator="," close=")">#{id}</foreach>
            </script>
            """)
    List<ReadyDocument> readyDocuments(@Param("merchantId") Long merchantId, @Param("ids") List<Long> ids);

    /** 专供 J01；SQL 先排除不完整及超大轮次，不改变 V14 的消息展示查询。 */
    @Options(timeout = 5)
    @Select("""
            SELECT e.id AS executionId, u.seq_no AS userSeq, a.seq_no AS assistantSeq,
                   u.content AS userContent, a.content AS assistantContent
            FROM agent_execution e
            JOIN conversation c ON c.merchant_id = e.merchant_id AND c.user_id = e.user_id AND c.id = e.conversation_id
            JOIN chat_message u ON u.execution_id = e.id AND u.merchant_id = e.merchant_id
                AND u.conversation_id = e.conversation_id AND u.role = 'USER' AND u.status = 'COMPLETE'
            JOIN chat_message a ON a.execution_id = e.id AND a.merchant_id = e.merchant_id
                AND a.conversation_id = e.conversation_id AND a.role = 'ASSISTANT' AND a.status = 'COMPLETE'
            WHERE e.merchant_id = #{merchantId} AND e.user_id = #{userId} AND e.conversation_id = #{conversationId}
                AND e.id <> #{executionId} AND e.status = 'SUCCEEDED'
                AND u.seq_no < a.seq_no AND a.seq_no < #{beforeSeqNo}
                AND OCTET_LENGTH(u.content) <= #{maxContentBytes} AND OCTET_LENGTH(a.content) <= #{maxContentBytes}
            ORDER BY a.seq_no DESC LIMIT #{limit}
            """)
    List<HistoryRound> findHistoryRounds(@Param("merchantId") Long merchantId, @Param("userId") Long userId,
            @Param("conversationId") Long conversationId, @Param("executionId") Long executionId,
            @Param("beforeSeqNo") Long beforeSeqNo, @Param("maxContentBytes") int maxContentBytes, @Param("limit") int limit);

    record HistoryRound(Long executionId, Long userSeq, Long assistantSeq, String userContent, String assistantContent) {
        @Override public String toString() { return "HistoryRound[executionId=" + executionId + ", 正文已脱敏]"; }
    }

    record ReadyDocument(Long id, String originalFilename) { }
}
