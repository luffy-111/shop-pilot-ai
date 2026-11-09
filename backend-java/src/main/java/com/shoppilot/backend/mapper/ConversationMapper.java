package com.shoppilot.backend.mapper;

import com.shoppilot.backend.entity.Conversation;
import org.apache.ibatis.annotations.Insert;
import org.apache.ibatis.annotations.Mapper;
import org.apache.ibatis.annotations.Options;
import org.apache.ibatis.annotations.Param;
import org.apache.ibatis.annotations.Select;

@Mapper
public interface ConversationMapper {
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
