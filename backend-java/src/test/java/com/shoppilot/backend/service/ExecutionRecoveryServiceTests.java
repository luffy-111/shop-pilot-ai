package com.shoppilot.backend.service;

import com.shoppilot.backend.mapper.AgentExecutionMapper;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import java.time.Instant;
import java.util.List;
import static org.assertj.core.api.Assertions.*;
import static org.mockito.Mockito.*;

class ExecutionRecoveryServiceTests {
    private final java.time.Clock clock=java.time.Clock.fixed(Instant.parse("2026-11-09T02:00:05Z"),java.time.ZoneOffset.UTC);
    private final AgentExecutionMapper mapper=mock(AgentExecutionMapper.class);
    private final AgentExecutionService executions=mock(AgentExecutionService.class);
    private final ExecutionRecoveryVerifier.Eligibility eligibility=mock(ExecutionRecoveryVerifier.Eligibility.class);
    @BeforeEach void eligibleByDefault() {
        when(executions.verifyRecovery(any())).thenReturn(new ExecutionRecoveryVerifier.Verification(ExecutionRecoveryVerifier.Outcome.ELIGIBLE,eligibility));
    }
    @Test void defaultOffNeverChecksSchemaOrScans() {
        assertThat(new ExecutionRecoveryService(mapper,executions,clock,false).recoverExpired()).isZero();verifyNoInteractions(mapper,executions);
    }
    @Test void demoBindingUsesOnlyReservedCandidatesAndExistingVerification() {
        var recovery = new ExecutionRecoveryService(mapper, executions, clock, false);
        org.springframework.test.util.ReflectionTestUtils.setField(recovery, "demoMerchant", 1L);
        org.springframework.test.util.ReflectionTestUtils.setField(recovery, "demoUser", 2L);
        var candidate = new AgentExecutionMapper.Candidate(9L, 1L, 2L, 3L, clock.instant());
        when(mapper.sourceColumnPresent()).thenReturn(1);
        when(mapper.expiredDemo(1L, 2L, 100, clock.instant(), null)).thenReturn(List.of(candidate));
        when(executions.recoverVerified(eligibility)).thenReturn(true);
        assertThat(recovery.recoverExpired()).isOne();
        verify(mapper, never()).expired(anyInt(), any(), any(), any());
        verify(executions).verifyRecovery(candidate);
        verify(executions).recoverVerified(eligibility);
    }
    @org.junit.jupiter.params.ParameterizedTest
    @org.junit.jupiter.params.provider.ValueSource(booleans = {true, false})
    void blockedDemoConversationCannotStarveAnotherAfterUnknownOrRoundTimeout(boolean unknown) {
        var nanos = new java.util.concurrent.atomic.AtomicLong();
        var recovery = new ExecutionRecoveryService(mapper, executions, clock, false,
                new ApplicationShutdownDeadline(), nanos::get);
        org.springframework.test.util.ReflectionTestUtils.setField(recovery, "demoMerchant", 1L);
        org.springframework.test.util.ReflectionTestUtils.setField(recovery, "demoUser", 2L);
        var first = new AgentExecutionMapper.Candidate(9L, 1L, 2L, 3L, clock.instant());
        var second = new AgentExecutionMapper.Candidate(10L, 1L, 2L, 4L, clock.instant());
        when(mapper.sourceColumnPresent()).thenReturn(1);
        when(mapper.expiredDemo(1L, 2L, 100, clock.instant(), null)).thenReturn(List.of(first, second));
        when(mapper.expiredDemo(1L, 2L, 100, clock.instant(), first)).thenReturn(List.of(second));
        doAnswer(call -> {
            nanos.addAndGet(java.util.concurrent.TimeUnit.SECONDS.toNanos(5));
            return unknown ? new ExecutionRecoveryVerifier.Verification(ExecutionRecoveryVerifier.Outcome.UNKNOWN, null)
                    : new ExecutionRecoveryVerifier.Verification(ExecutionRecoveryVerifier.Outcome.ELIGIBLE, eligibility);
        }).when(executions).verifyRecovery(first);
        when(executions.recoverVerified(eligibility)).thenReturn(true);
        if (unknown) assertThatThrownBy(recovery::recoverExpired)
                .isInstanceOf(ExecutionRecoveryVerifier.QualificationUncertainException.class);
        else assertThat(recovery.recoverExpired()).isZero();
        verify(executions, never()).recoverVerified(any());
        assertThat(recovery.recoverExpired()).isOne();
        verify(executions).verifyRecovery(second);
        verify(executions).recoverVerified(eligibility);
        verify(mapper).expiredDemo(1L, 2L, 100, clock.instant(), first);
    }
    @Test void emptyDemoSuffixWrapsAndRechecksEligibilityAfterWriteFailure() {
        var recovery = new ExecutionRecoveryService(mapper, executions, clock, false);
        org.springframework.test.util.ReflectionTestUtils.setField(recovery, "demoMerchant", 1L);
        org.springframework.test.util.ReflectionTestUtils.setField(recovery, "demoUser", 2L);
        var last = new AgentExecutionMapper.Candidate(9L, 1L, 2L, 3L, clock.instant());
        when(mapper.sourceColumnPresent()).thenReturn(1);
        when(mapper.expiredDemo(1L, 2L, 100, clock.instant(), null)).thenReturn(List.of(last));
        when(mapper.expiredDemo(1L, 2L, 100, clock.instant(), last)).thenReturn(List.of());
        when(executions.recoverVerified(eligibility)).thenThrow(AgentExecutionService.CommitVerificationException.class)
                .thenReturn(true);
        assertThatThrownBy(recovery::recoverExpired).isInstanceOf(AgentExecutionService.CommitVerificationException.class);
        assertThat(recovery.recoverExpired()).isOne();
        verify(mapper).expiredDemo(1L, 2L, 100, clock.instant(), last);
        verify(executions, times(2)).verifyRecovery(last);
    }
    @Test void missingSourceColumnRejectsBeforeScanningOrWriting() {
        assertThatThrownBy(()->new ExecutionRecoveryService(mapper,executions,clock,true).recoverExpired()).isInstanceOf(IllegalStateException.class);
        verify(mapper,never()).expired(anyInt(),any(),any(),any());verifyNoInteractions(executions);
    }
    @Test void globalOptInUsesBoundedKeysetPagesAndIndependentRecoveries() {
        var candidate=new AgentExecutionMapper.Candidate(9L,1L,2L,3L,Instant.parse("2026-11-09T02:00:00Z"));
        when(mapper.sourceColumnPresent()).thenReturn(1);when(mapper.expired(100,null,null,clock.instant())).thenReturn(List.of(candidate));
        when(mapper.expired(99,candidate.deadlineAt(),9L,clock.instant())).thenReturn(List.of());when(executions.recoverVerified(eligibility)).thenReturn(true);
        assertThat(new ExecutionRecoveryService(mapper,executions,clock,true).recoverExpired()).isEqualTo(1);
        verify(mapper).expired(99,candidate.deadlineAt(),9L,clock.instant());
        var order=inOrder(executions);order.verify(executions).verifyRecovery(candidate);order.verify(executions).recoverVerified(eligibility);
        verify(executions,never()).recoverOne(any());
    }
    @Test void selectedRecoveryNeverPerformsGlobalCandidateScan() {
        when(mapper.sourceColumnPresent()).thenReturn(1);var candidate=new AgentExecutionMapper.Candidate(9L,1L,2L,3L,Instant.EPOCH);
        new ExecutionRecoveryService(mapper,executions,clock,false).recoverSelected(List.of(candidate));
        verify(mapper,never()).expired(anyInt(),any(),any(),any());verify(executions).verifyRecovery(candidate);
        verify(executions).recoverVerified(eligibility);verify(executions,never()).recoverOne(any());
    }

    @Test void notApplicableDoesNotEnterWriteTransaction() {
        when(mapper.sourceColumnPresent()).thenReturn(1);
        var candidate=new AgentExecutionMapper.Candidate(9L,1L,2L,3L,Instant.EPOCH);
        when(executions.verifyRecovery(candidate)).thenReturn(new ExecutionRecoveryVerifier.Verification(ExecutionRecoveryVerifier.Outcome.NOT_APPLICABLE,null));
        assertThat(new ExecutionRecoveryService(mapper,executions,clock,false).recoverSelected(List.of(candidate))).isZero();
        verify(executions,never()).recoverVerified(any());verify(executions,never()).recoverOne(any());
    }
    @Test void selectedUnknownIsNotCollapsedIntoZeroOrCommitOutcome() {
        when(mapper.sourceColumnPresent()).thenReturn(1);
        var candidate=new AgentExecutionMapper.Candidate(9L,1L,2L,3L,Instant.EPOCH);
        when(executions.verifyRecovery(candidate)).thenReturn(new ExecutionRecoveryVerifier.Verification(ExecutionRecoveryVerifier.Outcome.UNKNOWN,null));
        assertThatThrownBy(()->new ExecutionRecoveryService(mapper,executions,clock,false).recoverSelected(List.of(candidate)))
                .isInstanceOfSatisfying(ExecutionRecoveryVerifier.QualificationUncertainException.class,
                        error->assertThat(error.getOutcome()).isEqualTo(ExecutionRecoveryVerifier.Outcome.UNKNOWN));
        verify(executions,never()).recoverVerified(any());verify(executions,never()).recoverOne(any());
    }
    @Test void globalUnknownStopsBeforeAnyWriteOrNextPage() {
        when(mapper.sourceColumnPresent()).thenReturn(1);
        var candidate=new AgentExecutionMapper.Candidate(9L,1L,2L,3L,Instant.EPOCH);
        when(mapper.expired(100,null,null,clock.instant())).thenReturn(List.of(candidate));
        when(executions.verifyRecovery(candidate)).thenReturn(new ExecutionRecoveryVerifier.Verification(ExecutionRecoveryVerifier.Outcome.UNKNOWN,null));
        assertThatThrownBy(()->new ExecutionRecoveryService(mapper,executions,clock,true).recoverExpired())
                .isInstanceOf(ExecutionRecoveryVerifier.QualificationUncertainException.class);
        verify(mapper,times(1)).expired(anyInt(),any(),any(),any());
        verify(executions,never()).recoverVerified(any());verify(executions,never()).recoverOne(any());
    }
}
