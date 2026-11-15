package com.shoppilot.backend.service;

import com.shoppilot.backend.agent.client.AgentStreamClient;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;

import static org.assertj.core.api.Assertions.*;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

class AgentExecutionRuntimeTests {
    @Test void threeDeadlinesAndConcurrentSupervisionDoNotDuplicateCleanupOrPersistence() throws Exception {
        var f = new RuntimeFixture(); var inputs = new java.util.ArrayList<RuntimeFixture.Input>();
        for (long i = 1; i <= 3; i++) { var input = new RuntimeFixture.Input(f.stream(i)); input.blockRead = true; f.inputs.put(i, input); inputs.add(input); }
        var runtime = f.runtime(); var supervisors = java.util.concurrent.Executors.newFixedThreadPool(2); var go = new CountDownLatch(1);
        try {
            runtime.start(); for (int i = 1; i <= 3; i++) runtime.begin(f.identity, f.command(i));
            for (var input : inputs) assertThat(input.reading.await(5, TimeUnit.SECONDS)).isTrue();
            f.time.set(f.now.plusSeconds(180));
            var first = supervisors.submit(() -> { RuntimeFixture.await(go); for (int i = 0; i < 20; i++) runtime.scan(); });
            var second = supervisors.submit(() -> { RuntimeFixture.await(go); for (int i = 0; i < 20; i++) runtime.scan(); });
            go.countDown(); first.get(5, TimeUnit.SECONDS); second.get(5, TimeUnit.SECONDS);
            RuntimeFixture.until(() -> runtime.counts().active() == 0);
            verify(f.finishes, times(3)).convergeFailure(any(), eq(AgentFinishService.FailureReason.TIMEOUT), isNull());
            verify(f.finishes, never()).finishCollected(any(), any(), any());
            assertThat(inputs).allSatisfy(input -> assertThat(input.closeCalls).hasValue(1));
        } finally { for (var input : inputs) input.release.countDown(); supervisors.shutdownNow(); runtime.stop(); }
    }

    @Test void unknownBlocksAnotherStartInItsConversationBeforeStartCanPerformImplicitRecovery() throws Exception {
        var f = new RuntimeFixture(); doThrow(RuntimeFixture.commitError("UNKNOWN")).when(f.finishes).finishCollected(any(), any(), any());
        var runtime = f.runtime();
        try {
            runtime.start(); runtime.begin(f.identity, f.command(1)); RuntimeFixture.until(() -> runtime.counts().active() == 0);
            assertThat(runtime.begin(f.identity, new com.shoppilot.backend.dto.StartExecutionCommand(701L, "request-2", "问题")).rejection().name()).isEqualTo("PROTECTED_EXECUTION");
            verify(f.executions, times(1)).start(any(), any());
        } finally { runtime.stop(); }
    }

    @Test void confirmedHttpCloseAloneDoesNotReleaseAStillRunningReceiver() throws Exception {
        var f = new RuntimeFixture(); var input = new RuntimeFixture.Input(f.stream(1)); input.blockRead = true; input.wakeOnClose = false; f.inputs.put(1L, input);
        var runtime = f.runtime();
        try {
            runtime.start(); var handle = runtime.begin(f.identity, f.command(1)).handle();
            assertThat(input.reading.await(5, TimeUnit.SECONDS)).isTrue(); f.time.set(f.now.plusSeconds(180)); runtime.scan();
            RuntimeFixture.until(() -> input.closed.get());
            assertThat(handle.view().http()).isEqualTo(AgentStreamClient.CleanupState.CONFIRMED);
            assertThat(runtime.counts().active()).isEqualTo(1); verifyNoInteractions(f.finishes);
            input.release.countDown(); RuntimeFixture.until(() -> runtime.counts().active() == 0);
        } finally { input.release.countDown(); runtime.stop(); }
    }

    @Test void protectedUnknownSurvivesOwnerHandoverInTheSameJvmScope() throws Exception {
        var f = new RuntimeFixture(); doThrow(RuntimeFixture.commitError("UNKNOWN")).when(f.finishes).finishCollected(any(), any(), any());
        var first = f.runtime(); var next = f.runtime();
        try {
            first.start(); first.begin(f.identity, f.command(1)); RuntimeFixture.until(() -> first.counts().active() == 0); first.stop();
            next.start(); assertThat(next.counts().registered()).isEqualTo(1);
            next.begin(f.identity, f.command(1)); RuntimeFixture.until(() -> next.counts().active() == 0);
            verify(f.client, times(1)).newCall(any(), any()); verify(f.finishes, times(1)).finishCollected(any(), any(), any());
        } finally { first.stop(); next.stop(); }
    }

    @Test void registryCapacityRejectsBeforeStartAndUnresolvedRecordsHaveNoHeavyCoordinator() throws Exception {
        var f = new RuntimeFixture(); f.openingFailure = new AgentStreamClient.Failure(AgentStreamClient.FailureKind.CONNECTION_FAILURE, null, AgentStreamClient.CleanupState.CONFIRMED);
        var runtime = f.runtime();
        try {
            runtime.start();
            for (int i = 1; i <= 128; i++) { assertThat(runtime.begin(f.identity, f.command(i)).accepted()).isTrue(); RuntimeFixture.until(() -> runtime.counts().active() == 0); }
            assertThat(runtime.begin(f.identity, f.command(129)).rejection()).isEqualTo(AgentExecutionRuntime.Rejection.REGISTRY_LIMIT);
            verify(f.executions, times(128)).start(any(), any()); verifyNoInteractions(f.finishes);
            var field = AgentExecutionRuntime.class.getDeclaredField("registry"); field.setAccessible(true);
            var registry = (AgentExecutionRegistry)field.get(runtime);
            assertThat(registry.entries()).allSatisfy(entry -> { assertThat(entry.coordinator).isNull(); assertThat(entry.tasks).isEmpty(); });
        } finally { runtime.stop(); }
    }

    @Test void productionRuntimeConnectsStartToOneCoordinatorAndNormalFinish() throws Exception {
        var f = new RuntimeFixture(); var runtime = f.runtime();
        try {
            runtime.start(); var accepted = runtime.begin(f.identity, f.command(1)); assertThat(accepted.accepted()).isTrue();
            RuntimeFixture.until(() -> runtime.counts().registered() == 0);
            verify(f.executions, times(1)).start(eq(f.identity), any()); verify(f.client, times(1)).newCall(any(), any());
            verify(f.finishes, times(1)).finishCollected(eq(f.identity), any(), any()); verify(f.finishes, never()).convergeFailure(any(), any(), any());
            assertThat(accepted.handle().view().decision().persistenceOutcome()).isEqualTo(AgentExecutionCoordinator.PersistenceOutcome.COMMITTED);
        } finally { runtime.stop(); }
    }

    @Test void threePendingStartsConsumeCapacityBeforeAnyDatabaseWorkCanComplete() throws Exception {
        var f = new RuntimeFixture(); var entered = new CountDownLatch(3); var release = new CountDownLatch(1);
        doAnswer(call -> { entered.countDown(); RuntimeFixture.await(release); return f.started(call.getArgument(1)); }).when(f.executions).start(any(), any());
        var runtime = f.runtime();
        try {
            runtime.start(); for (int i = 1; i <= 3; i++) assertThat(runtime.begin(f.identity, f.command(i)).accepted()).isTrue();
            assertThat(entered.await(5, TimeUnit.SECONDS)).isTrue();
            assertThat(runtime.begin(f.identity, f.command(4)).rejection()).isEqualTo(AgentExecutionRuntime.Rejection.ACTIVE_LIMIT);
            verify(f.executions, times(3)).start(any(), any()); verifyNoInteractions(f.client);
        } finally { release.countDown(); runtime.stop(); }
    }

    @Test void sameResultCannotDispatchAgainEvenAfterItsRegistrationWasReclaimed() throws Exception {
        var f = new RuntimeFixture(); var original = f.started(f.command(1)); doReturn(original).when(f.executions).start(any(), any());
        var runtime = f.runtime();
        try {
            runtime.start(); runtime.begin(f.identity, f.command(1)); RuntimeFixture.until(() -> runtime.counts().registered() == 0);
            var duplicate = runtime.begin(f.identity, f.command(1)).handle(); RuntimeFixture.until(() -> runtime.counts().active() == 0);
            verify(f.client, times(1)).newCall(any(), any()); assertThat(runtime.counts().registered()).isEqualTo(1);
            assertThat(duplicate.view().failureCategory()).isEqualTo("IllegalStateException");
            assertThat(duplicate.view().scope()).isNull(); assertThat(original.claim()).isFalse();
        } finally { runtime.stop(); }
    }

    @Test void activeConversationCannotReserveASecondStartBeforeExecutionBinding() throws Exception {
        var f = new RuntimeFixture(); var block = new RuntimeFixture.Input(f.stream(1)); block.blockRead = true; f.inputs.put(1L, block);
        doAnswer(call -> f.started(f.command(1))).when(f.executions).start(any(), any()); var runtime = f.runtime();
        try {
            runtime.start(); runtime.begin(f.identity, f.command(1)); assertThat(block.reading.await(5, TimeUnit.SECONDS)).isTrue();
            var duplicate = runtime.begin(f.identity, f.command(1));
            assertThat(duplicate.rejection()).isEqualTo(AgentExecutionRuntime.Rejection.PROTECTED_EXECUTION);
            assertThat(runtime.counts().active()).isEqualTo(1); assertThat(runtime.counts().registered()).isEqualTo(1);
            verify(f.client, times(1)).newCall(any(), any());
        } finally { block.release.countDown(); runtime.stop(); }
    }

    @ParameterizedTest @ValueSource(strings = {"UNKNOWN", "NO_FINAL_EVIDENCE", "ROLLED_BACK"})
    void evidenceSurvivesResourceRetirementWithoutSecondPersistence(String outcome) throws Exception {
        var f = new RuntimeFixture();
        RuntimeException failure = outcome.equals("NO_FINAL_EVIDENCE") ? new IllegalStateException("private-question-secret") : RuntimeFixture.commitError(outcome);
        doThrow(failure).when(f.finishes).finishCollected(any(), any(), any()); var runtime = f.runtime();
        try {
            runtime.start(); var handle = runtime.begin(f.identity, f.command(1)).handle();
            RuntimeFixture.until(() -> runtime.counts().active() == 0);
            assertThat(handle.view().decision().persistenceOutcome().name()).isEqualTo(outcome);
            assertThat(runtime.counts().registered()).isEqualTo(outcome.equals("ROLLED_BACK") ? 0 : 1);
            for (int i = 0; i < 10; i++) runtime.scan();
            verify(f.finishes, times(1)).finishCollected(any(), any(), any()); verify(f.finishes, never()).convergeFailure(any(), any(), any());
            assertThat(handle.cancel()).isFalse();
        } finally { runtime.stop(); }
    }

    @Test void deadlineSupervisorWakesBlockedReceiveAndPersistsOnlyAfterSafePublication() throws Exception {
        var f = new RuntimeFixture(); var input = new RuntimeFixture.Input(f.stream(1)); input.blockRead = true; f.inputs.put(1L, input);
        var runtime = f.runtime();
        try {
            runtime.start(); var handle = runtime.begin(f.identity, f.command(1)).handle();
            assertThat(input.reading.await(5, TimeUnit.SECONDS)).isTrue(); f.time.set(f.now.plusSeconds(180)); runtime.scan();
            RuntimeFixture.until(() -> runtime.counts().active() == 0);
            assertThat(handle.view().decision().selectedPath()).isEqualTo(AgentExecutionCoordinator.SelectedPath.TIMEOUT_CONVERGENCE);
            verify(f.finishes).convergeFailure(any(), eq(AgentFinishService.FailureReason.TIMEOUT), isNull());
            verify(f.finishes, never()).finishCollected(any(), any(), any());
        } finally { input.release.countDown(); runtime.stop(); }
    }

    @Test void completeEofCanPersistWhileCloseBlocksButKeepsActiveSlot() throws Exception {
        var f = new RuntimeFixture(); var input = new RuntimeFixture.Input(f.stream(1)); input.blockClose = true; f.inputs.put(1L, input);
        var runtime = f.runtime();
        try {
            runtime.start(); var handle = runtime.begin(f.identity, f.command(1)).handle();
            assertThat(input.closing.await(5, TimeUnit.SECONDS)).isTrue(); f.time.set(f.now.plusSeconds(180)); runtime.scan();
            RuntimeFixture.until(() -> handle.view().decision().persistenceOutcome() == AgentExecutionCoordinator.PersistenceOutcome.COMMITTED);
            assertThat(runtime.counts().active()).isEqualTo(1);
            assertThat(handle.view().decision().selectedPath()).isEqualTo(AgentExecutionCoordinator.SelectedPath.NORMAL_FINISH);
            for (int i = 0; i < 10; i++) runtime.scan();
            verify(f.finishes, times(1)).finishCollected(any(), any(), any());
        } finally { input.releaseClose.countDown(); runtime.stop(); }
    }

    @Test void preStreamRejectionIsNotConvergedAndRetainsMinimalUnresolvedRecord() throws Exception {
        var f = new RuntimeFixture(); f.openingFailure = new AgentStreamClient.Failure(AgentStreamClient.FailureKind.CONNECTION_FAILURE, null, AgentStreamClient.CleanupState.CONFIRMED);
        var runtime = f.runtime();
        try {
            runtime.start(); runtime.begin(f.identity, f.command(1)); RuntimeFixture.until(() -> runtime.counts().active() == 0);
            assertThat(runtime.counts().registered()).isEqualTo(1); verifyNoInteractions(f.finishes);
        } finally { runtime.stop(); }
    }
}
