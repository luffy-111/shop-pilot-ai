package com.shoppilot.backend.service;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.context.SmartLifecycle;

import java.util.concurrent.ConcurrentLinkedQueue;
import java.util.concurrent.ScheduledThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.function.Function;

/** 启动轮次结束后按固定延迟触发，并在共享关闭流程中等待实际退出。 */
public final class ExecutionRecoveryLifecycle implements SmartLifecycle {
    private static final Logger LOG = LoggerFactory.getLogger(ExecutionRecoveryLifecycle.class);
    private static final long DELAY_SECONDS = 5;
    private final Object lifecycle = new Object();
    private final ExecutionRecoveryService recovery;
    private final ApplicationShutdownDeadline shutdown;
    private final Function<Runnable, ScheduledThreadPoolExecutor> schedulerFactory;
    private final AtomicBoolean startup = new AtomicBoolean();
    private final AtomicBoolean stopped = new AtomicBoolean();
    private final ConcurrentLinkedQueue<Runnable> callbacks = new ConcurrentLinkedQueue<>();
    private ApplicationShutdownDeadline.Participant owner;
    private ScheduledThreadPoolExecutor scheduler;
    private boolean roundsDrained;
    private boolean schedulerDrained = true;
    private volatile boolean running, stopping;

    public ExecutionRecoveryLifecycle(ExecutionRecoveryService recovery, ApplicationShutdownDeadline shutdown) {
        this(recovery, shutdown, ExecutionRecoveryLifecycle::newScheduler);
    }

    ExecutionRecoveryLifecycle(ExecutionRecoveryService recovery, ApplicationShutdownDeadline shutdown,
                               Function<Runnable, ScheduledThreadPoolExecutor> schedulerFactory) {
        this.recovery = recovery; this.shutdown = shutdown;
        this.schedulerFactory = schedulerFactory;
    }

    @Override public void start() {
        synchronized (lifecycle) {
            if (running) return;
            if (stopping) throw new IllegalStateException("Recovery cannot restart");
            owner = shutdown.participate(this::requestStop);
            if (owner == null) throw new IllegalStateException("Application is stopping");
            running = true;
        }
    }

    public void startupCheck() {
        if (!running || stopping || !startup.compareAndSet(false, true)) return;
        recovery.recoverExpired();
        synchronized (lifecycle) {
            if (stopping || shutdown.closing()) return;
            scheduler = schedulerFactory.apply(this::schedulerExited);
            schedulerDrained = false;
            scheduler.scheduleWithFixedDelay(this::periodicCheck, DELAY_SECONDS, DELAY_SECONDS, TimeUnit.SECONDS);
        }
    }

    private void periodicCheck() {
        if (stopping || shutdown.closing()) return;
        try {
            recovery.recoverExpired();
        } catch (AgentExecutionService.CommitVerificationException failure) {
            LOG.warn("Scheduled recovery ended with commit outcome {}", failure.getOutcome());
        } catch (RuntimeException failure) {
            // 本轮异常不重试；保留下一次正常调度。
            LOG.warn("Scheduled recovery round failed: {}", failure.getClass().getSimpleName());
        }
    }

    private static ScheduledThreadPoolExecutor newScheduler(Runnable onExit) {
        return new ScheduledThreadPoolExecutor(1, task -> {
            var thread = new Thread(task, "execution-recovery");
            thread.setDaemon(true);
            return thread;
        }) {
            @Override protected void terminated() { onExit.run(); }
        };
    }

    private void requestStop() {
        ScheduledThreadPoolExecutor toStop;
        synchronized (lifecycle) {
            if (stopping) return;
            stopping = true;
            toStop = scheduler;
        }
        recovery.stopAdmission(() -> {
            synchronized (lifecycle) { roundsDrained = true; }
            finishStopIfDrained();
        });
        // shutdown 停止周期触发，让已执行的任务自然退出。
        if (toStop != null) toStop.shutdown();
    }

    private void schedulerExited() {
        synchronized (lifecycle) { schedulerDrained = true; }
        finishStopIfDrained();
    }

    private void finishStopIfDrained() {
        synchronized (lifecycle) {
            if (!roundsDrained || !schedulerDrained || stopped.get()) return;
            running = false;
            if (owner != null) owner.close();
            stopped.set(true);
        }
        notifyStopped();
    }

    private void notifyStopped() {
        if (!stopped.get()) return;
        Runnable callback;
        while ((callback = callbacks.poll()) != null) callback.run();
    }
    @Override public void stop() { shutdown.beginClosing(); requestStop(); }
    @Override public void stop(Runnable callback) { callbacks.add(callback); stop(); notifyStopped(); }
    @Override public boolean isRunning() { return running; }
    @Override public int getPhase() { return Integer.MAX_VALUE; }
}
