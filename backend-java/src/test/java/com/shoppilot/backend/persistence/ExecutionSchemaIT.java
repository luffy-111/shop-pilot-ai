package com.shoppilot.backend.persistence;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import java.sql.SQLException;
import static org.assertj.core.api.Assertions.*;

/** 结构和自建夹具的约束行为验收；绝不执行迁移。 */
class ExecutionSchemaIT extends ExecutionFixture {
    @Test void requiresExactApprovedSchemaWithoutChangingConstraints() {
        assertThat(executionMapper.sourceColumnPresent()).as("V002未应用时应明确失败，禁止测试自动迁移").isEqualTo(1);
        assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM information_schema.TABLES WHERE TABLE_SCHEMA=DATABASE() AND TABLE_TYPE='BASE TABLE'",Integer.class)).isEqualTo(10);
        assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM information_schema.COLUMNS WHERE TABLE_SCHEMA=DATABASE()",Integer.class)).isEqualTo(123);
        assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM information_schema.COLUMNS WHERE TABLE_SCHEMA=DATABASE() AND TABLE_NAME='agent_execution'",Integer.class)).isEqualTo(23);
        assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM information_schema.TABLE_CONSTRAINTS WHERE CONSTRAINT_SCHEMA=DATABASE() AND CONSTRAINT_TYPE='FOREIGN KEY'",Integer.class)).isEqualTo(10);
        assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM information_schema.TABLE_CONSTRAINTS WHERE CONSTRAINT_SCHEMA=DATABASE() AND CONSTRAINT_TYPE='CHECK'",Integer.class)).isEqualTo(38);
        assertThat(jdbc.queryForMap("SELECT IS_NULLABLE,COLUMN_DEFAULT,CHARACTER_MAXIMUM_LENGTH FROM information_schema.COLUMNS WHERE TABLE_SCHEMA=DATABASE() AND TABLE_NAME='agent_execution' AND COLUMN_NAME='execution_source'"))
                .containsEntry("IS_NULLABLE","YES").containsEntry("COLUMN_DEFAULT",null);
    }

    @ParameterizedTest @ValueSource(strings={"RUNNING","SUCCEEDED","PARTIAL","FAILED","INTERRUPTED"})
    void acceptsLegalStateAndFinishedAt(String status) {
        var run=start("legal-check","原文");long id=run.execution().getId();
        var finished=status.equals("RUNNING")?null:utc(clock.instant());
        assertThat(jdbc.update("UPDATE agent_execution SET status=?,finished_at=? WHERE id=? AND merchant_id=?",status,finished,id,merchant)).isEqualTo(1);
        var row=executionMapper.findOwned(merchant,user,conversation,id);
        assertThat(row.getStatus()).isEqualTo(status);
        assertThat(row.getFinishedAt()).isEqualTo(finished==null?null:finished.toInstant(java.time.ZoneOffset.UTC));
    }

    @ParameterizedTest @ValueSource(strings={"RUNNING","SUCCEEDED","PARTIAL","FAILED","INTERRUPTED"})
    void rejectsFinishedAtMismatchWithoutChangingOtherRows(String status) {
        rejectsCheck(status,status.equals("RUNNING")?utc(clock.instant()):null,"ck_execution_finished");
    }

    @ParameterizedTest @ValueSource(strings={"UNKNOWN","running","Running","succeeded","partial","failed","interrupted"})
    void rejectsUnknownAndCaseVariantStatuses(String status) {
        rejectsCheck(status,utc(clock.instant()),"ck_execution_status");
    }

    private void rejectsCheck(String status,java.time.LocalDateTime finished,String constraint) {
        var run=start("rejected-check","原文");long id=run.execution().getId();
        // 对照行满足全部约束，且不参与失败 UPDATE，检查没有连带修改。
        insert("INSERT INTO agent_execution (merchant_id,user_id,conversation_id,client_request_id,request_id,status,started_at,deadline_at) VALUES (?,?,?,?,?,'RUNNING',?,?)",
                merchant,user,conversation,"control",java.util.UUID.randomUUID().toString(),utc(run.execution().getStartedAt()),utc(run.execution().getDeadlineAt()));
        var before=jdbc.queryForList("SELECT * FROM agent_execution WHERE merchant_id=? ORDER BY id",merchant);
        var beforeConversation=jdbc.queryForMap("SELECT * FROM conversation WHERE id=? AND merchant_id=?",conversation,merchant);
        var beforeMessages=jdbc.queryForList("SELECT * FROM chat_message WHERE merchant_id=? ORDER BY id",merchant);
        // 在开始之后取结束时间，避免误触 ck_execution_times。
        if(finished!=null)finished=utc(clock.instant());
        var targetFinished=finished;
        assertThatThrownBy(()->jdbc.update("UPDATE agent_execution SET status=?,finished_at=? WHERE id=? AND merchant_id=?",status,targetFinished,id,merchant))
                .satisfies(failure->{
                    Throwable cause=failure;while(cause!=null&&!(cause instanceof SQLException))cause=cause.getCause();
                    assertThat(cause).isInstanceOf(SQLException.class);
                    assertThat(((SQLException)cause).getErrorCode()).isEqualTo(3819);
                    assertThat(cause.getMessage()).contains(constraint);
                });
        assertThat(jdbc.queryForList("SELECT * FROM agent_execution WHERE merchant_id=? ORDER BY id",merchant)).isEqualTo(before);
        assertThat(jdbc.queryForMap("SELECT * FROM conversation WHERE id=? AND merchant_id=?",conversation,merchant)).isEqualTo(beforeConversation);
        assertThat(jdbc.queryForList("SELECT * FROM chat_message WHERE merchant_id=? ORDER BY id",merchant)).isEqualTo(beforeMessages);
    }
}
