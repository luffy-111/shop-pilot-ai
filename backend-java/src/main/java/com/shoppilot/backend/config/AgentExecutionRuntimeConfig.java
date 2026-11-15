package com.shoppilot.backend.config;

import com.shoppilot.backend.agent.client.AgentStreamClient;
import com.shoppilot.backend.service.AgentExecutionRuntime;
import com.shoppilot.backend.service.AgentExecutionService;
import com.shoppilot.backend.service.AgentFinishService;
import com.shoppilot.backend.service.AgentStreamRequestFactory;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;

import java.time.Clock;

/** 显式开启运行时，不联动独立 Recovery。容量采用本批批准的固定值。 */
@Configuration(proxyBeanMethods = false)
public class AgentExecutionRuntimeConfig {
    @Bean(destroyMethod = "")
    @ConditionalOnProperty(name = "execution.agent.runtime.enabled", havingValue = "true")
    public AgentExecutionRuntime agentExecutionRuntime(AgentExecutionService executions, AgentStreamRequestFactory requests,
            AgentStreamClient client, AgentFinishService finishes, Clock clock) {
        return new AgentExecutionRuntime(executions, requests, client, finishes, clock);
    }
}
