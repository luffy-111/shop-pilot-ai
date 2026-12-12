package com.shoppilot.backend.service;

import java.io.IOException;
import com.shoppilot.backend.agent.sse.AgentEvent;
import com.shoppilot.backend.common.exception.ErrorCode;
import com.shoppilot.backend.vo.SourceView;

import java.time.Instant;
import java.util.ArrayDeque;
import java.util.List;
import java.util.concurrent.TimeUnit;
import java.util.function.LongSupplier;

/** 单次 HTTP 交付。容量包括尚未完成写入的一个在途帧。 */
public final class AgentHttpDelivery {
    private static final int CAPACITY = 16;
    private static final long BACKPRESSURE = TimeUnit.SECONDS.toNanos(5);
    private final ArrayDeque<AgentEvent> events = new ArrayDeque<>();
    private final LongSupplier monotonic;
    private Open open;
    private Failure failure;
    private Terminal terminal;
    private boolean accepted, detached, stopping, inFlight, httpEnded;
    private boolean writing, outputFailed, writeScopeEnded, servletCompleted;
    private long writeSignal;
    private long pendingSince;
    private boolean backpressured;
    private volatile long firstSseEventNanos;

    public AgentHttpDelivery() { this(System::nanoTime); }

    AgentHttpDelivery(LongSupplier monotonic) { this.monotonic = monotonic; }

    public record Open(AgentFinishService.ExecutionScope scope, Instant deadline) { }
    public record Failure(ErrorCode code, Object data, String requestId) { }
    public record Terminal(AgentExecutionCoordinator.PersistenceOutcome outcome, String status, Long durationMs,
                           Long promptTokens, Long completionTokens, ErrorCode code, boolean retryable, String committedAnswer,
                           List<SourceView> committedSources, String errorMessage) {
        public Terminal(AgentExecutionCoordinator.PersistenceOutcome outcome, String status, Long durationMs,
                        Long promptTokens, Long completionTokens, ErrorCode code, boolean retryable, String committedAnswer,
                        List<SourceView> committedSources) {
            this(outcome, status, durationMs, promptTokens, completionTokens, code, retryable, committedAnswer, committedSources, null);
        }
        public Terminal(AgentExecutionCoordinator.PersistenceOutcome outcome, String status, Long durationMs,
                        Long promptTokens, Long completionTokens, ErrorCode code, boolean retryable, String committedAnswer) {
            this(outcome, status, durationMs, promptTokens, completionTokens, code, retryable, committedAnswer, List.of(), null);
        }
        public Terminal(AgentExecutionCoordinator.PersistenceOutcome outcome, String status, Long durationMs,
                        Long promptTokens, Long completionTokens, ErrorCode code, boolean retryable) {
            this(outcome, status, durationMs, promptTokens, completionTokens, code, retryable, null, List.of(), null);
        }
        public Terminal {
            committedSources = List.copyOf(committedSources);
            if (!committedSources.isEmpty() && committedAnswer == null) {
                throw new IllegalArgumentException("Sources require a committed answer");
            }
            if (committedAnswer != null && (outcome != AgentExecutionCoordinator.PersistenceOutcome.COMMITTED
                    || !java.util.Set.of("SUCCEEDED", "CLARIFY_REQUIRED", "CLARIFY_CLOSED").contains(status))) {
                throw new IllegalArgumentException("Answer requires a committed success");
            }
        }
        @Override public String toString() { return "Terminal[outcome=" + outcome + ", status=" + status + "]"; }
    }
    public record Next(AgentEvent event, Terminal terminal, boolean stopping) { }

    synchronized void opened(Open result) {
        if (open == null && failure == null) open = result;
        notifyAll();
    }

    synchronized void failed(Failure result) {
        if (open == null && failure == null) failure = result;
        notifyAll();
    }

    synchronized void noMoreOpening() {
        if (open == null && failure == null) stopWaiting();
    }

    public synchronized Open awaitOpen() throws InterruptedException {
        while (open == null && failure == null && !stopping && !detached) wait();
        return open;
    }

    public synchronized Failure failure() { return failure; }

    public void markFirstSseEvent() {
        if (firstSseEventNanos == 0L) firstSseEventNanos = monotonic.getAsLong();
    }

    long firstSseEventNanos() { return firstSseEventNanos; }

    public synchronized void accepted() {
        accepted = true;
        notifyAll();
    }

    synchronized boolean awaitAccepted() {
        long end = System.nanoTime() + BACKPRESSURE;
        try {
            while (!accepted && !detached && !stopping) {
                long left = end - System.nanoTime();
                if (left <= 0) {
                    backpressured = true;
                    stopWaiting();
                    return false;
                }
                TimeUnit.NANOSECONDS.timedWait(this, left);
            }
            return accepted && !detached && !stopping;
        } catch (InterruptedException exception) {
            Thread.currentThread().interrupt();
            return false;
        }
    }

    synchronized boolean publish(AgentEvent event) {
        try {
            while (events.size() + (inFlight ? 1 : 0) == CAPACITY && !detached && !stopping) {
                long left = BACKPRESSURE - (monotonic.getAsLong() - pendingSince);
                if (left <= 0) {
                    backpressured = true;
                    return false;
                }
                TimeUnit.NANOSECONDS.timedWait(this, left);
            }
            if (detached || stopping) return false;
            if (!hasPendingOutput()) pendingSince = monotonic.getAsLong();
            events.addLast(event);
            notifyAll();
            return true;
        } catch (InterruptedException exception) {
            Thread.currentThread().interrupt();
            return false;
        }
    }

    public synchronized Next next(long waitNanos) throws InterruptedException {
        long end = System.nanoTime() + waitNanos;
        while (events.isEmpty() && terminal == null && !detached && !stopping) {
            long left = end - System.nanoTime();
            if (left <= 0) return new Next(null, null, false);
            TimeUnit.NANOSECONDS.timedWait(this, left);
        }
        var event = events.pollFirst();
        inFlight = event != null;
        return new Next(event, event == null ? terminal : null, stopping || detached);
    }

    public synchronized void written() throws IOException {
        if (writing) requireOutput();
        writing = false;
        inFlight = false;
        pendingSince = monotonic.getAsLong();
        notifyAll();
    }

    synchronized void finished(Terminal result) {
        if (result.committedAnswer() != null && (detached || stopping)) return;
        if (terminal == null) terminal = result;
        notifyAll();
    }

    public synchronized Terminal terminal() { return terminal; }
    public synchronized boolean stopping() { return stopping; }
    synchronized boolean detached() { return detached; }
    synchronized boolean backpressured() { return backpressured; }

    public synchronized void beginWrite() throws IOException {
        requireOutput();
        if (!hasPendingOutput()) pendingSince = monotonic.getAsLong();
        writing = true;
    }

    public synchronized long writeSignal() throws IOException {
        requireOutput();
        return writeSignal;
    }

    public synchronized void awaitWritePossible(long seen) throws IOException, InterruptedException {
        while (writeSignal == seen) {
            requireOutput();
            wait();
        }
        requireOutput();
    }

    public synchronized void writePossible() {
        writeSignal++;
        notifyAll();
    }

    public synchronized void outputFailed() {
        outputFailed = true;
        stopWaiting();
    }

    private void requireOutput() throws IOException {
        if (backpressured || outputFailed || stopping || detached) throw new IOException("V15 output is closed");
    }

    private boolean hasPendingOutput() {
        return writing || inFlight || !events.isEmpty();
    }

    /** 由 Runtime 监督扫描驱动，即使生产者已退出，也核验在途写入。 */
    synchronized boolean expireBackpressure() {
        if (httpEnded || detached || stopping) return false;
        if (!backpressured && hasPendingOutput()
                && monotonic.getAsLong() - pendingSince >= BACKPRESSURE) {
            backpressured = true;
        }
        if (!backpressured) return false;
        stopWaiting();
        return true;
    }

    public synchronized void writeScopeEnded() {
        writeScopeEnded = true;
        if (servletCompleted) httpEnded();
    }

    public synchronized void servletCompleted() {
        servletCompleted = true;
        if (writeScopeEnded) httpEnded();
        else outputFailed();
    }

    synchronized void stopWaiting() {
        stopping = true;
        notifyAll();
    }

    synchronized void detach() {
        detached = true;
        events.clear();
        inFlight = false;
        notifyAll();
    }

    public synchronized void httpEnded() {
        detach();
        httpEnded = true;
        notifyAll();
    }

    synchronized void awaitHttpEnd() {
        boolean interrupted = false;
        while (!httpEnded) {
            try { wait(); }
            catch (InterruptedException exception) { interrupted = true; }
        }
        if (interrupted) Thread.currentThread().interrupt();
    }
}
