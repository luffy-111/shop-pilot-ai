package com.shoppilot.backend.persistence;

import com.shoppilot.backend.common.exception.ErrorCode;
import com.shoppilot.backend.mapper.AgentExecutionMapper;
import com.shoppilot.backend.mapper.ConversationMapper;
import com.shoppilot.backend.service.AgentExecutionService;
import com.shoppilot.backend.dto.FinishExecutionCommand;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.transaction.support.TransactionTemplate;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.*;
import java.time.Clock;
import java.util.concurrent.atomic.AtomicReference;
import static org.assertj.core.api.Assertions.*;
import static org.mockito.AdditionalAnswers.delegatesTo;
import static org.mockito.Mockito.*;

class ExecutionRecoveryIT extends ExecutionFixture {
    @DynamicPropertySource
    static void isolateServices(DynamicPropertyRegistry registry) {
        AuthIntegrationTarget.isolateSpringApplication(registry);
    }

    @ParameterizedTest @ValueSource(longs={-3600,3600})
    void javaCutoffAndLockRecheckIgnoreDatabaseClockOffset(long offset) {
        var run=start("java-cutoff","原文");long id=run.execution().getId();
        var databaseNow=jdbc.queryForObject("SELECT UTC_TIMESTAMP(3)",java.time.LocalDateTime.class).toInstant(java.time.ZoneOffset.UTC);
        var deadline=databaseNow.plusSeconds(offset);
        jdbc.update("UPDATE agent_execution SET started_at=?,deadline_at=? WHERE id=? AND merchant_id=? AND user_id=?",utc(deadline.minusSeconds(180)),utc(deadline),id,merchant,user);
        assertThat(executionMapper.expired(1,deadline,id-1,deadline.minusMillis(1)))
                .extracting(AgentExecutionMapper.Candidate::id).doesNotContain(id);
        assertThat(executionMapper.expired(1,deadline,id-1,deadline))
                .extracting(AgentExecutionMapper.Candidate::id).containsExactly(id);
        var time=new AtomicReference<>(deadline.minusMillis(1));var controlled=mock(Clock.class);when(controlled.instant()).thenAnswer(call->time.get());
        var recovering=new AgentExecutionService(conversations,executionMapper,messageMapper,authentication,grants,controlled,json,manager);
        assertThat(recovering.recoverOne(candidate(id))).isFalse();time.set(deadline);
        assertThat(recovering.recoverOne(candidate(id))).isTrue();assertThat(recovering.recoverOne(candidate(id))).isFalse();
        var row=executionMapper.findOwned(merchant,user,conversation,id);
        assertThat(row.getStatus()).isEqualTo("INTERRUPTED");assertThat(row.getFinishedAt()).isEqualTo(deadline);
        assertThat(messageMapper.findRole(merchant,conversation,id,"USER")).isNotNull();
        assertThat(messageMapper.findRole(merchant,conversation,id,"ASSISTANT")).isNull();
    }
    @Test void expiredChatRunIsInterruptedOnceWithoutInventingMessages() {
        var run=start("expired","原文");expire(run.execution().getId(),"CHAT_API");
        assertThat(recovery.recoverSelected(List.of(candidate(run.execution().getId())))).isEqualTo(1);
        assertThat(recovery.recoverSelected(List.of(candidate(run.execution().getId())))).isZero();
        var row=executionMapper.findOwned(merchant,user,conversation,run.execution().getId());
        assertThat(row.getStatus()).isEqualTo("INTERRUPTED");assertThat(row.getFinishedAt()).isNotNull();assertThat(row.getDurationMs()).isNull();
        assertThat(messageMapper.findRole(merchant,conversation,row.getId(),"ASSISTANT")).isNull();
    }
    @ParameterizedTest @ValueSource(strings={"NULL","OTHER","chat_api","CHAT_API "})
    void unknownAndCaseVariantSourcesArePreserved(String source) {
        var run=start("manual","原文");expire(run.execution().getId(),source.equals("NULL")?null:source);
        assertThat(recovery.recoverSelected(List.of(candidate(run.execution().getId())))).isZero();
        assertThat(executionMapper.findOwned(merchant,user,conversation,run.execution().getId()).getStatus()).isEqualTo("RUNNING");
    }
    @Test void unexpiredAndTerminalExecutionsAreNotRecovered() {
        var run=start("active","原文");assertThat(recovery.recoverSelected(List.of(candidate(run.execution().getId())))).isZero();
        finishFailed(run.execution().getId());assertThat(recovery.recoverSelected(List.of(candidate(run.execution().getId())))).isZero();
    }
    @Test void concurrentRecoverersOnlyCommitOneTransition() throws Exception {
        var run=start("concurrent","原文");expire(run.execution().getId(),"CHAT_API");var gate=new CountDownLatch(1);var pool=resources.pool(2);
        try{Callable<Integer> action=()->{gate.await();return recovery.recoverSelected(List.of(candidate(run.execution().getId())));};
            var a=pool.submit(action);var b=pool.submit(action);gate.countDown();assertThat(a.get(15,TimeUnit.SECONDS)+b.get(15,TimeUnit.SECONDS)).isEqualTo(1);
        }finally{resources.stopWorkers();}
    }

    @ParameterizedTest @ValueSource(strings={"SUCCEEDED","PARTIAL","FAILED","INTERRUPTED"})
    void expiredTerminalRowsAreNotCandidatesOrModified(String status) {
        var run=start("terminal","原文");long id=run.execution().getId();expire(id,"CHAT_API");
        jdbc.update("UPDATE agent_execution SET status=?,finished_at=? WHERE id=? AND merchant_id=?",status,utc(clock.instant()),id,merchant);
        var before=jdbc.queryForMap("SELECT * FROM agent_execution WHERE id=? AND merchant_id=?",id,merchant);
        assertThat(executionMapper.expired(100,executionMapper.findOwned(merchant,user,conversation,id).getDeadlineAt(),id-1,clock.instant()))
                .extracting(AgentExecutionMapper.Candidate::id).doesNotContain(id);
        assertThat(recovery.recoverSelected(List.of(candidate(id)))).isZero();
        assertThat(jdbc.queryForMap("SELECT * FROM agent_execution WHERE id=? AND merchant_id=?",id,merchant)).isEqualTo(before);
    }

    @Test void historicalNullIsExcludedFromScanAndStillCauses409WithoutAnyRowChange() {
        var now=clock.instant();
        long id=insert("INSERT INTO agent_execution (merchant_id,user_id,conversation_id,client_request_id,request_id,status,started_at,deadline_at) VALUES (?,?,?,?,?,'RUNNING',?,?)",
                merchant,user,conversation,"history",UUID.randomUUID().toString(),utc(now.minusSeconds(300)),utc(now.minusSeconds(1)));
        var before=jdbc.queryForMap("SELECT * FROM agent_execution WHERE id=? AND merchant_id=?",id,merchant);
        assertThat(before.get("execution_source")).isNull();
        assertThat(executionMapper.expired(100,now.minusSeconds(1),id-1,clock.instant()))
                .extracting(AgentExecutionMapper.Candidate::id).doesNotContain(id);
        assertThat(recovery.recoverSelected(List.of(candidate(id)))).isZero();
        expect(()->start("after-history","新请求"),ErrorCode.CONVERSATION_BUSY);
        assertThat(ErrorCode.CONVERSATION_BUSY.getStatus().value()).isEqualTo(409);
        assertThat(jdbc.queryForMap("SELECT * FROM agent_execution WHERE id=? AND merchant_id=?",id,merchant)).isEqualTo(before);
    }

    @ParameterizedTest @ValueSource(strings={"STATUS","DEADLINE","SOURCE"})
    void lockWaitUsesCommittedRowInsteadOfStaleCandidate(String change) throws Exception {
        var run=start("lock-wait","原文");long id=run.execution().getId();expire(id,"CHAT_API");
        var stale=candidate(id);var enteringLock=new CountDownLatch(1);var pool=resources.pool(1);
        var mapper=mock(AgentExecutionMapper.class,delegatesTo(executionMapper));
        doAnswer(call->{enteringLock.countDown();return executionMapper.lockOwned(merchant,user,conversation,id);})
                .when(mapper).lockOwned(merchant,user,conversation,id);
        var recovering=new AgentExecutionService(conversations,mapper,messageMapper,authentication,grants,clock,json,manager);
        try {
            Future<Boolean> result=new TransactionTemplate(manager).execute(tx->{
                jdbc.queryForObject("SELECT id FROM agent_execution WHERE id=? AND merchant_id=? FOR UPDATE",Long.class,id,merchant);
                Future<Boolean> waiting=pool.submit(()->recovering.recoverOne(stale));
                try {
                    assertThat(enteringLock.await(2,TimeUnit.SECONDS)).isTrue();
                    assertThatThrownBy(()->waiting.get(200,TimeUnit.MILLISECONDS)).isInstanceOf(TimeoutException.class);
                } catch(InterruptedException e) {Thread.currentThread().interrupt();throw new AssertionError(e);}
                if(change.equals("STATUS"))jdbc.update("UPDATE agent_execution SET status='SUCCEEDED',finished_at=? WHERE id=? AND merchant_id=?",utc(clock.instant()),id,merchant);
                else if(change.equals("DEADLINE"))jdbc.update("UPDATE agent_execution SET deadline_at=? WHERE id=? AND merchant_id=?",utc(clock.instant().plusSeconds(180)),id,merchant);
                else jdbc.update("UPDATE agent_execution SET execution_source=NULL WHERE id=? AND merchant_id=?",id,merchant);
                return waiting;
            });
            assertThat(result.get(10,TimeUnit.SECONDS)).isFalse();
            verify(mapper,never()).interrupt(any(),any(),any(),any(),any());
            var row=executionMapper.findOwned(merchant,user,conversation,id);
            assertThat(row.getStatus()).isEqualTo(change.equals("STATUS")?"SUCCEEDED":"RUNNING");
            assertThat(row.getErrorCode()).isNull();
            if(change.equals("DEADLINE"))assertThat(row.getDeadlineAt()).isAfter(clock.instant());
            if(change.equals("SOURCE"))assertThat(row.getExecutionSource()).isNull();
        } finally {resources.stopWorkers();}
    }

    @Test void failedConversationTouchRollsBackTheActualRecoveryRow() {
        var run=start("rollback","原文");long id=run.execution().getId();expire(id,"CHAT_API");
        var before=jdbc.queryForMap("SELECT * FROM agent_execution WHERE id=? AND merchant_id=?",id,merchant);
        var mapper=mock(ConversationMapper.class,delegatesTo(conversations));
        doReturn(0).when(mapper).touchOwned(eq(merchant),eq(user),eq(conversation),any());
        var recovering=new AgentExecutionService(mapper,executionMapper,messageMapper,authentication,grants,clock,json,manager);
        expect(()->recovering.recoverOne(candidate(id)),ErrorCode.INTERNAL_ERROR);
        assertThat(jdbc.queryForMap("SELECT * FROM agent_execution WHERE id=? AND merchant_id=?",id,merchant)).isEqualTo(before);
        assertThat(messageMapper.findRole(merchant,conversation,id,"ASSISTANT")).isNull();
    }

    @ParameterizedTest @ValueSource(strings={"FINISH_FIRST","RECOVERY_FIRST","BOUNDARY"})
    void finishAndRecoverySerializeAtConversationLock(String scenario) throws Exception {
        var run=start("finish-recovery","原文");long id=run.execution().getId();
        var deadline=clock.instant().plusSeconds(60);
        jdbc.update("UPDATE agent_execution SET deadline_at=? WHERE id=? AND merchant_id=?",utc(deadline),id,merchant);
        var time=new AtomicReference<>(scenario.equals("RECOVERY_FIRST")?deadline:deadline.minusMillis(1));
        var controlled=mock(Clock.class);when(controlled.instant()).thenAnswer(call->time.get());
        var leaderLocked=new CountDownLatch(1);var followerEntering=new CountDownLatch(1);
        var leaderConversations=mock(ConversationMapper.class,delegatesTo(conversations));
        doAnswer(call->{
            var row=conversations.lockOwned(merchant,user,conversation);leaderLocked.countDown();
            assertThat(followerEntering.await(2,TimeUnit.SECONDS)).isTrue();
            if(scenario.equals("BOUNDARY"))time.set(deadline);
            return row;
        }).when(leaderConversations).lockOwned(merchant,user,conversation);
        var followerConversations=mock(ConversationMapper.class,delegatesTo(conversations));
        doAnswer(call->{followerEntering.countDown();return conversations.lockOwned(merchant,user,conversation);})
                .when(followerConversations).lockOwned(merchant,user,conversation);
        var tracked=mock(AgentExecutionMapper.class,delegatesTo(executionMapper));
        var leader=new AgentExecutionService(leaderConversations,tracked,messageMapper,authentication,grants,controlled,json,manager);
        var follower=new AgentExecutionService(followerConversations,tracked,messageMapper,authentication,grants,controlled,json,manager);
        var command=new FinishExecutionCommand(conversation,id,"SUCCEEDED","答复","COMPLETE",null,null,null,"[]","[]",null,null,null);
        var pool=resources.pool(2);
        try {
            boolean recoveryFirst=scenario.equals("RECOVERY_FIRST");
            var first=pool.submit(()->recoveryFirst?leader.recoverOne(candidate(id)):leader.finish(identity,command));
            assertThat(leaderLocked.await(2,TimeUnit.SECONDS)).isTrue();
            var second=pool.submit(()->recoveryFirst?follower.finish(identity,command):follower.recoverOne(candidate(id)));
            var a=first.get(10,TimeUnit.SECONDS);var b=second.get(10,TimeUnit.SECONDS);
            if(recoveryFirst) {
                assertThat(a).isEqualTo(true);
                var lateFinish = (AgentExecutionService.FinishResult) b;
                assertThat(lateFinish.execution().getStatus()).isEqualTo("INTERRUPTED");
                assertThat(lateFinish.committedAnswer()).isNull();
            } else assertThat(b).isEqualTo(false);
            boolean success=scenario.equals("FINISH_FIRST");
            var row=executionMapper.findOwned(merchant,user,conversation,id);
            assertThat(row.getStatus()).isEqualTo(success?"SUCCEEDED":"INTERRUPTED");
            assertThat(row.getFinishedAt()).isEqualTo(success?deadline.minusMillis(1):deadline);
            assertThat(jdbc.queryForList("SELECT seq_no FROM chat_message WHERE merchant_id=? AND conversation_id=? ORDER BY seq_no",Long.class,merchant,conversation))
                    .containsExactlyElementsOf(success?List.of(1L,2L):List.of(1L));
            assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM chat_message WHERE execution_id=? AND role='ASSISTANT'",Long.class,id)).isEqualTo(success?1L:0L);
            assertThat(jdbc.queryForObject("SELECT next_message_seq FROM conversation WHERE id=? AND merchant_id=?",Long.class,conversation,merchant)).isEqualTo(success?3L:2L);
            assertThat(jdbc.queryForObject("SELECT updated_at FROM conversation WHERE id=? AND merchant_id=?",java.time.LocalDateTime.class,conversation,merchant)).isEqualTo(utc(row.getFinishedAt()));
            verify(tracked,times(success?1:0)).finish(any());
            verify(tracked,times(success?0:1)).interrupt(any(),any(),any(),any(),any());
        } finally {resources.stopWorkers();}
    }
}
