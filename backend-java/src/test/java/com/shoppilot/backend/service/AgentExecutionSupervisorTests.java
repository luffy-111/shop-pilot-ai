package com.shoppilot.backend.service;

import org.junit.jupiter.api.Test;

import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;

import static org.assertj.core.api.Assertions.*;

class AgentExecutionSupervisorTests {
    @Test void onlyOnePeriodicLoopCanBeRegisteredAndStopWaitsForItsRealReturn() throws Exception {
        var terminated = new CountDownLatch(1); var entered = new CountDownLatch(1); var release = new CountDownLatch(1); var calls = new AtomicInteger();
        var supervisor = new AgentExecutionSupervisor(terminated::countDown);
        try {
            supervisor.start(() -> { calls.incrementAndGet(); entered.countDown(); RuntimeFixture.await(release); });
            assertThatThrownBy(() -> supervisor.start(() -> { })).isInstanceOf(IllegalStateException.class);
            assertThat(entered.await(5, TimeUnit.SECONDS)).isTrue(); supervisor.stop();
            assertThat(supervisor.terminated()).isFalse(); assertThat(terminated.getCount()).isEqualTo(1);
        } finally { release.countDown(); supervisor.stop(); }
        assertThat(terminated.await(5, TimeUnit.SECONDS)).isTrue(); assertThat(calls).hasValue(1);
    }
}
