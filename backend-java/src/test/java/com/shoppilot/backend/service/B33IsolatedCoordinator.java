package com.shoppilot.backend.service;

import com.shoppilot.backend.agent.client.AgentSseReceiver;
import com.shoppilot.backend.agent.client.AgentStreamClient;
import com.shoppilot.backend.common.auth.ExecutionIdentity;

import java.time.Clock;
import java.time.Instant;
import java.util.Arrays;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.TimeUnit;

import static org.assertj.core.api.Assertions.assertThat;

/** 仅供跨语言验收：用正式任务退出回执驱动 Registry，不启用生产 Runtime。 */
public final class B33IsolatedCoordinator implements AutoCloseable {
    private final AgentExecutionRegistry registry = new AgentExecutionRegistry();
    private final ExecutionTaskResources tasks = new ExecutionTaskResources();
    private final AgentExecutionRegistry.Entry entry;
    private final CompletableFuture<AgentSseReceiver.Outcome> read = new CompletableFuture<>();
    private final CompletableFuture<AgentStreamClient.Result> opening = new CompletableFuture<>();
    private final CompletableFuture<ExecutionTaskResources.ExitKind> exit = new CompletableFuture<>();
    private volatile Thread carrier;
    private boolean ioClosed;
    public final AgentExecutionCoordinator coordinator;
    public final AgentHttpDelivery delivery = new AgentHttpDelivery();

    public B33IsolatedCoordinator(ExecutionIdentity identity, AgentExecutionService.StartResult started,
            AgentStreamRequestFactory requests, AgentStreamClient client, AgentFinishService finishes,
            Clock clock, AgentResultEvidenceVerifier verifier) {
        registry.activate();
        entry = registry.reserve().entry();
        coordinator = registry.attach(entry, identity, started, requests, client, finishes, clock, verifier);
        coordinator.attachDelivery(delivery);
        assertThat(registry.claimDispatch(entry, coordinator)).isTrue();
        var task = tasks.taskWithReceipt(ExecutionTaskResources.Kind.IO, () -> {
            carrier = Thread.currentThread();
            try {
                var opened = coordinator.open();
                opening.complete(opened);
                if (opened instanceof AgentStreamClient.StreamResponse) {
                    delivery.accepted();
                    read.complete(coordinator.receive());
                } else {
                    read.completeExceptionally(new AssertionError("Java 未建立 J01 流"));
                }
            } catch (RuntimeException | AssertionError failure) {
                opening.completeExceptionally(failure);
                read.completeExceptionally(failure);
            }
        }, receipt -> {
            registry.taskExited(entry, receipt);
            exit.complete(receipt.kind());
        });
        assertThat(registry.install(entry, task)).isTrue();
        assertThat(tasks.execute(task)).isTrue();
    }

    public AgentSseReceiver.Outcome awaitRead() throws Exception {
        var result = read.get(20, TimeUnit.SECONDS);
        assertThat(exit.get(5, TimeUnit.SECONDS)).isEqualTo(ExecutionTaskResources.ExitKind.STARTED_AND_EXITED);
        assertThat(tasks.idle()).isTrue();
        return result;
    }

    public AgentStreamClient.Result awaitOpen() throws Exception {
        return opening.get(10, TimeUnit.SECONDS);
    }

    public boolean ioClosed() {
        return ioClosed;
    }

    public void publishFinish() { AgentExecutionRuntime.publishPersistence(registry, entry, coordinator); }

    public static AgentExecutionService.FinishResult finishReal(AgentFinishService finishes, ExecutionIdentity identity,
            AgentFinishService.ExecutionScope scope, Instant deadline, AgentSseReceiver.ProtocolOutcome protocol,
            AgentResultEvidenceVerifier verifier) {
        return finishes.finishReal(identity, scope, deadline, protocol, verifier);
    }

    public static AgentFinishService finishWithVerifier(AgentExecutionService executions, AgentResultEvidenceVerifier verifier) {
        return new AgentFinishService(executions) {
            @Override AgentExecutionService.FinishResult finishReal(ExecutionIdentity identity, ExecutionScope scope,
                    Instant deadline, AgentSseReceiver.ProtocolOutcome protocol, AgentResultEvidenceVerifier ignored) {
                return super.finishReal(identity, scope, deadline, protocol, verifier);
            }
        };
    }

    @Override public void close() throws InterruptedException {
        if (ioClosed) return;
        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(6);
        try {
            coordinator.closeResources();
        } finally {
            registry.stopAdmission();
            tasks.shutdown();
        }
        assertThat(tasks.awaitTermination(Math.max(0, deadline - System.nanoTime()), TimeUnit.NANOSECONDS)).isTrue();
        assertThat(exit.getNow(null)).isEqualTo(ExecutionTaskResources.ExitKind.STARTED_AND_EXITED);
        assertThat(carrier).as("实际承载 I/O 的线程").isNotNull();
        awaitCarrierExit(carrier, deadline);
        assertThat(coordinator.resources().http()).isEqualTo(AgentStreamClient.CleanupState.CONFIRMED);
        assertThat(coordinator.resources().carrierThreadAlive()).isFalse();
        registry.refresh(entry);
        assertThat(registry.counts().active()).isZero();
        // RUNNING 执行未持久化，保留逻辑保护记录，连接和任务所有权已结束。
        var persistence = coordinator.snapshot().persistenceOutcome();
        assertThat(registry.counts().registered()).isEqualTo(
                persistence == AgentExecutionCoordinator.PersistenceOutcome.COMMITTED
                        || persistence == AgentExecutionCoordinator.PersistenceOutcome.ROLLED_BACK ? 0 : 1);
        ioClosed = true;
    }

    static void awaitCarrierExit(Thread thread, long deadline) throws InterruptedException {
        while (thread.isAlive()) {
            long remaining = deadline - System.nanoTime();
            if (remaining <= 0) {
                throw new AssertionError("I/O carrier did not exit: " + thread.getName() + " " + thread.getState()
                        + " stack=" + Arrays.stream(thread.getStackTrace()).limit(8).toList());
            }
            TimeUnit.NANOSECONDS.timedJoin(thread, remaining);
        }
    }
}
