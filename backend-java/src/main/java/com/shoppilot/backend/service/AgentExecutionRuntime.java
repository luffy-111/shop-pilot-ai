package com.shoppilot.backend.service;

import com.shoppilot.backend.agent.client.AgentStreamClient;
import com.shoppilot.backend.agent.client.AgentSseReceiver;
import com.shoppilot.backend.common.auth.ExecutionIdentity;
import com.shoppilot.backend.dto.StartExecutionCommand;
import com.shoppilot.backend.config.CoordinatedApplicationContextFactory;
import com.shoppilot.backend.common.exception.BusinessException;
import com.shoppilot.backend.common.exception.ErrorCode;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.context.SmartLifecycle;
import org.springframework.context.ApplicationContext;
import org.springframework.context.ApplicationContextAware;

import java.time.Clock;
import java.util.Map;
import java.util.Objects;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.ConcurrentLinkedQueue;
import java.util.concurrent.atomic.AtomicReference;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.locks.LockSupport;
import java.util.function.LongConsumer;
import java.util.function.LongSupplier;

/** 唯一内部运行入口。正常 Finish、Grant 及 Recovery 仍由各原服务负责。 */
public final class AgentExecutionRuntime implements SmartLifecycle, ApplicationContextAware {
    public enum Rejection { DISABLED, STOPPING, ACTIVE_LIMIT, REGISTRY_LIMIT, TASK_REJECTED, PROTECTED_EXECUTION }
    public record Admission(Handle handle, Rejection rejection) { public boolean accepted() { return handle != null; } }
    private static final Logger LOG = LoggerFactory.getLogger(AgentExecutionRuntime.class);
    /** 同 JVM 切换 Spring Context 也继承受保护登记，不能借重建 Runtime 清空 UNKNOWN。 */
    static final class JvmOwnership {
        final AtomicReference<AgentExecutionRuntime> owner = new AtomicReference<>();
        final AgentExecutionRegistry registry = new AgentExecutionRegistry();
    }
    private static final JvmOwnership JVM = new JvmOwnership();
    private final Object lifecycle = new Object();
    private final JvmOwnership ownership;
    private final AgentExecutionRegistry registry;
    private final ExecutionTaskResources tasks = new ExecutionTaskResources();
    private final AgentExecutionSupervisor supervisor = new AgentExecutionSupervisor(this::releaseOwnerIfStopped);
    private final AgentExecutionService executions;
    private final AgentStreamRequestFactory requests;
    private final AgentStreamClient client;
    private final AgentFinishService finishes;
    private final AgentResultEvidenceVerifier evidence;
    private final Clock clock;
    private final LongConsumer park;
    private ApplicationShutdownDeadline shutdown;
    private volatile ApplicationShutdownDeadline.Participant shutdownOwner;
    private final ConcurrentLinkedQueue<Runnable> stopCallbacks = new ConcurrentLinkedQueue<>();
    private final AtomicBoolean stopCompleted = new AtomicBoolean();
    private volatile boolean running, stopping, shutdownPrepared;
    private boolean acquiredOwnership;

    public AgentExecutionRuntime(AgentExecutionService executions, AgentStreamRequestFactory requests,
            AgentStreamClient client, AgentFinishService finishes, Clock clock) {
        this(executions, requests, client, finishes, clock, JVM, System::nanoTime, LockSupport::parkNanos);
    }
    public AgentExecutionRuntime(AgentExecutionService executions, AgentStreamRequestFactory requests,
            AgentStreamClient client, AgentFinishService finishes, Clock clock, AgentResultEvidenceVerifier evidence) {
        this(executions, requests, client, finishes, clock, JVM, System::nanoTime, LockSupport::parkNanos,
                Objects.requireNonNull(evidence));
    }
    AgentExecutionRuntime(AgentExecutionService executions, AgentStreamRequestFactory requests,
            AgentStreamClient client, AgentFinishService finishes, Clock clock, JvmOwnership ownership,
            LongSupplier monotonic, LongConsumer park) {
        this(executions, requests, client, finishes, clock, ownership, monotonic, park, null);
    }
    private AgentExecutionRuntime(AgentExecutionService executions, AgentStreamRequestFactory requests,
            AgentStreamClient client, AgentFinishService finishes, Clock clock, JvmOwnership ownership,
            LongSupplier monotonic, LongConsumer park, AgentResultEvidenceVerifier evidence) {
        this.executions = executions; this.requests = requests; this.client = client; this.finishes = finishes;
        this.evidence = evidence;
        this.clock = clock; this.shutdown = new ApplicationShutdownDeadline(monotonic); this.park = park;
        this.ownership = ownership; registry = ownership.registry;
    }

    @Autowired(required = false)
    void useShutdownDeadline(ApplicationShutdownDeadline shutdown) {
        synchronized (lifecycle) {
            if (running || stopping) throw new IllegalStateException("Cannot replace an active shutdown owner");
            this.shutdown = shutdown;
        }
    }

    @Override public void setApplicationContext(ApplicationContext context) {
        if (context.getParent() != null) throw new IllegalStateException("Agent runtime must belong to the root context");
        useShutdownDeadline(CoordinatedApplicationContextFactory.managedDeadline(context)
                .orElseThrow(() -> new IllegalStateException("Agent runtime requires a coordinated context")));
    }

    @Override public void start() {
        synchronized (lifecycle) {
            if (running) return;
            if (stopping) throw new IllegalStateException("Agent runtime cannot restart");
            if (!ownership.owner.compareAndSet(null, this)) throw new IllegalStateException("Another JVM agent runtime owns execution admission");
            shutdownOwner = shutdown.participate(this::requestStop, this::observeStop);
            if (shutdownOwner == null) {
                ownership.owner.compareAndSet(this, null);
                throw new IllegalStateException("Application is stopping");
            }
            acquiredOwnership = true;
            registry.activate(); running = true; supervisor.start(this::scan);
        }
    }

    /** 不接受旧 StartResult、外部 executionId 或 Python 身份，容量预留先于原 Start。 */
    public Admission begin(ExecutionIdentity identity, StartExecutionCommand command) {
        return begin(identity, command, null);
    }

    public Admission begin(ExecutionIdentity identity, StartExecutionCommand command, AgentHttpDelivery delivery) {
        Objects.requireNonNull(identity); Objects.requireNonNull(command).validate();
        if (!running) return new Admission(null, stopping ? Rejection.STOPPING : Rejection.DISABLED);
        var admission = shutdown.tryEnter();
        if (admission == null) return new Admission(null, Rejection.STOPPING);
        try (admission) {
            var reserved = registry.reserve(identity, command);
            if (reserved.entry() == null) return new Admission(null, Rejection.valueOf(reserved.rejection().name()));
            var entry = reserved.entry();
            if (!submit(entry, ExecutionTaskResources.Kind.IO, () -> runExecution(entry, identity, command, delivery), delivery)) {
                registry.neverStarted(entry); return new Admission(null, Rejection.TASK_REJECTED);
            }
            return new Admission(new Handle(entry, delivery), null);
        }
    }

    public final class Handle {
        private final AgentExecutionRegistry.Entry entry;
        private final AgentHttpDelivery delivery;
        private Handle(AgentExecutionRegistry.Entry entry, AgentHttpDelivery delivery) {
            this.entry = entry; this.delivery = delivery;
        }
        public AgentExecutionRegistry.View view() { return registry.view(entry); }
        public boolean cancel() { return registry.requestCancel(entry); }
        public void downstreamDisconnected() {
            if (delivery == null) return;
            delivery.detach();
            var coordinator = registry.coordinator(entry);
            if (coordinator != null) stopTransport(entry, coordinator);
        }
        @Override public String toString() { return "AgentExecutionHandle[内容已脱敏]"; }
    }
    public AgentExecutionRegistry.Counts counts() { return registry.counts(); }

    void reconcileRecovery(AgentExecutionService.RecoveryProof proof) {
        registry.reconcileRecovery(proof);
    }

    private void runExecution(AgentExecutionRegistry.Entry entry, ExecutionIdentity identity, StartExecutionCommand command,
                              AgentHttpDelivery delivery) {
        if (registry.cancelled(entry) || (delivery != null && delivery.detached())) { registry.neverStarted(entry); return; }
        long executionStartNanos = System.nanoTime();
        AgentFinishService.ExecutionScope scope = null;
        boolean context = command.turn() != null;
        try {
            var attempt = executions.startForRuntime(identity, command);
            long admissionMs = Math.max(0L, TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - executionStartNanos));
            if (attempt.failure() != null) {
                registry.startFailed(entry, attempt);
                if (delivery != null) delivery.failed(requestFailure(attempt.failure(), null, context));
                return;
            }
            var started = attempt.started();
            var row = started.execution();
            scope = new AgentFinishService.ExecutionScope(row.getConversationId(), row.getId(), row.getRequestId());
            if (started.grant() == null && "CLARIFY_CLOSED".equals(row.getStatus())) {
                if (delivery != null) {
                    delivery.opened(new AgentHttpDelivery.Open(scope, row.getDeadlineAt()));
                    delivery.finished(new AgentHttpDelivery.Terminal(AgentExecutionCoordinator.PersistenceOutcome.COMMITTED,
                            row.getStatus(), row.getDurationMs(), null, null, null, false,
                            com.shoppilot.backend.context.TurnContextService.ABANDONED));
                    delivery.awaitHttpEnd();
                }
                registry.neverStarted(entry);
                return;
            }
            var coordinator = registry.attach(entry, identity, started, requests, client, finishes, clock, evidence);
            if (coordinator == null) return;
            coordinator.recordAdmission(executionStartNanos, admissionMs);
            coordinator.attachDelivery(delivery);
            if (!registry.claimDispatch(entry, coordinator)) return;
            if (registry.cancelled(entry)) coordinator.cancelHandle().request();
            if (delivery != null && delivery.detached()) coordinator.preventDispatchAfterDisconnect();
            var opened = coordinator.open();
            if (opened instanceof AgentStreamClient.StreamResponse) {
                if (delivery != null) {
                    delivery.opened(new AgentHttpDelivery.Open(scope, row.getDeadlineAt()));
                    if (!delivery.awaitAccepted()) stopTransport(entry, coordinator);
                }
                try { coordinator.receive(); }
                finally { if (delivery != null) delivery.awaitHttpEnd(); }
            } else {
                registry.openingFailure(entry, opened);
                if (delivery != null) delivery.failed(upstreamFailure(opened, scope, context));
            }
        } catch (RuntimeException exception) {
            registry.failure(entry, exception);
            if (delivery != null) delivery.failed(requestFailure(exception, scope, context));
        }
    }

    private void stopTransport(AgentExecutionRegistry.Entry entry, AgentExecutionCoordinator coordinator) {
        coordinator.preventDispatchAfterDisconnect();
        var stage = coordinator.snapshot().stage();
        if (stage == AgentExecutionCoordinator.Stage.STREAMING || stage == AgentExecutionCoordinator.Stage.OPENING) {
            cleanup(entry, coordinator);
        }
    }

    private static AgentHttpDelivery.Failure requestFailure(RuntimeException failure, AgentFinishService.ExecutionScope scope, boolean context) {
        if (failure instanceof BusinessException business) {
            Object data = business.getData();
            if (data instanceof AgentExecutionService.ConflictData || business.getErrorCode() == ErrorCode.AUTH_STATE_UNAVAILABLE) {
                return new AgentHttpDelivery.Failure(business.getErrorCode(), data != null ? data : location(scope, context), null);
            }
            return new AgentHttpDelivery.Failure(business.getErrorCode(), location(scope, context), null);
        }
        return new AgentHttpDelivery.Failure(ErrorCode.INTERNAL_ERROR, location(scope, context), null);
    }

    private static AgentHttpDelivery.Failure upstreamFailure(AgentStreamClient.Result result, AgentFinishService.ExecutionScope scope, boolean context) {
        ErrorCode code = ErrorCode.AGENT_TIMEOUT;
        String requestId = null;
        if (result instanceof AgentStreamClient.Failure failure) {
            code = switch (failure.kind()) {
                case DEADLINE_EXCEEDED -> ErrorCode.AGENT_TIMEOUT;
                case CONNECTION_FAILURE -> ErrorCode.AGENT_UNAVAILABLE;
                case READ_INTERRUPTED, HTTP_PROTOCOL_ERROR, INVALID_ERROR_ENVELOPE -> ErrorCode.UPSTREAM_PROTOCOL_ERROR;
                case LOCAL_REQUEST_ERROR -> ErrorCode.INTERNAL_ERROR;
                case CANCELLED -> ErrorCode.AGENT_UNAVAILABLE;
                case REJECTED -> switch (failure.rejection().code()) {
                    case AUTH_STATE_UNAVAILABLE, PARAM_INVALID, AGENT_TIMEOUT -> failure.rejection().code();
                    default -> ErrorCode.UPSTREAM_PROTOCOL_ERROR;
                };
            };
            if (code == ErrorCode.AUTH_STATE_UNAVAILABLE) requestId = failure.rejection().requestId();
        }
        return new AgentHttpDelivery.Failure(code, location(scope, context), requestId);
    }

    private static Object location(AgentFinishService.ExecutionScope scope, boolean context) {
        return scope == null ? null : Map.of("execution_id", scope.executionId().toString(),
                "status_url", "/api/" + (context ? "v2" : "v1") + "/agent-executions/" + scope.executionId());
    }

    void scan() {
        if (!running || shutdown.closing()) return;
        for (var entry : registry.entries()) {
            try {
                var coordinator = registry.coordinator(entry);
                if (coordinator != null) {
                    var delivery = coordinator.delivery();
                    if (delivery != null && delivery.expireBackpressure()) stopTransport(entry, coordinator);
                    var selected = coordinator.observe();
                    if (selected != AgentExecutionCoordinator.SelectedPath.UNDECIDED) {
                        if (selected != AgentExecutionCoordinator.SelectedPath.NORMAL_FINISH) cleanup(entry, coordinator);
                        if (coordinator.protocolOutcome().isPresent()) submit(entry, ExecutionTaskResources.Kind.PERSIST, () -> {
                            publishPersistence(registry, entry, coordinator);
                        });
                    }
                }
                registry.refresh(entry);
            } catch (RuntimeException exception) {
                registry.failure(entry, exception);
                LOG.error("Agent supervision failed: {}", exception.getClass().getSimpleName());
            }
        }
    }

    static void publishPersistence(AgentExecutionRegistry registry, AgentExecutionRegistry.Entry entry,
                                   AgentExecutionCoordinator coordinator) {
        var downstream = coordinator.delivery();
        try {
            var result = coordinator.persistSelected().orElse(null);
            if (result == null || downstream == null) return;
            var row = result.execution();
            var protocol = coordinator.protocolOutcome().orElseThrow();
            var error = protocol.result().flatMap(value -> value.error()).orElse(null);
            ErrorCode code = row.getErrorCode() == null ? null : ErrorCode.valueOf(row.getErrorCode());
            if (coordinator.snapshot().selectedPath() == AgentExecutionCoordinator.SelectedPath.STREAM_FAILURE_CONVERGENCE
                    && (protocol.fault() == AgentSseReceiver.Fault.DECODING_FAILURE
                    || protocol.fault() == AgentSseReceiver.Fault.PROTOCOL_FAILURE)) {
                code = ErrorCode.UPSTREAM_PROTOCOL_ERROR;
            }
            if (coordinator.snapshot().selectedPath() == AgentExecutionCoordinator.SelectedPath.STREAM_FAILURE_CONVERGENCE
                    && downstream.backpressured()) code = ErrorCode.INTERNAL_ERROR;
            String safeErrorMessage = code == null ? null
                    : SimpleDialogFastPath.safeErrorMessage(code, row.getErrorMessage());
            long firstSseMs = (downstream.firstSseEventNanos() > 0L && coordinator.createdNanos() > 0L)
                    ? Math.max(0L, TimeUnit.NANOSECONDS.toMillis(downstream.firstSseEventNanos() - coordinator.createdNanos()))
                    : -1L;
            LOG.info("agent_phase_timing execution_id={} request_id={} status={} error_code={} "
                            + "execution_admission_ms={} worker_dispatch_ms={} sse_first_event_ms={} "
                            + "finish_ms={} total_duration_ms={}",
                    row.getId(), row.getRequestId(), row.getStatus(),
                    code == null ? "none" : code.name(),
                    formatMs(coordinator.admissionMs()),
                    formatMs(coordinator.workerDispatchMs()),
                    formatMs(firstSseMs),
                    formatMs(coordinator.finishMs()),
                    row.getDurationMs() == null ? "unexecuted" : row.getDurationMs());
            downstream.finished(new AgentHttpDelivery.Terminal(coordinator.snapshot().persistenceOutcome(), row.getStatus(),
                    row.getDurationMs(), row.getPromptTokens(), row.getCompletionTokens(), code,
                    error != null && error.code() == code && error.retryable(), result.committedAnswer(),
                    result.committedSources(), safeErrorMessage));
        } catch (RuntimeException exception) {
            registry.failure(entry, exception);
            if (downstream != null) {
                var snapshot = coordinator.snapshot();
                ErrorCode code = snapshot.errorCode() == ErrorCode.AUTH_STATE_UNAVAILABLE
                        ? ErrorCode.AUTH_STATE_UNAVAILABLE : ErrorCode.PERSISTENCE_FAILED;
                if (snapshot.persistenceOutcome() == AgentExecutionCoordinator.PersistenceOutcome.COMMITTED) downstream.stopWaiting();
                else downstream.finished(new AgentHttpDelivery.Terminal(snapshot.persistenceOutcome(), "FAILED",
                        null, null, null, code, false));
            }
        }
    }

    private static String formatMs(long value) {
        return value < 0L ? "unexecuted" : Long.toString(value);
    }

    private void cleanup(AgentExecutionRegistry.Entry entry, AgentExecutionCoordinator coordinator) {
        submit(entry, ExecutionTaskResources.Kind.CLEANUP, () -> {
            try { coordinator.closeResources(); } catch (RuntimeException exception) { registry.failure(entry, exception); }
        });
    }

    private boolean submit(AgentExecutionRegistry.Entry entry, ExecutionTaskResources.Kind kind, Runnable work) {
        return submit(entry, kind, work, null);
    }

    private boolean submit(AgentExecutionRegistry.Entry entry, ExecutionTaskResources.Kind kind, Runnable work,
                           AgentHttpDelivery delivery) {
        var owner = shutdownOwner;
        var operation = kind == ExecutionTaskResources.Kind.CLEANUP
                ? (owner == null ? null : owner.fork()) : shutdown.tryEnter();
        if (operation == null) return false;
        var installed = new AtomicBoolean();
        var task = tasks.taskWithReceipt(kind, () -> {
            if (registry.mayBegin(entry, kind)) {
                if (kind == ExecutionTaskResources.Kind.CLEANUP) {
                    work.run();
                    return;
                }
                // 排队时的凭据只保护资源；在工作线程上单独裁决开工。
                try (var start = shutdown.tryEnter()) {
                    if (start != null) {
                        work.run();
                        return;
                    }
                }
            }
            if (kind == ExecutionTaskResources.Kind.IO) registry.neverStarted(entry);
        }, evidence -> {
            if (delivery != null) delivery.noMoreOpening();
            try { if (installed.get()) registry.taskExited(entry, evidence); }
            finally { operation.close(); releaseOwnerIfStopped(); }
        });
        if (!registry.install(entry, task)) { task.abortBeforeRun(); return false; }
        installed.set(true);
        return tasks.execute(task);
    }

    @Override public void stop() {
        shutdown.beginClosing();
        requestStop();
        do {
            if (stopCompleted.get()) return;
            for (var entry : registry.entries()) registry.refresh(entry);
            if (releaseOwnerIfStopped()) return;
            long left = shutdown.remainingNanos();
            if (left <= 0) break;
            park.accept(Math.min(left, TimeUnit.MILLISECONDS.toNanos(1)));
        } while (!Thread.currentThread().isInterrupted());
        LOG.warn("Agent runtime shutdown retains unconfirmed ownership: active={}, registered={}", counts().active(), counts().registered());
    }

    private void requestStop() {
        synchronized (lifecycle) {
            if (stopping) return;
            if (acquiredOwnership) registry.stopAdmission(() -> { stopping = true; running = false; });
            else { stopping = true; running = false; }
            supervisor.stop(); tasks.abortQueuedWork();
        }
        for (var entry : acquiredOwnership ? registry.entries() : java.util.List.<AgentExecutionRegistry.Entry>of()) {
            var coordinator = registry.coordinator(entry);
            if (coordinator != null) {
                var delivery = coordinator.delivery();
                if (delivery != null) delivery.stopWaiting();
                cleanup(entry, coordinator);
            }
        }
        tasks.shutdown();
        shutdownPrepared = true;
        releaseOwnerIfStopped();
    }
    private boolean releaseOwnerIfStopped() {
        if (!stopping || !shutdownPrepared || !tasks.idle() || (acquiredOwnership && registry.counts().active() != 0) || !supervisor.terminated()) return false;
        ownership.owner.compareAndSet(this, null);
        synchronized (stopCallbacks) {
            if (!stopCompleted.get()) {
                if (shutdownOwner != null) shutdownOwner.close();
                stopCompleted.set(true);
            }
        }
        notifyStopped(); return true;
    }
    private void observeStop() {
        if (!stopping) return;
        if (acquiredOwnership) for (var entry : registry.entries()) registry.refresh(entry);
        releaseOwnerIfStopped();
    }
    private void notifyStopped() {
        if (!stopCompleted.get()) return;
        Runnable callback;
        while ((callback = stopCallbacks.poll()) != null) callback.run();
    }
    @Override public void stop(Runnable callback) { stopCallbacks.add(callback); stop(); notifyStopped(); }
    @Override public boolean isRunning() { return running; }
    @Override public int getPhase() { return Integer.MAX_VALUE; }
}
