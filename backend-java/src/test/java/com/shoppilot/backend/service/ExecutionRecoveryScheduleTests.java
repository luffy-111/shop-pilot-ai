package com.shoppilot.backend.service;

import com.shoppilot.backend.config.CoordinatedApplicationContextFactory;
import com.shoppilot.backend.mapper.AgentExecutionMapper;
import org.junit.jupiter.api.Test;

import java.time.Clock;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledFuture;
import java.util.concurrent.ScheduledThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.atomic.AtomicReference;

import static org.assertj.core.api.Assertions.*;
import static org.mockito.Mockito.*;

class ExecutionRecoveryScheduleTests {
    private static final long FIXTURE_DELAY_MILLIS = 20;
    private static final Instant NOW = Instant.parse("2026-11-16T02:00:00.123Z");
    private static final AgentExecutionMapper.Candidate CANDIDATE =
            new AgentExecutionMapper.Candidate(1L, 1L, 2L, 3L, NOW);

    @Test void registersOneFixedDelayAfterStartupAndWaitsAfterAnExceptionalPeriodicRound() throws Exception {
        var shutdown = new ApplicationShutdownDeadline();
        var recovery = mock(ExecutionRecoveryService.class);
        var startupEntered = new CountDownLatch(1);
        var releaseStartup = new CountDownLatch(1);
        var periodicEntered = new CountDownLatch(1);
        var releasePeriodic = new CountDownLatch(1);
        var nextPeriodic = new CountDownLatch(1);
        var lastEnd = new AtomicLong();
        var nextStart = new AtomicLong();
        var calls = new AtomicInteger();
        when(recovery.recoverExpired()).thenAnswer(call -> {
            switch (calls.incrementAndGet()) {
                case 1 -> {
                    startupEntered.countDown();
                    RuntimeFixture.await(releaseStartup);
                }
                case 2 -> {
                    periodicEntered.countDown();
                    RuntimeFixture.await(releasePeriodic);
                    lastEnd.set(System.nanoTime());
                    throw new ExecutionRecoveryVerifier.QualificationUncertainException();
                }
                case 3 -> {
                    nextStart.set(System.nanoTime());
                    nextPeriodic.countDown();
                }
            }
            return 0;
        });
        doAnswer(call -> { call.getArgument(0, Runnable.class).run(); return null; }).when(recovery).stopAdmission(any());
        var actual = new AtomicReference<TestScheduler>();
        var lifecycle = new ExecutionRecoveryLifecycle(recovery, shutdown, onExit -> {
            var executor = new TestScheduler(onExit, false);
            assertThat(actual.compareAndSet(null, executor)).isTrue();
            return executor;
        });
        lifecycle.start();
        var caller = Executors.newSingleThreadExecutor();
        try {
            var startup = caller.submit(lifecycle::startupCheck);
            assertThat(startupEntered.await(5, TimeUnit.SECONDS)).isTrue();
            lifecycle.startupCheck();
            assertThat(actual.get()).isNull();
            releaseStartup.countDown();
            startup.get(5, TimeUnit.SECONDS);
            assertThat(periodicEntered.await(5, TimeUnit.SECONDS)).isTrue();
            var scheduler = actual.get();
            assertThat(scheduler.initialNanos).isEqualTo(TimeUnit.SECONDS.toNanos(5));
            assertThat(scheduler.delayNanos).isEqualTo(TimeUnit.SECONDS.toNanos(5));
            assertThat(nextPeriodic.getCount()).isEqualTo(1);
            assertThat(calls).hasValue(2);
            releasePeriodic.countDown();
            assertThat(nextPeriodic.await(5, TimeUnit.SECONDS)).isTrue();
            assertThat(nextStart.get() - lastEnd.get()).isGreaterThanOrEqualTo(
                    TimeUnit.MILLISECONDS.toNanos(FIXTURE_DELAY_MILLIS));
        } finally {
            releaseStartup.countDown();
            releasePeriodic.countDown();
            lifecycle.stop();
            if (actual.get() != null) assertThat(actual.get().awaitTermination(5, TimeUnit.SECONDS)).isTrue();
            caller.shutdown();
        }
        assertThat(shutdown.inFlight()).isZero();
    }

    @Test void scheduledTriggerSkipsManualRoundAndShutdownWaitsForTheActiveSchedulerTask() throws Exception {
        var shutdown = new ApplicationShutdownDeadline();
        var mapper = mock(AgentExecutionMapper.class);
        var executions = mock(AgentExecutionService.class);
        var recovery = new ExecutionRecoveryService(mapper, executions, Clock.fixed(NOW, ZoneOffset.UTC), true, shutdown);
        var manualEntered = new CountDownLatch(1);
        var releaseManual = new CountDownLatch(1);
        var scanEntered = new CountDownLatch(1);
        var releaseScan = new CountDownLatch(1);
        when(mapper.sourceColumnPresent()).thenReturn(1);
        when(mapper.expired(100, null, null, NOW)).thenReturn(List.of()).thenAnswer(call -> {
            scanEntered.countDown();
            RuntimeFixture.await(releaseScan);
            return List.of(CANDIDATE);
        });
        when(executions.verifyRecovery(CANDIDATE)).thenAnswer(call -> {
            manualEntered.countDown();
            RuntimeFixture.await(releaseManual);
            return new ExecutionRecoveryVerifier.Verification(ExecutionRecoveryVerifier.Outcome.NOT_APPLICABLE, null);
        });
        var actual = new AtomicReference<TestScheduler>();
        var lifecycle = new ExecutionRecoveryLifecycle(recovery, shutdown, onExit -> {
            var executor = new TestScheduler(onExit, true);
            actual.set(executor);
            return executor;
        });
        var closing = new CoordinatedApplicationContextFactory.PlainContext(shutdown);
        closing.refresh();
        var workers = Executors.newFixedThreadPool(2);
        try {
            lifecycle.start();
            lifecycle.startupCheck();
            var scheduler = actual.get();
            var manual = workers.submit(() -> recovery.recoverSelected(List.of(CANDIDATE)));
            assertThat(manualEntered.await(5, TimeUnit.SECONDS)).isTrue();
            scheduler.submit(scheduler.tick).get(5, TimeUnit.SECONDS);
            verify(mapper, times(1)).expired(100, null, null, NOW);
            releaseManual.countDown();
            assertThat(manual.get(5, TimeUnit.SECONDS)).isZero();

            var tick = scheduler.submit(scheduler.tick);
            assertThat(scanEntered.await(5, TimeUnit.SECONDS)).isTrue();
            var close = workers.submit(closing::close);
            RuntimeFixture.until(scheduler::isShutdown);
            assertThat(lifecycle.isRunning()).isTrue();
            assertThat(scheduler.isTerminated()).isFalse();
            assertThat(close.isDone()).isFalse();
            releaseScan.countDown();
            tick.get(5, TimeUnit.SECONDS);
            close.get(5, TimeUnit.SECONDS);
            assertThat(scheduler.awaitTermination(5, TimeUnit.SECONDS)).isTrue();
            assertThat(scheduler.getQueue()).isEmpty();
            assertThat(lifecycle.isRunning()).isFalse();
            verify(mapper, times(2)).expired(100, null, null, NOW);
            verify(executions, times(1)).verifyRecovery(CANDIDATE);
            verifyNoMoreInteractions(executions);
            assertThat(shutdown.inFlight()).isZero();
        } finally {
            releaseManual.countDown();
            releaseScan.countDown();
            closing.close();
            workers.shutdown();
        }
    }

    private static final class TestScheduler extends ScheduledThreadPoolExecutor {
        private final Runnable onExit;
        private final boolean manual;
        private long initialNanos;
        private long delayNanos;
        private Runnable tick;

        private TestScheduler(Runnable onExit, boolean manual) {
            super(1);
            this.onExit = onExit;
            this.manual = manual;
        }

        @Override public ScheduledFuture<?> scheduleWithFixedDelay(Runnable command, long initialDelay, long delay, TimeUnit unit) {
            initialNanos = unit.toNanos(initialDelay);
            delayNanos = unit.toNanos(delay);
            tick = command;
            if (manual) return super.scheduleWithFixedDelay(command, 1, 1, TimeUnit.DAYS);
            return super.scheduleWithFixedDelay(command, FIXTURE_DELAY_MILLIS, FIXTURE_DELAY_MILLIS, TimeUnit.MILLISECONDS);
        }

        @Override protected void terminated() { onExit.run(); }
    }
}
