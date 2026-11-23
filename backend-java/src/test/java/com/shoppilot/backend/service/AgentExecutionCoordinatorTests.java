package com.shoppilot.backend.service;

import com.shoppilot.backend.agent.client.AgentSseReceiver;
import com.shoppilot.backend.agent.client.AgentStreamClient;
import com.shoppilot.backend.agent.sse.B33WireFixture;
import com.shoppilot.backend.common.auth.ExecutionIdentity;
import com.shoppilot.backend.common.exception.BusinessException;
import com.shoppilot.backend.common.exception.ErrorCode;
import com.shoppilot.backend.entity.AgentExecution;
import com.shoppilot.backend.entity.ChatMessage;
import com.shoppilot.backend.mapper.AgentExecutionMapper;
import com.shoppilot.backend.mapper.ChatMessageMapper;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import tools.jackson.databind.json.JsonMapper;

import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.time.Clock;
import java.time.Instant;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.CyclicBarrier;
import java.util.concurrent.FutureTask;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicReference;

import static com.shoppilot.backend.service.AgentExecutionCoordinator.*;
import static org.assertj.core.api.Assertions.*;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

class AgentExecutionCoordinatorTests {
    private static final Instant NOW = Instant.parse("2026-11-15T02:00:00.123Z");
    private static final String ID = "abcdefab-abcd-abcd-abcd-abcdefabcdef";
    private static final JsonMapper JSON = JsonMapper.builder().build();

    @ParameterizedTest
    @ValueSource(strings = {"success", "cancel", "deadline"})
    void realVerificationUsesTheSameDecisionGateAndCannotPersistALateCandidate(String outcome) throws Exception {
        var verdict = mock(AgentResultEvidenceVerifier.class);
        var done = B33WireFixture.done().put("requestId", ID);
        var wire = B33WireFixture.wire("status", B33WireFixture.status(done)) + B33WireFixture.wire("done", done);
        var h = new Harness(wire, 801L, verdict);
        var entered = new CountDownLatch(1);
        var release = new CountDownLatch(1);
        var candidate = new AgentResultEvidenceVerifier.VerifiedCandidate(h.scope, "Java verified", List.of(), List.of());
        when(verdict.verify(same(h.identity), eq(h.scope), eq(h.deadline), any(), any())).thenAnswer(call -> {
            entered.countDown();
            assertThat(release.await(5, TimeUnit.SECONDS)).isTrue();
            return Optional.of(candidate);
        });
        h.open();
        var read = new FutureTask<>(h.coordinator::receive);
        var thread = new Thread(read);
        thread.start();
        try {
            assertThat(entered.await(5, TimeUnit.SECONDS)).isTrue();
            assertThat(h.coordinator.observe()).isEqualTo(SelectedPath.UNDECIDED);
            assertThat(h.coordinator.verifiedCandidate()).isEmpty();
            assertThat(h.coordinator.protocolOutcome()).isEmpty();
            assertThat(h.coordinator.persistSelected()).isEmpty();
            verifyNoInteractions(h.executions);
            if (!outcome.equals("success")) {
                if (outcome.equals("deadline")) h.time.set(h.deadline);
                assertThat(h.coordinator.cancelHandle().request()).isEqualTo(
                        outcome.equals("deadline") ? SelectedPath.TIMEOUT_CONVERGENCE : SelectedPath.TRUSTED_CANCEL_CONVERGENCE);
            }
        } finally {
            release.countDown();
            thread.join(5000);
        }
        read.get(5, TimeUnit.SECONDS);
        assertThat(thread.isAlive()).isFalse();
        assertThat(h.coordinator.verifiedCandidate()).isEqualTo(outcome.equals("success") ? Optional.of(candidate) : Optional.empty());
        assertThat(h.coordinator.snapshot().persistenceOutcome()).isEqualTo(PersistenceOutcome.NOT_STARTED);
        assertThat(h.coordinator.protocolOutcome().orElseThrow().partialAnswer()).isEmpty();
        verifyNoInteractions(h.executions);
        if (outcome.equals("success")) {
            when(h.executions.finishReal(same(h.identity), eq(h.scope), eq(h.deadline), any(), same(verdict)))
                    .thenReturn(new AgentExecutionService.FinishResult(h.row, true, "Java verified"));
            assertThat(h.coordinator.persistSelected().orElseThrow().committedAnswer()).isEqualTo("Java verified");
            verify(h.executions).finishReal(same(h.identity), eq(h.scope), eq(h.deadline), any(), same(verdict));
            verify(h.executions, never()).convergeFailure(any(), any(), any());
        } else {
            assertThat(h.coordinator.persistSelected().orElseThrow().committedAnswer()).isNull();
            verify(h.executions, never()).finishReal(any(), any(), any(), any(), any());
            verify(h.executions).convergeFailure(eq(h.scope), eq(outcome.equals("deadline")
                    ? AgentFinishService.FailureReason.TIMEOUT : AgentFinishService.FailureReason.TRUSTED_USER_CANCEL), isNull());
        }
        assertThat(h.coordinator.persistSelected()).isEmpty();
    }

    @ParameterizedTest @ValueSource(strings = {"SUCCEEDED", "PARTIAL", "FAILED", "INTERRUPTED"})
    void completeEofUsesOriginalCollectorAndNormalFinishForAllFourStatuses(String status) {
        var h = new Harness(stream(status)); h.open(); h.coordinator.receive();
        assertThat(h.coordinator.observe()).isEqualTo(SelectedPath.NORMAL_FINISH);
        assertThat(h.coordinator.snapshot().persistenceOutcome()).isEqualTo(PersistenceOutcome.NOT_STARTED);
        assertThat(h.coordinator.persistSelected()).isPresent();
        var original = h.coordinator.protocolOutcome().orElseThrow().collector();
        verify(h.finish).finishCollected(same(h.identity), eq(h.scope), same(original));
        verify(h.executions).finishBound(same(h.identity), argThat(c -> c.status().equals(status) && c.content().equals("可信中文😀")), eq(ID));
        verify(h.finish, never()).convergeFailure(any(), any(), any());
        assertThat(h.coordinator.snapshot().persistenceOutcome()).isEqualTo(PersistenceOutcome.COMMITTED);
        assertThat(h.coordinator.persistSelected()).isEmpty();
        assertThat(h.coordinator.cancelHandle().request()).isEqualTo(SelectedPath.NORMAL_FINISH);
        h.time.set(NOW.plusSeconds(300)); assertThat(h.coordinator.deadlineSignal()).isEqualTo(SelectedPath.NORMAL_FINISH);
        verify(h.finish, times(1)).finishCollected(any(), any(), any());
    }

    @ParameterizedTest @ValueSource(longs = {-1, 0, 1, 100000})
    void completeEofAlreadyPublishedWinsEvenWhenClockIsAtOrAfterDeadline(long millis) {
        var h = new Harness(stream("SUCCEEDED")); h.open(); h.coordinator.receive();
        h.time.set(h.deadline.plusMillis(millis));
        assertThat(h.coordinator.deadlineSignal()).isEqualTo(SelectedPath.NORMAL_FINISH);
    }

    @ParameterizedTest @ValueSource(longs = {-1, 0, 1})
    void deadlineSignalAlwaysRechecksInjectedClockAndDoesNotTrustEarlyWakeup(long millis) {
        var h = new Harness(prefix()); h.open(); h.time.set(h.deadline.plusMillis(millis));
        assertThat(h.coordinator.deadlineSignal()).isEqualTo(millis < 0 ? SelectedPath.UNDECIDED : SelectedPath.TIMEOUT_CONVERGENCE);
        assertThat(h.coordinator.persistSelected()).isEmpty(); verifyNoInteractions(h.executions);
    }

    @Test void earlyDeadlineSignalDoesNotPoisonLaterCompleteEof() {
        var h = new Harness(stream("SUCCEEDED")); h.open();
        assertThat(h.coordinator.deadlineSignal()).isEqualTo(SelectedPath.UNDECIDED);
        h.coordinator.receive(); assertThat(h.coordinator.observe()).isEqualTo(SelectedPath.NORMAL_FINISH);
    }

    @ParameterizedTest @ValueSource(strings = {"done-only", "bad-tail", "missing", "read", "local-stop"})
    void invalidOrIncompleteEofNeverBecomesNormalFinishOrTrustedUserCancellation(String kind) throws Exception {
        String text = switch (kind) { case "done-only" -> done(1, "SUCCEEDED"); case "bad-tail" -> stream("SUCCEEDED") + "event: delta\ndata: {}"; default -> prefix(); };
        var h = new Harness(text); if (kind.equals("read")) h.input.failRead = true;
        h.open(); if (kind.equals("local-stop")) h.coordinator.closeResources(); h.coordinator.receive();
        assertThat(h.coordinator.observe()).isEqualTo(SelectedPath.STREAM_FAILURE_CONVERGENCE);
        h.coordinator.persistSelected();
        var reason = kind.equals("missing") ? AgentFinishService.FailureReason.MISSING_DONE
                : kind.equals("read") ? AgentFinishService.FailureReason.STREAM_DISCONNECTED : AgentFinishService.FailureReason.STREAM_FAILURE;
        verify(h.finish).convergeFailure(eq(h.scope), eq(reason), any());
        verify(h.finish, never()).finishCollected(any(), any(), any());
    }

    @ParameterizedTest @ValueSource(strings = {"TIMEOUT", "TRUSTED_USER_CANCEL", "STREAM_DISCONNECTED", "MISSING_DONE", "STREAM_FAILURE"})
    void allFrozenReasonsUseOnlyTheExistingConvergenceEntryAndValidatedAnswer(String reason) {
        var h = new Harness(prefix() + (reason.equals("STREAM_FAILURE") ? "bad\n\n" : ""));
        h.input.failRead = reason.equals("STREAM_DISCONNECTED"); h.open();
        if (reason.equals("TIMEOUT")) { h.time.set(h.deadline); h.coordinator.deadlineSignal(); }
        if (reason.equals("TRUSTED_USER_CANCEL")) h.coordinator.cancelHandle().request();
        h.coordinator.receive(); h.coordinator.observe(); h.coordinator.persistSelected();
        verify(h.executions).convergeFailure(eq(h.scope), eq(AgentFinishService.FailureReason.valueOf(reason)), argThat(a -> a.text().equals("可信中文😀") && a.deltaCount() == 1));
        h.coordinator.observe(); h.coordinator.persistSelected();
        verify(h.executions, times(1)).convergeFailure(any(), any(), any());
        verify(h.executions, never()).finishBound(any(), any(), any());
    }

    @Test void noEffectiveDeltaPassesNullRatherThanCreatingAnEmptyAssistantCandidate() {
        var h = new Harness(status() + delta(2, " \t\n")); h.open(); h.coordinator.receive();
        h.coordinator.observe(); h.coordinator.persistSelected();
        verify(h.executions).convergeFailure(eq(h.scope), eq(AgentFinishService.FailureReason.MISSING_DONE), isNull());
    }

    @Test void selectedInterruptionCannotSwitchToNormalFinishWhenCompleteDoneArrivesLater() {
        var h = new Harness(stream("SUCCEEDED")); h.open();
        assertThat(h.coordinator.cancelHandle().request()).isEqualTo(SelectedPath.TRUSTED_CANCEL_CONVERGENCE);
        assertThat(h.coordinator.persistSelected()).isEmpty();
        h.coordinator.receive(); assertThat(h.coordinator.observe()).isEqualTo(SelectedPath.TRUSTED_CANCEL_CONVERGENCE);
        h.coordinator.persistSelected();
        verify(h.finish).convergeFailure(eq(h.scope), eq(AgentFinishService.FailureReason.TRUSTED_USER_CANCEL), any());
        verify(h.finish, never()).finishCollected(any(), any(), any());
    }

    @Test void immutablePublishedPartialAnswerCannotBePollutedByInvalidSuffix() {
        var h = new Harness(prefix() + wire("delta", 2, Map.of("text", "非法后缀")));
        h.open(); h.coordinator.receive(); h.coordinator.observe(); h.coordinator.persistSelected();
        var answer = h.coordinator.protocolOutcome().orElseThrow().partialAnswer().orElseThrow();
        assertThat(answer.text()).isEqualTo("可信中文😀");
        verify(h.finish).convergeFailure(eq(h.scope), any(), same(answer));
    }

    @Test void timeoutIsRecheckedInTheGateEvenWhenCancellationIsTheArrivingSignal() {
        var h = new Harness(prefix()); h.open(); h.time.set(h.deadline);
        assertThat(h.coordinator.cancelHandle().request()).isEqualTo(SelectedPath.TIMEOUT_CONVERGENCE);
        h.coordinator.receive(); h.coordinator.persistSelected();
        verify(h.finish).convergeFailure(eq(h.scope), eq(AgentFinishService.FailureReason.TIMEOUT), any());
    }

    @ParameterizedTest @ValueSource(strings = {"cancel", "deadline", "both"})
    void twoOrThreeConcurrentCandidatesChooseOnlyOnePersistencePath(String competitors) throws Exception {
        var h = new Harness(stream("SUCCEEDED")); h.open();
        int count = competitors.equals("both") ? 3 : 2; var start = new CyclicBarrier(count);
        var tasks = new ArrayList<FutureTask<SelectedPath>>(); var threads = new ArrayList<Thread>();
        tasks.add(new FutureTask<>(() -> { start.await(5, TimeUnit.SECONDS); h.coordinator.receive(); return h.coordinator.observe(); }));
        if (!competitors.equals("deadline")) tasks.add(new FutureTask<>(() -> { start.await(5, TimeUnit.SECONDS); return h.coordinator.cancelHandle().request(); }));
        if (!competitors.equals("cancel")) tasks.add(new FutureTask<>(() -> { start.await(5, TimeUnit.SECONDS); h.time.set(h.deadline); return h.coordinator.deadlineSignal(); }));
        for (var task : tasks) { var t = new Thread(task); threads.add(t); t.start(); }
        try { for (var task : tasks) task.get(5, TimeUnit.SECONDS); } finally { for (var t : threads) t.join(5000); }
        var selected = h.coordinator.snapshot().selectedPath(); assertThat(selected).isNotEqualTo(SelectedPath.UNDECIDED);
        for (var task : tasks) assertThat(task.get()).isEqualTo(selected);
        h.coordinator.persistSelected(); h.coordinator.persistSelected();
        assertThat(mockingDetails(h.executions).getInvocations()).hasSize(1);
    }

    @Test void cancellationAndDeadlineContendWithoutEofAndTimeoutWinsAtTheExactBoundary() throws Exception {
        var h = new Harness(prefix()); h.open(); h.time.set(h.deadline); var start = new CyclicBarrier(2);
        var cancel = new FutureTask<>(() -> { start.await(); return h.coordinator.cancelHandle().request(); });
        var timeout = new FutureTask<>(() -> { start.await(); return h.coordinator.deadlineSignal(); });
        var a = new Thread(cancel); var b = new Thread(timeout); a.start(); b.start();
        try { assertThat(cancel.get(5, TimeUnit.SECONDS)).isEqualTo(SelectedPath.TIMEOUT_CONVERGENCE); assertThat(timeout.get(5, TimeUnit.SECONDS)).isEqualTo(SelectedPath.TIMEOUT_CONVERGENCE); }
        finally { a.join(5000); b.join(5000); }
    }

    @Test void simultaneousPersistenceRequestsInvokeFinishOnlyOnceAndDoNotHoldTheDecisionLock() throws Exception {
        var h = new Harness(stream("SUCCEEDED")); h.open(); h.coordinator.receive(); h.coordinator.observe();
        var entered = new CountDownLatch(1); var release = new CountDownLatch(1);
        doAnswer(call -> { entered.countDown(); await(release); return new AgentExecutionService.FinishResult(h.row, false); }).when(h.executions).finishBound(any(), any(), any());
        var first = new FutureTask<>(h.coordinator::persistSelected); var thread = new Thread(first); thread.start();
        try {
            assertThat(entered.await(5, TimeUnit.SECONDS)).isTrue();
            assertThat(h.coordinator.cancelHandle().request()).isEqualTo(SelectedPath.NORMAL_FINISH);
            assertThat(h.coordinator.snapshot().persistenceOutcome()).isEqualTo(PersistenceOutcome.IN_PROGRESS);
            assertThat(h.coordinator.persistSelected()).isEmpty();
        } finally { release.countDown(); thread.join(5000); }
        assertThat(first.get()).isPresent(); verify(h.executions, times(1)).finishBound(any(), any(), any());
    }

    @ParameterizedTest @ValueSource(strings = {"AUTH_REQUIRED", "ACCOUNT_DISABLED", "EXECUTION_SCOPE_DENIED", "PARAM_INVALID", "AGENT_TIMEOUT", "DATA_SERVICE_UNAVAILABLE"})
    void ordinaryFinishRejectionHasNoFinalTransactionEvidenceAndNeverFallsBack(String code) {
        var h = new Harness(stream("SUCCEEDED")); h.open(); h.coordinator.receive(); h.coordinator.observe();
        var error = new BusinessException(ErrorCode.valueOf(code)); doThrow(error).when(h.executions).finishBound(any(), any(), any());
        assertThatThrownBy(h.coordinator::persistSelected).isSameAs(error);
        assertThat(h.coordinator.snapshot().persistenceOutcome()).isEqualTo(PersistenceOutcome.NO_FINAL_EVIDENCE);
        assertThat(h.coordinator.snapshot().errorCode()).isEqualTo(ErrorCode.valueOf(code));
        assertThat(h.coordinator.persistSelected()).isEmpty(); h.coordinator.cancelHandle().request(); h.time.set(h.deadline); h.coordinator.deadlineSignal();
        verify(h.executions, times(1)).finishBound(any(), any(), any()); verify(h.executions, never()).convergeFailure(any(), any(), any());
    }

    @ParameterizedTest @ValueSource(strings = {"normal:ROLLED_BACK", "normal:UNKNOWN", "failure:ROLLED_BACK", "failure:UNKNOWN"})
    void explicitCommitEvidenceIsRetainedAndNeverRetriedEvenAfterCleanup(String scenario) {
        boolean normal = scenario.startsWith("normal:"); String value = scenario.substring(scenario.indexOf(':') + 1);
        var h = new Harness(normal ? stream("SUCCEEDED") : prefix()); h.open(); h.coordinator.receive(); h.coordinator.observe();
        var error = commitError(value);
        if (normal) doAnswer(call -> { throw error; }).when(h.executions).finishBound(any(), any(), any());
        else doAnswer(call -> { throw error; }).when(h.executions).convergeFailure(any(), any(), any());
        assertThatThrownBy(h.coordinator::persistSelected).isSameAs(error);
        h.coordinator.closeResources(); h.coordinator.cancelHandle().request(); h.time.set(h.deadline); h.coordinator.deadlineSignal();
        assertThat(h.coordinator.snapshot().persistenceOutcome().name()).isEqualTo(value);
        assertThat(h.coordinator.persistSelected()).isEmpty();
        verify(h.executions, times(normal ? 1 : 0)).finishBound(any(), any(), any());
        verify(h.executions, times(normal ? 0 : 1)).convergeFailure(any(), any(), any());
        verify(h.client, times(1)).newCall(any(), any()); verify(h.call, times(1)).open();
    }

    @Test void unexpectedLocalExceptionIsNotInventedAsCommitUnknownOrRollback() {
        var h = new Harness(stream("SUCCEEDED")); h.open(); h.coordinator.receive(); h.coordinator.observe();
        var error = new IllegalStateException("private-exception-secret"); doThrow(error).when(h.executions).finishBound(any(), any(), any());
        assertThatThrownBy(h.coordinator::persistSelected).isSameAs(error);
        assertThat(h.coordinator.snapshot().persistenceOutcome()).isEqualTo(PersistenceOutcome.NO_FINAL_EVIDENCE);
        assertThat(h.coordinator.snapshot().toString()).doesNotContain("private", "可信", "question", "grant");
        assertThat(h.coordinator.persistSelected()).isEmpty();
    }

    @Test void protocolResultCanBeFinishedWhileCloseBlocksWithoutClaimingWorkerOrResourceExit() throws Exception {
        var h = new Harness(stream("SUCCEEDED")); h.open(); h.input.blockClose = true;
        var task = new FutureTask<>(h.coordinator::receive); var thread = new Thread(task); thread.start();
        try {
            assertThat(h.input.closing.await(5, TimeUnit.SECONDS)).isTrue();
            assertThat(h.coordinator.protocolOutcome().orElseThrow().complete()).isTrue();
            assertThat(h.coordinator.resources().worker()).isEqualTo(WorkerState.RUNNING);
            assertThat(h.coordinator.resources().http()).isEqualTo(AgentStreamClient.CleanupState.UNCONFIRMED);
            h.time.set(h.deadline); assertThat(h.coordinator.deadlineSignal()).isEqualTo(SelectedPath.NORMAL_FINISH);
            assertThat(h.coordinator.persistSelected()).isPresent(); assertThat(task.isDone()).isFalse();
            assertThat(h.coordinator.resources().worker()).isEqualTo(WorkerState.RUNNING);
        } finally { h.input.releaseClose.countDown(); thread.join(5000); }
        assertThat(thread.isAlive()).isFalse(); task.get();
        assertThat(h.coordinator.resources().worker()).isEqualTo(WorkerState.BODY_RETURNED);
        assertThat(h.coordinator.resources().carrierThreadAlive()).isFalse();
    }

    @Test void cancellationAndFutureCancellationCannotPublishUnsafePartialOrProveWorkerExit() throws Exception {
        var h = new Harness(prefix()); h.open(); h.input.blockRead = true;
        var task = new FutureTask<>(h.coordinator::receive); var thread = new Thread(task); thread.start();
        try {
            assertThat(h.input.reading.await(5, TimeUnit.SECONDS)).isTrue();
            assertThat(h.coordinator.cancelHandle().request()).isEqualTo(SelectedPath.TRUSTED_CANCEL_CONVERGENCE);
            h.coordinator.closeResources(); task.cancel(false);
            assertThat(task.isCancelled()).isTrue(); assertThat(h.coordinator.protocolOutcome()).isEmpty();
            assertThat(h.coordinator.persistSelected()).isEmpty(); verifyNoInteractions(h.executions);
            assertThat(h.coordinator.resources().worker()).isEqualTo(WorkerState.RUNNING);
            assertThat(h.coordinator.resources().http()).isEqualTo(AgentStreamClient.CleanupState.UNCONFIRMED);
        } finally { h.input.releaseRead.countDown(); thread.join(5000); }
        assertThat(thread.isAlive()).isFalse();
        assertThat(h.coordinator.resources().worker()).isEqualTo(WorkerState.BODY_RETURNED);
        assertThat(h.coordinator.resources().carrierThreadAlive()).isFalse();
        h.coordinator.persistSelected(); verify(h.executions).convergeFailure(eq(h.scope), eq(AgentFinishService.FailureReason.TRUSTED_USER_CANCEL), isNull());
    }

    @Test void cleanupFailureDoesNotChangeCommittedEvidenceOrReleaseUnconfirmedResource() {
        var h = new Harness(stream("SUCCEEDED")); h.input.failClose = true; h.open(); h.coordinator.receive();
        h.coordinator.observe(); h.coordinator.persistSelected(); h.coordinator.closeResources();
        assertThat(h.coordinator.snapshot().persistenceOutcome()).isEqualTo(PersistenceOutcome.COMMITTED);
        assertThat(h.coordinator.resources().http()).isEqualTo(AgentStreamClient.CleanupState.UNCONFIRMED);
        assertThat(h.coordinator.resources().worker()).isEqualTo(WorkerState.BODY_RETURNED);
        assertThat(h.coordinator.resources().carrierThreadAlive()).isTrue();
    }

    @ParameterizedTest @ValueSource(strings = {"factory", "rejected", "header-timeout", "network", "expired"})
    void preStreamFailuresKeepTheirClassificationWithoutConvergingOrRedispatching(String kind) {
        var h = new Harness(prefix());
        if (kind.equals("factory")) when(h.mapper.findOwned(any(), any(), any(), any())).thenThrow(new BusinessException(ErrorCode.PARAM_INVALID));
        else if (kind.equals("header-timeout")) when(h.call.open()).thenReturn(new AgentStreamClient.HeaderTimeout(AgentStreamClient.CleanupState.UNCONFIRMED));
        else when(h.call.open()).thenReturn(new AgentStreamClient.Failure(kind.equals("rejected") ? AgentStreamClient.FailureKind.REJECTED : kind.equals("expired") ? AgentStreamClient.FailureKind.DEADLINE_EXCEEDED : AgentStreamClient.FailureKind.CONNECTION_FAILURE, null, AgentStreamClient.CleanupState.UNCONFIRMED));
        if (kind.equals("factory")) assertThatThrownBy(h.coordinator::open).isInstanceOf(BusinessException.class);
        else assertThat(h.coordinator.open()).isNotInstanceOf(AgentStreamClient.StreamResponse.class);
        h.time.set(h.deadline); h.coordinator.cancelHandle().request(); h.coordinator.deadlineSignal();
        assertThat(h.coordinator.snapshot().selectedPath()).isEqualTo(SelectedPath.UNDECIDED);
        assertThat(h.coordinator.snapshot().stage()).isEqualTo(Stage.PRE_STREAM_FAILED);
        assertThat(h.coordinator.persistSelected()).isEmpty(); verifyNoInteractions(h.executions);
        assertThatThrownBy(h.coordinator::open).isInstanceOf(IllegalStateException.class);
        verify(h.client, atMostOnce()).newCall(any(), any());
        verify(h.call, atMostOnce()).open();
    }

    @Test void cancelBeforeOpeningDoesNotDispatchOrInventAnInterruption() {
        var h = new Harness(prefix()); assertThat(h.coordinator.cancelHandle().request()).isEqualTo(SelectedPath.UNDECIDED);
        assertThat(h.coordinator.open()).isInstanceOfSatisfying(AgentStreamClient.Failure.class, f -> assertThat(f.kind()).isEqualTo(AgentStreamClient.FailureKind.CANCELLED));
        verifyNoInteractions(h.client, h.mapper, h.executions);
    }

    @Test void contextsAndCancellationHandlesCannotAffectAnotherExecution() {
        var first = new Harness(prefix()); var second = new Harness(stream("SUCCEEDED").replace("\"801\"", "\"802\""), 802L); first.open(); second.open();
        first.coordinator.cancelHandle().request();
        assertThat(second.coordinator.snapshot().selectedPath()).isEqualTo(SelectedPath.UNDECIDED);
        second.coordinator.receive(); assertThat(second.coordinator.observe()).isEqualTo(SelectedPath.NORMAL_FINISH);
    }

    @Test void receiverCannotBeRestartedOrUsedBeforeSuccessfulOpening() {
        var h = new Harness(stream("SUCCEEDED")); assertThatThrownBy(h.coordinator::receive).isInstanceOf(IllegalStateException.class);
        h.open(); h.coordinator.receive(); assertThatThrownBy(h.coordinator::receive).isInstanceOf(IllegalStateException.class);
    }

    @Test void protocolPublishedDuringClockReadIsNotLostToAnOlderEofSnapshot() throws Exception {
        var h = new Harness(stream("SUCCEEDED")); h.open(); h.input.blockClose = true;
        var eofReady = new CountDownLatch(1); var releaseEof = new CountDownLatch(1);
        var clockEntered = new CountDownLatch(1); var releaseClock = new CountDownLatch(1);
        h.input.beforeEof = () -> { eofReady.countDown(); await(releaseEof); };
        var receive = new FutureTask<>(h.coordinator::receive); var receiving = new Thread(receive); receiving.start();
        assertThat(eofReady.await(5, TimeUnit.SECONDS)).isTrue();
        when(h.clock.instant()).thenAnswer(call -> { clockEntered.countDown(); await(releaseClock); return h.deadline; });
        var decision = new FutureTask<>(h.coordinator::deadlineSignal); var deciding = new Thread(decision); deciding.start();
        try {
            assertThat(clockEntered.await(5, TimeUnit.SECONDS)).isTrue(); releaseEof.countDown();
            assertThat(h.input.closing.await(5, TimeUnit.SECONDS)).isTrue();
            assertThat(h.coordinator.protocolOutcome().orElseThrow().complete()).isTrue();
            releaseClock.countDown(); assertThat(decision.get(5, TimeUnit.SECONDS)).isEqualTo(SelectedPath.NORMAL_FINISH);
        } finally { releaseEof.countDown(); releaseClock.countDown(); h.input.releaseClose.countDown(); receiving.join(5000); deciding.join(5000); }
        receive.get();
    }

    @Test void receiverThreadCannotRunFinishEvenAfterItHasPublishedTheProtocolOutcome() {
        var h = new Harness(stream("SUCCEEDED")); h.open();
        h.input.beforeClose = () -> {
            assertThat(h.coordinator.protocolOutcome().orElseThrow().complete()).isTrue();
            assertThatThrownBy(h.coordinator::persistSelected).isInstanceOf(IllegalStateException.class);
            verifyNoInteractions(h.executions);
        };
        h.coordinator.receive(); h.coordinator.observe(); assertThat(h.coordinator.persistSelected()).isPresent();
    }

    @Test void deadlineAndCancelSelectedBeforeSnapshotCannotPersistUntilConsumptionStops() throws Exception {
        var h = new Harness(prefix()); h.open(); h.input.blockRead = true;
        var receive = new FutureTask<>(h.coordinator::receive); var receiving = new Thread(receive); receiving.start();
        try {
            assertThat(h.input.reading.await(5, TimeUnit.SECONDS)).isTrue(); h.time.set(h.deadline);
            assertThat(h.coordinator.deadlineSignal()).isEqualTo(SelectedPath.TIMEOUT_CONVERGENCE);
            assertThat(h.coordinator.cancelHandle().request()).isEqualTo(SelectedPath.TIMEOUT_CONVERGENCE);
            assertThat(h.coordinator.persistSelected()).isEmpty(); verifyNoInteractions(h.executions);
            h.coordinator.closeResources();
        } finally { h.input.releaseRead.countDown(); receiving.join(5000); }
        receive.get(); h.coordinator.persistSelected();
        verify(h.executions).convergeFailure(eq(h.scope), eq(AgentFinishService.FailureReason.TIMEOUT), isNull());
    }

    @Test void cancellationDuringFactoryWorkPreventsLaterHttpDispatchWithoutHoldingTheGate() throws Exception {
        var h = new Harness(prefix()); var reading = new CountDownLatch(1); var release = new CountDownLatch(1);
        when(h.mapper.findOwned(any(), any(), any(), any())).thenAnswer(call -> { reading.countDown(); await(release); return h.row; });
        var open = new FutureTask<>(h.coordinator::open); var thread = new Thread(open); thread.start();
        try {
            assertThat(reading.await(5, TimeUnit.SECONDS)).isTrue();
            assertThat(h.coordinator.cancelHandle().request()).isEqualTo(SelectedPath.UNDECIDED);
        } finally { release.countDown(); thread.join(5000); }
        assertThat(open.get()).isInstanceOf(AgentStreamClient.Failure.class); verifyNoInteractions(h.client, h.executions);
    }

    @Test void originalDeadlineCannotBeExtendedByAChangedDatabaseRowOrByDispatch() {
        var h = new Harness(prefix()); h.row.setDeadlineAt(h.deadline.plusSeconds(10));
        assertThatThrownBy(h.coordinator::open).isInstanceOfSatisfying(BusinessException.class, e -> assertThat(e.getErrorCode()).isEqualTo(ErrorCode.EXECUTION_SCOPE_DENIED));
        verifyNoInteractions(h.client, h.executions);
    }

    @Test void localCloseBeforeDispatchDoesNotCreateATrustedCancellationOrANewRequest() {
        var h = new Harness(prefix()); h.coordinator.closeResources();
        assertThat(h.coordinator.open()).isInstanceOf(AgentStreamClient.Failure.class);
        assertThat(h.coordinator.snapshot().selectedPath()).isEqualTo(SelectedPath.UNDECIDED); verifyNoInteractions(h.client, h.executions);
    }

    @Test void opaqueCancelHandleHasNoPublicConstructorOrExecutionIdParameter() {
        assertThat(AgentExecutionCoordinator.CancelHandle.class.getConstructors()).isEmpty();
        assertThat(AgentExecutionCoordinator.CancelHandle.class.getDeclaredMethods()).filteredOn(m -> m.getName().equals("request"))
                .allSatisfy(m -> assertThat(m.getParameterCount()).isZero());
    }

    @ParameterizedTest @ValueSource(strings = {"merchant", "user", "source", "status", "request", "grant"})
    void originalJavaScopeMustBeValidBeforeAnyDispatch(String kind) {
        var h = new Harness(prefix());
        switch (kind) {
            case "merchant" -> h.row.setMerchantId(2L);
            case "user" -> h.row.setUserId(102L);
            case "source" -> h.row.setExecutionSource(null);
            case "status" -> h.row.setStatus("SUCCEEDED");
            case "request" -> h.row.setRequestId("not-an-execution-uuid");
            default -> { }
        }
        var grant = new ExecutionGrantService.IssuedGrant("g".repeat(43), kind.equals("grant") ? 802L : 801L);
        assertThatThrownBy(() -> coordinator(h.identity, new AgentExecutionService.StartResult(h.row, grant),
                new AgentStreamRequestFactory(h.mapper, h.messages, JSON), h.client, h.finish, h.clock)).isInstanceOf(IllegalArgumentException.class);
        verifyNoInteractions(h.client, h.executions);
    }

    private static class Harness {
        final AgentExecution row = new AgentExecution(); final Instant deadline = NOW.plusSeconds(180);
        final ExecutionIdentity identity = new ExecutionIdentity(1L, 101L, new LoginSessionService.SessionIdentity("login:" + "a".repeat(64), "test-snapshot", 101L, 1L, "MERCHANT_ADMIN"));
        final AgentFinishService.ExecutionScope scope;
        final AgentExecutionMapper mapper = mock(AgentExecutionMapper.class); final ChatMessageMapper messages = mock(ChatMessageMapper.class);
        final AgentStreamClient client = mock(AgentStreamClient.class); final AgentStreamClient.Call call = mock(AgentStreamClient.Call.class);
        final AgentExecutionService executions = mock(AgentExecutionService.class); final AgentFinishService finish = spy(new AgentFinishService(executions));
        final AtomicReference<Instant> time = new AtomicReference<>(NOW); final Clock clock = mock(Clock.class);
        final AgentStreamClient.StreamResponse response = mock(AgentStreamClient.StreamResponse.class);
        final TestInput input; final AgentExecutionCoordinator coordinator;
        Harness(String stream) { this(stream, 801L); }
        Harness(String stream, Long executionId) { this(stream, executionId, null); }
        Harness(String stream, Long executionId, AgentResultEvidenceVerifier evidence) {
            scope = new AgentFinishService.ExecutionScope(701L, executionId, ID);
            row.setId(executionId); row.setMerchantId(1L); row.setUserId(101L); row.setConversationId(701L); row.setRequestId(ID);
            row.setExecutionSource("CHAT_API"); row.setStatus("RUNNING"); row.setStartedAt(NOW); row.setDeadlineAt(deadline);
            when(mapper.findOwned(1L, 101L, 701L, executionId)).thenReturn(row);
            when(messages.findRole(1L, 701L, executionId, "USER")).thenReturn(new ChatMessage(5L, 1L, 701L, executionId, 1L, "USER", "可信问题", "COMPLETE", null, NOW, NOW));
            when(messages.findHistoryRounds(any(), any(), any(), any(), any(), anyInt(), anyInt())).thenReturn(List.of());
            when(clock.instant()).thenAnswer(c -> time.get());
            input = new TestInput(stream.getBytes(StandardCharsets.UTF_8)); when(response.body()).thenReturn(input);
            var closing = new AtomicBoolean(); var closed = new AtomicBoolean(); var failed = new AtomicBoolean();
            try {
                doAnswer(c -> { if (closing.compareAndSet(false, true)) { try { input.close(); closed.set(true); } catch (IOException e) { failed.set(true); throw e; } } return null; }).when(response).close();
            } catch (IOException e) { throw new AssertionError(e); }
            when(response.cleanup()).thenAnswer(c -> failed.get() || closing.get() && (!closed.get() || input.readingActive.get()) ? AgentStreamClient.CleanupState.UNCONFIRMED : closed.get() ? AgentStreamClient.CleanupState.CONFIRMED : AgentStreamClient.CleanupState.ACTIVE);
            when(call.cleanup()).thenAnswer(c -> response.cleanup()); when(call.open()).thenReturn(response); when(client.newCall(any(), any())).thenReturn(call);
            when(client.newCall(any(), any(), eq(true))).thenReturn(call);
            when(executions.finishBound(any(), any(), any())).thenAnswer(c -> { row.setStatus(((com.shoppilot.backend.dto.FinishExecutionCommand)c.getArgument(1)).status()); return new AgentExecutionService.FinishResult(row, false); });
            when(executions.convergeFailure(any(), any(), any())).thenAnswer(c -> { row.setStatus("INTERRUPTED"); return new AgentExecutionService.FinishResult(row, false); });
            var registry = new AgentExecutionRegistry(); registry.activate();
            coordinator = registry.attach(registry.reserve().entry(), identity,
                    new AgentExecutionService.StartResult(row, new ExecutionGrantService.IssuedGrant("g".repeat(43), executionId)),
                    new AgentStreamRequestFactory(mapper, messages, JSON), client, finish, clock, evidence);
        }
        void open() { assertThat(coordinator.open()).isSameAs(response); }
    }

    private static AgentExecutionCoordinator coordinator(ExecutionIdentity identity, AgentExecutionService.StartResult started,
            AgentStreamRequestFactory requests, AgentStreamClient client, AgentFinishService finishes, Clock clock) {
        var registry = new AgentExecutionRegistry(); registry.activate();
        return registry.attach(registry.reserve().entry(), identity, started, requests, client, finishes, clock);
    }

    private static class TestInput extends InputStream {
        final CountDownLatch reading = new CountDownLatch(1), releaseRead = new CountDownLatch(1), closing = new CountDownLatch(1), releaseClose = new CountDownLatch(1);
        final AtomicBoolean readingActive = new AtomicBoolean(); boolean blockRead, blockClose, failRead, failClose;
        Runnable beforeEof = () -> { }, beforeClose = () -> { };
        final ByteArrayInputStream delegate;
        TestInput(byte[] bytes) { delegate = new ByteArrayInputStream(bytes); }
        @Override public int read() throws IOException { throw new IOException("Use bounded reads"); }
        @Override public int read(byte[] b, int o, int n) throws IOException {
            readingActive.set(true);
            try {
                if (blockRead) { reading.countDown(); await(releaseRead); return -1; }
                int count = delegate.read(b, o, n); if (count == -1) { beforeEof.run(); if (failRead) throw new IOException("private-read"); } return count;
            } finally { readingActive.set(false); }
        }
        @Override public void close() throws IOException {
            beforeClose.run(); closing.countDown(); if (blockClose) await(releaseClose); if (failClose) throw new IOException("private-cleanup");
        }
    }
    private static void await(CountDownLatch latch) { try { if (!latch.await(5, TimeUnit.SECONDS)) throw new AssertionError("Test coordination timed out"); } catch (InterruptedException e) { Thread.currentThread().interrupt(); throw new AssertionError(e); } }
    private static AgentExecutionService.CommitVerificationException commitError(String value) {
        try {
            var constructor = AgentExecutionService.CommitVerificationException.class.getDeclaredConstructor(AgentExecutionService.CommitOutcome.class);
            constructor.setAccessible(true); return constructor.newInstance(AgentExecutionService.CommitOutcome.valueOf(value));
        } catch (ReflectiveOperationException e) { throw new AssertionError(e); }
    }
    private static String status() { return wire("status", 1, Map.of("stage", "planning", "message", "规划")); }
    private static String delta(long seq, String text) { return wire("delta", seq, Map.of("text", text)); }
    private static String prefix() { return status() + delta(2, "可信中文😀"); }
    private static String stream(String status) { return prefix() + (status.equals("SUCCEEDED") ? done(3, status) : wire("error", 3, Map.of("code", "AGENT_EXECUTION_FAILED", "message", "错误不是正文", "retryable", false)) + done(4, status)); }
    private static String done(long seq, String status) {
        var result = new LinkedHashMap<String, Object>();
        for (var field : List.of("model_provider", "model_name", "prompt_tokens", "completion_tokens", "resolved_context")) result.put(field, null);
        result.put("model_usage", List.of()); result.put("tool_calls", List.of()); result.put("error_code", status.equals("SUCCEEDED") ? null : "AGENT_EXECUTION_FAILED");
        result.put("error_message", status.equals("SUCCEEDED") ? null : "脱敏提示"); return wire("done", seq, Map.of("status", status, "execution_result", result));
    }
    private static String wire(String event, long seq, Map<String, ?> extra) {
        var data = new LinkedHashMap<String, Object>(); data.put("requestId", ID); data.put("execution_id", "801"); data.put("conversation_id", "701");
        data.put("seq", seq); data.put("timestamp", NOW.toString()); data.putAll(extra);
        return "event: " + event + "\ndata: " + JSON.writeValueAsString(data) + "\n\n";
    }
}
