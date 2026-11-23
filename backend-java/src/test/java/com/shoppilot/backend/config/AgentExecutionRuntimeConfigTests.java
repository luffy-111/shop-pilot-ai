package com.shoppilot.backend.config;

import com.shoppilot.backend.service.AgentExecutionRuntime;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.boot.test.context.runner.ApplicationContextRunner;

import static org.assertj.core.api.Assertions.assertThat;

class AgentExecutionRuntimeConfigTests {
    private final ApplicationContextRunner context = new ApplicationContextRunner()
            .withUserConfiguration(AgentExecutionRuntimeConfig.class);

    @Test void defaultsToMockWithRuntimeDisabled() {
        context.run(app -> {
            assertThat(app).hasNotFailed().doesNotHaveBean(AgentExecutionRuntime.class);
            assertThat(app.getBean(AgentExecutionRuntimeConfig.WorkerMode.class)).isEqualTo(AgentExecutionRuntimeConfig.WorkerMode.MOCK);
        });
    }

    @Test void realModeDoesNotImplicitlyEnableRuntime() {
        context.withPropertyValues("execution.agent.worker-mode=real").run(app -> {
            assertThat(app).hasNotFailed().doesNotHaveBean(AgentExecutionRuntime.class);
            assertThat(app.getBean(AgentExecutionRuntimeConfig.WorkerMode.class)).isEqualTo(AgentExecutionRuntimeConfig.WorkerMode.REAL);
        });
    }

    @ParameterizedTest
    @ValueSource(strings = {"REAL", "yes", "unknown"})
    void invalidModeFailsEvenWithRuntimeDisabled(String mode) {
        context.withPropertyValues("execution.agent.worker-mode=" + mode).run(app ->
                assertThat(app.getStartupFailure()).hasRootCauseMessage("Invalid execution.agent.worker-mode"));
    }
}
