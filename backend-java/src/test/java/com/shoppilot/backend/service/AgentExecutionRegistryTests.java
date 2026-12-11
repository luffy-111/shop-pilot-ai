package com.shoppilot.backend.service;

import com.shoppilot.backend.agent.client.AgentStreamClient;
import com.shoppilot.backend.dto.StartExecutionCommand;
import com.shoppilot.backend.entity.AgentExecution;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import tools.jackson.databind.json.JsonMapper;

import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;

import static org.assertj.core.api.Assertions.*;

class AgentExecutionRegistryTests {
    @ParameterizedTest
    @ValueSource(booleans = {true, false})
    void exactRecoveryAndLocalExitAreBothRequiredInEitherOrder(boolean proofFirst) throws Exception {
        var f = new RuntimeFixture();
        f.openingFailure = new AgentStreamClient.Failure(AgentStreamClient.FailureKind.CONNECTION_FAILURE,
                null, AgentStreamClient.CleanupState.CONFIRMED);
        var registry = new AgentExecutionRegistry();
        registry.activate();
        var first = attach(registry, f, f.command(1));
        var other = attach(registry, f, f.command(2));
        var proof = proof(first);
        var next = new StartExecutionCommand(first.conversationId, "request-3", "新请求");
        if (proofFirst) {
            registry.reconcileRecovery(proof);
            assertThat(registry.counts().active()).isEqualTo(2);
        } else {
            registry.taskExited(first, ExecutionTaskResources.Kind.IO);
            assertThat(registry.counts().active()).isEqualTo(1);
            registry.reconcileRecovery(new AgentExecutionService.RecoveryProof(proof.merchantId(), proof.userId(),
                    proof.conversationId(), proof.executionId(), "wrong-request", proof.deadlineAt()));
        }
        assertThat(registry.reserve(f.identity, next).rejection())
                .isEqualTo(AgentExecutionRegistry.Rejection.PROTECTED_EXECUTION);
        if (proofFirst) registry.taskExited(first, ExecutionTaskResources.Kind.IO);
        else registry.reconcileRecovery(proof);
        assertThat(registry.entries()).containsExactly(other);
        assertThat(registry.reserve(f.identity, f.command(2)).rejection())
                .isEqualTo(AgentExecutionRegistry.Rejection.PROTECTED_EXECUTION);

        var successor = attach(registry, f, next);
        registry.taskExited(successor, ExecutionTaskResources.Kind.IO);
        registry.reconcileRecovery(proof);
        registry.reconcileRecovery(proof);
        assertThat(registry.entries()).containsExactly(other, successor);
        assertThat(registry.counts().active()).isEqualTo(1);
        assertThat(registry.reserve(f.identity, next).rejection())
                .isEqualTo(AgentExecutionRegistry.Rejection.PROTECTED_EXECUTION);
    }

    private static AgentExecutionRegistry.Entry attach(AgentExecutionRegistry registry, RuntimeFixture f,
                                                         StartExecutionCommand command) {
        var entry = registry.reserve(f.identity, command).entry();
        var coordinator = registry.attach(entry, f.identity, f.started(command), f.factory, f.client, f.finishes, f.clock);
        coordinator.open();
        return entry;
    }

    private static AgentExecutionService.RecoveryProof proof(AgentExecutionRegistry.Entry entry) {
        return new AgentExecutionService.RecoveryProof(entry.merchantId, entry.userId, entry.conversationId,
                entry.scope.executionId(), entry.scope.requestId(), entry.deadlineAt);
    }

    @Test void coordinatorHasNoPublicConstructorAndDuplicateExecutionBindHasOnlyOneWinner() throws Exception {
        assertThat(AgentExecutionCoordinator.class.getConstructors()).isEmpty();
        assertThat(AgentExecutionRegistry.Permit.class.getConstructors()).isEmpty();
        var f = new RuntimeFixture(); var registry = new AgentExecutionRegistry(); registry.activate();
        var a = registry.reserve().entry(); var b = registry.reserve().entry();
        var first = f.started(f.command(1)); var second = f.started(f.command(1));
        var pool = Executors.newFixedThreadPool(2); var go = new CountDownLatch(1);
        try {
            var wins = new AtomicInteger(); var duplicates = new AtomicInteger(); var futures = new ArrayList<java.util.concurrent.Future<?>>();
            for (int i = 0; i < 2; i++) { final int index = i; futures.add(pool.submit(() -> {
                go.await();
                try { registry.attach(index == 0 ? a : b, f.identity, index == 0 ? first : second, f.factory, f.client, f.finishes, f.clock); wins.incrementAndGet(); }
                catch (IllegalStateException expected) { assertThat(expected).hasMessage("Execution already registered"); duplicates.incrementAndGet(); }
                return null;
            })); }
            go.countDown(); for (var future : futures) future.get(5, TimeUnit.SECONDS);
            assertThat(wins).hasValue(1); assertThat(duplicates).hasValue(1);
            assertThat(registry.counts().registered()).isEqualTo(2); assertThat(registry.counts().active()).isEqualTo(2);
            assertThat(List.of(a, b).stream().filter(entry -> registry.coordinator(entry) != null).count()).isEqualTo(1);
            assertThat(first.claim()).isFalse(); assertThat(second.claim()).isFalse(); verifyNoClientCalls(f);
        } finally { pool.shutdownNow(); }
    }

    private static void verifyNoClientCalls(RuntimeFixture f) { org.mockito.Mockito.verifyNoInteractions(f.client, f.finishes); }

    @Test void failedHttpCleanupKeepsCapacityEvenAfterCommittedEvidenceAndTaskExit() throws Exception {
        var f = new RuntimeFixture(); var input = new RuntimeFixture.Input(f.stream(1)); input.failClose = true; f.inputs.put(1L, input);
        var registry = new AgentExecutionRegistry(); registry.activate(); var entry = registry.reserve().entry();
        var coordinator = registry.attach(entry, f.identity, f.started(f.command(1)), f.factory, f.client, f.finishes, f.clock);
        coordinator.open(); coordinator.receive(); coordinator.persistSelected();
        registry.taskExited(entry, ExecutionTaskResources.Kind.IO); registry.taskExited(entry, ExecutionTaskResources.Kind.PERSIST);
        for (int i = 0; i < 10; i++) { coordinator.closeResources(); registry.refresh(entry); }
        assertThat(registry.counts().active()).isEqualTo(1);
        assertThat(registry.view(entry).decision().persistenceOutcome()).isEqualTo(AgentExecutionCoordinator.PersistenceOutcome.COMMITTED);
        assertThat(registry.view(entry).http()).isEqualTo(com.shoppilot.backend.agent.client.AgentStreamClient.CleanupState.UNCONFIRMED);
    }

    @Test void startResultConsumptionIsAtomicAndIsNotSerialized() throws Exception {
        var row = new AgentExecution(); row.setId(801L);
        var result = new AgentExecutionService.StartResult(row, new ExecutionGrantService.IssuedGrant("test-grant", 801L));
        var executor = Executors.newFixedThreadPool(8); var wins = new AtomicInteger(); var go = new CountDownLatch(1);
        try {
            var futures = new ArrayList<java.util.concurrent.Future<?>>();
            for (int i = 0; i < 32; i++) futures.add(executor.submit(() -> { go.await(); if (result.claim()) wins.incrementAndGet(); return null; }));
            go.countDown(); for (var f : futures) f.get(5, TimeUnit.SECONDS);
            assertThat(wins).hasValue(1); assertThat(result.claim()).isFalse();
            var json = JsonMapper.builder().build().readTree(JsonMapper.builder().build().writeValueAsString(result));
            assertThat(json.properties()).extracting(java.util.Map.Entry::getKey).containsExactly("execution");
            assertThat(result.execution()).isSameAs(row); assertThat(result.grant().executionId()).isEqualTo(801L);
        } finally { executor.shutdownNow(); }
    }

    @Test void admissionIsAtomicAtThreeAndProtectedRecordsFillExactly128() {
        var registry = new AgentExecutionRegistry(); registry.activate();
        var tickets = List.of(registry.reserve().entry(), registry.reserve().entry(), registry.reserve().entry());
        assertThat(registry.reserve().rejection()).isEqualTo(AgentExecutionRegistry.Rejection.ACTIVE_LIMIT);
        assertThat(registry.counts().active()).isEqualTo(3);
        for (var ticket : tickets) registry.unresolvedWithoutCoordinator(ticket);
        assertThat(registry.counts().active()).isZero();
        for (int i = 3; i < 128; i++) registry.unresolvedWithoutCoordinator(registry.reserve().entry());
        assertThat(registry.counts().registered()).isEqualTo(128);
        assertThat(registry.reserve().rejection()).isEqualTo(AgentExecutionRegistry.Rejection.REGISTRY_LIMIT);
        registry.stopAdmission();
        assertThat(registry.reserve().rejection()).isEqualTo(AgentExecutionRegistry.Rejection.STOPPING);
    }

    @Test void concurrentReservationsCannotExceedThree() throws Exception {
        var registry = new AgentExecutionRegistry(); registry.activate();
        var executor = Executors.newFixedThreadPool(8); var go = new CountDownLatch(1);
        try {
            var futures = new ArrayList<java.util.concurrent.Future<Boolean>>();
            for (int i = 0; i < 40; i++) futures.add(executor.submit(() -> { go.await(); return registry.reserve().entry() != null; }));
            go.countDown(); int wins = 0; for (var f : futures) if (f.get(5, TimeUnit.SECONDS)) wins++;
            assertThat(wins).isEqualTo(3); assertThat(registry.counts().registered()).isEqualTo(3);
        } finally { executor.shutdownNow(); }
    }

    @Test void unusedAdmissionCanBeReturnedOnlyOnceAndOldTicketCannotChangeNewCapacity() {
        var registry = new AgentExecutionRegistry(); registry.activate(); var old = registry.reserve().entry();
        registry.neverStarted(old); registry.neverStarted(old);
        assertThat(registry.counts().registered()).isZero();
        var current = registry.reserve().entry(); registry.neverStarted(old);
        assertThat(registry.counts().active()).isEqualTo(1);
        registry.neverStarted(current); assertThat(registry.counts().active()).isZero();
    }
}
