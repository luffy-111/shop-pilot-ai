package com.shoppilot.backend.mapper;

import com.shoppilot.backend.entity.Conversation;
import com.shoppilot.backend.entity.ChatMessage;
import org.apache.ibatis.annotations.Insert;
import org.apache.ibatis.annotations.Mapper;
import org.apache.ibatis.annotations.Options;
import org.apache.ibatis.annotations.Param;
import org.apache.ibatis.annotations.Select;

import java.util.List;

@Mapper
public interface ConversationMapper {
    @Options(timeout = 5)
    @Select("""
            SELECT id, next_message_seq FROM conversation
            WHERE merchant_id = #{merchantId} AND user_id = #{userId} AND id = #{conversationId}
            FOR UPDATE
            """)
    Conversation lockOwned(@Param("merchantId") Long merchantId, @Param("userId") Long userId,
                           @Param("conversationId") Long conversationId);

    @Options(timeout = 5)
    @org.apache.ibatis.annotations.Update("""
            UPDATE conversation SET next_message_seq = #{next}, updated_at = #{now}
            WHERE merchant_id = #{merchantId} AND user_id = #{userId} AND id = #{conversationId}
            """)
    int advanceSequence(@Param("merchantId") Long merchantId, @Param("userId") Long userId,
                        @Param("conversationId") Long conversationId, @Param("next") Long next,
                        @Param("now") java.time.Instant now);

    @Options(timeout = 5)
    @org.apache.ibatis.annotations.Update("""
            UPDATE conversation SET updated_at = #{now}
            WHERE merchant_id = #{merchantId} AND user_id = #{userId} AND id = #{conversationId}
            """)
    int touchOwned(@Param("merchantId") Long merchantId, @Param("userId") Long userId,
                   @Param("conversationId") Long conversationId, @Param("now") java.time.Instant now);

    @Options(timeout = 5)
    @Select("""
            <script>
            SELECT m.id, m.merchant_id, m.conversation_id, m.execution_id, m.seq_no,
                   m.role, m.content, m.status, m.sources AS sources_json, m.created_at, m.updated_at
            FROM chat_message m
            JOIN conversation c ON c.merchant_id = m.merchant_id AND c.id = m.conversation_id
            WHERE m.merchant_id = #{merchantId} AND m.conversation_id = #{conversationId} AND c.user_id = #{userId}
            <if test="beforeSeqNo != null">AND m.seq_no &lt; #{beforeSeqNo}</if>
            ORDER BY m.seq_no DESC
            LIMIT #{fetchLimit}
            </script>
            """)
    List<ChatMessage> findMessagesByOwner(@Param("merchantId") Long merchantId, @Param("userId") Long userId,
                                         @Param("conversationId") Long conversationId, @Param("beforeSeqNo") Long beforeSeqNo,
                                         @Param("fetchLimit") int fetchLimit);

    @Options(timeout = 5)
    @Select("""
            SELECT COUNT(*) FROM conversation
            WHERE merchant_id = #{merchantId} AND user_id = #{userId}
            """)
    long countByOwner(@Param("merchantId") Long merchantId, @Param("userId") Long userId);

    @Options(timeout = 5)
    @Select("""
            SELECT id, merchant_id, user_id, title, next_message_seq, created_at, updated_at
            FROM conversation
            WHERE merchant_id = #{merchantId} AND user_id = #{userId}
            ORDER BY updated_at DESC, id DESC
            LIMIT #{pageSize} OFFSET #{offset}
            """)
    List<Conversation> findPageByOwner(@Param("merchantId") Long merchantId, @Param("userId") Long userId,
                                     @Param("pageSize") int pageSize, @Param("offset") long offset);

    @Options(timeout = 5)
    @Select("""
            <script>
            SELECT id, merchant_id, user_id, title, created_at, updated_at FROM conversation
            WHERE merchant_id = #{merchantId} AND user_id = #{userId}
            AND id IN <foreach collection="ids" item="id" open="(" separator="," close=")">#{id}</foreach>
            ORDER BY updated_at DESC, id DESC
            LIMIT #{pageSize} OFFSET #{offset}
            </script>
            """)
    List<Conversation> findVisitorPage(@Param("merchantId") Long merchantId, @Param("userId") Long userId,
                                      @Param("ids") java.util.Set<Long> ids, @Param("pageSize") int pageSize,
                                      @Param("offset") long offset);

    @Options(useGeneratedKeys = true, keyProperty = "id", timeout = 5)
    @Insert("""
            INSERT INTO conversation (merchant_id, user_id, title)
            VALUES (#{merchantId}, #{userId}, #{title,jdbcType=VARCHAR})
            """)
    int insert(Conversation conversation);

    @Options(timeout = 5)
    @Select("""
            SELECT id, merchant_id, user_id, title, next_message_seq, created_at, updated_at
            FROM conversation
            WHERE merchant_id = #{merchantId} AND user_id = #{userId} AND id = #{id}
            """)
    Conversation findOwnedById(@Param("merchantId") Long merchantId, @Param("userId") Long userId, @Param("id") Long id);
}
