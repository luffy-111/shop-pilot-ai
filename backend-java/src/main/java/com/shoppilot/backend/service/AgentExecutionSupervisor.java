package com.shoppilot.backend.service;

import java.util.concurrent.ArrayBlockingQueue;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.locks.LockSupport;

/** 一个固定延迟任务扫描有界登记，不为每个 execution 创建计时任务。 */
final class AgentExecutionSupervisor {
    private final ThreadPoolExecutor timer;
    private final AtomicBoolean registered = new AtomicBoolean();
    private volatile boolean stopping;
    private volatile Thread carrier;
    private volatile boolean terminated;
    AgentExecutionSupervisor(Runnable onTermination) {
        timer = new ThreadPoolExecutor(1, 1, 0, TimeUnit.MILLISECONDS, new ArrayBlockingQueue<>(1), body -> {
            var thread = new Thread(body, "agent-supervisor"); thread.setDaemon(false); return thread;
        }, new ThreadPoolExecutor.AbortPolicy()) {
            @Override protected void afterExecute(Runnable command, Throwable failure) {
                try { terminated = true; onTermination.run(); } finally { super.afterExecute(command, failure); }
            }
            @Override protected void terminated() { terminated = true; onTermination.run(); }
        };
    }
    void start(Runnable scan) {
        if (!registered.compareAndSet(false, true)) throw new IllegalStateException("Agent supervisor can only start once");
        // 只有这一个长驻扫描任务；就绪队列容量为 1，不使用无界延迟任务队列。
        timer.execute(() -> {
            carrier = Thread.currentThread();
            try {
                while (!stopping) {
                    long next = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(100);
                    long left;
                    while (!stopping && (left = next - System.nanoTime()) > 0) LockSupport.parkNanos(left);
                    if (!stopping) scan.run();
                }
            } finally { carrier = null; }
        });
    }
    void stop() { stopping = true; LockSupport.unpark(carrier); timer.shutdown(); }
    boolean terminated() { return terminated; }
}
