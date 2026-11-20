package com.shoppilot.backend.service;

import com.shoppilot.backend.mapper.AgentExecutionMapper;
import com.shoppilot.backend.mapper.AgentExecutionMapper.Candidate;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;

import java.time.Clock;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicLong;
import java.util.stream.IntStream;

import static org.assertj.core.api.Assertions.*;
import static org.mockito.Mockito.*;

class ExecutionRecoveryBatch3Tests {
    private static final Instant NOW = Instant.parse("2026-11-16T02:00:00.123Z");
    private static final long SECOND = TimeUnit.SECONDS.toNanos(1);
    private static final ExecutionRecoveryVerifier.Verification INELIGIBLE =
            new ExecutionRecoveryVerifier.Verification(ExecutionRecoveryVerifier.Outcome.NOT_APPLICABLE, null);
    private final AgentExecutionMapper mapper = mock(AgentExecutionMapper.class);
    private final AgentExecutionService executions = mock(AgentExecutionService.class);
    private final AtomicLong time = new AtomicLong();
    private final ApplicationShutdownDeadline shutdown = spy(new ApplicationShutdownDeadline());
    private final ExecutionRecoveryService recovery = new ExecutionRecoveryService(
            mapper, executions, Clock.fixed(NOW, ZoneOffset.UTC), true, shutdown, time::get);

    @ParameterizedTest
    @CsvSource({"100,0,0", "50,50,0", "50,30,20"})
    void oneRoundConsumesOnlyTheFirstHundredCandidatesAcrossPages(int first, int second, int third) {
        when(mapper.sourceColumnPresent()).thenReturn(1);
        var available = IntStream.rangeClosed(1, 101).mapToObj(ExecutionRecoveryBatch3Tests::candidate).toList();
        var pages = List.of(first, second, third).stream().filter(size -> size > 0).toList();
        var pageIndex = new java.util.concurrent.atomic.AtomicInteger();
        when(mapper.expired(anyInt(), any(), any(), eq(NOW))).thenAnswer(call -> {
            Long previous = call.getArgument(2);
            int start = previous == null ? 0 : previous.intValue();
            int index = pageIndex.getAndIncrement();
            int returned = index < pages.size() ? pages.get(index) : 1;
            return available.subList(start, start + returned);
        });
        when(executions.verifyRecovery(any())).thenReturn(INELIGIBLE);

        assertThat(recovery.recoverExpired()).isZero();

        var scanOrder = inOrder(mapper);
        scanOrder.verify(mapper).sourceColumnPresent();
        int scanned = 0;
        for (int size : pages) {
            scanOrder.verify(mapper).expired(100 - scanned, scanned == 0 ? null : NOW,
                    scanned == 0 ? null : (long) scanned, NOW);
            scanned += size;
        }
        scanOrder.verifyNoMoreInteractions();
        var qualifications = org.mockito.ArgumentCaptor.forClass(Candidate.class);
        verify(executions, times(100)).verifyRecovery(qualifications.capture());
        assertThat(qualifications.getAllValues()).containsExactlyElementsOf(available.subList(0, 100));
        verifyNoMoreInteractions(executions);
        assertThat(shutdown.inFlight()).isZero();
    }

    @Test void explicitSelectionHasTheSameHundredCandidateLimit() {
        when(mapper.sourceColumnPresent()).thenReturn(1);
        when(executions.verifyRecovery(any())).thenReturn(INELIGIBLE);
        var candidates = IntStream.rangeClosed(1, 101).mapToObj(ExecutionRecoveryBatch3Tests::candidate).toList();
        assertThat(recovery.recoverSelected(candidates)).isZero();
        verify(executions, times(100)).verifyRecovery(any());
        verify(executions, never()).verifyRecovery(candidate(101));
        verify(mapper).sourceColumnPresent();
        verifyNoMoreInteractions(mapper, executions);
    }

    @Test void fiveSecondsAreSharedAcrossPagesAndCandidatesThenResetForANewRound() {
        when(mapper.sourceColumnPresent()).thenReturn(1);
        when(mapper.expired(100, null, null, NOW)).thenAnswer(call -> {
            time.addAndGet(SECOND);
            return List.of(candidate(1), candidate(2));
        });
        when(mapper.expired(98, NOW, 2L, NOW)).thenAnswer(call -> {
            time.addAndGet(SECOND);
            return List.of(candidate(3), candidate(4));
        });
        when(executions.verifyRecovery(any())).thenAnswer(call -> {
            time.addAndGet(SECOND);
            return INELIGIBLE;
        });
        assertThat(recovery.recoverExpired()).isZero();
        assertThat(time).hasValue(5 * SECOND);
        verify(mapper, times(2)).expired(anyInt(), any(), any(), eq(NOW));
        verify(executions, times(3)).verifyRecovery(any());
        verify(executions, never()).verifyRecovery(candidate(4));
        verify(shutdown, times(6)).tryEnterBefore(any(), eq(5 * SECOND));
        assertThat(shutdown.epoch()).isNull();

        assertThat(recovery.recoverExpired()).isZero();
        assertThat(time).hasValue(10 * SECOND);
        verify(shutdown, times(6)).tryEnterBefore(any(), eq(10 * SECOND));
    }

    @Test void expiryAfterPrecheckButBeforePermitRefusesEligibilityWithoutIncreasingOwnership() {
        when(mapper.sourceColumnPresent()).thenReturn(1);
        when(mapper.expired(100, null, null, NOW)).thenReturn(List.of(candidate(1)));
        var admissions = new java.util.concurrent.atomic.AtomicInteger();
        doAnswer(call -> {
            if (admissions.incrementAndGet() != 3) return call.callRealMethod();
            time.set(5 * SECOND);
            assertThat(shutdown.inFlight()).isEqualTo(1);
            assertThat(call.callRealMethod()).isNull();
            assertThat(shutdown.inFlight()).isEqualTo(1);
            return null;
        }).when(shutdown).tryEnterBefore(any(), anyLong());

        assertThat(recovery.recoverExpired()).isZero();
        assertThat(admissions).hasValue(3);
        verifyNoInteractions(executions);
        assertThat(shutdown.inFlight()).isZero();
    }

    @ParameterizedTest
    @CsvSource({"false,0", "true,1"})
    void acquiredStageCanFinishAfterBudgetButNoFollowingStageMayStart(boolean admitWrite, int changed) {
        var eligibility = mock(ExecutionRecoveryVerifier.Eligibility.class);
        when(mapper.sourceColumnPresent()).thenReturn(1);
        when(executions.verifyRecovery(candidate(1))).thenAnswer(call -> {
            if (!admitWrite) time.set(5 * SECOND);
            return new ExecutionRecoveryVerifier.Verification(ExecutionRecoveryVerifier.Outcome.ELIGIBLE, eligibility);
        });
        if (admitWrite) when(executions.recoverVerified(eligibility)).thenAnswer(call -> {
            time.set(8 * SECOND);
            assertThat(shutdown.inFlight()).isEqualTo(2);
            return true;
        });

        assertThat(recovery.recoverSelected(List.of(candidate(1), candidate(2)))).isEqualTo(changed);
        verify(executions, times(changed)).recoverVerified(any());
        verify(executions, never()).verifyRecovery(candidate(2));
        assertThat(shutdown.inFlight()).isZero();
    }

    @Test void aSecondTriggerSkipsAnInFlightRoundEvenAfterItsBudgetAndFailuresReleaseOwnership() throws Exception {
        when(mapper.sourceColumnPresent()).thenReturn(1);
        var entered = new CountDownLatch(1);
        var release = new CountDownLatch(1);
        when(executions.verifyRecovery(candidate(1))).thenAnswer(call -> {
            entered.countDown();
            RuntimeFixture.await(release);
            throw new ExecutionRecoveryVerifier.QualificationUncertainException();
        });
        when(mapper.expired(100, null, null, NOW)).thenReturn(List.of());
        var workers = Executors.newFixedThreadPool(2);
        try {
            var selected = workers.submit(() -> recovery.recoverSelected(List.of(candidate(1))));
            assertThat(entered.await(5, TimeUnit.SECONDS)).isTrue();
            time.set(8 * SECOND);
            assertThat(workers.submit(recovery::recoverExpired).get(5, TimeUnit.SECONDS)).isZero();
            verify(mapper, never()).expired(anyInt(), any(), any(), any());
            assertThat(shutdown.inFlight()).isEqualTo(2);
            release.countDown();
            assertThatThrownBy(() -> selected.get(5, TimeUnit.SECONDS))
                    .hasCauseInstanceOf(ExecutionRecoveryVerifier.QualificationUncertainException.class);

            assertThat(recovery.recoverExpired()).isZero();
            verify(mapper).expired(100, null, null, NOW);
            assertThat(shutdown.inFlight()).isZero();
        } finally {
            release.countDown();
            workers.shutdown();
        }
    }

    private static Candidate candidate(int id) { return new Candidate((long) id, 1L, 2L, 3L, NOW); }
}
