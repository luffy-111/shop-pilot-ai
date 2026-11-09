package com.shoppilot.backend.mapper;

import com.shoppilot.backend.entity.Conversation;
import org.apache.ibatis.executor.keygen.Jdbc3KeyGenerator;
import org.apache.ibatis.session.Configuration;
import org.junit.jupiter.api.Test;
import org.w3c.dom.Element;

import javax.xml.parsers.DocumentBuilderFactory;
import java.nio.file.Path;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;

class ConversationMapperTests {
    @Test
    void countAndPageBindTheSameTwoOwnerConditionsWithoutJoinsOrLocks() {
        var config = new Configuration();
        config.addMapper(ConversationMapper.class);
        for (String method : new String[]{"countByOwner", "findPageByOwner"}) {
            var statement = config.getMappedStatement(ConversationMapper.class.getName() + "." + method);
            var bound = statement.getBoundSql(Map.of("merchantId", 1L, "userId", 101L, "pageSize", 100, "offset", 999900L));
            assertThat(statement.getTimeout()).isEqualTo(5);
            assertThat(bound.getSql()).contains("FROM conversation", "WHERE merchant_id = ? AND user_id = ?")
                    .doesNotContain("${", "JOIN", "FOR UPDATE", "chat_message", "agent_execution");
            if (method.equals("countByOwner")) {
                assertThat(bound.getSql()).contains("COUNT(*)").doesNotContain("LIMIT", "OFFSET");
                assertThat(bound.getParameterMappings()).extracting("property").containsExactly("merchantId", "userId");
            } else {
                assertThat(bound.getSql()).contains("ORDER BY updated_at DESC, id DESC", "LIMIT ? OFFSET ?");
                assertThat(bound.getParameterMappings()).extracting("property").containsExactly("merchantId", "userId", "pageSize", "offset");
            }
        }
    }

    @Test
    void insertUsesJdbcGeneratedKeysBoundIdentityAndDatabaseDefaults() {
        var config = new Configuration();
        config.addMapper(ConversationMapper.class);
        var statement = config.getMappedStatement(ConversationMapper.class.getName() + ".insert");
        var row = new Conversation();
        row.setMerchantId(1L);
        row.setUserId(101L);
        var bound = statement.getBoundSql(row);
        assertThat(statement.getTimeout()).isEqualTo(5);
        assertThat(statement.getKeyGenerator()).isInstanceOf(Jdbc3KeyGenerator.class);
        assertThat(statement.getKeyProperties()).containsExactly("id");
        assertThat(bound.getSql()).contains("INSERT INTO conversation (merchant_id, user_id, title)", "VALUES (?, ?, ?)")
                .doesNotContain("${", "created_at", "updated_at", "next_message_seq", "chat_message", "agent_execution");
        assertThat(bound.getParameterMappings()).extracting("property").containsExactly("merchantId", "userId", "title");
    }

    @Test
    void readBindsAllThreeOwnerConditionsAndReturnsDatabaseFields() {
        var config = new Configuration();
        config.addMapper(ConversationMapper.class);
        var statement = config.getMappedStatement(ConversationMapper.class.getName() + ".findOwnedById");
        var bound = statement.getBoundSql(Map.of("merchantId", 1L, "userId", 101L, "id", 701L));
        assertThat(statement.getTimeout()).isEqualTo(5);
        assertThat(bound.getSql()).contains("next_message_seq, created_at, updated_at", "FROM conversation",
                "WHERE merchant_id = ? AND user_id = ? AND id = ?").doesNotContain("${", "JOIN", "FOR UPDATE");
        assertThat(bound.getParameterMappings()).extracting("property").containsExactly("merchantId", "userId", "id");
    }

    @Test
    void createIntegrationTestIsIncludedOnlyInTheDedicatedBusinessProfile() throws Exception {
        var doc = DocumentBuilderFactory.newInstance().newDocumentBuilder().parse(Path.of("pom.xml").toFile());
        var profiles = doc.getElementsByTagName("profile");
        for (int i = 0; i < profiles.getLength(); i++) {
            var profile = (Element) profiles.item(i);
            String id = profile.getElementsByTagName("id").item(0).getTextContent();
            String text = profile.getTextContent();
            if (id.equals("business-integration")) {
                assertThat(text).contains("**/Auth*IT.java", "**/*ReadIT.java", "**/ConversationCreateIT.java");
                assertThat(profile.getElementsByTagName("excludes").getLength()).isZero();
            } else if (id.equals("integration")) {
                assertThat(profile.getElementsByTagName("excludes").item(0).getTextContent())
                        .contains("**/Auth*IT.java", "**/*ReadIT.java", "**/ConversationCreateIT.java");
            } else if (id.equals("auth-integration")) {
                assertThat(text).contains("**/Auth*IT.java").doesNotContain("ConversationCreateIT");
            }
        }
    }
}
