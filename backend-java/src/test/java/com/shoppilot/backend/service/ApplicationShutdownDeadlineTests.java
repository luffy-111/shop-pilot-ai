package com.shoppilot.backend.service;

import org.junit.jupiter.api.Test;

import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;

import static org.assertj.core.api.Assertions.*;

class ApplicationShutdownDeadlineTests {
    @Test void concurrentCloseCreatesExactlyOneMonotonicEpoch() throws Exception {
        var clock = new AtomicLong(123);
        var shutdown = new ApplicationShutdownDeadline(clock::get);
        var threads = Executors.newFixedThreadPool(8);
        var start = new CountDownLatch(1);
        try {
            var futures = new java.util.ArrayList<java.util.concurrent.Future<ApplicationShutdownDeadline.Epoch>>();
            for (int i = 0; i < 32; i++) futures.add(threads.submit(() -> { start.await(); return shutdown.beginClosing(); }));
            start.countDown();
            var first = futures.get(0).get(5, TimeUnit.SECONDS);
            for (var future : futures) assertThat(future.get(5, TimeUnit.SECONDS)).isSameAs(first);
            assertThat(first.startedNanos()).isEqualTo(123);
            assertThat(first.deadlineNanos()).isEqualTo(5_000_000_123L);
            clock.set(9_000_000_000L);
            assertThat(shutdown.beginClosing()).isSameAs(first);
        } finally { start.countDown(); threads.shutdown(); }
    }

    @Test void admissionAndCloseAreAtomicAndCannotLoseAnOperation() throws Exception {
        var threads = Executors.newFixedThreadPool(2);
        try {
            for (int i = 0; i < 40; i++) {
                var shutdown = new ApplicationShutdownDeadline();
                var start = new CountDownLatch(1);
                var admitted = threads.submit(() -> { start.await(); return shutdown.tryEnter(); });
                var closed = threads.submit(() -> { start.await(); return shutdown.beginClosing(); });
                start.countDown();
                var operation = admitted.get(5, TimeUnit.SECONDS); closed.get(5, TimeUnit.SECONDS);
                assertThat(shutdown.tryEnter()).isNull();
                if (operation == null) assertThat(shutdown.inFlight()).isZero();
                else {
                    assertThat(shutdown.inFlight()).isEqualTo(1);
                    operation.close(); operation.close();
                    assertThat(shutdown.inFlight()).isZero();
                }
            }
        } finally { threads.shutdown(); }
    }

    @Test void exceptionAndDuplicateCloseReleaseExactlyOnce() {
        var shutdown = new ApplicationShutdownDeadline();
        var operation = shutdown.tryEnter();
        assertThatThrownBy(() -> { try (operation) { throw new IllegalStateException("fixture"); } })
                .isInstanceOf(IllegalStateException.class);
        operation.close();
        assertThat(shutdown.inFlight()).isZero();
    }

    @Test void admittedOwnerCanFinishCleanupAfterClosingButCannotBeReusedAfterExit() {
        var shutdown = new ApplicationShutdownDeadline();
        var owner = shutdown.tryEnter();
        shutdown.beginClosing();
        assertThat(shutdown.tryEnter()).isNull();
        var cleanup = owner.fork();
        assertThat(cleanup).isNotNull();
        owner.close();
        assertThat(owner.fork()).isNull();
        assertThat(shutdown.inFlight()).isEqualTo(1);
        cleanup.close();
        assertThat(shutdown.inFlight()).isZero();
    }

    @Test void deadlineExpirationIsNotPermissionToDestroyContext() {
        var clock = new AtomicLong();
        var shutdown = new ApplicationShutdownDeadline(clock::get);
        var operation = shutdown.tryEnter();
        var epoch = shutdown.beginClosing();
        clock.set(4_999_999_999L);
        assertThat(shutdown.state()).isEqualTo(ApplicationShutdownDeadline.State.STOPPING);
        clock.incrementAndGet();
        assertThat(shutdown.state()).isEqualTo(ApplicationShutdownDeadline.State.STOPPING_UNCONFIRMED);
        assertThatThrownBy(shutdown::contextClosed).isInstanceOf(IllegalStateException.class);
        operation.close();
        assertThat(shutdown.state()).isEqualTo(ApplicationShutdownDeadline.State.STOPPING_UNCONFIRMED);
        shutdown.contextClosed();
        assertThat(shutdown.state()).isEqualTo(ApplicationShutdownDeadline.State.STOPPED);
        assertThat(shutdown.epoch()).isSameAs(epoch);
    }

    @Test void participantStopRequestsRunOnceAndOwnerRequiresRealExit() {
        var shutdown = new ApplicationShutdownDeadline();
        var requests = new AtomicInteger();
        var participant = shutdown.participate(requests::incrementAndGet);
        shutdown.beginClosing(); shutdown.beginClosing();
        assertThat(requests).hasValue(1);
        assertThat(shutdown.inFlight()).isEqualTo(1);
        assertThat(shutdown.participate(() -> { })).isNull();
        participant.close(); participant.close();
        assertThat(shutdown.inFlight()).isZero();
    }

    @Test void stopRequestFailureDoesNotReleaseItsOwnershipOrSkipOtherParticipants() {
        var shutdown = new ApplicationShutdownDeadline();
        var first = shutdown.participate(() -> { throw new IllegalStateException("private"); });
        var invoked = new AtomicInteger();
        var second = shutdown.participate(invoked::incrementAndGet);
        shutdown.beginClosing();
        assertThat(invoked).hasValue(1);
        assertThat(shutdown.inFlight()).isEqualTo(2);
        first.close(); second.close();
    }
}
