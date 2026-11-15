package com.shoppilot.backend.service;

import com.shoppilot.backend.common.exception.BusinessException;
import com.shoppilot.backend.common.exception.ErrorCode;
import com.shoppilot.backend.dto.StartExecutionCommand;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import static org.assertj.core.api.Assertions.*;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

class AgentExecutionStartEvidenceTests {
    @Test void invalidParametersAreProvenBeforeAnyAuthenticationOrWrite() {
        var f = new AgentExecutionServiceTests(); f.setup();
        var attempt = f.service.startForRuntime(f.identity, new StartExecutionCommand(701L, "bad", ""));
        assertThat(attempt.disposition()).isEqualTo(AgentExecutionService.StartDisposition.DEFINITIVELY_NOT_CREATED);
        assertThat(attempt.failure()).isInstanceOfSatisfying(BusinessException.class,
                e -> assertThat(e.getErrorCode()).isEqualTo(ErrorCode.PARAM_INVALID));
        assertThat(attempt.started()).isNull();
        verifyNoInteractions(f.auth, f.manager, f.conversations, f.executions, f.messages, f.grants);
    }

    @Test void originalAuthenticationFailureIsReturnedWithoutChangingItsPayload() {
        var f = new AgentExecutionServiceTests(); f.setup();
        var original = new BusinessException(ErrorCode.AUTH_REQUIRED);
        doThrow(original).when(f.auth).authenticateSession(any());
        var attempt = f.service.startForRuntime(f.identity, new StartExecutionCommand(701L, "key", "问题"));
        assertThat(attempt.disposition()).isEqualTo(AgentExecutionService.StartDisposition.DEFINITIVELY_NOT_CREATED);
        assertThat(attempt.failure()).isSameAs(original);
        verifyNoInteractions(f.manager, f.conversations, f.executions, f.messages, f.grants);
    }

    @Test void grantFailureAfterCommitIsNeverClassifiedAsNotCreated() {
        var f = new AgentExecutionServiceTests(); f.setup();
        doThrow(new BusinessException(ErrorCode.AUTH_STATE_UNAVAILABLE)).when(f.grants).issue(any(), any());
        var attempt = f.service.startForRuntime(f.identity, new StartExecutionCommand(701L, "key", "问题"));
        assertThat(attempt.disposition()).isEqualTo(AgentExecutionService.StartDisposition.START_OUTCOME_UNKNOWN);
        verify(f.executions).insert(any()); verify(f.manager, times(2)).commit(any());
        assertThat(attempt.failure()).isInstanceOfSatisfying(BusinessException.class,
                e -> assertThat(e.getData()).isEqualTo(java.util.Map.of("execution_id", "801", "status_url", "/api/v1/agent-executions/801")));
    }

    @ParameterizedTest @ValueSource(strings = {"RUNNING", "missing", "bad-id", "missing-status", "unknown-status", "bad-url", "untrusted-terminal"})
    void activeOrUnverifiableConflictIsProtectedAndNeverTreatedAsAStartResult(String kind) throws Exception {
        var f = new RuntimeFixture();
        var conflict = kind.equals("missing") ? null : new AgentExecutionService.ConflictData(kind.equals("bad-id") ? "-1" : "801",
                kind.equals("missing-status") ? null : kind.equals("unknown-status") ? "OTHER" : kind.equals("untrusted-terminal") ? "SUCCEEDED" : "RUNNING",
                kind.equals("bad-url") ? "/wrong" : "/api/v1/agent-executions/801");
        var error = new BusinessException(ErrorCode.EXECUTION_ALREADY_EXISTS, conflict);
        var disposition = kind.equals("untrusted-terminal") ? AgentExecutionService.StartDisposition.START_OUTCOME_UNKNOWN
                : AgentExecutionService.StartDisposition.EXISTING_EXECUTION_CONFLICT;
        doReturn(new AgentExecutionService.StartAttempt(null, disposition, error)).when(f.executions).startForRuntime(any(), any());
        var runtime = f.runtime();
        try {
            runtime.start(); var handle = runtime.begin(f.identity, f.command(1)).handle();
            RuntimeFixture.until(() -> runtime.counts().active() == 0);
            assertThat(runtime.counts().registered()).isEqualTo(1);
            assertThat(handle.view().startDisposition()).isEqualTo(disposition);
            assertThat(handle.view().scope()).isNull();
            if (!kind.equals("untrusted-terminal")) assertThat(handle.view().conflict()).isSameAs(conflict);
            if (kind.equals("RUNNING")) assertThat(f.ownership.registry.entries().get(0).protectedExecutionId).isEqualTo(801L);
            assertThat(runtime.begin(f.identity, f.command(1)).rejection()).isEqualTo(AgentExecutionRuntime.Rejection.PROTECTED_EXECUTION);
            verify(f.executions, times(1)).startForRuntime(any(), any()); verifyNoInteractions(f.client, f.finishes);
        } finally { runtime.stop(); }
    }

    @Test void provenUnusedEntryIsRetiredOnlyAfterItsTaskActuallyExitsAndStaleEvidenceCannotRemoveItsReplacement() throws Exception {
        var registry = new AgentExecutionRegistry(); registry.activate(); var f = new RuntimeFixture();
        var old = registry.reserve(f.identity, f.command(1)).entry();
        var resources = new ExecutionTaskResources(); var entered = new java.util.concurrent.CountDownLatch(1);
        var release = new java.util.concurrent.CountDownLatch(1);
        var evidence = new AgentExecutionService.StartAttempt(null, AgentExecutionService.StartDisposition.DEFINITIVELY_NOT_CREATED,
                new BusinessException(ErrorCode.PARAM_INVALID));
        var task = resources.task(ExecutionTaskResources.Kind.IO, () -> { entered.countDown(); RuntimeFixture.await(release); },
                () -> registry.taskExited(old, ExecutionTaskResources.Kind.IO));
        try {
            assertThat(registry.install(old, task)).isTrue(); assertThat(resources.execute(task)).isTrue(); RuntimeFixture.await(entered);
            registry.startFailed(old, evidence); registry.refresh(old);
            assertThat(registry.counts().active()).isEqualTo(1); assertThat(registry.counts().registered()).isEqualTo(1);
            release.countDown(); RuntimeFixture.until(() -> registry.counts().registered() == 0);
            var next = registry.reserve(f.identity, f.command(1)).entry();
            registry.startFailed(old, evidence); registry.taskExited(old, ExecutionTaskResources.Kind.IO); registry.neverStarted(old);
            assertThat(registry.entries()).containsExactly(next); assertThat(registry.counts().active()).isEqualTo(1);
            registry.neverStarted(next);
        } finally { release.countDown(); resources.shutdown(); assertThat(resources.awaitTermination(5, java.util.concurrent.TimeUnit.SECONDS)).isTrue(); }
    }
}
