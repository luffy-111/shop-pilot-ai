package com.shoppilot.backend.mapper;

import com.shoppilot.backend.entity.AgentExecution;
import org.apache.ibatis.session.Configuration;
import org.junit.jupiter.api.Test;
import java.time.Instant;
import java.util.HashMap;
import java.util.Map;
import static org.assertj.core.api.Assertions.*;

class AgentExecutionMapperTests {
    private final Configuration config=new Configuration();
    AgentExecutionMapperTests(){config.addMapper(AgentExecutionMapper.class);}
    @Test void demoCursorPreservesReservationScopeAndBreaksDeadlineTiesById() {
        var statement = config.getMappedStatement(AgentExecutionMapper.class.getName() + ".expiredDemo");
        var params = new HashMap<String, Object>();
        assertThat(statement.getBoundSql(params).getSql()).doesNotContain("e.id > ?");
        params.put("after", new AgentExecutionMapper.Candidate(9L, 1L, 2L, 3L, Instant.EPOCH));
        var sql = statement.getBoundSql(params);
        assertThat(sql.getSql()).contains("r.execution_id=e.id AND r.merchant_id=e.merchant_id AND r.user_id=e.user_id",
                "e.merchant_id=? AND e.user_id=?", "e.status='RUNNING' AND e.deadline_at <= ?",
                "AND (e.deadline_at > ? OR (e.deadline_at = ? AND e.id > ?))", "ORDER BY e.deadline_at, e.id LIMIT ?");
        assertThat(sql.getParameterMappings()).extracting("property")
                .containsExactly("merchant", "user", "nowUtc", "after.deadlineAt", "after.deadlineAt", "after.id", "limit");
    }
    @Test void explicitlyMapsAll23ColumnsAndScopesEveryOwnerQuery() {
        var mapping=config.getResultMap(AgentExecutionMapper.class.getName()+".execution");
        assertThat(mapping.getResultMappings()).hasSize(23);
        assertThat(mapping.getResultMappings()).extracting("property").contains("executionSource","deadlineAt","promptTokens","completionTokens","modelUsage","toolCalls");
        for(String method:new String[]{"findOwned","lockOwned","findClient","running"}) {
            var s=config.getMappedStatement(AgentExecutionMapper.class.getName()+"."+method);var sql=s.getBoundSql(Map.of("merchantId",1L,"userId",101L,"conversationId",701L,"id",801L,"clientRequestId","x")).getSql();
            assertThat(sql).contains("merchant_id = ? AND user_id = ? AND conversation_id = ?").doesNotContain("${","SELECT *");
            assertThat(s.getTimeout()).isEqualTo(5);
            if(method.equals("lockOwned"))assertThat(sql).contains("FOR UPDATE");
            else assertThat(sql).doesNotContain("FOR UPDATE", "FOR SHARE");
        }
    }
    @Test void insertAlwaysWritesServerSourceAndUsesGeneratedKey() {
        var s=config.getMappedStatement(AgentExecutionMapper.class.getName()+".insert");
        assertThat(s.getBoundSql(new AgentExecution()).getSql()).contains("execution_source","'CHAT_API'","'RUNNING'").doesNotContain("${");
        assertThat(s.getKeyProperties()).containsExactly("id");
    }
    @Test void finishAndRecoveryNeverUpdateOtherSourceOrExistingTerminal() {
        var finish=config.getMappedStatement(AgentExecutionMapper.class.getName()+".finish").getBoundSql(new AgentExecution()).getSql();
        assertThat(finish).contains("merchant_id = ? AND user_id = ? AND conversation_id = ?","status = 'RUNNING'","CAST(execution_source AS BINARY)");
        assertThat(finish).contains("deadline_at > ?").doesNotContain("UTC_TIMESTAMP", "CURRENT_TIMESTAMP");
        var compensation=config.getMappedStatement(AgentExecutionMapper.class.getName()+".failGrant").getBoundSql(new AgentExecution()).getSql();
        assertThat(compensation).contains("status = 'FAILED'", "status = 'RUNNING'", "AUTH_STATE_UNAVAILABLE", "CAST(execution_source AS BINARY)")
                .doesNotContain("deadline_at >");
        var interrupt=config.getMappedStatement(AgentExecutionMapper.class.getName()+".interrupt").getBoundSql(Map.of("merchantId",1L,"userId",101L,"conversationId",701L,"id",801L,"now",Instant.EPOCH)).getSql();
        assertThat(interrupt).contains("deadline_at <= ?","status = 'RUNNING'","CAST(execution_source AS BINARY)","duration_ms = NULL");
    }
    @Test void boundedRecoveryUsesJavaUtcParameterAndKeysetInsteadOfOffset() {
        var params=new HashMap<String,Object>();params.put("limit",100);params.put("nowUtc",Instant.EPOCH);params.put("afterDeadline",null);params.put("afterId",null);
        var s=config.getMappedStatement(AgentExecutionMapper.class.getName()+".expired");
        assertThat(s.getBoundSql(params).getSql()).contains("deadline_at <= ?","CAST(execution_source AS BINARY)","ORDER BY deadline_at, id LIMIT ?").doesNotContain("OFFSET","FOR UPDATE","UTC_TIMESTAMP","CURRENT_TIMESTAMP");
        params.put("afterDeadline",Instant.EPOCH);params.put("afterId",1L);
        assertThat(s.getBoundSql(params).getSql()).contains("deadline_at > ?","id > ?");
    }
    @Test void failureConvergenceHasItsOwnGuardedUpdateWithoutNormalFinishDeadlineGate() {
        var statement=config.getMappedStatement(AgentExecutionMapper.class.getName()+".convergeFailure");
        var sql=statement.getBoundSql(new AgentExecution()).getSql();
        assertThat(sql).contains("status = 'INTERRUPTED'", "status = 'RUNNING'", "duration_ms = NULL",
                "merchant_id = ? AND user_id = ? AND conversation_id = ?", "AND id = ?",
                "CAST(request_id AS BINARY) = CAST(? AS BINARY)", "CAST(execution_source AS BINARY)",
                "IN ('AGENT_TIMEOUT', 'AGENT_EXECUTION_FAILED')")
                .doesNotContain("deadline_at", "UTC_TIMESTAMP", "CURRENT_TIMESTAMP", "${", "model_usage =", "tool_calls =");
        assertThat(statement.getTimeout()).isEqualTo(5);
        var discovery=config.getMappedStatement(AgentExecutionMapper.class.getName()+".findFailureOwner")
                .getBoundSql(Map.of("id",801L)).getSql();
        assertThat(discovery).contains("merchant_id", "user_id", "conversation_id", "WHERE id = ?")
                .doesNotContain("FOR UPDATE", "status", "request_id", "execution_source");
    }
}
