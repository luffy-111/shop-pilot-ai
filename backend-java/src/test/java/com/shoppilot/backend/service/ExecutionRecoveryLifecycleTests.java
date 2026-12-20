package com.shoppilot.backend.service;

import com.shoppilot.backend.config.CoordinatedApplicationContextFactory;
import com.shoppilot.backend.config.ExecutionConfig;
import com.shoppilot.backend.config.AgentExecutionRuntimeConfig;
import com.shoppilot.backend.agent.client.AgentStreamClient;
import com.shoppilot.backend.entity.AgentExecution;
import com.shoppilot.backend.entity.Conversation;
import com.shoppilot.backend.mapper.AgentExecutionMapper;
import com.shoppilot.backend.mapper.ChatMessageMapper;
import com.shoppilot.backend.mapper.ConversationMapper;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.junit.jupiter.params.provider.CsvSource;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.TransactionSystemException;
import org.springframework.transaction.support.SimpleTransactionStatus;
import org.springframework.core.env.MapPropertySource;
import org.springframework.boot.ApplicationRunner;
import org.springframework.boot.DefaultApplicationArguments;
import org.springframework.test.util.ReflectionTestUtils;
import tools.jackson.databind.json.JsonMapper;

import java.time.Clock;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;

import static org.assertj.core.api.Assertions.*;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

class ExecutionRecoveryLifecycleTests {
    private static final Instant NOW = Instant.parse("2026-11-16T02:00:00.123Z");
    private static final AgentExecutionMapper.Candidate CANDIDATE = new AgentExecutionMapper.Candidate(801L, 1L, 101L, 701L, NOW);

    @Test void springWiringSharesTheRootEpochAndChildCannotOwnManagedBackgroundWork() throws Exception {
        var fixture = new RuntimeFixture(); var mapper = mock(AgentExecutionMapper.class);
        when(mapper.sourceColumnPresent()).thenReturn(1); when(mapper.expired(anyInt(), any(), any(), any())).thenReturn(List.of());
        var root = new CoordinatedApplicationContextFactory.PlainContext();
        root.getEnvironment().getPropertySources().addFirst(new MapPropertySource("shutdown-test", java.util.Map.of(
                "execution.agent.runtime.enabled", "true", "execution.recovery.enabled", "true")));
        root.registerBean(AgentExecutionService.class, () -> fixture.executions);
        root.registerBean(AgentStreamRequestFactory.class, () -> fixture.factory);
        root.registerBean(AgentStreamClient.class, () -> fixture.client);
        root.registerBean(AgentFinishService.class, () -> fixture.finishes);
        root.registerBean(Clock.class, () -> fixture.clock);
        root.registerBean(ExecutionRecoveryService.class, () -> new ExecutionRecoveryService(mapper, fixture.executions, fixture.clock, true, root.shutdownDeadline()));
        root.register(ExecutionConfig.class, AgentExecutionRuntimeConfig.class);
        try (root) {
            root.refresh();
            var runtime = root.getBean(AgentExecutionRuntime.class); var recovery = root.getBean(ExecutionRecoveryLifecycle.class);
            assertThat(ReflectionTestUtils.getField(runtime, "shutdown")).isSameAs(root.shutdownDeadline());
            assertThat(ReflectionTestUtils.getField(recovery, "shutdown")).isSameAs(root.shutdownDeadline());
            assertThat(root.shutdownDeadline().inFlight()).isEqualTo(2);
            var startup = root.getBean(ApplicationRunner.class);
            startup.run(new DefaultApplicationArguments()); startup.run(new DefaultApplicationArguments());
            verify(mapper, times(1)).expired(100, null, null, fixture.now);
            try (var child = new CoordinatedApplicationContextFactory.PlainContext()) {
                child.setParent(root); child.register(AgentExecutionRuntimeConfig.class);
                assertThatThrownBy(child::refresh).hasRootCauseMessage("Agent runtime must belong to the root context");
                assertThat(root.shutdownDeadline().epoch()).isNull(); assertThat(runtime.isRunning()).isTrue();
            }
            try (var child = new CoordinatedApplicationContextFactory.PlainContext()) {
                child.setParent(root); child.register(ExecutionConfig.class);
                assertThatThrownBy(child::refresh).hasRootCauseMessage("Recovery must belong to the root context");
                assertThat(root.shutdownDeadline().epoch()).isNull(); assertThat(root.shutdownDeadline().inFlight()).isEqualTo(2);
            }
        }
        assertThat(root.shutdownDeadline().state()).isEqualTo(ApplicationShutdownDeadline.State.STOPPED);
    }

    @ParameterizedTest
    @CsvSource({"true,1,2,true", "false,1,2,false", "true,0,0,false", "TRUE,1,2,true", "on,1,2,false", "1,1,2,false"})
    void boundDemoSchedulesRecoveryOnlyInExecutionRuntime(String runtime, long merchant, long user, boolean expected) {
        var recovery = mock(ExecutionRecoveryService.class);
        doAnswer(call -> { call.getArgument(0, Runnable.class).run(); return null; }).when(recovery).stopAdmission(any());
        try (var context = new CoordinatedApplicationContextFactory.PlainContext()) {
            context.getEnvironment().getPropertySources().addFirst(new MapPropertySource("demo", java.util.Map.of(
                    "execution.recovery.enabled", false, "execution.agent.runtime.enabled", runtime,
                    "demo.merchant-id", merchant, "demo.user-id", user)));
            context.registerBean(ExecutionRecoveryService.class, () -> recovery);
            context.register(ExecutionConfig.class);
            context.refresh();
            assertThat(context.getBeansOfType(ExecutionRecoveryLifecycle.class)).hasSize(expected ? 1 : 0);
        }
    }

    @Test void disabledConfigurationCreatesNoRecoveryLifecycleOrDatabaseCalls() {
        var recovery = mock(ExecutionRecoveryService.class);
        try (var context = new CoordinatedApplicationContextFactory.PlainContext()) {
            context.registerBean(ExecutionRecoveryService.class, () -> recovery);
            context.register(ExecutionConfig.class); context.refresh();
            assertThat(context.getBeansOfType(ExecutionRecoveryLifecycle.class)).isEmpty();
            assertThat(context.getBean(ApplicationShutdownDeadline.class)).isSameAs(context.shutdownDeadline());
            var runner = context.getBean(ApplicationRunner.class);
            assertThatCode(() -> runner.run(new DefaultApplicationArguments())).doesNotThrowAnyException();
            verifyNoInteractions(recovery);
        }
    }

    @Test void startupInvocationIsOnceAndStopDoesNotStartAnotherRound() throws Exception {
        var shutdown = new ApplicationShutdownDeadline();
        var recovery = mock(ExecutionRecoveryService.class);
        doAnswer(call -> { ((Runnable) call.getArgument(0)).run(); return null; }).when(recovery).stopAdmission(any());
        var lifecycle = new ExecutionRecoveryLifecycle(recovery, shutdown); lifecycle.start();
        var stopped = new CountDownLatch(1);
        lifecycle.startupCheck(); lifecycle.startupCheck();
        lifecycle.stop(stopped::countDown);
        lifecycle.startupCheck();
        assertThat(stopped.await(5, TimeUnit.SECONDS)).isTrue();
        verify(recovery, times(1)).recoverExpired();
        assertThat(shutdown.inFlight()).isZero(); assertThat(lifecycle.isRunning()).isFalse();
    }

    @ParameterizedTest @ValueSource(booleans = {false, true})
    void stoppingDuringQualificationNeverStartsWriteAndDoesNotHideUnknown(boolean unknown) throws Exception {
        var mapper = mock(AgentExecutionMapper.class); var executions = mock(AgentExecutionService.class);
        var entered = new CountDownLatch(1); var release = new CountDownLatch(1);
        var shutdown = new ApplicationShutdownDeadline();
        when(mapper.sourceColumnPresent()).thenReturn(1);
        when(executions.verifyRecovery(CANDIDATE)).thenAnswer(call -> {
            entered.countDown(); RuntimeFixture.await(release);
            return new ExecutionRecoveryVerifier.Verification(unknown ? ExecutionRecoveryVerifier.Outcome.UNKNOWN : ExecutionRecoveryVerifier.Outcome.ELIGIBLE,
                    unknown ? null : mock(ExecutionRecoveryVerifier.Eligibility.class));
        });
        var recovery = new ExecutionRecoveryService(mapper, executions, Clock.fixed(NOW, ZoneOffset.UTC), false, shutdown);
        var lifecycle = new ExecutionRecoveryLifecycle(recovery, shutdown); lifecycle.start();
        var callbacks = new AtomicInteger(); var threads = Executors.newSingleThreadExecutor();
        try {
            var task = threads.submit(() -> recovery.recoverSelected(List.of(CANDIDATE)));
            assertThat(entered.await(5, TimeUnit.SECONDS)).isTrue();
            lifecycle.stop(callbacks::incrementAndGet);
            assertThat(callbacks).hasValue(0); assertThat(shutdown.inFlight()).isEqualTo(3);
            assertThat(recovery.recoverSelected(List.of(CANDIDATE))).isZero();
            release.countDown();
            if (unknown) assertThatThrownBy(() -> task.get(5, TimeUnit.SECONDS))
                    .hasCauseInstanceOf(ExecutionRecoveryVerifier.QualificationUncertainException.class);
            else assertThat(task.get(5, TimeUnit.SECONDS)).isZero();
            assertThat(callbacks).hasValue(1); assertThat(shutdown.inFlight()).isZero();
            verify(executions, times(1)).verifyRecovery(CANDIDATE);
            verify(executions, never()).recoverVerified(any()); verify(executions, never()).recoverOne(any());
        } finally { release.countDown(); threads.shutdown(); }
    }

    @ParameterizedTest @ValueSource(ints = {2, 3})
    void closingBetweenCandidateSelectionAndStagePermissionDoesNotStartAnotherTransaction(int deniedStage) throws Exception {
        var shutdown = spy(new ApplicationShutdownDeadline());
        var stage = new AtomicInteger();
        var atGate = new CountDownLatch(1);
        var release = new CountDownLatch(1);
        doAnswer(call -> {
            if (stage.incrementAndGet() == deniedStage) {
                atGate.countDown();
                RuntimeFixture.await(release);
            }
            return call.callRealMethod();
        }).when(shutdown).tryEnterBefore(any(), anyLong());
        var conversations = mock(ConversationMapper.class);
        var executions = mock(AgentExecutionMapper.class);
        var messages = mock(ChatMessageMapper.class);
        var grants = mock(ExecutionGrantService.class);
        var manager = mock(PlatformTransactionManager.class);
        var clock = Clock.fixed(NOW, ZoneOffset.UTC);
        var conversation = new Conversation();
        conversation.setId(701L);
        var row = new AgentExecution();
        row.setId(801L); row.setMerchantId(1L); row.setUserId(101L); row.setConversationId(701L);
        row.setRequestId("11111111-1111-4111-8111-111111111111");
        row.setExecutionSource("CHAT_API"); row.setStatus("RUNNING"); row.setDeadlineAt(NOW);
        when(manager.getTransaction(any())).thenAnswer(call -> new SimpleTransactionStatus());
        when(conversations.lockOwned(1L, 101L, 701L)).thenReturn(conversation);
        when(executions.lockOwned(1L, 101L, 701L, 801L)).thenReturn(row);
        when(executions.sourceColumnPresent()).thenReturn(1);
        var service = new AgentExecutionService(conversations, executions, messages, mock(LoginAuthenticationService.class),
                grants, clock, JsonMapper.builder().build(), manager);
        var recovery = new ExecutionRecoveryService(executions, service, clock, false, shutdown);
        var threads = Executors.newSingleThreadExecutor();
        try {
            var call = threads.submit(() -> recovery.recoverSelected(List.of(CANDIDATE)));
            assertThat(atGate.await(5, TimeUnit.SECONDS)).isTrue();
            assertThat(shutdown.inFlight()).isEqualTo(1);
            shutdown.beginClosing();
            assertThat(shutdown.inFlight()).isEqualTo(1);
            release.countDown();
            assertThat(call.get(5, TimeUnit.SECONDS)).isZero();
            int expected = deniedStage == 2 ? 0 : 1;
            verify(manager, times(expected)).getTransaction(any());
            verify(manager, times(expected)).commit(any());
            verify(executions, never()).interrupt(any(), any(), any(), any(), any());
            verifyNoInteractions(messages, grants);
            assertThat(shutdown.inFlight()).isZero();
        } finally {
            release.countDown();
            threads.shutdown();
        }
    }

    @ParameterizedTest @CsvSource({"commit,COMMITTED", "verification,COMMITTED", "grant,COMMITTED", "verification,UNKNOWN"})
    void commitVerificationAndGrantCleanupRemainOwnedBeyondSharedDeadline(String stopPhase, String outcome) throws Exception {
        var clock = new AtomicLong(); var shutdown = new ApplicationShutdownDeadline(clock::get);
        var roundClock = new AtomicLong();
        var conversations = mock(ConversationMapper.class); var executions = mock(AgentExecutionMapper.class);
        var messages = mock(ChatMessageMapper.class); var auth = mock(LoginAuthenticationService.class);
        var grants = mock(ExecutionGrantService.class); var manager = mock(PlatformTransactionManager.class);
        var conversation = new Conversation(); conversation.setId(701L); conversation.setNextMessageSeq(2L);
        var row = new AgentExecution(); row.setId(801L); row.setMerchantId(1L); row.setUserId(101L); row.setConversationId(701L);
        row.setRequestId("11111111-1111-4111-8111-111111111111"); row.setExecutionSource("CHAT_API"); row.setStatus("RUNNING");
        row.setStartedAt(NOW.minusSeconds(180)); row.setDeadlineAt(NOW);
        when(manager.getTransaction(any())).thenAnswer(call -> new SimpleTransactionStatus());
        var commits = new AtomicInteger();
        var commitEntered = new CountDownLatch(1); var releaseCommit = new CountDownLatch(1);
        doAnswer(call -> {
            if (commits.incrementAndGet() == 2) {
                commitEntered.countDown();
                if (stopPhase.equals("commit")) RuntimeFixture.await(releaseCommit);
                throw new TransactionSystemException("fixture acknowledgement loss");
            }
            return null;
        }).when(manager).commit(any());
        when(conversations.lockOwned(1L, 101L, 701L)).thenReturn(conversation);
        var verificationEntered = new CountDownLatch(1); var releaseVerification = new CountDownLatch(1);
        var reads = new AtomicInteger();
        when(executions.lockOwned(1L, 101L, 701L, 801L)).thenAnswer(call -> {
            if (reads.incrementAndGet() == 3) {
                verificationEntered.countDown(); RuntimeFixture.await(releaseVerification);
                if (outcome.equals("UNKNOWN")) row.setRequestId("22222222-2222-4222-8222-222222222222");
            }
            return row;
        });
        when(executions.sourceColumnPresent()).thenReturn(1); when(executions.interrupt(any(), any(), any(), any(), any())).thenReturn(1);
        when(conversations.touchOwned(any(), any(), any(), any())).thenReturn(1);
        var grantEntered = new CountDownLatch(1); var releaseGrant = new CountDownLatch(1);
        when(grants.revokeForRecovery(row)).thenAnswer(call -> {
            assertThat(commits).hasValue(3); grantEntered.countDown(); RuntimeFixture.await(releaseGrant);
            return ExecutionGrantService.Revocation.FAILED;
        });
        var service = new AgentExecutionService(conversations, executions, messages, auth, grants,
                Clock.fixed(NOW, ZoneOffset.UTC), JsonMapper.builder().build(), manager);
        var recovery = new ExecutionRecoveryService(executions, service, Clock.fixed(NOW, ZoneOffset.UTC), false, shutdown, roundClock::get);
        var lifecycle = new ExecutionRecoveryLifecycle(recovery, shutdown); lifecycle.start();
        var context = new CoordinatedApplicationContextFactory.PlainContext(shutdown);
        var destroyed = new AtomicInteger();
        context.registerBean("probe", AutoCloseable.class, () -> destroyed::incrementAndGet, bean -> bean.setDestroyMethodName("close"));
        context.refresh(); var threads = Executors.newFixedThreadPool(2); var callbacks = new AtomicInteger();
        try {
            if (stopPhase.equals("grant")) releaseVerification.countDown();
            var task = threads.submit(() -> recovery.recoverSelected(List.of(CANDIDATE)));
            var stopAt = switch (stopPhase) {
                case "commit" -> commitEntered;
                case "grant" -> grantEntered;
                default -> verificationEntered;
            };
            assertThat(stopAt.await(5, TimeUnit.SECONDS)).isTrue();
            lifecycle.stop(callbacks::incrementAndGet); clock.set(5_000_000_000L); roundClock.set(5_000_000_000L);
            var closing = threads.submit(context::close);
            assertThat(shutdown.state()).isEqualTo(ApplicationShutdownDeadline.State.STOPPING_UNCONFIRMED);
            assertThat(destroyed).hasValue(0); assertThat(callbacks).hasValue(0); assertThat(closing.isDone()).isFalse();
            if (stopPhase.equals("commit")) {
                verify(manager, times(2)).getTransaction(any());
                releaseCommit.countDown();
                assertThat(verificationEntered.await(5, TimeUnit.SECONDS)).isTrue();
                assertThat(destroyed).hasValue(0); assertThat(callbacks).hasValue(0);
            }
            releaseVerification.countDown();
            if (outcome.equals("COMMITTED")) {
                assertThat(grantEntered.await(5, TimeUnit.SECONDS)).isTrue();
                assertThat(destroyed).hasValue(0); assertThat(callbacks).hasValue(0);
                releaseGrant.countDown(); assertThat(task.get(5, TimeUnit.SECONDS)).isEqualTo(1);
            } else {
                assertThatThrownBy(() -> task.get(5, TimeUnit.SECONDS))
                        .hasCauseInstanceOf(AgentExecutionService.CommitVerificationException.class)
                        .satisfies(error -> assertThat(((AgentExecutionService.CommitVerificationException) error.getCause()).getOutcome())
                                .isEqualTo(AgentExecutionService.CommitOutcome.UNKNOWN));
                verifyNoInteractions(grants);
            }
            closing.get(5, TimeUnit.SECONDS);
            assertThat(destroyed).hasValue(1); assertThat(callbacks).hasValue(1); assertThat(shutdown.inFlight()).isZero();
            verify(executions, times(1)).interrupt(1L, 101L, 701L, 801L, NOW);
            if (outcome.equals("COMMITTED")) verify(messages).lockRole(1L, 701L, 801L, "ASSISTANT");
            else verifyNoInteractions(messages);
            verify(messages, never()).insert(any()); verify(conversations, never()).advanceSequence(any(), any(), any(), any(), any());
            verify(manager, times(3)).getTransaction(any());
            if (outcome.equals("COMMITTED")) verify(grants, times(1)).revokeForRecovery(row);
        } finally { releaseCommit.countDown(); releaseVerification.countDown(); releaseGrant.countDown(); threads.shutdown(); context.close(); }
    }
}
