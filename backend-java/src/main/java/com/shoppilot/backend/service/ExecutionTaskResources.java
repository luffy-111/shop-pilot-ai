package com.shoppilot.backend.service;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.util.EnumMap;
import java.util.Set;
import java.util.concurrent.ArrayBlockingQueue;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.ThreadFactory;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.Consumer;

/** 只管理本批自有任务；退出回执在 Runnable.run 返回后发布。 */
final class ExecutionTaskResources {
    enum Kind { IO, PERSIST, CLEANUP }
    enum ExitKind { STARTED_AND_EXITED, CONFIRMED_NEVER_STARTED }
    /** 只由任务的合法退出路径创建，绑定原任务，不携带业务正文或异常。 */
    static final class ExitEvidence {
        private final Task task;
        private final ExitKind kind;
        private ExitEvidence(Task task, ExitKind kind) { this.task = task; this.kind = kind; }
        Task task() { return task; }
        ExitKind kind() { return kind; }
    }
    private static final Logger LOG = LoggerFactory.getLogger(ExecutionTaskResources.class);
    private final EnumMap<Kind, ThreadPoolExecutor> pools = new EnumMap<>(Kind.class);
    private final Set<Task> outstanding = ConcurrentHashMap.newKeySet();

    ExecutionTaskResources() {
        for (var kind : Kind.values()) {
            int size = kind == Kind.PERSIST ? 1 : 3;
            var sequence = new AtomicInteger();
            ThreadFactory factory = body -> {
                var thread = new Thread(body, "agent-" + kind.name().toLowerCase(java.util.Locale.ROOT) + "-" + sequence.incrementAndGet());
                thread.setUncaughtExceptionHandler((t, failure) -> LOG.error("Agent worker failed: {}", failure.getClass().getSimpleName()));
                thread.setDaemon(false); return thread;
            };
            pools.put(kind, new ThreadPoolExecutor(size, size, 0, TimeUnit.MILLISECONDS,
                    new ArrayBlockingQueue<>(3), factory, new ThreadPoolExecutor.AbortPolicy()) {
                @Override protected void afterExecute(Runnable command, Throwable failure) {
                    try { ((Task) command).exited(); } finally { super.afterExecute(command, failure); }
                }
            });
        }
    }

    Task task(Kind kind, Runnable body, Runnable onExit) { return taskWithReceipt(kind, body, evidence -> onExit.run()); }
    Task taskWithReceipt(Kind kind, Runnable body, Consumer<ExitEvidence> onExit) { return new Task(kind, body, onExit); }

    boolean execute(Task task) {
        if (task.state.get() != 0) return false;
        outstanding.add(task);
        // abort 可能先于入队；再次核对，避免留下已经结束的任务引用。
        if (task.state.get() != 0) { outstanding.remove(task); return false; }
        try { pools.get(task.kind).execute(task); return true; }
        catch (RejectedExecutionException exception) { task.abortBeforeRun(); return false; }
    }

    void abortQueuedWork() {
        for (var task : outstanding) if (task.kind != Kind.CLEANUP) task.abortBeforeRun();
    }
    void shutdown() { pools.values().forEach(ThreadPoolExecutor::shutdown); }
    boolean idle() { return outstanding.isEmpty(); }
    boolean awaitTermination(long amount, TimeUnit unit) throws InterruptedException {
        long end = System.nanoTime() + unit.toNanos(amount);
        for (var pool : pools.values()) if (!pool.awaitTermination(Math.max(0, end - System.nanoTime()), TimeUnit.NANOSECONDS)) return false;
        return true;
    }

    final class Task implements Runnable {
        final Kind kind;
        // 0 未开始，1 正在运行，2 已证明不会开始，3 run 已返回。
        private final AtomicInteger state = new AtomicInteger();
        private final AtomicBoolean reported = new AtomicBoolean();
        private volatile Runnable body;
        private volatile Consumer<ExitEvidence> onExit;
        private Task(Kind kind, Runnable body, Consumer<ExitEvidence> onExit) { this.kind = kind; this.body = body; this.onExit = onExit; }
        @Override public void run() {
            if (!state.compareAndSet(0, 1)) return;
            try { body.run(); } finally { body = null; }
        }
        boolean abortBeforeRun() {
            if (!state.compareAndSet(0, 2)) return false;
            pools.get(kind).remove(this); body = null; exited(); return true;
        }
        boolean finished() { return reported.get(); }
        private void exited() {
            if (!reported.compareAndSet(false, true)) return;
            int previous = state.get();
            if (previous == 1) state.set(3);
            var evidence = new ExitEvidence(this, previous == 2 ? ExitKind.CONFIRMED_NEVER_STARTED : ExitKind.STARTED_AND_EXITED);
            outstanding.remove(this);
            var callback = onExit; onExit = null;
            try { callback.accept(evidence); }
            catch (RuntimeException exception) { LOG.error("Agent task exit bookkeeping failed: {}", exception.getClass().getSimpleName()); }
        }
    }
}
