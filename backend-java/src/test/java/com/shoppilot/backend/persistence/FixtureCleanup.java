package com.shoppilot.backend.persistence;

import org.junit.jupiter.api.extension.*;
import org.junit.jupiter.api.function.Executable;

import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.*;

/** 仅供测试：先确认后台任务退出，再允许清理夹具；所有清理错误统一报告。 */
class FixtureCleanup implements TestExecutionExceptionHandler, LifecycleMethodExecutionExceptionHandler, AfterEachCallback {
    private final List<ManagedPool> pools = new ArrayList<>();
    private final List<Throwable> failures = new ArrayList<>();
    private Throwable primary;
    private boolean stopped;
    private boolean safe = true;

    ExecutorService pool(int threads) { return manage(Executors.newFixedThreadPool(threads)); }

    ExecutorService manage(ExecutorService executor) {
        if (stopped) throw new IllegalStateException("资源终止后不能创建新任务");
        var pool = new ManagedPool(executor, "线程池-" + (pools.size() + 1));
        pools.add(pool);
        return pool;
    }

    boolean attempt(String name, Executable action) {
        try { action.execute(); return true; }
        catch (Throwable failure) { failures.add(new AssertionError(name, failure)); return false; }
    }

    void stopWorkers() {
        if (stopped) return;
        stopped = true;
        boolean interrupted = Thread.interrupted();
        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(5);
        for (var pool : pools) {
            for (var future : pool.futures) if (!future.isDone()) attempt(pool.name + "取消任务", () -> future.cancel(true));
            attempt(pool.name + "关闭", pool::shutdownNow);
        }
        for (var pool : pools) {
            try { pool.awaitTermination(Math.max(0, deadline - System.nanoTime()), TimeUnit.NANOSECONDS); }
            catch (InterruptedException failure) { interrupted = true; failures.add(failure); }
            if (!pool.isTerminated()) {
                safe = false;
                failures.add(new AssertionError(pool.name + "未终止，已登记任务数=" + pool.futures.size()));
            }
            for (int i = 0; i < pool.futures.size(); i++) {
                var future = pool.futures.get(i);
                if (!future.isDone() || future.isCancelled()) continue;
                try { future.get(); }
                catch (ExecutionException failure) { failures.add(new AssertionError(pool.name + "任务-" + (i + 1) + "失败", failure.getCause())); }
                catch (InterruptedException failure) { interrupted = true; failures.add(failure); }
            }
        }
        if (interrupted) {
            failures.add(new AssertionError("等待资源终止期间测试线程被中断"));
            Thread.currentThread().interrupt();
        }
    }

    boolean canClean(String fixtureIds) {
        stopWorkers();
        if (!safe) failures.add(new AssertionError("禁止与后台任务竞争清理；保留夹具：" + fixtureIds));
        return safe;
    }

    private void remember(Throwable failure) {
        if (primary == null) primary = failure;
        else if (primary != failure) primary.addSuppressed(failure);
    }

    @Override public void handleTestExecutionException(ExtensionContext context, Throwable failure) throws Throwable {
        remember(failure); throw failure;
    }
    @Override public void handleBeforeEachMethodExecutionException(ExtensionContext context, Throwable failure) throws Throwable {
        remember(failure); throw failure;
    }
    @Override public void handleAfterEachMethodExecutionException(ExtensionContext context, Throwable failure) throws Throwable {
        if (primary == null) { remember(failure); throw failure; }
        remember(failure);
    }
    @Override public void afterEach(ExtensionContext context) {
        stopWorkers();
        if (failures.isEmpty()) return;
        var aggregate = new AssertionError("测试资源清理失败，共 " + failures.size() + " 项");
        failures.forEach(aggregate::addSuppressed);
        if (primary != null) primary.addSuppressed(aggregate);
        else throw aggregate;
    }

    private static class ManagedPool extends AbstractExecutorService {
        final ExecutorService delegate;
        final String name;
        final List<Future<?>> futures = new ArrayList<>();
        ManagedPool(ExecutorService delegate, String name) { this.delegate = delegate; this.name = name; }
        @Override public void execute(Runnable task) {
            if (task instanceof Future<?> future) futures.add(future);
            delegate.execute(task);
        }
        @Override public void shutdown() { delegate.shutdown(); }
        @Override public List<Runnable> shutdownNow() { return delegate.shutdownNow(); }
        @Override public boolean isShutdown() { return delegate.isShutdown(); }
        @Override public boolean isTerminated() { return delegate.isTerminated(); }
        @Override public boolean awaitTermination(long timeout, TimeUnit unit) throws InterruptedException { return delegate.awaitTermination(timeout, unit); }
    }
}
