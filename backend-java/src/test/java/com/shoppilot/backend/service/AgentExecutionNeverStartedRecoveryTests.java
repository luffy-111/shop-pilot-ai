package com.shoppilot.backend.service;

import com.shoppilot.backend.agent.client.AgentStreamClient;
import com.shoppilot.backend.agent.client.AgentStreamErrorReader;
import com.shoppilot.backend.common.auth.InternalServiceAuthenticator;
import com.shoppilot.backend.config.AgentClientConfig;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import tools.jackson.databind.json.JsonMapper;

import java.io.BufferedInputStream;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.net.InetAddress;
import java.net.ServerSocket;
import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.util.Map;
import java.util.concurrent.ConcurrentLinkedQueue;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.CyclicBarrier;
import java.util.concurrent.FutureTask;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;

import static org.assertj.core.api.Assertions.*;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

class AgentExecutionNeverStartedRecoveryTests {
    @Test void acceptedIoAbortedBeforeRunnableIsReclaimedAndTheSameConversationCanStartInTheNextRuntime() throws Exception {
        var f = new RuntimeFixture(); var registry = spy(f.ownership.registry);
        set(f.ownership, "registry", registry);
        var receipts = observeReceipts(registry);
        try (var peer = new Peer(f.stream(1))) {
            String origin = "http://127.0.0.1:" + peer.listener.getLocalPort();
            var client = spy(new AgentStreamClient(new AgentClientConfig().agentHttpClient(origin), URI.create(origin),
                    new InternalServiceAuthenticator("unit-incoming", "unit-outgoing"), f.clock, new AgentStreamErrorReader(JsonMapper.builder().build())));
            var first = runtime(f, client); var next = runtime(f, client);
            var resources = resources(first); var paused = pauseIoWorker(resources);
            var startEntered = new CountDownLatch(1); var returnStart = new CountDownLatch(1);
            try {
                first.start(); var accepted = first.begin(f.identity, f.command(1)); assertThat(accepted.accepted()).isTrue();
                RuntimeFixture.await(paused.entered); var old = registry.entries().get(0);
                var task = old.tasks.get(ExecutionTaskResources.Kind.IO);
                assertThat(task.finished()).isFalse();
                first.stop();
                assertThat(task.finished()).isTrue(); assertThat(first.counts().active()).isZero();
                assertThat(receipts).hasSize(1); assertThat(receipts.peek().task()).isSameAs(task);
                assertThat(receipts.peek().kind()).isEqualTo(ExecutionTaskResources.ExitKind.CONFIRMED_NEVER_STARTED);
                assertThat(first.counts().registered()).as("a proven unused reservation must not survive shutdown").isZero();
                assertThat(accepted.handle().view().scope()).isNull();
                verify(f.executions, never()).startForRuntime(any(), any()); verifyNoInteractions(f.mapper, f.messages, f.finishes, client);
                verify(registry, never()).attach(any(), any(), any(), any(), any(), any(), any());
                verify(registry, never()).claimDispatch(any(), any()); assertThat(peer.posts).hasValue(0);

                doAnswer(call -> { startEntered.countDown(); RuntimeFixture.await(returnStart); return f.started(call.getArgument(1)); })
                        .when(f.executions).start(any(), any());
                next.start(); assertThat(next.begin(f.identity, f.command(1)).accepted()).isTrue(); RuntimeFixture.await(startEntered);
                var replacement = registry.entries().get(0); assertThat(replacement).isNotSameAs(old);
                paused.release.countDown(); assertThat(resources.awaitTermination(5, TimeUnit.SECONDS)).isTrue();
                assertThat(receipts).hasSize(1);
                assertThat(registry.entries()).containsExactly(replacement); assertThat(next.counts().active()).isEqualTo(1);
                assertThat(peer.posts).hasValue(0);
                returnStart.countDown(); RuntimeFixture.until(() -> next.counts().registered() == 0);
                assertThat(peer.posts).hasValue(1); verify(f.executions, times(1)).startForRuntime(any(), any());
                verify(f.finishes, times(1)).finishCollected(any(), any(), any());
            } finally {
                returnStart.countDown(); paused.release.countDown(); first.stop(); next.stop();
                assertThat(resources.awaitTermination(5, TimeUnit.SECONDS)).isTrue();
            }
        }
    }

    @Test void runningIoKeepsOwnershipAndLateStartUnknownIsNeverReclaimed() throws Exception {
        var f = new RuntimeFixture(); var registry = spy(f.ownership.registry); set(f.ownership, "registry", registry);
        var receipts = observeReceipts(registry); var entered = new CountDownLatch(1); var release = new CountDownLatch(1);
        doAnswer(call -> { entered.countDown(); RuntimeFixture.await(release);
            return new AgentExecutionService.StartAttempt(null, AgentExecutionService.StartDisposition.START_OUTCOME_UNKNOWN,
                    new IllegalStateException("private-start-unknown")); }).when(f.executions).startForRuntime(any(), any());
        var elapsed = new AtomicLong();
        var runtime = new AgentExecutionRuntime(f.executions, f.factory, f.client, f.finishes, f.clock,
                f.ownership, elapsed::get, nanos -> { elapsed.addAndGet(nanos); Thread.yield(); });
        var next = f.runtime();
        try {
            runtime.start(); runtime.begin(f.identity, f.command(1)); RuntimeFixture.await(entered);
            var task = registry.entries().get(0).tasks.get(ExecutionTaskResources.Kind.IO);
            assertThat(task.abortBeforeRun()).isFalse(); assertThat(receipts).isEmpty();
            runtime.stop(); assertThat(elapsed).hasValue(TimeUnit.SECONDS.toNanos(5));
            assertThat(runtime.counts().active()).isEqualTo(1); assertThat(runtime.counts().registered()).isEqualTo(1);
            assertThatThrownBy(next::start).isInstanceOf(IllegalStateException.class);
            release.countDown(); RuntimeFixture.until(() -> runtime.counts().active() == 0);
            assertThat(receipts).hasSize(1); assertThat(receipts.peek().kind()).isEqualTo(ExecutionTaskResources.ExitKind.STARTED_AND_EXITED);
            assertThat(registry.entries().get(0).startDisposition).isEqualTo(AgentExecutionService.StartDisposition.START_OUTCOME_UNKNOWN);
            RuntimeFixture.until(() -> { try { next.start(); return true; } catch (IllegalStateException expected) { return false; } });
            assertThat(next.begin(f.identity, f.command(1)).rejection()).isEqualTo(AgentExecutionRuntime.Rejection.PROTECTED_EXECUTION);
            verify(f.executions, times(1)).startForRuntime(any(), any()); verifyNoInteractions(f.client, f.mapper, f.messages, f.finishes);
        } finally { release.countDown(); runtime.stop(); next.stop(); }
    }

    @Test void abortWinningBeforeRunPublishesOnceAndAnOldReceiptCannotDeleteANewEntry() throws Exception {
        try (var ticket = new Ticket()) {
            var runs = new AtomicInteger(); var task = ticket.install(runs::incrementAndGet);
            assertThat(task.abortBeforeRun()).isTrue(); assertThat(task.abortBeforeRun()).isFalse();
            task.run(); assertThat(ticket.resources.execute(task)).isFalse();
            assertThat(runs).hasValue(0); assertThat(ticket.receipts).hasSize(1);
            var receipt = ticket.receipts.peek(); assertThat(receipt.kind()).isEqualTo(ExecutionTaskResources.ExitKind.CONFIRMED_NEVER_STARTED);
            assertThat(ticket.registry.counts().active()).isZero(); assertThat(ticket.registry.counts().registered()).isZero();
            var next = ticket.registry.reserve().entry();
            var nextTask = ticket.resources.taskWithReceipt(ExecutionTaskResources.Kind.IO, runs::incrementAndGet,
                    evidence -> ticket.registry.taskExited(next, evidence));
            assertThat(ticket.registry.install(next, nextTask)).isTrue();
            ticket.registry.taskExited(ticket.entry, receipt); ticket.registry.taskExited(next, receipt);
            assertThat(ticket.registry.entries()).containsExactly(next); assertThat(ticket.registry.counts().active()).isEqualTo(1);
            assertThat(next.neverStarted).isFalse();
            assertThat(nextTask.finished()).isFalse(); nextTask.abortBeforeRun();
            assertThat(ticket.registry.counts().registered()).isZero(); assertThat(ticket.receipts).hasSize(1);
        }
    }

    @Test void abortingAnAcceptedIoDoesNotRetireAnotherRunningEntry() throws Exception {
        try (var ticket = new Ticket()) {
            var other = ticket.registry.reserve().entry(); var entered = new CountDownLatch(1); var release = new CountDownLatch(1);
            var otherReceipts = new ConcurrentLinkedQueue<ExecutionTaskResources.ExitEvidence>();
            var running = ticket.resources.taskWithReceipt(ExecutionTaskResources.Kind.IO,
                    () -> { entered.countDown(); RuntimeFixture.await(release); },
                    evidence -> { otherReceipts.add(evidence); ticket.registry.taskExited(other, evidence); });
            assertThat(ticket.registry.install(other, running)).isTrue(); assertThat(ticket.resources.execute(running)).isTrue(); RuntimeFixture.await(entered);
            var paused = pauseIoWorker(ticket.resources);
            try {
                var unused = ticket.install(() -> { throw new AssertionError("Aborted task must not run"); });
                assertThat(ticket.resources.execute(unused)).isTrue(); RuntimeFixture.await(paused.entered);
                ticket.resources.abortQueuedWork();
                assertThat(ticket.registry.entries()).containsExactly(other); assertThat(ticket.registry.counts().active()).isEqualTo(1);
                assertThat(running.finished()).isFalse(); assertThat(other.neverStarted).isFalse(); assertThat(otherReceipts).isEmpty();
                assertThat(ticket.receipts).hasSize(1); assertThat(ticket.receipts.peek().kind()).isEqualTo(ExecutionTaskResources.ExitKind.CONFIRMED_NEVER_STARTED);
            } finally { paused.release.countDown(); release.countDown(); }
            ticket.resources.shutdown(); assertThat(ticket.resources.awaitTermination(5, TimeUnit.SECONDS)).isTrue();
            assertThat(otherReceipts).hasSize(1); assertThat(otherReceipts.peek().kind()).isEqualTo(ExecutionTaskResources.ExitKind.STARTED_AND_EXITED);
            assertThat(ticket.registry.entries()).containsExactly(other); assertThat(ticket.registry.counts().active()).isZero();
        }
    }

    @Test void simultaneousRunAndAbortHaveOnlyOneWinnerAndOneTaskBoundReceipt() throws Exception {
        try (var ticket = new Ticket()) {
            var go = new CyclicBarrier(2); var releaseBody = new CountDownLatch(1); var enteredBody = new CountDownLatch(1); var runs = new AtomicInteger();
            var io = (ThreadPoolExecutor) ((Map<?, ?>) get(ticket.resources, "pools")).get(ExecutionTaskResources.Kind.IO);
            io.setThreadFactory(worker -> new Thread(() -> { barrier(go); worker.run(); }, "run-abort-cas-test"));
            var task = ticket.install(() -> { runs.incrementAndGet(); enteredBody.countDown(); RuntimeFixture.await(releaseBody); });
            var aborter = java.util.concurrent.Executors.newSingleThreadExecutor();
            try {
                assertThat(ticket.resources.execute(task)).isTrue();
                var aborted = aborter.submit(() -> { barrier(go); return task.abortBeforeRun(); }).get(5, TimeUnit.SECONDS);
                if (!aborted) {
                    RuntimeFixture.await(enteredBody); assertThat(ticket.receipts).isEmpty();
                    assertThat(ticket.registry.counts().active()).isEqualTo(1);
                }
                releaseBody.countDown(); ticket.resources.shutdown(); assertThat(ticket.resources.awaitTermination(5, TimeUnit.SECONDS)).isTrue();
                assertThat(ticket.receipts).hasSize(1); assertThat(ticket.receipts.peek().task()).isSameAs(task);
                assertThat(ticket.receipts.peek().kind()).isEqualTo(aborted ? ExecutionTaskResources.ExitKind.CONFIRMED_NEVER_STARTED
                        : ExecutionTaskResources.ExitKind.STARTED_AND_EXITED);
                assertThat(runs).hasValue(aborted ? 0 : 1); assertThat(ticket.registry.counts().active()).isZero();
                assertThat(ticket.registry.counts().registered()).isEqualTo(aborted ? 0 : 1);
                assertThat(task.abortBeforeRun()).isFalse(); assertThat(ticket.receipts).hasSize(1);
            } finally { releaseBody.countDown(); aborter.shutdownNow(); assertThat(aborter.awaitTermination(5, TimeUnit.SECONDS)).isTrue(); }
        }
    }

    @ParameterizedTest @ValueSource(booleans = {false, true})
    void normalAndExceptionalBodiesOnlyPublishStartedEvidenceAfterRunnableReturns(boolean fail) throws Exception {
        try (var ticket = new Ticket()) {
            var bodyEnding = new CountDownLatch(1); var returnBody = new CountDownLatch(1);
            var task = ticket.install(() -> {
                try { if (fail) throw new IllegalStateException("private-task-failure"); }
                finally { bodyEnding.countDown(); RuntimeFixture.await(returnBody); }
            });
            try {
                assertThat(ticket.resources.execute(task)).isTrue(); RuntimeFixture.await(bodyEnding);
                assertThat(ticket.receipts).isEmpty(); assertThat(task.finished()).isFalse(); assertThat(task.abortBeforeRun()).isFalse();
            } finally { returnBody.countDown(); }
            ticket.resources.shutdown(); assertThat(ticket.resources.awaitTermination(5, TimeUnit.SECONDS)).isTrue();
            assertThat(ticket.receipts).hasSize(1); assertThat(ticket.receipts.peek().kind()).isEqualTo(ExecutionTaskResources.ExitKind.STARTED_AND_EXITED);
            assertThat(ticket.registry.counts().registered()).isEqualTo(1);
        }
    }

    @Test void cancelledFutureAndThreadInterruptDoNotProveThatTheIoTaskNeverStarted() throws Exception {
        try (var ticket = new Ticket()) {
            var entered = new CountDownLatch(1); var release = new CountDownLatch(1); var interrupted = new CountDownLatch(1);
            var future = new FutureTask<Void>(() -> {
                entered.countDown();
                boolean restoreInterrupt = false;
                while (true) {
                    try { if (!release.await(5, TimeUnit.SECONDS)) throw new AssertionError("Test release timed out"); break; }
                    catch (InterruptedException ignored) { restoreInterrupt = true; interrupted.countDown(); }
                }
                if (restoreInterrupt) Thread.currentThread().interrupt();
                return null;
            });
            var task = ticket.install(future);
            try {
                assertThat(ticket.resources.execute(task)).isTrue(); RuntimeFixture.await(entered);
                assertThat(future.cancel(true)).isTrue(); RuntimeFixture.await(interrupted);
                assertThat(future.isDone()).isTrue(); assertThat(future.isCancelled()).isTrue();
                assertThat(task.abortBeforeRun()).isFalse(); assertThat(task.finished()).isFalse(); assertThat(ticket.receipts).isEmpty();
                assertThat(ticket.registry.counts().active()).isEqualTo(1);
            } finally { release.countDown(); }
            ticket.resources.shutdown(); assertThat(ticket.resources.awaitTermination(5, TimeUnit.SECONDS)).isTrue();
            assertThat(ticket.receipts).hasSize(1); assertThat(ticket.receipts.peek().kind()).isEqualTo(ExecutionTaskResources.ExitKind.STARTED_AND_EXITED);
            assertThat(ticket.registry.counts().active()).isZero(); assertThat(ticket.registry.counts().registered()).isEqualTo(1);
        }
    }

    @ParameterizedTest @ValueSource(strings = {"START_UNKNOWN", "UNKNOWN", "NO_FINAL_EVIDENCE", "scope", "dispatch", "conflict", "protected-id", "http", "failure", "coordinator"})
    void aNeverStartedReceiptCannotOverrideAnyExistingExecutionOrResourceEvidence(String fact) throws Exception {
        try (var ticket = new Ticket()) {
            var f = new RuntimeFixture();
            switch (fact) {
                case "START_UNKNOWN" -> ticket.entry.startDisposition = AgentExecutionService.StartDisposition.START_OUTCOME_UNKNOWN;
                case "UNKNOWN", "NO_FINAL_EVIDENCE" -> ticket.entry.snapshot = new AgentExecutionCoordinator.Snapshot(AgentExecutionCoordinator.Stage.STREAMING,
                        AgentExecutionCoordinator.SelectedPath.NORMAL_FINISH, AgentExecutionCoordinator.PersistenceOutcome.valueOf(fact), null);
                case "scope" -> ticket.entry.scope = new AgentFinishService.ExecutionScope(701L, 1L, RuntimeFixture.ID);
                case "dispatch" -> ticket.entry.dispatchClaimed = true;
                case "conflict" -> ticket.entry.conflict = new AgentExecutionService.ConflictData("1", "RUNNING", "/api/v1/agent-executions/1");
                case "protected-id" -> ticket.entry.protectedExecutionId = 1L;
                case "http" -> ticket.entry.http = AgentStreamClient.CleanupState.UNCONFIRMED;
                case "failure" -> ticket.entry.failureCategory = "UnresolvedFailure";
                case "coordinator" -> ticket.registry.attach(ticket.entry, f.identity, f.started(f.command(1)), f.factory, f.client, f.finishes, f.clock);
                default -> throw new AssertionError("Unknown test case");
            }
            var task = ticket.install(() -> { throw new AssertionError("Aborted body must never run"); });
            assertThat(task.abortBeforeRun()).isTrue();
            assertThat(ticket.receipts.peek().kind()).isEqualTo(ExecutionTaskResources.ExitKind.CONFIRMED_NEVER_STARTED);
            assertThat(ticket.entry.neverStarted).isFalse(); assertThat(ticket.registry.entries()).containsExactly(ticket.entry);
            assertThat(ticket.registry.counts().active()).isEqualTo(fact.equals("http") || fact.equals("coordinator") ? 1 : 0);
            verifyNoInteractions(f.client, f.finishes, f.executions, f.mapper, f.messages);
        }
    }

    @ParameterizedTest @ValueSource(strings = {"UNKNOWN", "NO_FINAL_EVIDENCE"})
    void actualPersistenceUncertaintySurvivesStartedIoExitAndReceiptReplay(String outcome) throws Exception {
        var f = new RuntimeFixture(); var registry = spy(f.ownership.registry); set(f.ownership, "registry", registry);
        var receipts = observeReceipts(registry);
        doThrow(outcome.equals("UNKNOWN") ? RuntimeFixture.commitError("UNKNOWN") : new IllegalStateException("private-finish-failure"))
                .when(f.finishes).finishCollected(any(), any(), any());
        var runtime = f.runtime();
        try {
            runtime.start(); var handle = runtime.begin(f.identity, f.command(1)).handle(); RuntimeFixture.until(() -> runtime.counts().active() == 0);
            var entry = registry.entries().get(0);
            assertThat(handle.view().decision().persistenceOutcome().name()).isEqualTo(outcome);
            var io = receipts.stream().filter(e -> e.task().kind == ExecutionTaskResources.Kind.IO).findFirst().orElseThrow();
            assertThat(io.kind()).isEqualTo(ExecutionTaskResources.ExitKind.STARTED_AND_EXITED);
            registry.taskExited(entry, io); for (int i = 0; i < 5; i++) runtime.scan();
            assertThat(registry.entries()).containsExactly(entry); assertThat(runtime.counts().registered()).isEqualTo(1);
            assertThat(runtime.begin(f.identity, f.command(1)).rejection()).isEqualTo(AgentExecutionRuntime.Rejection.PROTECTED_EXECUTION);
            verify(f.finishes, times(1)).finishCollected(any(), any(), any()); verify(f.finishes, never()).convergeFailure(any(), any(), any());
        } finally { runtime.stop(); }
    }

    @Test void releasingAnUnusedEntryRestoresCapacityWithoutEvictingProtectedOrOtherActiveEntries() throws Exception {
        try (var ticket = new Ticket()) {
            for (int i = 0; i < 126; i++) {
                var protectedEntry = ticket.registry.reserve().entry();
                if (i == 0) protectedEntry.snapshot = new AgentExecutionCoordinator.Snapshot(AgentExecutionCoordinator.Stage.STREAMING,
                        AgentExecutionCoordinator.SelectedPath.NORMAL_FINISH, AgentExecutionCoordinator.PersistenceOutcome.NO_FINAL_EVIDENCE, null);
                else protectedEntry.startDisposition = AgentExecutionService.StartDisposition.START_OUTCOME_UNKNOWN;
                ticket.registry.unresolvedWithoutCoordinator(protectedEntry);
            }
            var other = ticket.registry.reserve().entry();
            assertThat(ticket.registry.counts().registered()).isEqualTo(128); assertThat(ticket.registry.counts().active()).isEqualTo(2);
            assertThat(ticket.registry.reserve().rejection()).isEqualTo(AgentExecutionRegistry.Rejection.REGISTRY_LIMIT);
            ticket.install(() -> { throw new AssertionError("Unused task must not run"); }).abortBeforeRun();
            assertThat(ticket.registry.counts().registered()).isEqualTo(127); assertThat(ticket.registry.counts().active()).isEqualTo(1);
            assertThat(ticket.registry.entries()).contains(other); assertThat(other.active).isTrue();
            assertThat(ticket.registry.entries().stream().filter(e -> e.startDisposition == AgentExecutionService.StartDisposition.START_OUTCOME_UNKNOWN).count()).isEqualTo(125);
            assertThat(ticket.registry.entries().stream().filter(e -> e.snapshot != null
                    && e.snapshot.persistenceOutcome() == AgentExecutionCoordinator.PersistenceOutcome.NO_FINAL_EVIDENCE).count()).isEqualTo(1);
            assertThat(ticket.registry.reserve().entry()).isNotNull(); assertThat(ticket.registry.counts().registered()).isEqualTo(128);
            assertThat(ticket.registry.reserve().rejection()).isEqualTo(AgentExecutionRegistry.Rejection.REGISTRY_LIMIT);
        }
    }

    @Test void exitEvidenceConstructionIsPrivateAndDoesNotExposeMutableOrBusinessPayload() {
        assertThat(ExecutionTaskResources.ExitEvidence.class.getDeclaredConstructors()).allSatisfy(c -> assertThat(java.lang.reflect.Modifier.isPrivate(c.getModifiers())).isTrue());
        assertThat(ExecutionTaskResources.ExitEvidence.class.getDeclaredFields()).allSatisfy(f -> {
            assertThat(java.lang.reflect.Modifier.isPrivate(f.getModifiers())).isTrue(); assertThat(java.lang.reflect.Modifier.isFinal(f.getModifiers())).isTrue();
            assertThat(f.getType()).isIn(ExecutionTaskResources.Task.class, ExecutionTaskResources.ExitKind.class);
        });
    }

    private static ConcurrentLinkedQueue<ExecutionTaskResources.ExitEvidence> observeReceipts(AgentExecutionRegistry registry) {
        var receipts = new ConcurrentLinkedQueue<ExecutionTaskResources.ExitEvidence>();
        doAnswer(call -> { receipts.add(call.getArgument(1)); return call.callRealMethod(); })
                .when(registry).taskExited(any(), any(ExecutionTaskResources.ExitEvidence.class));
        return receipts;
    }
    private static void barrier(CyclicBarrier barrier) {
        try { barrier.await(5, TimeUnit.SECONDS); }
        catch (Exception exception) { throw new AssertionError("Test barrier failed", exception); }
    }
    private static final class Ticket implements AutoCloseable {
        final AgentExecutionRegistry registry = new AgentExecutionRegistry();
        final ExecutionTaskResources resources = new ExecutionTaskResources();
        final AgentExecutionRegistry.Entry entry;
        final ConcurrentLinkedQueue<ExecutionTaskResources.ExitEvidence> receipts = new ConcurrentLinkedQueue<>();
        Ticket() { registry.activate(); entry = registry.reserve().entry(); }
        ExecutionTaskResources.Task install(Runnable body) {
            var task = resources.taskWithReceipt(ExecutionTaskResources.Kind.IO, body, evidence -> { receipts.add(evidence); registry.taskExited(entry, evidence); });
            assertThat(registry.install(entry, task)).isTrue(); return task;
        }
        @Override public void close() throws Exception { resources.shutdown(); assertThat(resources.awaitTermination(5, TimeUnit.SECONDS)).isTrue(); }
    }

    private static AgentExecutionRuntime runtime(RuntimeFixture f, AgentStreamClient client) {
        return new AgentExecutionRuntime(f.executions, f.factory, client, f.finishes, f.clock,
                f.ownership, System::nanoTime, java.util.concurrent.locks.LockSupport::parkNanos);
    }
    private record PausedWorker(CountDownLatch entered, CountDownLatch release) { }
    private static PausedWorker pauseIoWorker(ExecutionTaskResources resources) throws Exception {
        var paused = new PausedWorker(new CountDownLatch(1), new CountDownLatch(1));
        var pools = (Map<?, ?>) get(resources, "pools");
        ((ThreadPoolExecutor) pools.get(ExecutionTaskResources.Kind.IO)).setThreadFactory(worker -> new Thread(() -> {
            paused.entered.countDown(); RuntimeFixture.await(paused.release); worker.run();
        }, "never-started-io-test"));
        return paused;
    }
    private static ExecutionTaskResources resources(AgentExecutionRuntime runtime) throws Exception { return (ExecutionTaskResources) get(runtime, "tasks"); }
    private static Object get(Object target, String name) throws Exception {
        var field = target.getClass().getDeclaredField(name); field.setAccessible(true); return field.get(target);
    }
    private static void set(Object target, String name, Object value) throws Exception {
        var field = target.getClass().getDeclaredField(name); field.setAccessible(true); field.set(target, value);
    }

    private static final class Peer implements AutoCloseable {
        final ServerSocket listener = new ServerSocket(0, 1, InetAddress.getByName("127.0.0.1"));
        final AtomicInteger posts = new AtomicInteger();
        final Thread worker;
        volatile IOException failure;
        Peer(String body) throws IOException {
            worker = new Thread(() -> {
                try (var socket = listener.accept()) {
                    socket.setSoTimeout(5000); var input = new BufferedInputStream(socket.getInputStream());
                    if (!line(input).equals("POST /internal/v1/agent/stream HTTP/1.1")) throw new IOException("Unexpected loopback request");
                    int length = -1; String header;
                    while (!(header = line(input)).isEmpty()) if (header.toLowerCase(java.util.Locale.ROOT).startsWith("content-length:")) length = Integer.parseInt(header.substring(15).strip());
                    if (length < 0 || length > 1048576 || input.readNBytes(length).length != length) throw new IOException("Unexpected loopback body");
                    posts.incrementAndGet(); byte[] bytes = body.getBytes(StandardCharsets.UTF_8);
                    socket.getOutputStream().write(("HTTP/1.1 200 OK\r\nContent-Type: text/event-stream\r\nX-Request-ID: " + RuntimeFixture.ID
                            + "\r\nContent-Length: " + bytes.length + "\r\n\r\n").getBytes(StandardCharsets.US_ASCII));
                    socket.getOutputStream().write(bytes); socket.getOutputStream().flush();
                } catch (IOException exception) { if (!listener.isClosed()) failure = exception; }
            }, "never-started-loopback-test"); worker.start();
        }
        private static String line(BufferedInputStream input) throws IOException {
            var bytes = new ByteArrayOutputStream(); int value;
            while ((value = input.read()) != -1) {
                if (value == '\n') return bytes.toString(StandardCharsets.US_ASCII).stripTrailing();
                if (bytes.size() >= 8192) throw new IOException("Oversized loopback header"); bytes.write(value);
            }
            throw new IOException("Incomplete loopback header");
        }
        @Override public void close() throws Exception { listener.close(); worker.join(5000); assertThat(worker.isAlive()).isFalse(); assertThat(failure).isNull(); }
    }
}
