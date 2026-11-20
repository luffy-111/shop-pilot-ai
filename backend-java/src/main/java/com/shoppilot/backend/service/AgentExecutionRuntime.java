package com.shoppilot.backend.service;

import com.shoppilot.backend.agent.client.AgentStreamClient;
import com.shoppilot.backend.common.auth.ExecutionIdentity;
import com.shoppilot.backend.dto.StartExecutionCommand;
import com.shoppilot.backend.config.CoordinatedApplicationContextFactory;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.context.SmartLifecycle;
import org.springframework.context.ApplicationContext;
import org.springframework.context.ApplicationContextAware;

import java.time.Clock;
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
    AgentExecutionRuntime(AgentExecutionService executions, AgentStreamRequestFactory requests,
            AgentStreamClient client, AgentFinishService finishes, Clock clock, JvmOwnership ownership,
            LongSupplier monotonic, LongConsumer park) {
        this.executions = executions; this.requests = requests; this.client = client; this.finishes = finishes;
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
        Objects.requireNonNull(identity); Objects.requireNonNull(command).validate();
        if (!running) return new Admission(null, stopping ? Rejection.STOPPING : Rejection.DISABLED);
        var admission = shutdown.tryEnter();
        if (admission == null) return new Admission(null, Rejection.STOPPING);
        try (admission) {
            var reserved = registry.reserve(identity, command);
            if (reserved.entry() == null) return new Admission(null, Rejection.valueOf(reserved.rejection().name()));
            var entry = reserved.entry();
            if (!submit(entry, ExecutionTaskResources.Kind.IO, () -> runExecution(entry, identity, command))) {
                registry.neverStarted(entry); return new Admission(null, Rejection.TASK_REJECTED);
            }
            return new Admission(new Handle(entry), null);
        }
    }

    public final class Handle {
        private final AgentExecutionRegistry.Entry entry;
        private Handle(AgentExecutionRegistry.Entry entry) { this.entry = entry; }
        public AgentExecutionRegistry.View view() { return registry.view(entry); }
        public boolean cancel() { return registry.requestCancel(entry); }
        @Override public String toString() { return "AgentExecutionHandle[内容已脱敏]"; }
    }
    public AgentExecutionRegistry.Counts counts() { return registry.counts(); }

    private void runExecution(AgentExecutionRegistry.Entry entry, ExecutionIdentity identity, StartExecutionCommand command) {
        if (registry.cancelled(entry)) { registry.neverStarted(entry); return; }
        try {
            var attempt = executions.startForRuntime(identity, command);
            if (attempt.failure() != null) { registry.startFailed(entry, attempt); return; }
            var started = attempt.started();
            var coordinator = registry.attach(entry, identity, started, requests, client, finishes, clock);
            if (coordinator == null) return;
            if (!registry.claimDispatch(entry, coordinator)) return;
            if (registry.cancelled(entry)) coordinator.cancelHandle().request();
            var opened = coordinator.open();
            if (opened instanceof AgentStreamClient.StreamResponse) coordinator.receive();
            else registry.openingFailure(entry, opened);
        } catch (RuntimeException exception) { registry.failure(entry, exception); }
    }

    void scan() {
        if (!running || shutdown.closing()) return;
        for (var entry : registry.entries()) {
            try {
                var coordinator = registry.coordinator(entry);
                if (coordinator != null) {
                    var selected = coordinator.observe();
                    if (selected != AgentExecutionCoordinator.SelectedPath.UNDECIDED) {
                        if (selected != AgentExecutionCoordinator.SelectedPath.NORMAL_FINISH) cleanup(entry, coordinator);
                        if (coordinator.protocolOutcome().isPresent()) submit(entry, ExecutionTaskResources.Kind.PERSIST, () -> {
                            try { coordinator.persistSelected(); } catch (RuntimeException exception) { registry.failure(entry, exception); }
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

    private void cleanup(AgentExecutionRegistry.Entry entry, AgentExecutionCoordinator coordinator) {
        submit(entry, ExecutionTaskResources.Kind.CLEANUP, () -> {
            try { coordinator.closeResources(); } catch (RuntimeException exception) { registry.failure(entry, exception); }
        });
    }

    private boolean submit(AgentExecutionRegistry.Entry entry, ExecutionTaskResources.Kind kind, Runnable work) {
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
            if (coordinator != null) cleanup(entry, coordinator);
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
