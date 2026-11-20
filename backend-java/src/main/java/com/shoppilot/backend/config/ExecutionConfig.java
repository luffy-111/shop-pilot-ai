package com.shoppilot.backend.config;

import com.shoppilot.backend.service.ExecutionRecoveryService;
import com.shoppilot.backend.service.ApplicationShutdownDeadline;
import org.springframework.boot.ApplicationRunner;
import org.springframework.context.ApplicationContext;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;

import java.time.Duration;

@Configuration(proxyBeanMethods = false)
public class ExecutionConfig {
    public static final Duration EXECUTION_LIMIT = Duration.ofSeconds(180);
    public static final Duration MODEL_LIMIT = Duration.ofSeconds(60);
    public static final int MAX_MODEL_CALLS = 6;
    public static final int MAX_TOOL_CALLS = 5;

    @Bean
    ApplicationShutdownDeadline applicationShutdownDeadline(ApplicationContext context) {
        return CoordinatedApplicationContextFactory.managedDeadline(context).orElseGet(ApplicationShutdownDeadline::new);
    }

    @Bean
    ApplicationRunner executionRecoveryRunner(ExecutionRecoveryService recovery) {
        // 默认关闭；显式启用后仍先验证来源列，不执行任何迁移。
        return args -> recovery.recoverExpired();
    }
}
