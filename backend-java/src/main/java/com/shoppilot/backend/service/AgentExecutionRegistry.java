package com.shoppilot.backend.service;

import com.shoppilot.backend.agent.client.AgentStreamClient;
import com.shoppilot.backend.common.auth.ExecutionIdentity;
import com.shoppilot.backend.common.exception.BusinessException;
import com.shoppilot.backend.common.exception.ErrorCode;
import com.shoppilot.backend.dto.StartExecutionCommand;

import java.time.Clock;
import java.util.EnumMap;
import java.util.HashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;

/** 容量、登记凭据与本地任务归属；不执行数据库、网络或阻塞等待。 */
public final class AgentExecutionRegistry {
    public enum Rejection { STOPPING, ACTIVE_LIMIT, REGISTRY_LIMIT, PROTECTED_EXECUTION }
    public record Counts(int active, int registered, boolean accepting) { }
    public record View(AgentFinishService.ExecutionScope scope, AgentExecutionCoordinator.Snapshot decision,
                       AgentStreamClient.CleanupState http, boolean active, AgentStreamClient.Result openingFailure,
                       ErrorCode errorCode, String failureCategory, String clientRequestId,
                       AgentExecutionService.StartDisposition startDisposition, AgentExecutionService.ConflictData conflict) { }
    record Reservation(Entry entry, Rejection rejection) { }
    private final Object lock = new Object();
    private final LinkedHashSet<Entry> entries = new LinkedHashSet<>();
    private final Map<Long, Entry> executions = new HashMap<>();
    private int active;
    private boolean accepting;

    static final class Entry {
        AgentExecutionCoordinator coordinator;
        AgentFinishService.ExecutionScope scope;
        java.time.Instant deadlineAt;
        AgentExecutionCoordinator.Snapshot snapshot;
        Long merchantId, userId, conversationId;
        String clientRequestId;
        AgentStreamClient.Result openingFailure;
        ErrorCode errorCode;
        String failureCategory;
        AgentExecutionService.StartDisposition startDisposition;
        AgentExecutionService.ConflictData conflict;
        Long protectedExecutionId;
        boolean startNotCreated, dispatchClaimed, recoveryConfirmed;
        final EnumMap<ExecutionTaskResources.Kind, ExecutionTaskResources.Task> tasks = new EnumMap<>(ExecutionTaskResources.Kind.class);
        boolean active = true, initialDone, persistenceDone, neverStarted, cancelRequested;
        AgentStreamClient.CleanupState http = AgentStreamClient.CleanupState.CONFIRMED;
    }

    /** 私有构造、一次性使用，且只绑定原 StartResult 对象。 */
    static final class Permit {
        private AgentExecutionService.StartResult original;
        private Permit(AgentExecutionService.StartResult original) { this.original = original; }
        synchronized void consume(AgentExecutionService.StartResult started) {
            if (original == null || original != started) throw new IllegalStateException("Invalid coordinator registration permit");
            original = null;
        }
    }

    void activate() { synchronized (lock) { accepting = true; } }
    void stopAdmission() { stopAdmission(() -> { }); }
    void stopAdmission(Runnable publishStopping) {
        synchronized (lock) {
            accepting = false;
            publishStopping.run();
            for (var entry : entries) entry.persistenceDone = true;
        }
    }
    Reservation reserve() { return reserve(null, null); }
    Reservation reserve(ExecutionIdentity identity, StartExecutionCommand command) {
        synchronized (lock) {
            if (!accepting) return new Reservation(null, Rejection.STOPPING);
            // 原 Start 有会话内过期恢复；已有活动或未决登记时，不让另一轮 Start 绕过提交保护。
            if (identity != null && entries.stream().anyMatch(entry -> Objects.equals(entry.merchantId, identity.merchantId()) && Objects.equals(entry.userId, identity.userId())
                    && Objects.equals(entry.conversationId, command.conversationId()))) return new Reservation(null, Rejection.PROTECTED_EXECUTION);
            if (active >= 3) return new Reservation(null, Rejection.ACTIVE_LIMIT);
            if (entries.size() >= 128) return new Reservation(null, Rejection.REGISTRY_LIMIT);
            var entry = new Entry();
            if (identity != null) { entry.merchantId = identity.merchantId(); entry.userId = identity.userId(); entry.conversationId = command.conversationId(); entry.clientRequestId = command.clientRequestId(); }
            entries.add(entry); active++; return new Reservation(entry, null);
        }
    }
    AgentExecutionCoordinator attach(Entry entry, ExecutionIdentity identity, AgentExecutionService.StartResult started,
            AgentStreamRequestFactory requests, AgentStreamClient client, AgentFinishService finishes, Clock clock) {
        return attach(entry, identity, started, requests, client, finishes, clock, null);
    }

    AgentExecutionCoordinator attach(Entry entry, ExecutionIdentity identity, AgentExecutionService.StartResult started,
            AgentStreamRequestFactory requests, AgentStreamClient client, AgentFinishService finishes, Clock clock,
            AgentResultEvidenceVerifier evidence) {
        synchronized (lock) {
            if (!entries.contains(entry) || !entry.active || entry.coordinator != null || !started.claim()) throw new IllegalStateException("Start result already consumed");
            var row = started.execution();
            if (entry.conversationId != null && (!Objects.equals(entry.conversationId, row.getConversationId())
                    || !Objects.equals(entry.merchantId, row.getMerchantId()) || !Objects.equals(entry.userId, row.getUserId()))) {
                throw new IllegalArgumentException("Start result does not match its admission");
            }
            entry.scope = new AgentFinishService.ExecutionScope(row.getConversationId(), row.getId(), row.getRequestId());
            entry.deadlineAt = row.getDeadlineAt();
            entry.merchantId = identity.merchantId(); entry.userId = identity.userId(); entry.conversationId = entry.scope.conversationId();
            if (executions.containsKey(row.getId())) throw new IllegalStateException("Execution already registered");
            executions.put(row.getId(), entry);
            if (!accepting) return null;
            var coordinator = new AgentExecutionCoordinator(new Permit(started), identity, started, requests, client, finishes,
                    clock, evidence);
            entry.coordinator = coordinator; return coordinator;
        }
    }
    /** 与 STOPPING、创建许可共用同一边界；许可先取得才可在锁外进入在途 Open。 */
    boolean claimDispatch(Entry entry, AgentExecutionCoordinator coordinator) {
        synchronized (lock) {
            if (!accepting || !entries.contains(entry) || !entry.active || coordinator == null || entry.coordinator != coordinator || entry.dispatchClaimed) return false;
            entry.dispatchClaimed = true;
            return true;
        }
    }
    boolean install(Entry entry, ExecutionTaskResources.Task task) {
        synchronized (lock) {
            if (!entries.contains(entry) || !entry.active || entry.tasks.containsKey(task.kind)
                    || (!accepting && task.kind != ExecutionTaskResources.Kind.CLEANUP)) return false;
            entry.tasks.put(task.kind, task);
            return true;
        }
    }
    boolean mayBegin(Entry entry, ExecutionTaskResources.Kind kind) {
        synchronized (lock) { return entries.contains(entry) && entry.active && (accepting || kind == ExecutionTaskResources.Kind.CLEANUP); }
    }
    void taskExited(Entry entry, ExecutionTaskResources.Kind kind) {
        synchronized (lock) {
            if (!entries.contains(entry)) return;
            if (kind == ExecutionTaskResources.Kind.IO) entry.initialDone = true;
            if (kind == ExecutionTaskResources.Kind.PERSIST) entry.persistenceDone = true;
        }
        refresh(entry);
    }
    /** 精确匹配已登记的原任务；只有未启动 IO 的受限证据可回收空预留。 */
    void taskExited(Entry entry, ExecutionTaskResources.ExitEvidence evidence) {
        var task = evidence.task();
        synchronized (lock) {
            if (!entries.contains(entry) || entry.tasks.get(task.kind) != task || !task.finished()) return;
            if (task.kind == ExecutionTaskResources.Kind.IO && evidence.kind() == ExecutionTaskResources.ExitKind.CONFIRMED_NEVER_STARTED
                    && entry.http == AgentStreamClient.CleanupState.CONFIRMED
                    && entry.coordinator == null && !entry.dispatchClaimed && entry.scope == null && entry.snapshot == null
                    && entry.startDisposition == null && entry.conflict == null && entry.protectedExecutionId == null
                    && entry.openingFailure == null && entry.errorCode == null && entry.failureCategory == null) {
                entry.neverStarted = true;
            }
            if (task.kind == ExecutionTaskResources.Kind.IO) entry.initialDone = true;
            if (task.kind == ExecutionTaskResources.Kind.PERSIST) entry.persistenceDone = true;
        }
        refresh(entry);
    }
    void unresolvedWithoutCoordinator(Entry entry) {
        synchronized (lock) { if (entries.contains(entry)) entry.initialDone = true; }
        refresh(entry);
    }
    void neverStarted(Entry entry) {
        synchronized (lock) { if (entries.contains(entry)) { entry.neverStarted = true; entry.initialDone = true; } }
        refresh(entry);
    }
    boolean requestCancel(Entry entry) {
        AgentExecutionCoordinator coordinator;
        synchronized (lock) {
            if (!accepting || !entries.contains(entry) || !entry.active) return false;
            entry.cancelRequested = true; coordinator = entry.coordinator;
        }
        if (coordinator != null) coordinator.cancelHandle().request();
        return true;
    }
    boolean cancelled(Entry entry) { synchronized (lock) { return entry.cancelRequested; } }
    void openingFailure(Entry entry, AgentStreamClient.Result result) {
        if (result instanceof AgentStreamClient.StreamResponse) throw new IllegalArgumentException("Cannot retain a response as failure");
        synchronized (lock) { entry.openingFailure = result; }
    }
    void failure(Entry entry, RuntimeException failure) {
        synchronized (lock) {
            if (!entries.contains(entry)) return;
            entry.failureCategory = failure.getClass().getSimpleName();
            if (failure instanceof BusinessException business) entry.errorCode = business.getErrorCode();
        }
    }
    void startFailed(Entry entry, AgentExecutionService.StartAttempt attempt) {
        failure(entry, attempt.failure());
        synchronized (lock) {
            if (!entries.contains(entry)) return;
            entry.startDisposition = attempt.disposition();
            entry.startNotCreated = attempt.disposition() == AgentExecutionService.StartDisposition.DEFINITIVELY_NOT_CREATED;
            if (attempt.disposition() == AgentExecutionService.StartDisposition.EXISTING_EXECUTION_CONFLICT
                    && attempt.failure() instanceof BusinessException business
                    && business.getData() instanceof AgentExecutionService.ConflictData conflict) {
                entry.conflict = conflict;
                if (conflict.executionId() != null && conflict.executionId().matches("[1-9][0-9]{0,18}")
                        && java.util.Set.of("/api/v1/agent-executions/" + conflict.executionId(),
                            "/api/v2/agent-executions/" + conflict.executionId()).contains(conflict.statusUrl())) {
                    try {
                        long id = Long.parseLong(conflict.executionId());
                        if (conflict.status() != null && java.util.Set.of("SUCCEEDED", "PARTIAL", "FAILED",
                                "INTERRUPTED", "CLARIFY_REQUIRED", "CLARIFY_CLOSED").contains(conflict.status())) {
                            entry.startNotCreated = !executions.containsKey(id);
                        } else if ("RUNNING".equals(conflict.status())) {
                            entry.protectedExecutionId = id;
                            executions.putIfAbsent(id, entry);
                        }
                    } catch (NumberFormatException ignored) { /* 无法验证的定位继续保护。 */ }
                }
            }
        }
    }
    AgentExecutionCoordinator coordinator(Entry entry) { synchronized (lock) { return entry.coordinator; } }
    List<Entry> entries() { synchronized (lock) { return List.copyOf(entries); } }
    public Counts counts() { synchronized (lock) { return new Counts(active, entries.size(), accepting); } }
    View view(Entry entry) {
        refresh(entry);
        synchronized (lock) { return new View(entry.scope, entry.snapshot, entry.http, entry.active, entry.openingFailure, entry.errorCode, entry.failureCategory, entry.clientRequestId, entry.startDisposition, entry.conflict); }
    }

    void reconcileRecovery(AgentExecutionService.RecoveryProof proof) {
        synchronized (lock) {
            var entry = executions.get(proof.executionId());
            if (entry == null || entry.scope == null || !entries.contains(entry)
                    || !Objects.equals(entry.scope.executionId(), proof.executionId())
                    || !Objects.equals(entry.scope.requestId(), proof.requestId())
                    || !Objects.equals(entry.deadlineAt, proof.deadlineAt())
                    || !Objects.equals(entry.merchantId, proof.merchantId())
                    || !Objects.equals(entry.userId, proof.userId())
                    || !Objects.equals(entry.conversationId, proof.conversationId())) return;
            entry.recoveryConfirmed = true;
            if (!entry.active) remove(entry);
        }
    }

    void refresh(Entry entry) {
        AgentExecutionCoordinator coordinator;
        int completedTasks;
        synchronized (lock) {
            if (!entries.contains(entry) || !entry.active) return;
            coordinator = entry.coordinator;
            completedTasks = tasksExited(entry) ? entry.tasks.size() : -1;
        }
        // 在原任务确认退出后观察资源，避免用建流前的空连接状态证明退出。
        var snapshot = coordinator == null ? null : coordinator.snapshot();
        var resources = coordinator == null ? null : coordinator.resources();
        synchronized (lock) {
            if (!entries.contains(entry) || !entry.active || coordinator != entry.coordinator) return;
            if (snapshot != null) { entry.snapshot = snapshot; entry.http = resources.http(); }
            boolean localDone = completedTasks == entry.tasks.size() && tasksExited(entry)
                    && entry.http == AgentStreamClient.CleanupState.CONFIRMED
                    && (resources == null || resources.worker() != AgentExecutionCoordinator.WorkerState.RUNNING)
                    && (coordinator == null || snapshot.stage() == AgentExecutionCoordinator.Stage.PRE_STREAM_FAILED || entry.persistenceDone);
            if (!localDone) return;
            entry.active = false; active--;
            boolean confirmed = snapshot != null && (snapshot.persistenceOutcome() == AgentExecutionCoordinator.PersistenceOutcome.COMMITTED
                    || snapshot.persistenceOutcome() == AgentExecutionCoordinator.PersistenceOutcome.ROLLED_BACK);
            // 未决保护只保留定位及证据枚举，不长期持有正文、登录上下文或异常。
            entry.coordinator = null; entry.tasks.clear();
            if (entry.neverStarted || entry.startNotCreated || confirmed || entry.recoveryConfirmed) remove(entry);
        }
    }

    private boolean tasksExited(Entry entry) {
        return entry.initialDone && entry.tasks.values().stream().allMatch(ExecutionTaskResources.Task::finished);
    }

    private void remove(Entry entry) {
        entries.remove(entry);
        if (entry.scope != null) executions.remove(entry.scope.executionId(), entry);
        if (entry.protectedExecutionId != null) executions.remove(entry.protectedExecutionId, entry);
    }
}
