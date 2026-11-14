package com.shoppilot.backend.mapper;

import org.apache.ibatis.session.Configuration;
import org.junit.jupiter.api.Test;
import java.util.Map;
import static org.assertj.core.api.Assertions.*;

class ChatMessageMapperTests {
    @Test void historyUsesSuccessfulCompletePairsWithinOwnerAndBeforeCurrentUser() {
        var config=new Configuration();config.addMapper(ChatMessageMapper.class);
        var statement=config.getMappedStatement(ChatMessageMapper.class.getName()+".findHistoryRounds");
        var bound=statement.getBoundSql(Map.of("merchantId",1L,"userId",101L,"conversationId",701L,"executionId",801L,
                "beforeSeqNo",1000L,"maxContentBytes",32768,"limit",10));
        assertThat(bound.getSql()).contains("e.merchant_id = ?", "e.user_id = ?", "e.conversation_id = ?", "e.id <> ?",
                "e.status = 'SUCCEEDED'", "u.role = 'USER'", "a.role = 'ASSISTANT'", "u.status = 'COMPLETE'", "a.status = 'COMPLETE'",
                "u.execution_id = e.id", "a.execution_id = e.id", "u.merchant_id = e.merchant_id", "a.merchant_id = e.merchant_id",
                "u.conversation_id = e.conversation_id", "a.conversation_id = e.conversation_id", "c.user_id = e.user_id",
                "u.seq_no < a.seq_no", "a.seq_no < ?", "OCTET_LENGTH(u.content) <= ?", "OCTET_LENGTH(a.content) <= ?",
                "ORDER BY a.seq_no DESC", "LIMIT ?")
                .doesNotContain("${", "SELECT *", "OFFSET", "FOR UPDATE", "SUBSTRING(", "CHAR_LENGTH(");
        assertThat(statement.getTimeout()).isEqualTo(5);
    }
    @Test void writesOnlyBoundValuesAndReadsRoleWithinTenantAndConversation() {
        var config=new Configuration();config.addMapper(ChatMessageMapper.class);
        var parameters=Map.of("merchantId",1L,"conversationId",701L,"executionId",801L,"seqNo",1L,"role","USER","content","x","status","COMPLETE","sourcesJson","[]");
        var insert=config.getMappedStatement(ChatMessageMapper.class.getName()+".insert");var bound=insert.getBoundSql(parameters);
        assertThat(bound.getSql()).contains("merchant_id, conversation_id, execution_id, seq_no").doesNotContain("${");
        assertThat(bound.getParameterMappings()).extracting("property").containsExactly("merchantId","conversationId","executionId","seqNo","role","content","status","sourcesJson");
        var read=config.getMappedStatement(ChatMessageMapper.class.getName()+".findRole").getBoundSql(parameters).getSql();
        assertThat(read).contains("merchant_id = ? AND conversation_id = ?","execution_id = ? AND role = ?").doesNotContain("SELECT *");
    }
    @Test void documentValidationBindsMerchantAndEveryDocumentId() {
        var config=new Configuration();config.addMapper(ChatMessageMapper.class);
        var bound=config.getMappedStatement(ChatMessageMapper.class.getName()+".readyDocuments").getBoundSql(Map.of("merchantId",1L,"ids",java.util.List.of(10L,11L)));
        assertThat(bound.getSql()).contains("merchant_id = ? AND index_status = 'READY'").doesNotContain("${");assertThat(bound.getParameterMappings()).hasSize(3);
    }
    @Test void commitVerificationReadsAssistantWithCurrentLockAndFullScope() {
        var config=new Configuration();config.addMapper(ChatMessageMapper.class);
        var statement=config.getMappedStatement(ChatMessageMapper.class.getName()+".lockRole");
        var bound=statement.getBoundSql(Map.of("merchantId",1L,"conversationId",701L,"executionId",801L,"role","ASSISTANT"));
        assertThat(bound.getSql()).contains("merchant_id = ? AND conversation_id = ?", "execution_id = ? AND role = ?", "FOR UPDATE")
                .doesNotContain("${", "SELECT *", "INSERT", "UPDATE chat_message");
        assertThat(statement.getTimeout()).isEqualTo(5);
    }
}
