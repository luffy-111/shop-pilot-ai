package com.shoppilot.backend.service;

import com.shoppilot.backend.mapper.AgentExecutionMapper;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Service;

import java.time.Instant;
import java.time.Clock;
import java.util.List;

@Service
public class ExecutionRecoveryService {
    private final AgentExecutionMapper executions;
    private final AgentExecutionService service;
    private final boolean enabled;
    private final Clock clock;

    public ExecutionRecoveryService(AgentExecutionMapper executions, AgentExecutionService service, Clock clock,
                                    @Value("${execution.recovery.enabled:false}") boolean enabled) {
        this.executions = executions; this.service = service; this.clock = clock; this.enabled = enabled;
    }

    public int recoverExpired() {
        if (!enabled) return 0;
        requireSchema();
        // 一轮扫描使用固定 Java 截止锚点；锁后仍由执行服务重新取时复核。
        Instant nowUtc = clock.instant();
        Instant deadline = null; Long id = null; int changed = 0;
        while (true) {
            List<AgentExecutionMapper.Candidate> batch = executions.expired(100, deadline, id, nowUtc);
            if (batch.isEmpty()) return changed;
            for (var candidate : batch) if (service.recoverOne(candidate)) changed++;
            var last = batch.get(batch.size() - 1); deadline = last.deadlineAt(); id = last.id();
        }
    }

    /** 测试及受控维护仅处理显式候选，仍执行相同的锁后条件核验。 */
    public int recoverSelected(List<AgentExecutionMapper.Candidate> candidates) {
        requireSchema();
        int changed = 0;
        for (var candidate : List.copyOf(candidates)) if (service.recoverOne(candidate)) changed++;
        return changed;
    }

    private void requireSchema() {
        if (executions.sourceColumnPresent() != 1) throw new IllegalStateException("恢复已拒绝：尚未确认 V002 execution_source 结构");
    }
}
