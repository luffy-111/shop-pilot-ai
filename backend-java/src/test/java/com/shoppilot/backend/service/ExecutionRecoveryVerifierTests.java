package com.shoppilot.backend.service;

import com.shoppilot.backend.common.exception.ErrorCode;
import com.shoppilot.backend.entity.AgentExecution;
import com.shoppilot.backend.entity.Conversation;
import com.shoppilot.backend.mapper.AgentExecutionMapper;
import com.shoppilot.backend.mapper.ChatMessageMapper;
import com.shoppilot.backend.mapper.ConversationMapper;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.EnumSource;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.beans.BeanUtils;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.dao.CannotAcquireLockException;
import org.springframework.dao.DataAccessResourceFailureException;
import org.springframework.dao.QueryTimeoutException;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.TransactionDefinition;
import org.springframework.transaction.TransactionSystemException;
import org.springframework.transaction.support.SimpleTransactionStatus;
import org.springframework.transaction.support.TransactionSynchronizationManager;
import org.springframework.transaction.support.TransactionSynchronizationUtils;
import tools.jackson.databind.json.JsonMapper;

import java.time.Clock;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.atomic.AtomicInteger;

import static com.shoppilot.backend.service.ExecutionRecoveryVerifier.Outcome.*;
import static org.assertj.core.api.Assertions.*;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

/** 锁和提交均为隔离模拟；不声称验证了真实 MySQL 连接与锁等待。 */
class ExecutionRecoveryVerifierTests {
    private static final Instant NOW=Instant.parse("2026-11-16T03:00:00.123Z");
    private static final String REQUEST_ID="abcdefab-abcd-abcd-abcd-abcdefabcdef";
    private final ConversationMapper conversations=mock(ConversationMapper.class);
    private final AgentExecutionMapper executions=mock(AgentExecutionMapper.class);
    private final ChatMessageMapper messages=mock(ChatMessageMapper.class);
    private final LoginAuthenticationService authentication=mock(LoginAuthenticationService.class);
    private final ExecutionGrantService grants=mock(ExecutionGrantService.class);
    private final PlatformTransactionManager manager=mock(PlatformTransactionManager.class);
    private final Clock clock=mock(Clock.class);
    private final AgentExecution current=row();
    private final Conversation conversation=conversation(2);
    private final List<SimpleTransactionStatus> transactions=new ArrayList<>();
    private final AtomicInteger commits=new AtomicInteger();
    private ExecutionRecoveryVerifier verifier;
    private AgentExecutionService service;
    private ExecutionRecoveryService recovery;

    @BeforeEach void setup() {
        when(clock.instant()).thenReturn(NOW);when(clock.getZone()).thenReturn(ZoneOffset.UTC);
        when(manager.getTransaction(any())).thenAnswer(call->{
            TransactionDefinition definition=call.getArgument(0);
            assertThat(definition.getPropagationBehavior()).isEqualTo(TransactionDefinition.PROPAGATION_REQUIRES_NEW);
            assertThat(definition.getIsolationLevel()).isEqualTo(TransactionDefinition.ISOLATION_REPEATABLE_READ);
            assertThat(definition.getTimeout()).isEqualTo(5);
            assertThat(definition.isReadOnly()).isFalse();
            var transaction=new SimpleTransactionStatus();transactions.add(transaction);
            TransactionSynchronizationManager.setActualTransactionActive(true);
            TransactionSynchronizationManager.initSynchronization();
            return transaction;
        });
        doAnswer(call->{commits.incrementAndGet();completeTransaction(true);return null;}).when(manager).commit(any());
        doAnswer(call->{completeTransaction(false);return null;}).when(manager).rollback(any());
        when(conversations.lockOwned(1L,101L,701L)).thenReturn(conversation);
        when(executions.lockOwned(1L,101L,701L,801L)).thenReturn(current);
        when(executions.sourceColumnPresent()).thenReturn(1);
        when(executions.interrupt(any(),any(),any(),any(),any())).thenReturn(1);
        when(conversations.touchOwned(any(),any(),any(),any())).thenReturn(1);
        when(grants.revokeForRecovery(any())).thenReturn(ExecutionGrantService.Revocation.REVOKED);
        verifier=new ExecutionRecoveryVerifier(conversations,executions,clock,manager);
        service=spy(new AgentExecutionService(conversations,executions,messages,authentication,grants,clock,
                JsonMapper.builder().build(),manager));
        recovery=new ExecutionRecoveryService(executions,service,clock,false);
    }

    @AfterEach void noMessagesReplaysOrAuthorizationChanges() {
        if (TransactionSynchronizationManager.isSynchronizationActive()) completeTransaction(false);
        verify(messages,never()).insert(any());verify(conversations,never()).advanceSequence(any(),any(),any(),any(),any());
        verify(executions,never()).finish(any());verify(executions,never()).convergeFailure(any());
        verify(executions,never()).insert(any());verify(executions,never()).failGrant(any());
        verify(executions,never()).expired(anyInt(),any(),any(),any());
        verify(executions,never()).findOwned(any(),any(),any(),any());
        verify(grants,never()).issue(any(),any());verifyNoInteractions(authentication);
        verify(service,never()).recoverOne(any());
    }

    private static void completeTransaction(boolean committed) {
        try {
            if (committed) TransactionSynchronizationUtils.triggerAfterCommit();
        } finally {
            TransactionSynchronizationManager.clearSynchronization();
            TransactionSynchronizationManager.setActualTransactionActive(false);
        }
    }

    @Test void expiredChatIsEligibleOnlyAfterLockingReadTransactionCompletes() {
        var result=verifier.verify(candidate());
        assertThat(result.outcome()).isEqualTo(ELIGIBLE);assertThat(result.eligibility()).isNotNull();
        assertThat(result.eligibility().candidate()).isEqualTo(candidate());
        var order=inOrder(manager,conversations,executions,clock);
        order.verify(manager).getTransaction(any());order.verify(conversations).lockOwned(1L,101L,701L);
        order.verify(executions).lockOwned(1L,101L,701L,801L);order.verify(clock).instant();
        order.verify(manager).commit(transactions.get(0));
        assertNoWrite();verifyNoInteractions(messages,grants);
    }

    @ParameterizedTest @ValueSource(strings={"NULL","OTHER","chat_api","CHAT_API "})
    void nonChatSourcesAreNotApplicable(String source) {
        current.setExecutionSource(source.equals("NULL")?null:source);
        assertThat(verifier.verify(candidate()).outcome()).isEqualTo(NOT_APPLICABLE);assertNoWrite();
    }

    @ParameterizedTest @ValueSource(strings={"SUCCEEDED","PARTIAL","FAILED","INTERRUPTED"})
    void terminalExecutionsAreNotApplicable(String status) {
        current.setStatus(status);
        assertThat(verifier.verify(candidate()).outcome()).isEqualTo(NOT_APPLICABLE);assertNoWrite();
    }

    @Test void matchingFutureDeadlineIsNotApplicable() {
        current.setDeadlineAt(NOW.plusMillis(1));
        var candidate=new AgentExecutionMapper.Candidate(801L,1L,101L,701L,current.getDeadlineAt());
        assertThat(verifier.verify(candidate).outcome()).isEqualTo(NOT_APPLICABLE);assertNoWrite();
    }

    @ParameterizedTest @ValueSource(strings={"conversation","execution"})
    void definitelyMissingOwnedRowsAreNotApplicable(String missing) {
        if(missing.equals("conversation"))when(conversations.lockOwned(1L,101L,701L)).thenReturn(null);
        else when(executions.lockOwned(1L,101L,701L,801L)).thenReturn(null);
        var result=verifier.verify(candidate());
        assertThat(result.outcome()).isEqualTo(NOT_APPLICABLE);assertThat(result.eligibility()).isNull();assertNoWrite();
    }

    @ParameterizedTest @ValueSource(strings={"conversation","merchant","user","execution","execution-conversation","request-null","request-invalid","deadline"})
    void inconsistentCurrentIdentityIsUnknown(String field) {
        switch(field){
            case "conversation"->conversation.setId(702L);
            case "merchant"->current.setMerchantId(2L);
            case "user"->current.setUserId(102L);
            case "execution"->current.setId(802L);
            case "execution-conversation"->current.setConversationId(702L);
            case "request-null"->current.setRequestId(null);
            case "request-invalid"->current.setRequestId("not-a-request-id");
            default->current.setDeadlineAt(NOW.minusMillis(1));
        }
        var result=verifier.verify(candidate());
        assertThat(result.outcome()).isEqualTo(UNKNOWN);assertThat(result.eligibility()).isNull();assertNoWrite();
    }

    @ParameterizedTest @ValueSource(strings={"database","lock","timeout","commit"})
    void uncertainReadNeverReturnsAnEligibilityReceipt(String fault) {
        switch(fault){
            case "database"->doThrow(new DataAccessResourceFailureException("private connection details")).when(manager).getTransaction(any());
            case "lock"->when(conversations.lockOwned(1L,101L,701L)).thenThrow(new CannotAcquireLockException("private lock details"));
            case "timeout"->when(executions.lockOwned(1L,101L,701L,801L)).thenThrow(new QueryTimeoutException("private timeout details"));
            default->doThrow(new TransactionSystemException("private read completion details")).when(manager).commit(any());
        }
        var result=verifier.verify(candidate());
        assertThat(result.outcome()).isEqualTo(UNKNOWN);assertThat(result.eligibility()).isNull();
        assertNoWrite();verifyNoInteractions(grants,messages);
    }

    @Test void nullCandidateIsUnknownWithoutStartingATransaction() {
        assertThat(verifier.verify(null).outcome()).isEqualTo(UNKNOWN);
        verifyNoInteractions(manager,conversations,executions);assertNoWrite();
    }

    @Test void writeBeginsOnlyAfterReadCommitAndUsesFreshLocks() {
        assertThat(recovery.recoverSelected(List.of(candidate()))).isEqualTo(1);
        assertThat(transactions).hasSize(2);assertThat(transactions.get(0)).isNotSameAs(transactions.get(1));
        var order=inOrder(manager,conversations,executions,grants);
        order.verify(manager).getTransaction(any());order.verify(conversations).lockOwned(1L,101L,701L);
        order.verify(executions).lockOwned(1L,101L,701L,801L);order.verify(manager).commit(transactions.get(0));
        order.verify(manager).getTransaction(any());order.verify(conversations).lockOwned(1L,101L,701L);
        order.verify(executions).lockOwned(1L,101L,701L,801L);
        order.verify(executions).interrupt(1L,101L,701L,801L,NOW);
        order.verify(conversations).touchOwned(1L,101L,701L,NOW);order.verify(manager).commit(transactions.get(1));
        order.verify(grants).revokeForRecovery(current);
        assertThat(current.getStatus()).isEqualTo("INTERRUPTED");assertThat(current.getErrorCode()).isEqualTo("AGENT_TIMEOUT");
        assertThat(current.getDurationMs()).isNull();assertOneWrite();
    }

    @ParameterizedTest @ValueSource(strings={"SUCCEEDED","PARTIAL","FAILED","INTERRUPTED","OTHER","NULL"})
    void noUpdateWhenStateOrSourceChangesAfterQualification(String change) {
        var changed=copy(current);
        if(change.equals("OTHER")||change.equals("NULL"))changed.setExecutionSource(change.equals("NULL")?null:change);
        else changed.setStatus(change);
        when(executions.lockOwned(1L,101L,701L,801L)).thenReturn(current,changed);
        assertThat(recovery.recoverSelected(List.of(candidate()))).isZero();
        assertThat(transactions).hasSize(2);assertNoWrite();verifyNoInteractions(grants);
    }

    @ParameterizedTest @ValueSource(strings={"request","deadline-past","deadline-future","merchant","user","conversation","execution"})
    void changedBindingCannotAuthorizeANewWrite(String field) {
        var changed=copy(current);
        switch(field){
            case "request"->changed.setRequestId("11111111-1111-1111-1111-111111111111");
            case "deadline-past"->changed.setDeadlineAt(NOW.minusMillis(1));
            case "deadline-future"->changed.setDeadlineAt(NOW.plusSeconds(180));
            case "merchant"->changed.setMerchantId(2L);
            case "user"->changed.setUserId(102L);
            case "conversation"->changed.setConversationId(702L);
            default->changed.setId(802L);
        }
        when(executions.lockOwned(1L,101L,701L,801L)).thenReturn(current,changed);
        assertThatThrownBy(()->recovery.recoverSelected(List.of(candidate())))
                .isInstanceOf(ExecutionRecoveryVerifier.QualificationUncertainException.class)
                .isNotInstanceOf(AgentExecutionService.CommitVerificationException.class);
        verify(manager).rollback(transactions.get(1));assertThat(commits.get()).isEqualTo(1);
        assertNoWrite();verifyNoInteractions(grants);
    }

    @Test void changedConversationBindingAlsoPreventsWrite() {
        var wrong=conversation(2);wrong.setId(702L);
        when(conversations.lockOwned(1L,101L,701L)).thenReturn(conversation,wrong);
        assertThatThrownBy(()->recovery.recoverSelected(List.of(candidate())))
                .isInstanceOf(ExecutionRecoveryVerifier.QualificationUncertainException.class);
        assertNoWrite();verifyNoInteractions(grants);
    }

    @Test void writeUsesTheLatestConversationSequenceWithoutAdvancingIt() {
        var latest=conversation(8);
        when(conversations.lockOwned(1L,101L,701L)).thenReturn(conversation,latest);
        assertThat(recovery.recoverSelected(List.of(candidate()))).isEqualTo(1);
        assertThat(conversation.getNextMessageSeq()).isEqualTo(2L);assertThat(latest.getNextMessageSeq()).isEqualTo(8L);
        assertOneWrite();
    }

    @Test void businessClockIsReadAgainInTheWriteTransaction() {
        when(clock.instant()).thenReturn(NOW,NOW.plusMillis(1));
        assertThat(recovery.recoverSelected(List.of(candidate()))).isEqualTo(1);
        verify(executions).interrupt(1L,101L,701L,801L,NOW.plusMillis(1));
        assertThat(current.getFinishedAt()).isEqualTo(NOW.plusMillis(1));
    }

    @Test void clockMovingBackCannotReuseTheOldExpiredDecision() {
        when(clock.instant()).thenReturn(NOW,NOW.minusMillis(1));
        assertThat(recovery.recoverSelected(List.of(candidate()))).isZero();
        assertNoWrite();verifyNoInteractions(grants);
    }

    @Test void qualificationUnknownNeverStartsAWriteOrClaimsRollback() {
        when(conversations.lockOwned(1L,101L,701L)).thenThrow(new CannotAcquireLockException("private"));
        assertThatThrownBy(()->recovery.recoverSelected(List.of(candidate())))
                .isInstanceOfSatisfying(ExecutionRecoveryVerifier.QualificationUncertainException.class,error->{
                    assertThat(error.getOutcome()).isEqualTo(UNKNOWN);assertThat(error.getErrorCode()).isEqualTo(ErrorCode.DATA_SERVICE_UNAVAILABLE);
                    assertThat(error.getCause()).isNull();assertThat(error.getMessage()).doesNotContain("private");
                }).isNotInstanceOf(AgentExecutionService.CommitVerificationException.class);
        assertThat(transactions).hasSize(1);verify(service,never()).recoverVerified(any());
        assertNoWrite();verifyNoInteractions(grants);
    }

    @ParameterizedTest @ValueSource(strings={"COMMITTED","ROLLED_BACK","UNKNOWN"})
    void newRecoveryRetainsBatchOneCommitEvidenceSemantics(String outcome) {
        var writing=copy(current);var stored=copy(current);var latest=conversation(8);
        if(!outcome.equals("ROLLED_BACK")){
            stored.setStatus("INTERRUPTED");stored.setFinishedAt(NOW);stored.setErrorCode("AGENT_TIMEOUT");stored.setErrorMessage("Agent 执行超时");
        }
        if(outcome.equals("UNKNOWN"))stored.setRequestId("11111111-1111-1111-1111-111111111111");
        when(conversations.lockOwned(1L,101L,701L)).thenReturn(conversation,latest,latest);
        when(executions.lockOwned(1L,101L,701L,801L)).thenReturn(current,writing,stored);
        doAnswer(call->{
            boolean confirmed=commits.incrementAndGet()!=2;
            completeTransaction(confirmed);
            if (!confirmed) throw new TransactionSystemException("private write acknowledgement loss");
            return null;
        })
                .when(manager).commit(any());
        var runtime = observeProofs();
        when(grants.revokeForRecovery(any())).thenAnswer(call->{
            assertThat(commits.get()).isEqualTo(3);
            return ExecutionGrantService.Revocation.REVOKED;
        });
        if(outcome.equals("COMMITTED")){
            assertThat(recovery.recoverSelected(List.of(candidate()))).isEqualTo(1);verify(grants).revokeForRecovery(stored);
            verify(runtime).reconcileRecovery(proof());
        }else{
            assertThatThrownBy(()->recovery.recoverSelected(List.of(candidate())))
                    .isInstanceOfSatisfying(AgentExecutionService.CommitVerificationException.class,error->assertThat(error.getOutcome().name()).isEqualTo(outcome));
            verifyNoInteractions(grants);
            verifyNoInteractions(runtime);
        }
        assertThat(transactions).hasSize(3);assertThat(latest.getNextMessageSeq()).isEqualTo(8L);assertOneWrite();
        // requestId 不匹配时必须在读取消息前拒绝；其余两态核实消息证据。
        if(outcome.equals("UNKNOWN"))verifyNoInteractions(messages);
        else verify(messages).lockRole(1L,701L,801L,"ASSISTANT");
    }

    @Test void eligibilityReceiptCannotStartASecondWrite() {
        var receipt=verifier.verify(candidate()).eligibility();
        assertThat(service.recoverVerified(receipt)).isTrue();
        assertThatThrownBy(()->service.recoverVerified(receipt)).isInstanceOf(ExecutionRecoveryVerifier.QualificationUncertainException.class);
        assertThat(transactions).hasSize(2);assertThat(commits.get()).isEqualTo(2);assertOneWrite();
        verify(grants,times(1)).revokeForRecovery(current);
    }

    @Test void commitUnknownCannotReplayTheSameQualificationReceipt() {
        var receipt=verifier.verify(candidate()).eligibility();
        when(executions.interrupt(any(),any(),any(),any(),any())).thenThrow(new DataAccessResourceFailureException("private connection loss"));
        assertThatThrownBy(()->service.recoverVerified(receipt))
                .isInstanceOfSatisfying(AgentExecutionService.CommitVerificationException.class,
                        error->assertThat(error.getOutcome()).isEqualTo(AgentExecutionService.CommitOutcome.UNKNOWN));
        assertThatThrownBy(()->service.recoverVerified(receipt)).isInstanceOf(ExecutionRecoveryVerifier.QualificationUncertainException.class);
        assertThat(transactions).hasSize(2);verify(executions,times(1)).interrupt(1L,101L,701L,801L,NOW);
        verifyNoInteractions(grants);verify(conversations,never()).touchOwned(any(),any(),any(),any());
    }

    @ParameterizedTest
    @EnumSource(ExecutionGrantService.Revocation.class)
    void proofRequiresConfirmedCommitAndRevocation(ExecutionGrantService.Revocation revocation) {
        var runtime = observeProofs();
        when(grants.revokeForRecovery(current)).thenAnswer(call -> {
            assertThat(commits).hasValue(2);
            assertThat(TransactionSynchronizationManager.isActualTransactionActive()).isFalse();
            return revocation;
        });
        assertThat(recovery.recoverSelected(List.of(candidate()))).isEqualTo(1);
        var order = inOrder(manager, grants, runtime);
        order.verify(manager).commit(transactions.get(1));
        order.verify(grants).revokeForRecovery(current);
        if (revocation.confirmed()) order.verify(runtime).reconcileRecovery(proof());
        else verifyNoInteractions(runtime);
    }

    @Test void transactionReturningWithoutAfterCommitNeverRevokesOrPublishes() {
        var runtime = observeProofs();
        doAnswer(call -> {
            completeTransaction(commits.incrementAndGet() == 1);
            return null;
        }).when(manager).commit(any());
        assertThatThrownBy(() -> recovery.recoverSelected(List.of(candidate())))
                .isInstanceOfSatisfying(AgentExecutionService.CommitVerificationException.class,
                        error -> assertThat(error.getOutcome()).isEqualTo(AgentExecutionService.CommitOutcome.UNKNOWN));
        verifyNoInteractions(grants, runtime);
    }

    private AgentExecutionRuntime observeProofs() {
        var runtime = mock(AgentExecutionRuntime.class);
        @SuppressWarnings("unchecked")
        ObjectProvider<AgentExecutionRuntime> provider = mock(ObjectProvider.class);
        when(provider.getIfAvailable()).thenReturn(runtime);
        service.recoveryRuntime(provider);
        return runtime;
    }

    private static AgentExecutionService.RecoveryProof proof() {
        return new AgentExecutionService.RecoveryProof(1L,101L,701L,801L,REQUEST_ID,NOW);
    }

    private void assertNoWrite(){verify(executions,never()).interrupt(any(),any(),any(),any(),any());verify(conversations,never()).touchOwned(any(),any(),any(),any());}
    private void assertOneWrite(){verify(executions,times(1)).interrupt(1L,101L,701L,801L,NOW);verify(conversations,times(1)).touchOwned(1L,101L,701L,NOW);}
    private static AgentExecutionMapper.Candidate candidate(){return new AgentExecutionMapper.Candidate(801L,1L,101L,701L,NOW);}
    private static Conversation conversation(long sequence){var value=new Conversation();value.setId(701L);value.setNextMessageSeq(sequence);return value;}
    private static AgentExecution row(){var value=new AgentExecution();value.setId(801L);value.setMerchantId(1L);value.setUserId(101L);value.setConversationId(701L);
        value.setRequestId(REQUEST_ID);value.setExecutionSource("CHAT_API");value.setStatus("RUNNING");value.setStartedAt(NOW.minusSeconds(180));value.setDeadlineAt(NOW);return value;}
    private static AgentExecution copy(AgentExecution value){var copy=new AgentExecution();BeanUtils.copyProperties(value,copy);return copy;}
}
