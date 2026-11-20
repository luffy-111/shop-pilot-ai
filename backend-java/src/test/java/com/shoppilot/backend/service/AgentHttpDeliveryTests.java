package com.shoppilot.backend.service;

import com.shoppilot.backend.agent.client.AgentStreamClient;
import com.shoppilot.backend.agent.client.AgentStreamErrorReader;
import com.shoppilot.backend.agent.sse.AgentEvent;
import com.shoppilot.backend.common.exception.BusinessException;
import com.shoppilot.backend.common.exception.ErrorCode;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import java.time.Instant;
import java.util.Map;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.FutureTask;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicLong;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

class AgentHttpDeliveryTests {
    @Test void fullQueueIncludesInFlightFrameAndFailsWithoutDroppingTheBufferedEvents() throws Exception {
        var tick = new AtomicLong();
        var stream = new AgentHttpDelivery(tick::get);
        var other = new AgentHttpDelivery(tick::get);
        for (int seq = 1; seq <= 16; seq++) assertThat(stream.publish(delta(seq))).isTrue();
        assertThat(stream.next(0).event()).isEqualTo(delta(1));
        tick.set(TimeUnit.SECONDS.toNanos(5));
        assertThat(stream.publish(delta(17))).isFalse();
        assertThat(stream.backpressured()).isTrue();
        assertThat(other.next(0).event()).isNull();
        assertThat(other.publish(delta(30))).isTrue();
        stream.written();
        for (int seq = 2; seq <= 16; seq++) {
            assertThat(stream.next(0).event()).isEqualTo(delta(seq));
            stream.written();
        }
        assertThat(stream.next(0).event()).isNull();
        assertThat(other.next(0).event()).isEqualTo(delta(30));
    }

    @ParameterizedTest @ValueSource(strings = {"COMMITTED", "ROLLED_BACK", "UNKNOWN"})
    void deliversTheExactPersistenceEvidenceAndRetainsSlotUntilHttpEnds(String outcome) throws Exception {
        var fixture = new RuntimeFixture();
        doAnswer(call -> {
            if (!outcome.equals("COMMITTED")) throw RuntimeFixture.commitError(outcome);
            var row = fixture.rows.get(1L);
            row.setStatus("SUCCEEDED");
            row.setDurationMs(321L);
            return new AgentExecutionService.FinishResult(row, true);
        }).when(fixture.finishes).finishCollected(any(), any(), any());
        var runtime = fixture.runtime();
        var stream = new AgentHttpDelivery();
        try {
            runtime.start();
            var handle = runtime.begin(fixture.identity, fixture.command(1), stream).handle();
            assertThat(stream.awaitOpen().scope().executionId()).isEqualTo(1L);
            assertThat(stream.next(0).event()).isNull();
            stream.accepted();
            assertThat(stream.next(TimeUnit.SECONDS.toNanos(2)).event()).isInstanceOf(AgentEvent.Status.class);
            stream.written();
            assertThat(stream.next(TimeUnit.SECONDS.toNanos(2)).event()).isInstanceOf(AgentEvent.Delta.class);
            stream.written();
            RuntimeFixture.until(() -> stream.terminal() != null);
            assertThat(stream.terminal().outcome().name()).isEqualTo(outcome);
            if (outcome.equals("COMMITTED")) {
                assertThat(stream.terminal().status()).isEqualTo("SUCCEEDED");
                assertThat(stream.terminal().durationMs()).isEqualTo(321L);
            } else {
                assertThat(stream.terminal().code()).isEqualTo(ErrorCode.PERSISTENCE_FAILED);
            }
            assertThat(handle.view().active()).isTrue();
            stream.httpEnded();
            RuntimeFixture.until(() -> runtime.counts().active() == 0);
            verify(fixture.finishes, times(1)).finishCollected(any(), any(), any());
            verify(fixture.finishes, never()).convergeFailure(any(), any(), any());
        } finally {
            stream.httpEnded();
            runtime.stop();
        }
    }

    @Test void deliversCommittedExecutionLocationOnGrantFailure() throws Exception {
        var fixture = new RuntimeFixture();
        var data = Map.of("execution_id", "88", "status_url", "/api/v1/agent-executions/88");
        doReturn(new AgentExecutionService.StartAttempt(null, AgentExecutionService.StartDisposition.START_OUTCOME_UNKNOWN,
                new BusinessException(ErrorCode.AUTH_STATE_UNAVAILABLE, data))).when(fixture.executions).startForRuntime(any(), any());
        var runtime = fixture.runtime();
        var stream = new AgentHttpDelivery();
        try {
            runtime.start();
            assertThat(runtime.begin(fixture.identity, fixture.command(1), stream).accepted()).isTrue();
            assertThat(stream.awaitOpen()).isNull();
            assertThat(stream.failure().code()).isEqualTo(ErrorCode.AUTH_STATE_UNAVAILABLE);
            assertThat(stream.failure().data()).isEqualTo(data);
            verifyNoInteractions(fixture.client, fixture.finishes);
        } finally {
            stream.httpEnded();
            runtime.stop();
        }
    }

    @Test void downstreamDisconnectUsesTransportFailureInsteadOfUserCancellation() throws Exception {
        var fixture = new RuntimeFixture();
        var input = new RuntimeFixture.Input("");
        input.blockRead = true;
        fixture.inputs.put(1L, input);
        var runtime = fixture.runtime();
        var stream = new AgentHttpDelivery();
        try {
            runtime.start();
            var handle = runtime.begin(fixture.identity, fixture.command(1), stream).handle();
            assertThat(stream.awaitOpen()).isNotNull();
            stream.accepted();
            assertThat(input.reading.await(3, TimeUnit.SECONDS)).isTrue();
            handle.downstreamDisconnected();
            RuntimeFixture.until(() -> stream.terminal() != null);
            assertThat(handle.view().decision().selectedPath())
                    .isEqualTo(AgentExecutionCoordinator.SelectedPath.STREAM_FAILURE_CONVERGENCE);
            assertThat(handle.view().active()).isTrue();
            stream.httpEnded();
            RuntimeFixture.until(() -> runtime.counts().active() == 0);
            verify(fixture.finishes).convergeFailure(any(), eq(AgentFinishService.FailureReason.STREAM_FAILURE), any());
            verify(fixture.finishes, never()).finishCollected(any(), any(), any());
        } finally {
            stream.httpEnded();
            input.release.countDown();
            runtime.stop();
        }
    }

    @ParameterizedTest @ValueSource(strings = {"AUTH_STATE_UNAVAILABLE", "AGENT_UNAVAILABLE", "AGENT_TIMEOUT", "UPSTREAM_PROTOCOL_ERROR"})
    void openingFailuresAreLocatedBeforeAnyPublicEvent(String expected) throws Exception {
        var fixture = new RuntimeFixture();
        var confirmed = AgentStreamClient.CleanupState.CONFIRMED;
        var code = ErrorCode.valueOf(expected);
        fixture.openingFailure = switch (code) {
            case AUTH_STATE_UNAVAILABLE -> new AgentStreamClient.Failure(AgentStreamClient.FailureKind.REJECTED,
                    new AgentStreamErrorReader.Rejection(503, code, RuntimeFixture.ID), confirmed);
            case AGENT_UNAVAILABLE -> new AgentStreamClient.Failure(AgentStreamClient.FailureKind.CONNECTION_FAILURE, null, confirmed);
            case AGENT_TIMEOUT -> new AgentStreamClient.HeaderTimeout(confirmed);
            default -> new AgentStreamClient.Failure(AgentStreamClient.FailureKind.HTTP_PROTOCOL_ERROR, null, confirmed);
        };
        var runtime = fixture.runtime();
        var stream = new AgentHttpDelivery();
        try {
            runtime.start();
            assertThat(runtime.begin(fixture.identity, fixture.command(1), stream).accepted()).isTrue();
            assertThat(stream.awaitOpen()).isNull();
            assertThat(stream.failure().code()).isEqualTo(code);
            assertThat(stream.failure().data()).isEqualTo(Map.of("execution_id", "1", "status_url", "/api/v1/agent-executions/1"));
            assertThat(stream.next(0).event()).isNull();
            verifyNoInteractions(fixture.finishes);
        } finally {
            stream.httpEnded();
            runtime.stop();
        }
    }

    @ParameterizedTest @ValueSource(booleans = {true, false})
    void onlyTrustedJ01TimeoutRejectionReachesPublic504(boolean trusted) throws Exception {
        var fixture = new RuntimeFixture();
        var cleanup = AgentStreamClient.CleanupState.CONFIRMED;
        fixture.openingFailure = trusted
                ? new AgentStreamClient.Failure(AgentStreamClient.FailureKind.REJECTED,
                    new AgentStreamErrorReader.Rejection(504, ErrorCode.AGENT_TIMEOUT, RuntimeFixture.ID), cleanup)
                : new AgentStreamClient.Failure(AgentStreamClient.FailureKind.INVALID_ERROR_ENVELOPE, null, cleanup);
        var runtime = fixture.runtime();
        var stream = new AgentHttpDelivery();
        try {
            runtime.start();
            assertThat(runtime.begin(fixture.identity, fixture.command(1), stream).accepted()).isTrue();
            assertThat(stream.awaitOpen()).isNull();
            assertThat(stream.failure().code().getStatus().value()).isEqualTo(trusted ? 504 : 502);
            assertThat(stream.failure().code()).isEqualTo(trusted ? ErrorCode.AGENT_TIMEOUT : ErrorCode.UPSTREAM_PROTOCOL_ERROR);
            assertThat(stream.failure().data()).isEqualTo(Map.of("execution_id", "1", "status_url", "/api/v1/agent-executions/1"));
            verifyNoInteractions(fixture.finishes);
        } finally {
            stream.httpEnded();
            runtime.stop();
        }
    }

    @ParameterizedTest @ValueSource(booleans = {true, false})
    void singleInFlightWriteIsTimedEvenWithAnEmptyQueueAndAfterProducerExit(boolean producerEnded) throws Exception {
        var fixture = new RuntimeFixture();
        var tick = new AtomicLong();
        var stream = new AgentHttpDelivery(tick::get);
        var input = new RuntimeFixture.Input(producerEnded ? fixture.stream(1L) : "");
        input.blockRead = !producerEnded;
        fixture.inputs.put(1L, input);
        var runtime = fixture.runtime();
        try {
            runtime.start();
            var handle = runtime.begin(fixture.identity, fixture.command(1), stream).handle();
            assertThat(stream.awaitOpen()).isNotNull();
            stream.accepted();
            if (producerEnded) {
                RuntimeFixture.until(() -> stream.terminal() != null);
                stream.next(0);
                stream.written();
                assertThat(stream.next(0).event()).isInstanceOf(AgentEvent.Delta.class);
            } else {
                assertThat(input.reading.await(3, TimeUnit.SECONDS)).isTrue();
            }
            stream.beginWrite();
            tick.set(TimeUnit.SECONDS.toNanos(5) - 1);
            runtime.scan();
            assertThat(stream.stopping()).isFalse();
            tick.incrementAndGet();
            RuntimeFixture.until(stream::stopping);
            assertThat(stream.backpressured()).isTrue();
            if (!producerEnded) {
                assertThat(input.closing.await(3, TimeUnit.SECONDS)).isTrue();
                verify(fixture.finishes, timeout(3000))
                        .convergeFailure(any(), eq(AgentFinishService.FailureReason.STREAM_FAILURE), any());
            }
            stream.servletCompleted();
            assertThat(handle.view().active()).isTrue();
            stream.writeScopeEnded();
            RuntimeFixture.until(() -> runtime.counts().active() == 0);
        } finally {
            stream.writeScopeEnded();
            stream.servletCompleted();
            input.release.countDown();
            runtime.stop();
        }
    }

    @Test void shorterWriteProgressStartsAFreshStallWindowAndCompletionRequiresBothReceipts() throws Exception {
        var tick = new AtomicLong();
        var stream = new AgentHttpDelivery(tick::get);
        stream.beginWrite();
        tick.set(TimeUnit.SECONDS.toNanos(4));
        assertThat(stream.expireBackpressure()).isFalse();
        stream.written();
        stream.beginWrite();
        tick.set(TimeUnit.SECONDS.toNanos(8));
        assertThat(stream.expireBackpressure()).isFalse();
        stream.written();
        assertThat(stream.backpressured()).isFalse();
    }

    @Test void heartbeatStallKeepsItsOriginalDeadlineAcrossEnqueueAndWakeups() throws Exception {
        var tick = new AtomicLong();
        var stream = new AgentHttpDelivery(tick::get);
        stream.beginWrite();

        tick.set(TimeUnit.MILLISECONDS.toNanos(4900));
        assertThat(stream.expireBackpressure()).isFalse();
        assertThat(stream.publish(delta(1))).isTrue();
        stream.writePossible();
        assertThat(stream.publish(delta(2))).isTrue();
        tick.set(TimeUnit.SECONDS.toNanos(5) - 1);
        assertThat(stream.expireBackpressure()).isFalse();
        tick.incrementAndGet();
        assertThat(stream.expireBackpressure()).isTrue();
        assertThat(stream.backpressured()).isTrue();
    }

    @ParameterizedTest @ValueSource(booleans = {true, false})
    void heartbeatProgressAllowsFreshBudgetForBusinessQueuedBeforeOrAfterCompletion(boolean queuedBeforeCompletion)
            throws Exception {
        var tick = new AtomicLong();
        var stream = new AgentHttpDelivery(tick::get);
        stream.beginWrite();
        tick.set(TimeUnit.MILLISECONDS.toNanos(3900));
        if (queuedBeforeCompletion) assertThat(stream.publish(delta(1))).isTrue();
        tick.set(TimeUnit.SECONDS.toNanos(4));
        stream.written();
        if (!queuedBeforeCompletion) {
            tick.set(TimeUnit.MILLISECONDS.toNanos(4500));
            assertThat(stream.publish(delta(1))).isTrue();
        }

        long deadline = TimeUnit.MILLISECONDS.toNanos(queuedBeforeCompletion ? 9000 : 9500);
        tick.set(deadline - 1);
        assertThat(stream.next(0).event()).isEqualTo(delta(1));
        stream.beginWrite();
        assertThat(stream.expireBackpressure()).isFalse();
        tick.incrementAndGet();
        assertThat(stream.expireBackpressure()).isTrue();
    }

    @ParameterizedTest @ValueSource(booleans = {true, false})
    void concurrentBeginWriteAndPublishPreserveTheFirstPendingInterval(boolean heartbeatFirst) throws Exception {
        var tick = new AtomicLong();
        var firstClockRead = new CountDownLatch(1);
        var releaseFirstOperation = new CountDownLatch(1);
        var stream = new AgentHttpDelivery(() -> {
            long now = tick.get();
            if (firstClockRead.getCount() != 0) {
                firstClockRead.countDown();
                RuntimeFixture.await(releaseFirstOperation);
            }
            return now;
        });
        var event = delta(1);
        var first = new FutureTask<Void>(() -> {
            if (heartbeatFirst) stream.beginWrite();
            else assertThat(stream.publish(event)).isTrue();
            return null;
        });
        var second = new FutureTask<Void>(() -> {
            if (heartbeatFirst) assertThat(stream.publish(event)).isTrue();
            else stream.beginWrite();
            return null;
        });
        var competingThread = new Thread(second);
        try {
            new Thread(first).start();
            assertThat(firstClockRead.await(3, TimeUnit.SECONDS)).isTrue();
            tick.set(TimeUnit.MILLISECONDS.toNanos(4900));
            competingThread.start();
            RuntimeFixture.until(() -> competingThread.getState() == Thread.State.BLOCKED);
            releaseFirstOperation.countDown();
            first.get(3, TimeUnit.SECONDS);
            second.get(3, TimeUnit.SECONDS);
            assertThat(stream.expireBackpressure()).isFalse();
            tick.set(TimeUnit.SECONDS.toNanos(5));
            assertThat(stream.expireBackpressure()).isTrue();
        } finally {
            releaseFirstOperation.countDown();
        }
    }

    @Test void stalledHeartbeatWithQueuedBusinessStartsCleanupButRetainsSlotUntilWriterExits() throws Exception {
        var fixture = new RuntimeFixture();
        var tick = new AtomicLong();
        var stream = new AgentHttpDelivery(tick::get);
        var input = new RuntimeFixture.Input("");
        input.blockRead = true;
        fixture.inputs.put(1L, input);
        var runtime = fixture.runtime();
        var writeStarted = new CountDownLatch(1);
        var releaseWrite = new CountDownLatch(1);
        var writer = Executors.newSingleThreadExecutor();
        try {
            runtime.start();
            var handle = runtime.begin(fixture.identity, fixture.command(1), stream).handle();
            assertThat(stream.awaitOpen()).isNotNull();
            stream.accepted();
            assertThat(input.reading.await(3, TimeUnit.SECONDS)).isTrue();
            var write = writer.submit(() -> {
                stream.beginWrite();
                try {
                    writeStarted.countDown();
                    RuntimeFixture.await(releaseWrite);
                } finally {
                    stream.writeScopeEnded();
                }
                return null;
            });
            assertThat(writeStarted.await(3, TimeUnit.SECONDS)).isTrue();
            tick.set(TimeUnit.MILLISECONDS.toNanos(4900));
            assertThat(stream.publish(delta(1))).isTrue();
            runtime.scan();
            assertThat(stream.stopping()).isFalse();
            assertThat(input.closing.getCount()).isEqualTo(1L);

            tick.set(TimeUnit.SECONDS.toNanos(5));
            runtime.scan();
            assertThat(input.closing.await(3, TimeUnit.SECONDS)).isTrue();
            assertThat(stream.backpressured()).isTrue();
            RuntimeFixture.until(input.closed::get);
            RuntimeFixture.until(() -> stream.terminal() != null);
            assertThat(handle.view().active()).isTrue();
            stream.servletCompleted();
            assertThat(handle.view().active()).isTrue();

            releaseWrite.countDown();
            write.get(3, TimeUnit.SECONDS);
            RuntimeFixture.until(() -> runtime.counts().active() == 0);
        } finally {
            releaseWrite.countDown();
            input.release.countDown();
            stream.servletCompleted();
            stream.writeScopeEnded();
            writer.shutdownNow();
            runtime.stop();
        }
    }

    @Test void disconnectWhileFinishIsRunningDoesNotReleaseItsOwnership() throws Exception {
        var fixture = new RuntimeFixture();
        var entered = new CountDownLatch(1);
        var release = new CountDownLatch(1);
        doAnswer(call -> {
            entered.countDown();
            RuntimeFixture.await(release);
            var row = fixture.rows.get(1L);
            row.setStatus("SUCCEEDED");
            return new AgentExecutionService.FinishResult(row, true);
        }).when(fixture.finishes).finishCollected(any(), any(), any());
        var runtime = fixture.runtime();
        var stream = new AgentHttpDelivery();
        try {
            runtime.start();
            var handle = runtime.begin(fixture.identity, fixture.command(1), stream).handle();
            assertThat(stream.awaitOpen()).isNotNull();
            stream.accepted();
            assertThat(entered.await(3, TimeUnit.SECONDS)).isTrue();
            handle.downstreamDisconnected();
            stream.httpEnded();
            assertThat(handle.view().decision().persistenceOutcome())
                    .isEqualTo(AgentExecutionCoordinator.PersistenceOutcome.IN_PROGRESS);
            assertThat(handle.view().active()).isTrue();
            release.countDown();
            RuntimeFixture.until(() -> runtime.counts().active() == 0);
            assertThat(stream.terminal().outcome()).isEqualTo(AgentExecutionCoordinator.PersistenceOutcome.COMMITTED);
            verify(fixture.finishes, times(1)).finishCollected(any(), any(), any());
            verify(fixture.finishes, never()).convergeFailure(any(), any(), any());
        } finally {
            release.countDown();
            stream.httpEnded();
            runtime.stop();
        }
    }

    private static AgentEvent.Delta delta(long seq) {
        return new AgentEvent.Delta(new AgentEvent.Header("id", "1", "2", seq, Instant.EPOCH), "测试");
    }
}
