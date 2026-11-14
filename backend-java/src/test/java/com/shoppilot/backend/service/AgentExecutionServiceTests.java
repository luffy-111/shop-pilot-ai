package com.shoppilot.backend.service;

import com.shoppilot.backend.common.auth.*;
import com.shoppilot.backend.common.exception.*;
import com.shoppilot.backend.dto.*;
import com.shoppilot.backend.entity.*;
import com.shoppilot.backend.mapper.*;
import com.shoppilot.backend.vo.UserView;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.junit.jupiter.params.provider.MethodSource;
import org.junit.jupiter.params.provider.Arguments;
import org.springframework.dao.DataAccessResourceFailureException;
import org.springframework.transaction.*;
import org.springframework.transaction.support.SimpleTransactionStatus;
import tools.jackson.databind.json.JsonMapper;

import java.time.*;
import java.util.List;

import static org.assertj.core.api.Assertions.*;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

class AgentExecutionServiceTests {
    static final Instant NOW = Instant.parse("2026-11-09T02:00:05.123Z");
    final ConversationMapper conversations = mock(ConversationMapper.class);
    final AgentExecutionMapper executions = mock(AgentExecutionMapper.class);
    final ChatMessageMapper messages = mock(ChatMessageMapper.class);
    final LoginAuthenticationService auth = mock(LoginAuthenticationService.class);
    final ExecutionGrantService grants = mock(ExecutionGrantService.class);
    final PlatformTransactionManager manager = mock(PlatformTransactionManager.class);
    final Clock clock = Clock.fixed(NOW, ZoneOffset.UTC);
    final AgentExecutionService service = new AgentExecutionService(conversations,executions,messages,auth,grants,clock,JsonMapper.builder().build(),manager);
    final ExecutionIdentity identity = identity();
    Conversation conversation;

    @BeforeEach void setup() {
        when(manager.getTransaction(any())).thenAnswer(c -> {
            TransactionDefinition d=c.getArgument(0); assertThat(d.isReadOnly()).isFalse();
            assertThat(d.getPropagationBehavior()).isEqualTo(TransactionDefinition.PROPAGATION_REQUIRES_NEW);
            assertThat(d.getIsolationLevel()).isEqualTo(TransactionDefinition.ISOLATION_REPEATABLE_READ);
            assertThat(d.getTimeout()).isEqualTo(5); return new SimpleTransactionStatus();
        });
        when(auth.authenticateSession(identity.session())).thenReturn(principal());
        conversation=new Conversation(); conversation.setId(701L); conversation.setNextMessageSeq(1L);
        when(conversations.lockOwned(1L,101L,701L)).thenReturn(conversation);
        when(conversations.advanceSequence(anyLong(),anyLong(),anyLong(),anyLong(),any())).thenReturn(1);
        when(conversations.touchOwned(anyLong(),anyLong(),anyLong(),any())).thenReturn(1);
        when(executions.insert(any())).thenAnswer(c -> { ((AgentExecution)c.getArgument(0)).setId(801L); return 1; });
        when(executions.finish(any())).thenReturn(1);
        when(executions.failGrant(any())).thenReturn(1);
        when(executions.interrupt(anyLong(),anyLong(),anyLong(),anyLong(),any())).thenReturn(1);
        when(executions.running(anyLong(),anyLong(),anyLong())).thenReturn(List.of());
        when(messages.insert(any())).thenReturn(1);
        when(grants.issue(eq(identity),any())).thenReturn(new ExecutionGrantService.IssuedGrant("test",801L));
        when(grants.revokeBestEffort(any())).thenReturn(true);
    }
    @Test void atomicallyCreatesUserAndDeadlineBeforeIssuingGrant() {
        var result=service.start(identity,new StartExecutionCommand(701L,"Key:a","  问题😀  "));
        var row=result.execution(); assertThat(row.getExecutionSource()).isEqualTo("CHAT_API");
        assertThat(row.getStartedAt()).isEqualTo(NOW); assertThat(row.getDeadlineAt()).isEqualTo(NOW.plusSeconds(180));
        assertThat(row.getRequestId()).matches("[0-9a-f-]{36}");
        var order=inOrder(conversations,executions,messages,manager,grants);
        order.verify(conversations).lockOwned(1L,101L,701L); order.verify(executions).findClient(1L,101L,701L,"Key:a");
        order.verify(executions).running(1L,101L,701L); order.verify(executions).insert(any());
        order.verify(messages).insert(argThat(m -> m.role().equals("USER") && m.status().equals("COMPLETE") && m.sourcesJson()==null && m.seqNo()==1 && m.content().equals("  问题😀  ")));
        order.verify(conversations).advanceSequence(1L,101L,701L,2L,NOW); order.verify(manager).commit(any()); order.verify(grants).issue(eq(identity),any());
    }
    @ParameterizedTest @ValueSource(strings={"oversize","high-surrogate","low-surrogate"})
    void rejectsInvalidQuestionBeforeAuthenticationTransactionOrWrites(String kind) {
        String text=switch(kind){case "oversize"->"x".repeat(16385);case "high-surrogate"->"a\uD800";default->"\uDC00a";};
        expect(()->service.start(identity,new StartExecutionCommand(701L,"new",text)),ErrorCode.PARAM_INVALID);
        verifyNoInteractions(auth,manager,conversations,executions,messages,grants);
    }
    @ParameterizedTest @ValueSource(strings={"same","case","space","unicode"})
    void comparesOriginalUserTextAndNeverReissuesGrant(String kind) {
        var row=row(); row.setExecutionSource(null); when(executions.findClient(anyLong(),anyLong(),anyLong(),anyString())).thenReturn(row);
        when(executions.lockOwned(1L,101L,701L,801L)).thenReturn(row);
        when(messages.findRole(1L,701L,801L,"USER")).thenReturn(new ChatMessage(1L,1L,701L,801L,1L,"USER","Aé ","COMPLETE",null,NOW,NOW));
        String text=switch(kind){case "same"->"Aé ";case "case"->"aé ";case "space"->"Aé";default->"Ae\u0301 ";};
        expect(() -> service.start(identity,new StartExecutionCommand(701L,"key",text)),kind.equals("same")?ErrorCode.EXECUTION_ALREADY_EXISTS:ErrorCode.REQUEST_CONTENT_CONFLICT);
        verify(manager).commit(any()); verifyNoInteractions(grants); verify(messages,never()).insert(any());
    }
    @Test void nullSourceRunningRemainsBusyAndIsNeverRecovered() {
        var old=row();old.setExecutionSource(null);old.setDeadlineAt(NOW.minusSeconds(1));when(executions.running(1L,101L,701L)).thenReturn(List.of(old));
        when(executions.lockOwned(1L,101L,701L,801L)).thenReturn(old);
        expect(() -> service.start(identity,new StartExecutionCommand(701L,"new","x")),ErrorCode.CONVERSATION_BUSY);
        verify(executions,never()).interrupt(any(),any(),any(),any(),any());verify(executions,never()).insert(any());
    }
    @Test void recoveryCommitsEvenWhenAnotherHistoricalRunCauses409() {
        var expired=row();expired.setDeadlineAt(NOW);var old=row();old.setId(802L);old.setExecutionSource(null);
        when(executions.running(1L,101L,701L)).thenReturn(List.of(expired,old));
        when(executions.lockOwned(1L,101L,701L,801L)).thenReturn(expired);
        when(executions.lockOwned(1L,101L,701L,802L)).thenReturn(old);
        expect(() -> service.start(identity,new StartExecutionCommand(701L,"new","x")),ErrorCode.CONVERSATION_BUSY);
        var order=inOrder(executions,manager,grants);order.verify(executions).interrupt(1L,101L,701L,801L,NOW);order.verify(manager).commit(any());order.verify(grants).revokeBestEffort(expired);
        verify(manager,never()).rollback(any());
    }
    @Test void rollbackAndUnknownCommitNeverIssueGrant() {
        when(messages.insert(any())).thenThrow(new DataAccessResourceFailureException("测试失败"));
        expect(() -> service.start(identity,new StartExecutionCommand(701L,"key","x")),ErrorCode.DATA_SERVICE_UNAVAILABLE);
        verify(manager).rollback(any());verifyNoInteractions(grants);
        reset(messages,manager);when(manager.getTransaction(any())).thenReturn(new SimpleTransactionStatus());when(messages.insert(any())).thenReturn(1);
        doThrow(new TransactionSystemException("提交未确认")).when(manager).commit(any());
        expect(() -> service.start(identity,new StartExecutionCommand(701L,"key","x")),ErrorCode.DATA_SERVICE_UNAVAILABLE);verifyNoInteractions(grants);
    }
    @Test void grantFailurePreservesUserAndCompensatesInAnotherTransaction() {
        var stored=row();when(executions.lockOwned(1L,101L,701L,801L)).thenReturn(stored);
        when(grants.issue(any(),any())).thenThrow(new BusinessException(ErrorCode.AUTH_STATE_UNAVAILABLE));
        expect(() -> service.start(identity,new StartExecutionCommand(701L,"key","x")),ErrorCode.AUTH_STATE_UNAVAILABLE);
        verify(messages,times(1)).insert(any());verify(manager,times(2)).commit(any());
        verify(executions).failGrant(stored);verify(executions,never()).finish(any());
        assertThat(stored.getStatus()).isEqualTo("FAILED");assertThat(stored.getErrorCode()).isEqualTo("AUTH_STATE_UNAVAILABLE");
    }
    @Test void executionInsertFailureRollsBackWithoutWritingUserOrIssuingGrant() {
        doThrow(new DataAccessResourceFailureException("模拟执行写入失败")).when(executions).insert(any());
        expect(()->service.start(identity,new StartExecutionCommand(701L,"key","x")),ErrorCode.DATA_SERVICE_UNAVAILABLE);
        verify(manager).rollback(any());verify(messages,never()).insert(any());verifyNoInteractions(grants);
    }
    @Test void failedGrantCompensationKeepsLocationWithoutClaimingDatabaseStatus() {
        when(grants.issue(any(),any())).thenThrow(new BusinessException(ErrorCode.AUTH_STATE_UNAVAILABLE));
        when(executions.lockOwned(1L,101L,701L,801L)).thenThrow(new DataAccessResourceFailureException("模拟补偿失败"));
        assertThatThrownBy(()->service.start(identity,new StartExecutionCommand(701L,"key","x")))
                .isInstanceOfSatisfying(BusinessException.class,e->{
                    assertThat(e.getErrorCode()).isEqualTo(ErrorCode.AUTH_STATE_UNAVAILABLE);
                    assertThat(e.getData()).isEqualTo(java.util.Map.of("execution_id","801","status_url","/api/v1/agent-executions/801"));
                });
        verify(messages,times(1)).insert(any());verify(executions,times(1)).insert(any());
        verify(manager).commit(any());verify(manager).rollback(any());
    }
    @Test void assistantInsertFailureRollsBackAndDoesNotRevokeBeforeCommit() {
        when(executions.lockOwned(1L,101L,701L,801L)).thenReturn(row());
        when(messages.insert(any())).thenThrow(new DataAccessResourceFailureException("模拟回复写入失败"));
        expect(()->service.finish(identity,finish("SUCCEEDED","答复","COMPLETE",null)),ErrorCode.DATA_SERVICE_UNAVAILABLE);
        verify(manager).rollback(any());verify(executions,never()).finish(any());verifyNoInteractions(grants);
    }
    @Test void unknownFinishCommitDoesNotClaimSuccessOrReinsertAssistant() {
        when(executions.lockOwned(1L,101L,701L,801L)).thenReturn(row());
        doThrow(new TransactionSystemException("模拟提交结果未知")).when(manager).commit(any());
        expect(()->service.finish(identity,finish("SUCCEEDED","答复","COMPLETE",null)),ErrorCode.DATA_SERVICE_UNAVAILABLE);
        verify(messages,times(1)).insert(any());verifyNoInteractions(grants);
    }
    @Test void rejectsMissingOwnershipAndSequenceOverflow() {
        when(conversations.lockOwned(1L,101L,701L)).thenReturn(null);
        expect(() -> service.start(identity,new StartExecutionCommand(701L,"key","x")),ErrorCode.RESOURCE_NOT_FOUND);
        when(conversations.lockOwned(1L,101L,701L)).thenReturn(conversation);conversation.setNextMessageSeq(Long.MAX_VALUE);
        expect(() -> service.start(identity,new StartExecutionCommand(701L,"key","x")),ErrorCode.INTERNAL_ERROR);verify(messages,never()).insert(any());
    }
    @Test void savesAssistantAndTerminalBeforeRevocationAndNeverDowngradesForRedis() {
        var row=row();when(executions.lockOwned(1L,101L,701L,801L)).thenReturn(row);when(grants.revokeBestEffort(any())).thenReturn(false);
        var result=service.finish(identity,finish("SUCCEEDED","答复","COMPLETE",null));
        assertThat(result.execution().getStatus()).isEqualTo("SUCCEEDED");assertThat(result.grantRevoked()).isFalse();assertThat(row.getDurationMs()).isEqualTo(5000L);
        var order=inOrder(conversations,executions,messages,manager,grants);order.verify(conversations).lockOwned(1L,101L,701L);
        order.verify(executions).lockOwned(1L,101L,701L,801L);order.verify(messages).insert(argThat(m -> m.role().equals("ASSISTANT") && m.seqNo()==1));
        order.verify(conversations).advanceSequence(1L,101L,701L,2L,NOW);order.verify(executions).finish(row);order.verify(manager).commit(any());order.verify(grants).revokeBestEffort(row);
        service.finish(identity,finish("FAILED",null,null,"MODEL_CALL_FAILED"));verify(messages,times(1)).insert(any());assertThat(row.getStatus()).isEqualTo("SUCCEEDED");
    }
    @Test void expiredExecutionWinsAgainstLateSuccessWithoutInventingReply() {
        var row=row();row.setDeadlineAt(NOW);when(executions.lockOwned(1L,101L,701L,801L)).thenReturn(row);
        service.finish(identity,finish("SUCCEEDED","迟到","COMPLETE",null));
        assertThat(row.getStatus()).isEqualTo("INTERRUPTED");assertThat(row.getDurationMs()).isNull();verify(messages,never()).insert(any());
    }
    @ParameterizedTest @ValueSource(strings={"NULL","chat_api","OTHER","SUCCEEDED","FUTURE"})
    void recoveryRechecksSourceStatusAndDeadlineAfterLock(String variant) {
        var row=row();row.setDeadlineAt(NOW.minusSeconds(1));
        if(variant.equals("NULL"))row.setExecutionSource(null);else if(variant.equals("SUCCEEDED"))row.setStatus("SUCCEEDED");else if(variant.equals("FUTURE"))row.setDeadlineAt(NOW.plusMillis(1));else row.setExecutionSource(variant);
        when(executions.lockOwned(1L,101L,701L,801L)).thenReturn(row);
        assertThat(service.recoverOne(new AgentExecutionMapper.Candidate(801L,1L,101L,701L,NOW))).isFalse();verify(executions,never()).interrupt(any(),any(),any(),any(),any());
    }
    @Test void recoveryIsIdempotentAndLocksInTheSameOrder() {
        var row=row();row.setDeadlineAt(NOW);when(executions.lockOwned(1L,101L,701L,801L)).thenReturn(row);
        var candidate=new AgentExecutionMapper.Candidate(801L,1L,101L,701L,NOW);
        assertThat(service.recoverOne(candidate)).isTrue();assertThat(service.recoverOne(candidate)).isFalse();
        var order=inOrder(conversations,executions);order.verify(conversations).lockOwned(1L,101L,701L);order.verify(executions).lockOwned(1L,101L,701L,801L);
        verify(executions,times(1)).interrupt(1L,101L,701L,801L,NOW);
    }
    @Test void recoveryReadsClockAfterLockAndCommitsBeforeRevokingGrant() {
        var movingClock=mock(Clock.class);
        var recovering=new AgentExecutionService(conversations,executions,messages,auth,grants,movingClock,JsonMapper.builder().build(),manager);
        var row=row();row.setDeadlineAt(NOW.plusSeconds(1));
        when(executions.lockOwned(1L,101L,701L,801L)).thenAnswer(call->{
            when(movingClock.instant()).thenReturn(NOW.plusSeconds(2));return row;
        });
        assertThat(recovering.recoverOne(new AgentExecutionMapper.Candidate(801L,1L,101L,701L,NOW.minusSeconds(1)))).isTrue();
        var order=inOrder(manager,conversations,executions,movingClock,grants);
        order.verify(manager).getTransaction(any());order.verify(conversations).lockOwned(1L,101L,701L);
        order.verify(executions).lockOwned(1L,101L,701L,801L);order.verify(movingClock).instant();
        order.verify(executions).interrupt(1L,101L,701L,801L,NOW.plusSeconds(2));
        order.verify(conversations).touchOwned(1L,101L,701L,NOW.plusSeconds(2));
        order.verify(manager).commit(any());order.verify(grants).revokeBestEffort(row);
    }
    @Test void recoveryRollsBackWhenConversationTouchFailsAndDoesNotRevokeGrant() {
        var row=row();row.setDeadlineAt(NOW);when(executions.lockOwned(1L,101L,701L,801L)).thenReturn(row);
        when(conversations.touchOwned(1L,101L,701L,NOW)).thenReturn(0);
        expect(()->service.recoverOne(new AgentExecutionMapper.Candidate(801L,1L,101L,701L,NOW)),ErrorCode.INTERNAL_ERROR);
        verify(executions).interrupt(1L,101L,701L,801L,NOW);verify(manager).rollback(any());
        verify(manager,never()).commit(any());verifyNoInteractions(grants);
    }
    @Test void startEstablishesSnapshotOnlyAfterConversationLockAndLocksExistingId() {
        var stored=row();stored.setExecutionSource(null);
        when(executions.findClient(1L,101L,701L,"key")).thenReturn(stored);
        when(executions.lockOwned(1L,101L,701L,801L)).thenReturn(stored);
        when(messages.findRole(1L,701L,801L,"USER")).thenReturn(new ChatMessage(1L,1L,701L,801L,1L,"USER","x","COMPLETE",null,NOW,NOW));
        expect(()->service.start(identity,new StartExecutionCommand(701L,"key","x")),ErrorCode.EXECUTION_ALREADY_EXISTS);
        var order=inOrder(auth,manager,conversations,executions,messages);
        order.verify(auth).authenticateSession(identity.session());order.verify(manager).getTransaction(any());
        order.verify(conversations).lockOwned(1L,101L,701L);order.verify(executions).findClient(1L,101L,701L,"key");
        order.verify(executions).lockOwned(1L,101L,701L,801L);order.verify(messages).findRole(1L,701L,801L,"USER");
        order.verify(manager).commit(any());verify(executions,never()).insert(any());
    }
    @ParameterizedTest @ValueSource(strings={"SUCCEEDED","PARTIAL","FAILED","INTERRUPTED"})
    void acceptsTerminalBeforeDeadlineAndNeverOverwritesIt(String status) {
        var stored=row();stored.setDeadlineAt(NOW.plusMillis(1));when(executions.lockOwned(1L,101L,701L,801L)).thenReturn(stored);
        boolean text=status.equals("SUCCEEDED")||status.equals("PARTIAL");
        var command=finish(status,text?"答复":null,text?"COMPLETE":null,status.equals("SUCCEEDED")?null:"MODEL_CALL_FAILED");
        assertThat(service.finish(identity,command).execution().getStatus()).isEqualTo(status);
        assertThat(stored.getFinishedAt()).isEqualTo(NOW);assertThat(stored.getDurationMs()).isEqualTo(5000L);
        service.finish(identity,finish("SUCCEEDED","迟到覆盖","COMPLETE",null));
        assertThat(stored.getStatus()).isEqualTo(status);verify(executions,times(1)).finish(any());
        verify(messages,times(text?1:0)).insert(any());
    }
    @ParameterizedTest @ValueSource(longs={0,1})
    void secondClockCheckAtOrAfterDeadlineInterruptsWithoutAssistant(long delay) {
        var moving=mock(Clock.class);var deadline=NOW.plusMillis(1);when(moving.instant()).thenReturn(NOW,deadline.plusMillis(delay));
        var stored=row();stored.setDeadlineAt(deadline);when(executions.lockOwned(1L,101L,701L,801L)).thenReturn(stored);
        var recovering=new AgentExecutionService(conversations,executions,messages,auth,grants,moving,JsonMapper.builder().build(),manager);
        var result=recovering.finish(identity,finish("SUCCEEDED","答复","COMPLETE",null));
        assertThat(result.execution().getStatus()).isEqualTo("INTERRUPTED");assertThat(stored.getFinishedAt()).isEqualTo(deadline.plusMillis(delay));
        verify(executions).interrupt(1L,101L,701L,801L,deadline.plusMillis(delay));
        verify(messages,never()).insert(any());verify(executions,never()).finish(any());verify(manager).commit(any());
    }
    @ParameterizedTest @ValueSource(longs={0,1})
    void firstClockCheckAtOrAfterDeadlineInterrupts(long delay) {
        var stored=row();stored.setDeadlineAt(NOW.minusMillis(delay));when(executions.lockOwned(1L,101L,701L,801L)).thenReturn(stored);
        assertThat(service.finish(identity,finish("SUCCEEDED","答复","COMPLETE",null)).execution().getStatus()).isEqualTo("INTERRUPTED");
        verify(messages,never()).insert(any());verify(executions,never()).finish(any());
    }
    @Test void sourceLookupCanCrossDeadlineAndMustBeRecheckedAfterQuery() {
        var time=new java.util.concurrent.atomic.AtomicReference<>(NOW);var moving=mock(Clock.class);when(moving.instant()).thenAnswer(call->time.get());
        var stored=row();stored.setDeadlineAt(NOW.plusMillis(1));when(executions.lockOwned(1L,101L,701L,801L)).thenReturn(stored);
        when(messages.readyDocuments(1L,List.of(9L))).thenAnswer(call->{time.set(stored.getDeadlineAt());return List.of(new ChatMessageMapper.ReadyDocument(9L,"说明.pdf"));});
        var command=new FinishExecutionCommand(701L,801L,"SUCCEEDED","答复","COMPLETE",
                "[{\"document_id\":\"9\",\"chunk_id\":\"c\",\"original_filename\":\"说明.pdf\",\"page\":null,\"heading\":null}]",null,null,"[]","[]",null,null,null);
        var recovering=new AgentExecutionService(conversations,executions,messages,auth,grants,moving,JsonMapper.builder().build(),manager);
        assertThat(recovering.finish(identity,command).execution().getStatus()).isEqualTo("INTERRUPTED");
        var order=inOrder(messages,executions);order.verify(messages).readyDocuments(1L,List.of(9L));
        order.verify(executions).interrupt(1L,101L,701L,801L,stored.getDeadlineAt());
        verify(messages,never()).insert(any());verify(executions,never()).finish(any());
    }
    @Test void conditionalUpdateFailureRollsBackAssistantAndSequenceWithoutRevoking() {
        when(executions.lockOwned(1L,101L,701L,801L)).thenReturn(row());when(executions.finish(any())).thenReturn(0);
        expect(()->service.finish(identity,finish("SUCCEEDED","答复","COMPLETE",null)),ErrorCode.INTERNAL_ERROR);
        verify(messages).insert(any());verify(conversations).advanceSequence(1L,101L,701L,2L,NOW);
        verify(manager).rollback(any());verify(manager,never()).commit(any());verifyNoInteractions(grants);
    }
    @ParameterizedTest @ValueSource(longs={-1,0,1})
    void finalJavaAcceptanceIsAfterMessageAndSequenceWrites(long offset) {
        var time=new java.util.concurrent.atomic.AtomicReference<>(NOW);var moving=mock(Clock.class);
        when(moving.instant()).thenAnswer(call->time.get());
        var row=row();var deadline=NOW.plusMillis(10);row.setDeadlineAt(deadline);
        when(executions.lockOwned(1L,101L,701L,801L)).thenReturn(row);
        when(conversations.advanceSequence(1L,101L,701L,2L,NOW)).thenAnswer(call->{time.set(deadline.plusMillis(offset));return 1;});
        var finishing=new AgentExecutionService(conversations,executions,messages,auth,grants,moving,JsonMapper.builder().build(),manager);
        if(offset<0) {
            assertThat(finishing.finish(identity,finish("SUCCEEDED","答复","COMPLETE",null)).execution().getStatus()).isEqualTo("SUCCEEDED");
            assertThat(row.getFinishedAt()).isEqualTo(deadline.minusMillis(1));assertThat(row.getDurationMs()).isEqualTo(5009L);
            var order=inOrder(conversations,moving,executions);
            order.verify(conversations).advanceSequence(1L,101L,701L,2L,NOW);order.verify(moving).instant();
            order.verify(executions).finish(argThat(e->e.getFinishedAt().equals(deadline.minusMillis(1))));
            verify(manager).commit(any());
        } else {
            expect(()->finishing.finish(identity,finish("SUCCEEDED","答复","COMPLETE",null)),ErrorCode.AGENT_TIMEOUT);
            verify(manager).rollback(any());verify(manager,never()).commit(any());verify(executions,never()).finish(any());verifyNoInteractions(grants);
            assertThat(row.getStatus()).isEqualTo("RUNNING");assertThat(row.getFinishedAt()).isNull();
        }
        verify(messages).insert(any());verify(conversations).advanceSequence(1L,101L,701L,2L,NOW);
    }
    @ParameterizedTest @MethodSource("emptyToolFinishes")
    void f3AllowsEmptyFactsWithoutChangingTerminalOrUnknownUsage(String status, String tools) {
        var stored=row();when(executions.lockOwned(1L,101L,701L,801L)).thenReturn(stored);
        var command=factsCommand(status,tools,null);
        var result=service.finish(identity,command);
        assertThat(result.execution().getStatus()).isEqualTo(status);
        assertThat(stored.getToolCalls()).isEqualTo(tools==null?null:"[]");assertThat(stored.getResolvedContext()).isNull();
        assertThat(stored.getPromptTokens()).isNull();assertThat(stored.getCompletionTokens()).isNull();
        verify(manager).commit(any());verify(conversations).advanceSequence(1L,101L,701L,2L,NOW);
        service.finish(identity,finish("SUCCEEDED","不能覆盖","COMPLETE",null));
        assertThat(stored.getStatus()).isEqualTo(status);verify(executions,times(1)).finish(any());verify(messages,times(1)).insert(any());
    }
    static java.util.stream.Stream<Arguments> emptyToolFinishes() {
        return java.util.stream.Stream.of("SUCCEEDED","PARTIAL","FAILED","INTERRUPTED")
                .flatMap(status->java.util.stream.Stream.of(Arguments.of(status,(String)null),Arguments.of(status," [ \n ] ")));
    }
    @ParameterizedTest @ValueSource(strings={"TOOL_ONLY","ALIGNED","RANGE_MISMATCH","BASIS_MISMATCH","CONTEXT_ONLY","FAILED_ADOPTED","MULTIPLE_CALLS"})
    void f3RejectsStructurallyValidSelfReportsBeforeAnyWrite(String scenario) {
        String tools="["+f3RefundTool("a")+"]",context=f3Context();
        if(scenario.equals("TOOL_ONLY"))context=null;
        if(scenario.equals("RANGE_MISMATCH"))context=context.replace("2026-11-01", "2026-11-02");
        if(scenario.equals("BASIS_MISMATCH"))context=context.replace("\"refund_basis\":\"SUCCEEDED_AT\"", "\"sales_basis\":\"PAID_AT_GROSS\"");
        if(scenario.equals("CONTEXT_ONLY"))tools="[]";
        if(scenario.equals("FAILED_ADOPTED")) {
            var node=JsonMapper.builder().build().readTree(f3RefundTool("a"));
            var object=(tools.jackson.databind.node.ObjectNode)node;
            object.put("status","FAILED");object.putNull("result");object.put("error_code","TOOL_CALL_FAILED");tools="["+object+"]";
        }
        if(scenario.equals("MULTIPLE_CALLS"))tools="["+f3RefundTool("a")+","+f3RefundTool("b").replace("2026-11-01","2026-11-02")+"]";
        var command=factsCommand("SUCCEEDED",tools,context);
        // 先证明结构校验通过，再验证服务拒绝；不能把结构错误算作可信来源验证。
        assertThat(command.validate(JsonMapper.builder().build(),clock)).isNotNull();
        expect(()->service.finish(identity,command),ErrorCode.UPSTREAM_PROTOCOL_ERROR);
        verifyNoInteractions(manager,conversations,executions,messages,grants);
    }
    @ParameterizedTest @ValueSource(strings={"UNKNOWN_TOOL","TRUSTED_TOOL","TRUSTED_CONTEXT","TIME_ZONE","BAD_JSON"})
    void f3MalformedFactsFailAtDtoInsteadOfBeingCountedAsTrustVerification(String scenario) {
        String tools="["+f3RefundTool("a")+"]",context=f3Context();
        if(scenario.equals("UNKNOWN_TOOL"))tools=tools.replace("get_refund_summary","execute_sql");
        if(scenario.equals("TRUSTED_TOOL"))tools=tools.replace("\"call_id\":", "\"trusted\":true,\"call_id\":");
        if(scenario.equals("TRUSTED_CONTEXT"))context=context.replace("\"start_time\":", "\"trusted\":true,\"start_time\":");
        if(scenario.equals("TIME_ZONE"))context=context.replace("Asia/Shanghai","UTC");
        if(scenario.equals("BAD_JSON"))tools="[broken";
        var command=factsCommand("SUCCEEDED",tools,context);
        expect(()->command.validate(JsonMapper.builder().build(),clock),ErrorCode.UPSTREAM_PROTOCOL_ERROR);
        expect(()->service.finish(identity,command),ErrorCode.UPSTREAM_PROTOCOL_ERROR);
        verifyNoInteractions(auth,manager,conversations,executions,messages,grants);
    }
    @Test void f3RejectionLeavesRunningUntouchedAndAllowsSubsequentFactFreeFinish() {
        var stored=row();when(executions.lockOwned(1L,101L,701L,801L)).thenReturn(stored);
        expect(()->service.finish(identity,factsCommand("SUCCEEDED","[]",f3Context())),ErrorCode.UPSTREAM_PROTOCOL_ERROR);
        assertThat(stored.getStatus()).isEqualTo("RUNNING");assertThat(stored.getFinishedAt()).isNull();
        verifyNoInteractions(manager,conversations,executions,messages,grants);
        assertThat(service.finish(identity,factsCommand("FAILED","[]",null)).execution().getStatus()).isEqualTo("FAILED");
        verify(manager,times(1)).commit(any());verify(messages,times(1)).insert(any());
    }
    static FinishExecutionCommand factsCommand(String status,String tools,String context) {
        return new FinishExecutionCommand(701L,801L,status,"文本","COMPLETE",null,null,null,null,tools,context,
                status.equals("SUCCEEDED")?null:"TOOL_CALL_FAILED",null);
    }
    static String f3Context() {
        return """
                {"start_time":"2026-11-01T16:00:00.000Z","end_time":"2026-11-08T16:00:00.000Z",
                 "time_zone":"Asia/Shanghai","refund_basis":"SUCCEEDED_AT"}
                """;
    }
    static String f3RefundTool(String id) {
        return """
                {"call_id":"%s","tool_name":"get_refund_summary",
                 "arguments":{"start_time":"2026-11-01T16:00:00.000Z","end_time":"2026-11-08T16:00:00.000Z","time_zone":"Asia/Shanghai"},
                 "result":{"interval":{"start_time":"2026-11-01T16:00:00.000Z","end_time":"2026-11-08T16:00:00.000Z","time_zone":"Asia/Shanghai","boundary":"[start,end)"},
                           "currency":"CNY","basis":"SUCCEEDED_AT","refund_amount":"12.34","refund_count":"2","refunded_order_count":"1","has_data":true},
                 "status":"SUCCEEDED","duration_ms":"5","error_code":null}
                """.formatted(id);
    }
    static ExecutionIdentity identity() {
        String value="{\"session_id\":\"11111111-1111-1111-1111-111111111111\",\"user_id\":\"101\",\"merchant_id\":\"1\",\"role\":\"MERCHANT_ADMIN\",\"issued_at\":\"2026-11-09T02:00:00.000Z\"}";
        return new ExecutionIdentity(1L,101L,new LoginSessionService.SessionIdentity("login:"+"a".repeat(64),value,101L,1L,"MERCHANT_ADMIN"));
    }
    static LoginPrincipal principal() {return new LoginPrincipal(UserView.from(new SysUser(101L,1L,"test", "redacted","测试","MERCHANT_ADMIN","ACTIVE","ACTIVE")));}
    static AgentExecution row() {
        var r=new AgentExecution();r.setId(801L);r.setMerchantId(1L);r.setUserId(101L);r.setConversationId(701L);r.setClientRequestId("key");
        r.setRequestId("11111111-1111-1111-1111-111111111111");r.setStatus("RUNNING");r.setExecutionSource("CHAT_API");r.setStartedAt(NOW.minusSeconds(5));r.setDeadlineAt(NOW.plusSeconds(175));return r;
    }
    static FinishExecutionCommand finish(String status,String content,String messageStatus,String error) {
        return new FinishExecutionCommand(701L,801L,status,content,messageStatus,null,null,null,"[]","[]",null,error,null);
    }
    static void expect(Runnable action,ErrorCode code){assertThatThrownBy(action::run).isInstanceOfSatisfying(BusinessException.class,e->assertThat(e.getErrorCode()).isEqualTo(code));}
}
