package com.shoppilot.backend.service;

import com.shoppilot.backend.common.exception.BusinessException;
import com.shoppilot.backend.common.exception.ErrorCode;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.transaction.TransactionSystemException;

import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;

import static org.assertj.core.api.Assertions.*;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

class AgentExecutionRemediationTests {
    @Test void authenticationRefusalReleasesOnlyItsReservationAndAllowsTheSameConversation() throws Exception {
        var service = new AgentExecutionServiceTests(); service.setup();
        var f = new RuntimeFixture(); var runtime = runtime(f, service.service);
        doThrow(new BusinessException(ErrorCode.AUTH_REQUIRED)).when(service.auth).authenticateSession(any());
        try {
            runtime.start(); var first = runtime.begin(service.identity, f.command(1)).handle();
            RuntimeFixture.until(() -> runtime.counts().active() == 0);
            assertThat(first.view().errorCode()).isEqualTo(ErrorCode.AUTH_REQUIRED);
            assertThat(runtime.counts().registered()).isZero();
            doReturn(AgentExecutionServiceTests.principal()).when(service.auth).authenticateSession(any());
            assertThat(runtime.begin(service.identity, f.command(1)).accepted()).isTrue();
            RuntimeFixture.until(() -> runtime.counts().active() == 0);
            verify(service.executions, times(1)).insert(any());
            verifyNoInteractions(f.finishes);
        } finally { runtime.stop(); }
    }

    @ParameterizedTest @ValueSource(strings = {"SUCCEEDED", "PARTIAL", "FAILED", "INTERRUPTED"})
    void committedExistingTerminalConflictDoesNotPermanentlyBlockTheConversation(String status) throws Exception {
        var service = new AgentExecutionServiceTests(); service.setup();
        var row = AgentExecutionServiceTests.row(); row.setStatus(status);
        when(service.executions.findClient(any(), any(), any(), any())).thenReturn(row);
        when(service.executions.lockOwned(any(), any(), any(), any())).thenReturn(row);
        when(service.messages.findRole(any(), any(), any(), eq("USER"))).thenReturn(
                new com.shoppilot.backend.entity.ChatMessage(1L, 1L, 701L, 801L, 1L, "USER", "问题", "COMPLETE", null, null, null));
        var f = new RuntimeFixture(); var runtime = runtime(f, service.service);
        try {
            runtime.start(); var handle = runtime.begin(service.identity, f.command(1)).handle();
            RuntimeFixture.until(() -> runtime.counts().active() == 0);
            assertThat(handle.view().errorCode()).isEqualTo(ErrorCode.EXECUTION_ALREADY_EXISTS);
            assertThat(runtime.counts().registered()).isZero();
            assertThat(runtime.begin(service.identity, f.command(1)).accepted()).isTrue();
            RuntimeFixture.until(() -> runtime.counts().active() == 0);
            verify(service.manager, times(2)).commit(any()); verifyNoInteractions(service.grants, f.client, f.finishes);
        } finally { runtime.stop(); }
    }

    @ParameterizedTest @ValueSource(strings = {"write", "commit", "unproven-business"})
    void writeStageOrUnprovenFailuresRemainProtectedWithoutReplay(String failure) throws Exception {
        var service = new AgentExecutionServiceTests(); service.setup();
        if (failure.equals("commit")) doThrow(new TransactionSystemException("private-commit")).when(service.manager).commit(any());
        else doThrow(failure.equals("write") ? new org.springframework.dao.DataAccessResourceFailureException("private-write")
                : new BusinessException(ErrorCode.PARAM_INVALID)).when(service.messages).insert(any());
        var f = new RuntimeFixture(); var runtime = runtime(f, service.service);
        try {
            runtime.start(); runtime.begin(service.identity, f.command(1));
            RuntimeFixture.until(() -> runtime.counts().active() == 0);
            assertThat(runtime.counts().registered()).isEqualTo(1);
            assertThat(runtime.begin(service.identity, f.command(1)).rejection()).isEqualTo(AgentExecutionRuntime.Rejection.PROTECTED_EXECUTION);
            for (int i = 0; i < 5; i++) runtime.scan();
            verify(service.executions, times(1)).insert(any()); verifyNoInteractions(service.grants, f.client, f.finishes);
        } finally { runtime.stop(); }
    }

    @Test void stoppingPublicationCannotPrecedeTheRegistryAtomicBoundary() throws Exception {
        var f = new RuntimeFixture(); var runtime = f.runtime(); runtime.start();
        var field = AgentExecutionRegistry.class.getDeclaredField("lock"); field.setAccessible(true);
        var stopped = new Thread(runtime::stop, "atomic-stop-review");
        try {
            synchronized (field.get(f.ownership.registry)) {
                stopped.start(); RuntimeFixture.until(() -> stopped.getState() == Thread.State.BLOCKED);
                assertThat(runtime.isRunning()).as("STOPPING cannot be published before the admission lock is acquired").isTrue();
            }
        } finally { stopped.join(5000); runtime.stop(); }
        assertThat(stopped.isAlive()).isFalse(); assertThat(runtime.counts().accepting()).isFalse();
    }

    private static AgentExecutionRuntime runtime(RuntimeFixture f, AgentExecutionService service) {
        return new AgentExecutionRuntime(service, f.factory, f.client, f.finishes, f.clock,
                f.ownership, System::nanoTime, java.util.concurrent.locks.LockSupport::parkNanos);
    }
}
