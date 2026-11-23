package com.shoppilot.backend.persistence;

import com.shoppilot.backend.mapper.AgentToolReceiptMapper;
import org.apache.ibatis.binding.MapperMethod.ParamMap;
import org.apache.ibatis.mapping.BoundSql;
import org.apache.ibatis.session.Configuration;
import org.junit.jupiter.api.Test;

import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;

class B33FaultProbeTests {
    @Test
    void doesNotInspectExecutionParameterInUnrelatedSql() {
        var parameters = new ParamMap<Object>() {
            @Override public boolean containsKey(Object key) {
                if ("executionId".equals(key)) throw new AssertionError("非目标 SQL 读取了执行参数");
                return super.containsKey(key);
            }
        };
        parameters.put("id", 45L);
        var sql = new BoundSql(new Configuration(), "SELECT id FROM agent_execution WHERE id=?", List.of(), parameters);
        assertThat(B33CrossLanguageIT.EvidenceProbe.targetsTimeout(sql, 45L)).isFalse();
    }

    @Test
    void selectsOnlyRealEvidenceSqlForTheExactExecution() {
        var config = new Configuration();
        config.addMapper(AgentToolReceiptMapper.class);
        var parameters = new ParamMap<>();
        parameters.put("queryBudgetMs", 50);
        var statement = config.getMappedStatement(AgentToolReceiptMapper.class.getName() + ".readEvidence");
        var sql = statement.getBoundSql(parameters);

        assertThat(B33CrossLanguageIT.EvidenceProbe.targetsTimeout(sql, 45L)).isFalse();
        parameters.put("executionId", "45");
        assertThat(B33CrossLanguageIT.EvidenceProbe.targetsTimeout(sql, 45L)).isFalse();
        parameters.put("executionId", 45L);
        assertThat(B33CrossLanguageIT.EvidenceProbe.targetsTimeout(sql, 46L)).isFalse();
        assertThat(B33CrossLanguageIT.EvidenceProbe.targetsTimeout(sql, 45L)).isTrue();
    }
}
