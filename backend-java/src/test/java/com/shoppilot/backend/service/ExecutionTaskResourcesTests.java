package com.shoppilot.backend.service;

import org.junit.jupiter.api.Test;

import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;

import static org.assertj.core.api.Assertions.*;

class ExecutionTaskResourcesTests {
    @Test void stoppingAbortsQueuedPersistenceButDoesNotPretendRunningPersistenceExited() throws Exception {
        var tasks = new ExecutionTaskResources(); var entered = new CountDownLatch(1); var release = new CountDownLatch(1); var runs = new AtomicInteger(); var exits = new AtomicInteger();
        try {
            tasks.execute(tasks.task(ExecutionTaskResources.Kind.PERSIST, () -> { runs.incrementAndGet(); entered.countDown(); await(release); }, exits::incrementAndGet));
            assertThat(entered.await(5, TimeUnit.SECONDS)).isTrue();
            tasks.execute(tasks.task(ExecutionTaskResources.Kind.PERSIST, runs::incrementAndGet, exits::incrementAndGet));
            tasks.abortQueuedWork(); assertThat(exits).hasValue(1); assertThat(runs).hasValue(1); assertThat(tasks.idle()).isFalse();
        } finally { release.countDown(); tasks.shutdown(); }
        assertThat(tasks.awaitTermination(5, TimeUnit.SECONDS)).isTrue(); assertThat(exits).hasValue(2);
    }

    @Test void taskFailureStillPublishesExitAndDoesNotBlockOtherTasks() throws Exception {
        var tasks = new ExecutionTaskResources(); var exits = new CountDownLatch(2); var runs = new AtomicInteger();
        try {
            tasks.execute(tasks.task(ExecutionTaskResources.Kind.CLEANUP, () -> { throw new IllegalStateException("sensitive-test-message"); }, exits::countDown));
            tasks.execute(tasks.task(ExecutionTaskResources.Kind.CLEANUP, runs::incrementAndGet, exits::countDown));
            assertThat(exits.await(5, TimeUnit.SECONDS)).isTrue(); assertThat(runs).hasValue(1);
        } finally { tasks.shutdown(); }
        assertThat(tasks.awaitTermination(5, TimeUnit.SECONDS)).isTrue();
    }

    @Test void eachReadyQueueIsBoundedAndRejectionNeverFallsBackToCallerRuns() throws Exception {
        var tasks = new ExecutionTaskResources(); var entered = new CountDownLatch(3); var release = new CountDownLatch(1); var exits = new AtomicInteger();
        try {
            for (int i = 0; i < 3; i++) tasks.execute(tasks.task(ExecutionTaskResources.Kind.IO, () -> { entered.countDown(); await(release); }, exits::incrementAndGet));
            assertThat(entered.await(5, TimeUnit.SECONDS)).isTrue();
            for (int i = 0; i < 3; i++) assertThat(tasks.execute(tasks.task(ExecutionTaskResources.Kind.IO, () -> { }, exits::incrementAndGet))).isTrue();
            var unexpected = new AtomicInteger();
            assertThat(tasks.execute(tasks.task(ExecutionTaskResources.Kind.IO, unexpected::incrementAndGet, exits::incrementAndGet))).isFalse();
            assertThat(unexpected).hasValue(0); assertThat(exits).hasValue(1);
        } finally { release.countDown(); tasks.shutdown(); }
        assertThat(tasks.awaitTermination(5, TimeUnit.SECONDS)).isTrue(); assertThat(exits).hasValue(7);
    }

    @Test void rejectedOrAbortedTaskCannotRunAndReportsExitExactlyOnce() throws Exception {
        var tasks = new ExecutionTaskResources(); var exits = new AtomicInteger(); var runs = new AtomicInteger();
        var task = tasks.task(ExecutionTaskResources.Kind.IO, runs::incrementAndGet, exits::incrementAndGet);
        assertThat(task.abortBeforeRun()).isTrue(); tasks.execute(task); task.abortBeforeRun();
        assertThat(runs).hasValue(0); assertThat(exits).hasValue(1);
        tasks.shutdown(); assertThat(tasks.awaitTermination(5, TimeUnit.SECONDS)).isTrue();
    }

    @Test void runningTaskRetainsOwnershipUntilItsBodyActuallyReturns() throws Exception {
        var tasks = new ExecutionTaskResources(); var entered = new CountDownLatch(1); var release = new CountDownLatch(1); var exited = new CountDownLatch(1);
        var task = tasks.task(ExecutionTaskResources.Kind.IO, () -> { entered.countDown(); await(release); }, exited::countDown);
        try {
            tasks.execute(task); assertThat(entered.await(5, TimeUnit.SECONDS)).isTrue();
            assertThat(task.abortBeforeRun()).isFalse(); assertThat(exited.getCount()).isEqualTo(1);
        } finally { release.countDown(); tasks.shutdown(); }
        assertThat(exited.await(5, TimeUnit.SECONDS)).isTrue(); assertThat(tasks.awaitTermination(5, TimeUnit.SECONDS)).isTrue();
    }

    private static void await(CountDownLatch latch) { try { if (!latch.await(5, TimeUnit.SECONDS)) throw new AssertionError("Test coordination timed out"); } catch (InterruptedException e) { Thread.currentThread().interrupt(); throw new AssertionError(e); } }
}
