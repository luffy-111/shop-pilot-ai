package com.shoppilot.backend.service;

import com.shoppilot.backend.config.CoordinatedApplicationContextFactory;
import com.shoppilot.backend.agent.client.AgentStreamClient;
import org.junit.jupiter.api.Test;
import org.springframework.test.util.ReflectionTestUtils;

import java.util.concurrent.Executors;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.atomic.AtomicBoolean;

import static org.assertj.core.api.Assertions.*;
import static org.mockito.Mockito.*;
import static org.mockito.ArgumentMatchers.*;

class ApplicationShutdownRuntimeTests {
    @Test void runtimeMustAcquirePermissionOnTheWorkerEvenBeforeRegistryStops() throws Exception {
        var fixture = new RuntimeFixture();
        var shutdown = spy(new ApplicationShutdownDeadline());
        var secondAtGate = new CountDownLatch(1);
        var releaseSecond = new CountDownLatch(1);
        var firstRunning = new CountDownLatch(1);
        var finishFirst = new CountDownLatch(1);
        var published = new CountDownLatch(1);
        var notifyRuntime = new CountDownLatch(1);
        var workerClaims = new AtomicInteger();
        doAnswer(call -> {
            if (Thread.currentThread().getName().startsWith("agent-io-") && workerClaims.incrementAndGet() == 2) {
                secondAtGate.countDown();
                RuntimeFixture.await(releaseSecond);
            }
            return call.callRealMethod();
        }).when(shutdown).tryEnter();
        var blocker = shutdown.participate(owner -> {
            published.countDown();
            RuntimeFixture.await(notifyRuntime);
            owner.close();
        });
        var first = fixture.command(1);
        var second = fixture.command(2);
        doAnswer(call -> {
            firstRunning.countDown();
            RuntimeFixture.await(finishFirst);
            return fixture.started(first);
        }).when(fixture.executions).start(fixture.identity, first);
        var runtime = fixture.runtime();
        runtime.useShutdownDeadline(shutdown);
        var context = new CoordinatedApplicationContextFactory.PlainContext(shutdown);
        context.refresh();
        var threads = Executors.newSingleThreadExecutor();
        try {
            runtime.start();
            assertThat(runtime.begin(fixture.identity, first).accepted()).isTrue();
            assertThat(firstRunning.await(5, TimeUnit.SECONDS)).isTrue();
            assertThat(runtime.begin(fixture.identity, second).accepted()).isTrue();
            assertThat(secondAtGate.await(5, TimeUnit.SECONDS)).isTrue();
            var close = threads.submit(context::close);
            assertThat(published.await(5, TimeUnit.SECONDS)).isTrue();
            assertThat(runtime.counts().accepting()).isTrue();
            int outstanding = shutdown.inFlight();
            releaseSecond.countDown();
            RuntimeFixture.until(() -> runtime.counts().active() == 1 && shutdown.inFlight() == outstanding - 1);
            verify(fixture.executions, never()).startForRuntime(fixture.identity, second);
            assertThat(close.isDone()).isFalse();
            notifyRuntime.countDown();
            RuntimeFixture.until(() -> !runtime.counts().accepting());
            finishFirst.countDown();
            close.get(5, TimeUnit.SECONDS);
            verify(fixture.executions, times(1)).startForRuntime(fixture.identity, first);
            verifyNoInteractions(fixture.client, fixture.finishes);
            assertThat(shutdown.inFlight()).isZero();
        } finally {
            releaseSecond.countDown();
            notifyRuntime.countDown();
            finishFirst.countDown();
            blocker.close();
            threads.shutdown();
            context.close();
        }
    }

    @Test void anEnabledRuntimeCannotSilentlyUseAnUncoordinatedRootContext() throws Exception {
        var fixture = new RuntimeFixture(); var runtime = fixture.runtime();
        try (var context = new org.springframework.context.annotation.AnnotationConfigApplicationContext()) {
            assertThatThrownBy(() -> runtime.setApplicationContext(context)).hasMessage("Agent runtime requires a coordinated context");
            verifyNoInteractions(fixture.executions, fixture.client, fixture.finishes);
        } finally { runtime.stop(); }
    }

    @Test void lateCleanupReceiptAfterAllTasksExitedCanStillFinishTheContextClose() throws Exception {
        var fixture = new RuntimeFixture(); var shutdown = new ApplicationShutdownDeadline();
        var runtime = fixture.runtime(); runtime.useShutdownDeadline(shutdown);
        var input = new RuntimeFixture.Input(fixture.stream(1)); input.blockRead = true;
        var confirmed = new AtomicBoolean();
        var response = mock(AgentStreamClient.StreamResponse.class); var call = mock(AgentStreamClient.Call.class);
        when(response.body()).thenReturn(input); when(call.open()).thenReturn(response);
        doAnswer(invocation -> { input.close(); return null; }).when(response).close();
        when(response.cleanup()).thenAnswer(invocation -> confirmed.get() ? AgentStreamClient.CleanupState.CONFIRMED : AgentStreamClient.CleanupState.UNCONFIRMED);
        when(call.cleanup()).thenAnswer(invocation -> confirmed.get() ? AgentStreamClient.CleanupState.CONFIRMED : AgentStreamClient.CleanupState.UNCONFIRMED);
        doReturn(call).when(fixture.client).newCall(any(), any());
        runtime.start(); runtime.begin(fixture.identity, fixture.command(1));
        assertThat(input.reading.await(5, TimeUnit.SECONDS)).isTrue();
        var context = new CoordinatedApplicationContextFactory.PlainContext(shutdown); context.refresh();
        var thread = Executors.newSingleThreadExecutor();
        try {
            var closing = thread.submit(context::close);
            assertThat(input.closing.await(5, TimeUnit.SECONDS)).isTrue();
            var tasks = (ExecutionTaskResources) ReflectionTestUtils.getField(runtime, "tasks");
            RuntimeFixture.until(tasks::idle);
            assertThat(closing.isDone()).isFalse(); assertThat(runtime.counts().active()).isEqualTo(1);
            confirmed.set(true);
            closing.get(5, TimeUnit.SECONDS);
            assertThat(runtime.counts().active()).isZero(); assertThat(shutdown.inFlight()).isZero();
            verifyNoInteractions(fixture.finishes);
        } finally { confirmed.set(true); input.release.countDown(); thread.shutdown(); runtime.stop(); context.close(); }
    }

    @Test void contextAndRuntimeCallbackWaitForActualNetworkCleanupAndOwnershipRelease() throws Exception {
        var fixture = new RuntimeFixture(); var clock = new AtomicLong();
        var shutdown = new ApplicationShutdownDeadline(clock::get);
        var runtime = fixture.runtime(); runtime.useShutdownDeadline(shutdown);
        var input = new RuntimeFixture.Input(fixture.stream(1)); input.blockRead = true; input.blockClose = true;
        fixture.inputs.put(1L, input); runtime.start(); runtime.begin(fixture.identity, fixture.command(1));
        assertThat(input.reading.await(5, TimeUnit.SECONDS)).isTrue();
        var context = new CoordinatedApplicationContextFactory.PlainContext(shutdown);
        var destroyed = new AtomicInteger();
        context.registerBean("probe", AutoCloseable.class, () -> destroyed::incrementAndGet, bean -> bean.setDestroyMethodName("close"));
        context.refresh(); var thread = Executors.newSingleThreadExecutor(); var callbacks = new AtomicInteger();
        try {
            var closing = thread.submit(context::close);
            assertThat(input.closing.await(5, TimeUnit.SECONDS)).isTrue(); clock.set(5_000_000_000L);
            runtime.stop(callbacks::incrementAndGet);
            assertThat(callbacks).hasValue(0); assertThat(destroyed).hasValue(0); assertThat(closing.isDone()).isFalse();
            assertThat(shutdown.state()).isEqualTo(ApplicationShutdownDeadline.State.STOPPING_UNCONFIRMED);
            assertThat(runtime.begin(fixture.identity, fixture.command(2)).rejection()).isEqualTo(AgentExecutionRuntime.Rejection.STOPPING);
            var other = fixture.runtime(); assertThatThrownBy(other::start).isInstanceOf(IllegalStateException.class); other.stop();
            input.releaseClose.countDown(); closing.get(5, TimeUnit.SECONDS);
            assertThat(callbacks).hasValue(1); assertThat(destroyed).hasValue(1); assertThat(runtime.counts().active()).isZero();
            assertThat(shutdown.inFlight()).isZero(); verifyNoInteractions(fixture.finishes);
            assertThat(input.closeCalls).hasValue(1);
        } finally { input.release.countDown(); input.releaseClose.countDown(); thread.shutdown(); runtime.stop(); context.close(); }
    }
}
