package com.shoppilot.backend.service;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class B33IsolatedCoordinatorTests {
    @Test @Timeout(8)
    void expiredBudgetRejectsLiveCarrierAndRealExitIsAccepted() throws Exception {
        var entered = new CountDownLatch(1);
        var release = new CountDownLatch(1);
        var carrier = new Thread(() -> {
            entered.countDown();
            try {
                release.await();
            } catch (InterruptedException interrupted) {
                Thread.currentThread().interrupt();
            }
        }, "b33-fixture-blocked-carrier");
        carrier.setDaemon(true);
        carrier.start();
        try {
            assertThat(entered.await(2, TimeUnit.SECONDS)).isTrue();
            assertThatThrownBy(() -> B33IsolatedCoordinator.awaitCarrierExit(carrier, System.nanoTime()))
                    .isInstanceOf(AssertionError.class)
                    .hasMessageContaining("b33-fixture-blocked-carrier")
                    .hasMessageContaining("stack=");
            assertThat(carrier.isAlive()).isTrue();
        } finally {
            release.countDown();
            carrier.join(2000);
        }
        B33IsolatedCoordinator.awaitCarrierExit(carrier, System.nanoTime());
        assertThat(carrier.isAlive()).isFalse();
    }
}
