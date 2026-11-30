package com.shoppilot.backend.mapper;

import org.apache.ibatis.session.Configuration;
import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;

class KnowledgeDocumentMapperTests {
    @Test
    void p05UsesBoundTenantAndDocumentIdsInOneReadyOnlyQuery() {
        var configuration = new Configuration();
        configuration.addMapper(KnowledgeDocumentMapper.class);
        var statement = configuration.getMappedStatement(KnowledgeDocumentMapper.class.getName() + ".findReadyEvidence");
        var sql = statement.getBoundSql(Map.of("merchantId", 101L, "documentIds", List.of(25L, 26L)));
        assertThat(sql.getSql()).contains("merchant_id = ?", "index_status = 'READY'", "JSON_EXTRACT", "index_config_id")
                .doesNotContain("storage_key", "uploaded_by", "FOR UPDATE", "101", "25", "26");
        assertThat(sql.getParameterMappings()).hasSize(3);
        assertThat(sql.getParameterMappings().get(0).getProperty()).isEqualTo("merchantId");
        assertThat(statement.getTimeout()).isEqualTo(5);
    }
}
