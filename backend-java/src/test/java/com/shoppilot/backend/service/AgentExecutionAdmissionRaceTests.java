package com.shoppilot.backend.service;

import com.shoppilot.backend.agent.client.AgentStreamClient;
import com.shoppilot.backend.common.exception.BusinessException;
import com.shoppilot.backend.common.exception.ErrorCode;
import org.junit.jupiter.api.Test;

import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;

import static org.assertj.core.api.Assertions.*;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

class AgentExecutionAdmissionRaceTests {
    @Test void stoppingBeforeDispatchPermissionPreventsAnAlreadyCreatedCoordinatorFromOpening() throws Exception {
        var f = new RuntimeFixture(); var waiting = new CountDownLatch(1); var release = new CountDownLatch(1);
        var registry = spy(f.ownership.registry);
        var field = AgentExecutionRuntime.JvmOwnership.class.getDeclaredField("registry"); field.setAccessible(true); field.set(f.ownership, registry);
        doAnswer(call -> { waiting.countDown(); RuntimeFixture.await(release); return call.callRealMethod(); })
                .when(registry).claimDispatch(any(), any());
        var runtime = f.runtime(); var stopped = new Thread(runtime::stop, "queued-open-stop");
        try {
            runtime.start(); var handle = runtime.begin(f.identity, f.command(1)).handle(); RuntimeFixture.await(waiting);
            var entry = registry.entries().get(0); assertThat(registry.coordinator(entry)).isNotNull();
            assertThat(entry.dispatchClaimed).isFalse(); stopped.start();
            RuntimeFixture.until(() -> !runtime.isRunning());
            assertThat(runtime.counts().accepting()).isFalse(); assertThat(runtime.counts().active()).isEqualTo(1);
            release.countDown(); stopped.join(5000); assertThat(stopped.isAlive()).isFalse();
            assertThat(runtime.counts().active()).isZero(); assertThat(runtime.counts().registered()).isEqualTo(1);
            assertThat(handle.view().scope().executionId()).isEqualTo(1L); assertThat(entry.dispatchClaimed).isFalse();
            verifyNoInteractions(f.client, f.finishes); verify(f.executions, times(1)).start(any(), any());
        } finally { release.countDown(); stopped.join(5000); runtime.stop(); }
    }

    @Test void dispatchPermissionBeforeStoppingIsInFlightAndCannotReleaseItsActiveSlotUntilExit() throws Exception {
        var f = new RuntimeFixture(); var entered = new CountDownLatch(1); var release = new CountDownLatch(1);
        var registry = spy(f.ownership.registry); var cleanupExited = new CountDownLatch(1);
        var registryField = AgentExecutionRuntime.JvmOwnership.class.getDeclaredField("registry");
        registryField.setAccessible(true); registryField.set(f.ownership, registry);
        var call = mock(AgentStreamClient.Call.class);
        when(call.open()).thenReturn(new AgentStreamClient.Failure(AgentStreamClient.FailureKind.CANCELLED, null, AgentStreamClient.CleanupState.CONFIRMED));
        when(call.cleanup()).thenReturn(AgentStreamClient.CleanupState.CONFIRMED);
        doAnswer(invocation -> { entered.countDown(); RuntimeFixture.await(release); return call; }).when(f.client).newCall(any(), any());
        var runtime = f.runtime(); var stopped = new Thread(runtime::stop, "in-flight-open-stop");
        try {
            runtime.start(); var handle = runtime.begin(f.identity, f.command(1)).handle(); RuntimeFixture.await(entered);
            var entry = registry.entries().get(0);
            doAnswer(invocation -> {
                var evidence = invocation.getArgument(1, ExecutionTaskResources.ExitEvidence.class);
                var result = invocation.callRealMethod();
                if (evidence.task().kind == ExecutionTaskResources.Kind.CLEANUP
                        && evidence.kind() == ExecutionTaskResources.ExitKind.STARTED_AND_EXITED) cleanupExited.countDown();
                return result;
            }).when(registry).taskExited(same(entry), any(ExecutionTaskResources.ExitEvidence.class));
            assertThat(f.ownership.registry.entries().get(0).dispatchClaimed).isTrue(); stopped.start();
            RuntimeFixture.until(() -> !runtime.counts().accepting());
            // 当前 Entry 的清理 Runnable 已返回并完成真实退出处理，才允许 Open 继续。
            assertThat(cleanupExited.await(5, TimeUnit.SECONDS)).isTrue();
            assertThat(runtime.counts().active()).isEqualTo(1);
            assertThat(entry.tasks.get(ExecutionTaskResources.Kind.IO).finished()).isFalse();
            assertThat(runtime.begin(f.identity, f.command(2)).rejection()).isEqualTo(AgentExecutionRuntime.Rejection.STOPPING);
            release.countDown(); stopped.join(5000); assertThat(stopped.isAlive()).isFalse();
            assertThat(runtime.counts().active()).isZero(); assertThat(runtime.counts().registered()).isEqualTo(1);
            assertThat(handle.view().http()).isEqualTo(AgentStreamClient.CleanupState.CONFIRMED);
            verify(f.client, times(1)).newCall(any(), any()); verify(call, times(1)).open(); verify(call, times(1)).cancel();
            verify(registry, times(1)).taskExited(same(entry), argThat((ExecutionTaskResources.ExitEvidence evidence) -> evidence.task().kind == ExecutionTaskResources.Kind.CLEANUP));
            verifyNoInteractions(f.finishes);
        } finally { release.countDown(); stopped.join(5000); runtime.stop(); }
    }

    @Test void lateProvenAuthenticationRefusalAfterStoppingReleasesItsReservation() throws Exception {
        var f = new RuntimeFixture(); var real = new AgentExecutionServiceTests(); real.setup();
        var entered = new CountDownLatch(1); var release = new CountDownLatch(1);
        doAnswer(call -> { entered.countDown(); RuntimeFixture.await(release); throw new BusinessException(ErrorCode.AUTH_REQUIRED); })
                .when(real.auth).authenticateSession(any());
        var runtime = new AgentExecutionRuntime(real.service, f.factory, f.client, f.finishes, f.clock,
                f.ownership, System::nanoTime, java.util.concurrent.locks.LockSupport::parkNanos);
        var stopped = new Thread(runtime::stop, "late-refusal-stop");
        try {
            runtime.start(); var handle = runtime.begin(real.identity, f.command(1)).handle(); RuntimeFixture.await(entered);
            stopped.start(); RuntimeFixture.until(() -> !runtime.isRunning()); release.countDown(); stopped.join(5000);
            assertThat(stopped.isAlive()).isFalse(); assertThat(runtime.counts().registered()).isZero(); assertThat(runtime.counts().active()).isZero();
            assertThat(handle.view().startDisposition()).isEqualTo(AgentExecutionService.StartDisposition.DEFINITIVELY_NOT_CREATED);
            verifyNoInteractions(real.manager, real.executions, real.messages, real.grants, f.client, f.finishes);
        } finally { release.countDown(); stopped.join(5000); runtime.stop(); }
    }

    @Test void queuedOpenWithoutAPermissionCannotStartAfterStoppingAndDoesNotAffectOtherEntries() throws Exception {
        var f = new RuntimeFixture(); var registry = f.ownership.registry; registry.activate();
        var entry = registry.reserve(f.identity, f.command(1)).entry(); var other = registry.reserve(f.identity, f.command(2)).entry();
        var coordinator = registry.attach(entry, f.identity, f.started(f.command(1)), f.factory, f.client, f.finishes, f.clock);
        var pool = java.util.concurrent.Executors.newSingleThreadExecutor(); var occupied = new CountDownLatch(1); var release = new CountDownLatch(1);
        try {
            var blocking = pool.submit(() -> { occupied.countDown(); RuntimeFixture.await(release); }); RuntimeFixture.await(occupied);
            var queued = pool.submit(() -> { if (registry.claimDispatch(entry, coordinator)) coordinator.open(); });
            registry.stopAdmission(); release.countDown(); blocking.get(5, TimeUnit.SECONDS); queued.get(5, TimeUnit.SECONDS);
            assertThat(entry.dispatchClaimed).isFalse(); assertThat(registry.entries()).containsExactly(entry, other);
            assertThat(registry.counts().active()).isEqualTo(2); verifyNoInteractions(f.client, f.finishes);
        } finally { release.countDown(); pool.shutdownNow(); assertThat(pool.awaitTermination(5, TimeUnit.SECONDS)).isTrue(); }
    }

    @Test void registrationAndDispatchPermissionsAreOneUseAndBoundToTheirEntry() throws Exception {
        var f = new RuntimeFixture(); var registry = f.ownership.registry; registry.activate();
        var a = registry.reserve().entry(); var b = registry.reserve().entry();
        var coordinator = registry.attach(a, f.identity, f.started(f.command(1)), f.factory, f.client, f.finishes, f.clock);
        assertThat(registry.claimDispatch(b, coordinator)).isFalse();
        assertThat(registry.claimDispatch(a, coordinator)).isTrue(); assertThat(registry.claimDispatch(a, coordinator)).isFalse();
        registry.stopAdmission();
        assertThat(registry.attach(b, f.identity, f.started(f.command(2)), f.factory, f.client, f.finishes, f.clock)).isNull();
        assertThat(registry.coordinator(b)).isNull(); assertThat(registry.claimDispatch(b, coordinator)).isFalse();
        verifyNoInteractions(f.client, f.finishes);
    }
}
