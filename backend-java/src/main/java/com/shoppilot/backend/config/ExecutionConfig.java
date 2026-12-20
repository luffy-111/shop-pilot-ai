package com.shoppilot.backend.config;

import com.shoppilot.backend.service.ExecutionRecoveryService;
import com.shoppilot.backend.service.ExecutionRecoveryLifecycle;
import com.shoppilot.backend.service.ApplicationShutdownDeadline;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.boot.ApplicationRunner;
import org.springframework.context.annotation.Condition;
import org.springframework.context.annotation.ConditionContext;
import org.springframework.context.annotation.Conditional;
import org.springframework.core.type.AnnotatedTypeMetadata;
import org.springframework.context.ApplicationContext;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;

import java.time.Duration;

@Configuration(proxyBeanMethods = false)
@org.springframework.boot.context.properties.EnableConfigurationProperties(com.shoppilot.backend.context.ClarificationPolicy.class)
public class ExecutionConfig {
    public static final Duration EXECUTION_LIMIT = Duration.ofSeconds(180);
    public static final Duration MODEL_LIMIT = Duration.ofSeconds(60);
    public static final int MAX_MODEL_CALLS = 6;
    public static final int MAX_TOOL_CALLS = 5;

    @Bean
    ApplicationShutdownDeadline applicationShutdownDeadline(ApplicationContext context) {
        return CoordinatedApplicationContextFactory.managedDeadline(context).orElseGet(ApplicationShutdownDeadline::new);
    }

    static final class RecoveryRequired implements Condition {
        @Override public boolean matches(ConditionContext context, AnnotatedTypeMetadata metadata) {
            var env = context.getEnvironment();
            return env.getProperty("execution.recovery.enabled", Boolean.class, false)
                    // DemoSeed 等非执行进程也会加载演示身份，不能在其中启动后台恢复。
                    || ("true".equalsIgnoreCase(env.getProperty("execution.agent.runtime.enabled"))
                    && env.getProperty("demo.merchant-id", Long.class, 0L) > 0
                    && env.getProperty("demo.user-id", Long.class, 0L) > 0);
        }
    }

    @Bean
    @Conditional(RecoveryRequired.class)
    ExecutionRecoveryLifecycle executionRecoveryLifecycle(ExecutionRecoveryService recovery, ApplicationShutdownDeadline shutdown, ApplicationContext context) {
        if (context.getParent() != null) throw new IllegalStateException("Recovery must belong to the root context");
        if (CoordinatedApplicationContextFactory.managedDeadline(context).isEmpty()) {
            throw new IllegalStateException("Recovery requires a coordinated context");
        }
        return new ExecutionRecoveryLifecycle(recovery, shutdown);
    }

    @Bean
    ApplicationRunner executionRecoveryRunner(ObjectProvider<ExecutionRecoveryLifecycle> recovery) {
        return args -> { var enabled = recovery.getIfAvailable(); if (enabled != null) enabled.startupCheck(); };
    }
}
