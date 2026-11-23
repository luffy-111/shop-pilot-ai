package com.shoppilot.backend.config;

import com.shoppilot.backend.agent.client.AgentStreamClient;
import com.shoppilot.backend.service.AgentExecutionRuntime;
import com.shoppilot.backend.service.AgentExecutionService;
import com.shoppilot.backend.service.AgentFinishService;
import com.shoppilot.backend.service.AgentResultEvidenceVerifier;
import com.shoppilot.backend.service.AgentStreamRequestFactory;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.jdbc.core.JdbcTemplate;

import java.time.Clock;

/** 显式开启运行时，不联动独立 Recovery。容量采用本批批准的固定值。 */
@Configuration(proxyBeanMethods = false)
public class AgentExecutionRuntimeConfig {
    enum WorkerMode { MOCK, REAL }

    @Bean
    WorkerMode agentWorkerMode(@Value("${execution.agent.worker-mode:mock}") String value) {
        return switch (value) {
            case "mock" -> WorkerMode.MOCK;
            case "real" -> WorkerMode.REAL;
            default -> throw new IllegalArgumentException("Invalid execution.agent.worker-mode");
        };
    }

    @Bean(destroyMethod = "")
    @ConditionalOnProperty(name = "execution.agent.runtime.enabled", havingValue = "true")
    public AgentExecutionRuntime agentExecutionRuntime(AgentExecutionService executions, AgentStreamRequestFactory requests,
            AgentStreamClient client, AgentFinishService finishes, Clock clock, WorkerMode mode,
            ObjectProvider<AgentResultEvidenceVerifier> evidence, ObjectProvider<JdbcTemplate> jdbc) {
        if (mode == WorkerMode.MOCK) return new AgentExecutionRuntime(executions, requests, client, finishes, clock);
        Integer receipts = jdbc.getObject().queryForObject("""
                SELECT COUNT(*) FROM information_schema.STATISTICS
                WHERE TABLE_SCHEMA=DATABASE() AND TABLE_NAME='agent_tool_receipt'
                    AND NON_UNIQUE=0 AND SEQ_IN_INDEX=1
                    AND INDEX_NAME IN ('uk_tool_receipt_call', 'uk_tool_receipt_seq')
                """, Integer.class);
        if (!Integer.valueOf(2).equals(receipts)) throw new IllegalStateException("Real Agent requires V003 tool receipts");
        return new AgentExecutionRuntime(executions, requests, client, finishes, clock, evidence.getObject());
    }
}
