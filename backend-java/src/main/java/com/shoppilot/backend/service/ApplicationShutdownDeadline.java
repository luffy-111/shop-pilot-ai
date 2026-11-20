package com.shoppilot.backend.service;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.Set;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.function.Consumer;
import java.util.function.LongSupplier;

/** 根 Context 的关闭门禁；五秒到期只改变状态，不授权销毁仍被使用的基础设施。 */
public final class ApplicationShutdownDeadline {
    public enum State { RUNNING, STOPPING, STOPPING_UNCONFIRMED, STOPPED }
    public record Epoch(long startedNanos, long deadlineNanos) { }
    private static final Logger LOG = LoggerFactory.getLogger(ApplicationShutdownDeadline.class);
    private final Object gate = new Object();
    private final LongSupplier monotonic;
    private final Set<Participant> participants = new LinkedHashSet<>();
    private Epoch epoch;
    private State state = State.RUNNING;
    private int operations;
    private Thread contextClosingThread;
    private boolean contextClosed;

    public ApplicationShutdownDeadline() { this(System::nanoTime); }
    public ApplicationShutdownDeadline(LongSupplier monotonic) { this.monotonic = monotonic; }

    public Operation tryEnter() {
        synchronized (gate) { return epoch == null ? newOperation() : null; }
    }

    /** 在同一个准入点核对调用方的单调期限，不修改应用关闭期限。 */
    Operation tryEnterBefore(LongSupplier clock, long deadlineNanos) {
        synchronized (gate) {
            return epoch == null && clock.getAsLong() - deadlineNanos < 0 ? newOperation() : null;
        }
    }

    public Participant participate(Runnable stop) { return participate(participant -> stop.run(), () -> { }); }
    public Participant participate(Runnable stop, Runnable observe) { return participate(participant -> stop.run(), observe); }
    public Participant participate(Consumer<Participant> stop) {
        return participate(stop, () -> { });
    }
    private Participant participate(Consumer<Participant> stop, Runnable observe) {
        synchronized (gate) {
            if (epoch != null) return null;
            var participant = new Participant(newOperation(), stop, observe);
            participants.add(participant); return participant;
        }
    }

    public Epoch beginClosing() {
        ArrayList<Participant> stopping;
        Epoch current;
        synchronized (gate) {
            if (epoch != null) return epoch;
            long now = monotonic.getAsLong();
            epoch = new Epoch(now, now + TimeUnit.SECONDS.toNanos(5));
            current = epoch; state = State.STOPPING;
            stopping = new ArrayList<>(participants);
            gate.notifyAll();
        }
        // 不持有门禁调用组件，避免组件登记/退出与关闭线程互相等待。
        for (var participant : stopping) {
            try { participant.stop.accept(participant); }
            catch (RuntimeException failure) {
                LOG.error("Shutdown stop request failed; ownership retained: {}", failure.getClass().getSimpleName());
            }
        }
        return current;
    }

    public boolean closing() { synchronized (gate) { return epoch != null; } }
    public Epoch epoch() { synchronized (gate) { return epoch; } }
    public int inFlight() { synchronized (gate) { return operations; } }
    public State state() { synchronized (gate) { updateState(); return state; } }
    public long remainingNanos() {
        synchronized (gate) { return epoch == null ? 0 : Math.max(0, epoch.deadlineNanos() - monotonic.getAsLong()); }
    }

    /** 返回等待中观察到的中断，由关闭入口在完整关闭后恢复；中断不作为操作退出证据。 */
    public boolean awaitDrained() {
        beginClosing();
        boolean interrupted = false;
        while (true) {
            ArrayList<Participant> observing;
            synchronized (gate) { observing = new ArrayList<>(participants); }
            // 只观察现有退出证据，不重新执行任务；用于晚于任务返回才可见的网络清理确认。
            for (var participant : observing) {
                try { participant.observe.run(); }
                catch (RuntimeException failure) {
                    if (participant.observationFailed.compareAndSet(false, true)) {
                        LOG.error("Shutdown evidence observation failed; ownership retained: {}", failure.getClass().getSimpleName());
                    }
                }
            }
            synchronized (gate) {
                if (operations == 0) return interrupted;
                updateState();
                long left = epoch.deadlineNanos() - monotonic.getAsLong();
                try {
                    // 观察频率不是新的等待预算；期限耗尽后仍保留凭据并继续等待真实退出。
                    TimeUnit.NANOSECONDS.timedWait(gate, left > 0 ? Math.min(left, TimeUnit.MILLISECONDS.toNanos(50))
                            : TimeUnit.MILLISECONDS.toNanos(50));
                } catch (InterruptedException failure) { interrupted = true; }
            }
        }
    }

    public boolean closingOnCurrentThread() {
        synchronized (gate) { return contextClosingThread == Thread.currentThread(); }
    }
    public boolean contextCloseClaimed() {
        synchronized (gate) { return contextClosingThread != null || contextClosed; }
    }
    public boolean claimContextClose() {
        synchronized (gate) {
            if (contextClosingThread != null || contextClosed) return false;
            contextClosingThread = Thread.currentThread();
            return true;
        }
    }
    public void contextClosed() {
        synchronized (gate) {
            if (epoch == null || operations != 0) throw new IllegalStateException("Context still owns active operations");
            contextClosed = true; contextClosingThread = null; state = State.STOPPED; gate.notifyAll();
        }
    }
    public void contextCloseFailed(Throwable failure) {
        synchronized (gate) { state = State.STOPPING_UNCONFIRMED; }
        LOG.error("Context close remains unconfirmed: {}", failure.getClass().getSimpleName());
    }
    public boolean awaitContextClosed() {
        boolean interrupted = false;
        synchronized (gate) {
            while (!contextClosed) {
                try { gate.wait(); } catch (InterruptedException failure) { interrupted = true; }
            }
        }
        return interrupted;
    }

    private Operation newOperation() { operations++; return new Operation(); }
    private void updateState() {
        if (!contextClosed && epoch != null && monotonic.getAsLong() - epoch.deadlineNanos() >= 0) {
            if (state == State.STOPPING) LOG.warn("Application shutdown deadline exhausted; retaining {} in-flight operations", operations);
            state = State.STOPPING_UNCONFIRMED;
        }
    }

    /** 不可自行构造；关闭和派生操作都与同一个门禁原子协调。 */
    public final class Operation implements AutoCloseable {
        private final AtomicBoolean exited = new AtomicBoolean();
        private Operation() { }
        Operation fork() {
            synchronized (gate) { return exited.get() ? null : newOperation(); }
        }
        @Override public void close() {
            synchronized (gate) {
                if (!exited.compareAndSet(false, true)) return;
                operations--; gate.notifyAll();
            }
        }
    }

    public final class Participant implements AutoCloseable {
        private final Operation owner;
        private final Consumer<Participant> stop;
        private final Runnable observe;
        private final AtomicBoolean observationFailed = new AtomicBoolean();
        private Participant(Operation owner, Consumer<Participant> stop, Runnable observe) {
            this.owner = owner; this.stop = stop; this.observe = observe;
        }
        Operation fork() { return owner.fork(); }
        @Override public void close() {
            synchronized (gate) { participants.remove(this); owner.close(); }
        }
    }
}
