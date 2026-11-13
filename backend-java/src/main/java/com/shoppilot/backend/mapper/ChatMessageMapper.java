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

    @Options(timeout = 5)
    @Select("""
            <script>
            SELECT id, original_filename FROM knowledge_document
            WHERE merchant_id = #{merchantId} AND index_status = 'READY' AND id IN
            <foreach collection="ids" item="id" open="(" separator="," close=")">#{id}</foreach>
            </script>
            """)
    List<ReadyDocument> readyDocuments(@Param("merchantId") Long merchantId, @Param("ids") List<Long> ids);

    record ReadyDocument(Long id, String originalFilename) { }
}
