package com.shoppilot.backend.service;

import com.shoppilot.backend.agent.client.AgentStreamClient;
import com.shoppilot.backend.config.AgentExecutionRuntimeConfig;
import com.shoppilot.backend.config.CoordinatedApplicationContextFactory;
import org.junit.jupiter.api.Test;
import org.springframework.context.annotation.AnnotationConfigApplicationContext;
import org.springframework.core.env.MapPropertySource;

import java.time.Clock;
import java.util.Map;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicLong;

import static org.assertj.core.api.Assertions.*;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

class AgentExecutionRuntimeLifecycleTests {
    @Test void failedOwnerCannotStopOrCloseTheCurrentOwnersAdmission() throws Exception {
        var f = new RuntimeFixture(); var first = f.runtime(); var rejected = f.runtime();
        try {
            first.start(); assertThatThrownBy(rejected::start).isInstanceOf(IllegalStateException.class); rejected.stop();
            assertThat(first.counts().accepting()).isTrue(); first.begin(f.identity, f.command(1));
            RuntimeFixture.until(() -> first.counts().registered() == 0);
        } finally { rejected.stop(); first.stop(); }
    }

    @Test void disabledByDefaultAndTwoRealContextsCannotBothBecomeJvmOwner() throws Exception {
        var f = new RuntimeFixture();
        try (var disabled = context(f, null)) {
            disabled.refresh(); assertThat(disabled.getBeansOfType(AgentExecutionRuntime.class)).isEmpty();
        }
        try (var first = context(f, true); var second = context(f, true)) {
            first.refresh(); assertThat(first.getBean(AgentExecutionRuntime.class).isRunning()).isTrue();
            assertThatThrownBy(second::refresh).hasRootCauseInstanceOf(IllegalStateException.class);
            assertThat(first.getBean(AgentExecutionRuntime.class).isRunning()).isTrue();
        }
        try (var next = context(f, true)) { next.refresh(); assertThat(next.getBean(AgentExecutionRuntime.class).isRunning()).isTrue(); }
        // 四个真实 Spring 上下文刷新时会向 mock 注入 @Autowired recoveryRuntime(ObjectProvider)，但不应触发任何业务方法。
        verify(f.executions, times(4)).recoveryRuntime(notNull());
        verifyNoMoreInteractions(f.executions);
        verifyNoInteractions(f.client, f.finishes);
    }

    @Test void allCleanupSharesFiveSecondsAndTimeoutKeepsOwnershipUntilRealExit() throws Exception {
        var f = new RuntimeFixture(); var inputs = new java.util.ArrayList<RuntimeFixture.Input>();
        for (long i = 1; i <= 3; i++) { var input = new RuntimeFixture.Input(f.stream(i)); input.blockRead = true; input.blockClose = true; f.inputs.put(i, input); inputs.add(input); }
        var elapsed = new AtomicLong();
        var runtime = new AgentExecutionRuntime(f.executions, f.factory, f.client, f.finishes, f.clock,
                f.ownership, elapsed::get, nanos -> { elapsed.addAndGet(nanos); Thread.yield(); });
        var next = f.runtime();
        try {
            runtime.start(); for (int i = 1; i <= 3; i++) runtime.begin(f.identity, f.command(i));
            for (var input : inputs) assertThat(input.reading.await(5, TimeUnit.SECONDS)).isTrue();
            runtime.stop(); assertThat(elapsed).hasValue(TimeUnit.SECONDS.toNanos(5));
            assertThat(runtime.counts().active()).isEqualTo(3);
            assertThatThrownBy(next::start).isInstanceOf(IllegalStateException.class);
            verifyNoInteractions(f.finishes);
            for (var input : inputs) input.releaseClose.countDown(); RuntimeFixture.until(() -> runtime.counts().active() == 0);
            RuntimeFixture.until(() -> { try { next.start(); return true; } catch (IllegalStateException expected) { return false; } });
        } finally { for (var input : inputs) { input.release.countDown(); input.releaseClose.countDown(); } runtime.stop(); next.stop(); }
    }

    @Test void startReturningAfterStoppingCannotCreateCoordinatorOrDispatchOrRevoke() throws Exception {
        var f = new RuntimeFixture(); var entered = new CountDownLatch(1); var release = new CountDownLatch(1);
        doAnswer(call -> { entered.countDown(); RuntimeFixture.await(release); return f.started(call.getArgument(1)); }).when(f.executions).start(any(), any());
        var runtime = f.runtime(); runtime.start(); var accepted = runtime.begin(f.identity, f.command(1));
        var stopped = new Thread(runtime::stop, "runtime-stop-test");
        try {
            assertThat(entered.await(5, TimeUnit.SECONDS)).isTrue(); stopped.start();
            RuntimeFixture.until(() -> !runtime.counts().accepting()); release.countDown(); stopped.join(5000);
            assertThat(stopped.isAlive()).isFalse(); assertThat(runtime.counts().active()).isZero();
            assertThat(runtime.counts().registered()).isEqualTo(1); assertThat(accepted.handle().view().decision()).isNull();
            assertThat(accepted.handle().view().clientRequestId()).isEqualTo("request-1");
            verifyNoInteractions(f.client, f.finishes); verify(f.executions, times(1)).start(any(), any());
            assertThat(runtime.begin(f.identity, f.command(2)).rejection()).isEqualTo(AgentExecutionRuntime.Rejection.STOPPING);
        } finally { release.countDown(); stopped.join(5000); runtime.stop(); }
    }

    private static AnnotationConfigApplicationContext context(RuntimeFixture f, Boolean enabled) {
        var context = new CoordinatedApplicationContextFactory.PlainContext();
        if (enabled != null) context.getEnvironment().getPropertySources().addFirst(new MapPropertySource("runtime-test", Map.of("execution.agent.runtime.enabled", enabled.toString())));
        context.registerBean(AgentExecutionService.class, () -> f.executions);
        context.registerBean(AgentStreamRequestFactory.class, () -> f.factory);
        context.registerBean(AgentStreamClient.class, () -> f.client);
        context.registerBean(AgentFinishService.class, () -> f.finishes);
        context.registerBean(Clock.class, () -> f.clock); context.register(AgentExecutionRuntimeConfig.class); return context;
    }
}
