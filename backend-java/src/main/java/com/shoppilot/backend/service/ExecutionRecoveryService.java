package com.shoppilot.backend.service;

import com.shoppilot.backend.mapper.AgentExecutionMapper;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Service;

import java.time.Instant;
import java.time.Clock;
import java.util.List;
import java.util.ArrayList;
import java.util.concurrent.TimeUnit;
import java.util.function.LongSupplier;

@Service
public class ExecutionRecoveryService {
    private static final int CANDIDATE_LIMIT = 100;
    private static final long ROUND_BUDGET_NANOS = TimeUnit.SECONDS.toNanos(5);

    private record Round(ApplicationShutdownDeadline.Operation operation, long deadlineNanos) { }

    private final AgentExecutionMapper executions;
    private final AgentExecutionService service;
    private final boolean enabled;
    @Value("${demo.merchant-id:0}") private long demoMerchant;
    @Value("${demo.user-id:0}") private long demoUser;
    private final Clock clock;
    private final ApplicationShutdownDeadline shutdown;
    private final LongSupplier monotonic;
    private final Object rounds = new Object();
    private final List<Runnable> stoppedCallbacks = new ArrayList<>();
    private boolean roundActive;
    // 只在互斥的 Demo 轮次内使用，保存遍历位置，不复用恢复资格。
    private AgentExecutionMapper.Candidate demoAfter;
    private volatile boolean stopping;

    public ExecutionRecoveryService(AgentExecutionMapper executions, AgentExecutionService service, Clock clock,
                                    boolean enabled) {
        this(executions, service, clock, enabled, new ApplicationShutdownDeadline());
    }

    @Autowired
    public ExecutionRecoveryService(AgentExecutionMapper executions, AgentExecutionService service, Clock clock,
                                    @Value("${execution.recovery.enabled:false}") boolean enabled, ApplicationShutdownDeadline shutdown) {
        this(executions, service, clock, enabled, shutdown, System::nanoTime);
    }

    ExecutionRecoveryService(AgentExecutionMapper executions, AgentExecutionService service, Clock clock,
                             boolean enabled, ApplicationShutdownDeadline shutdown, LongSupplier monotonic) {
        this.executions = executions; this.service = service; this.clock = clock; this.enabled = enabled;
        this.shutdown = shutdown;
        this.monotonic = monotonic;
    }

    public int recoverExpired() {
        if (!enabled && (demoMerchant <= 0 || demoUser <= 0)) return 0;
        var round = enterRound();
        if (round == null) return 0;
        try {
            if (!checkSchema(round)) return 0;
            // 一轮扫描使用固定 Java 截止锚点；锁后仍由执行服务重新取时复核。
            Instant nowUtc = clock.instant();
            Instant afterDeadline = null;
            Long afterId = null;
            int changed = 0;
            int remaining = CANDIDATE_LIMIT;
            while (remaining > 0 && mayContinue(round)) {
                List<AgentExecutionMapper.Candidate> batch;
                try (var scan = startWork(round)) {
                    if (scan == null) return changed;
                    // 未开启全局扫描时，仅恢复当前 Demo 身份已预留的执行。
                    batch = enabled ? executions.expired(remaining, afterDeadline, afterId, nowUtc)
                            : executions.expiredDemo(demoMerchant, demoUser, remaining, nowUtc, demoAfter);
                }
                if (!enabled && batch.isEmpty() && demoAfter != null) {
                    demoAfter = null;
                    continue;
                }
                if (batch.isEmpty()) return changed;
                if (batch.size() > remaining) throw new IllegalStateException("恢复候选查询超过本轮剩余额度");
                remaining -= batch.size();
                for (var candidate : batch) {
                    if (!mayContinue(round)) return changed;
                    // 锁等待、资格未知或提交异常仍结束本轮，下轮先检查其他会话。
                    if (!enabled) demoAfter = candidate;
                    if (recoverCandidate(round, candidate)) changed++;
                }
                if (!enabled) {
                    if (remaining > 0) demoAfter = null;
                    break;
                }
                var last = batch.get(batch.size() - 1);
                afterDeadline = last.deadlineAt();
                afterId = last.id();
            }
            return changed;
        } finally { exitRound(round); }
    }

    /** 测试及受控维护仅处理显式候选，仍执行相同的锁后条件核验。 */
    public int recoverSelected(List<AgentExecutionMapper.Candidate> candidates) {
        var round = enterRound();
        if (round == null) return 0;
        try {
            if (!checkSchema(round)) return 0;
            int changed = 0;
            for (var candidate : List.copyOf(candidates.subList(0, Math.min(candidates.size(), CANDIDATE_LIMIT)))) {
                if (!mayContinue(round)) break;
                if (recoverCandidate(round, candidate)) changed++;
            }
            return changed;
        } finally { exitRound(round); }
    }

    private boolean recoverCandidate(Round round, AgentExecutionMapper.Candidate candidate) {
        ExecutionRecoveryVerifier.Verification verification;
        try (var start = startWork(round)) {
            if (start == null) return false;
            verification = service.verifyRecovery(candidate);
        }
        return switch (verification.outcome()) {
            case ELIGIBLE -> recoverQualified(round, verification.eligibility());
            case NOT_APPLICABLE -> false;
            case UNKNOWN -> throw new ExecutionRecoveryVerifier.QualificationUncertainException();
        };
    }

    private boolean recoverQualified(Round round, ExecutionRecoveryVerifier.Eligibility eligibility) {
        try (var start = startWork(round)) {
            // 写入、可能的提交核实和撤销是同一个已准入操作，关停期间须完整收敛。
            return start != null && service.recoverVerified(eligibility);
        }
    }

    private ApplicationShutdownDeadline.Operation startWork(Round round) {
        return shutdown.tryEnterBefore(monotonic, round.deadlineNanos());
    }

    private boolean mayContinue(Round round) {
        return !stopping && monotonic.getAsLong() - round.deadlineNanos() < 0 && !shutdown.closing();
    }

    private Round enterRound() {
        synchronized (rounds) {
            if (stopping || roundActive) return null;
            long deadlineNanos = monotonic.getAsLong() + ROUND_BUDGET_NANOS;
            var operation = shutdown.tryEnter();
            if (operation == null) return null;
            roundActive = true;
            return new Round(operation, deadlineNanos);
        }
    }
    private void exitRound(Round round) {
        List<Runnable> callbacks;
        synchronized (rounds) {
            round.operation().close();
            roundActive = false;
            callbacks = stopping ? List.copyOf(stoppedCallbacks) : List.of();
            if (!callbacks.isEmpty()) stoppedCallbacks.clear();
        }
        callbacks.forEach(Runnable::run);
    }
    void stopAdmission(Runnable stopped) {
        boolean idle;
        synchronized (rounds) {
            stopping = true; idle = !roundActive;
            if (!idle) stoppedCallbacks.add(stopped);
        }
        if (idle) stopped.run();
    }

    private boolean checkSchema(Round round) {
        try (var start = startWork(round)) {
            if (start == null) return false;
            if (executions.sourceColumnPresent() != 1) throw new IllegalStateException("恢复已拒绝：尚未确认 V002 execution_source 结构");
            return true;
        }
    }
}
