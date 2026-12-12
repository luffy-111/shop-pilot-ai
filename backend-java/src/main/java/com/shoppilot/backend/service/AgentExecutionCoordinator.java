package com.shoppilot.backend.service;

import com.shoppilot.backend.agent.client.AgentSseReceiver;
import com.shoppilot.backend.agent.client.AgentStreamClient;
import com.shoppilot.backend.agent.sse.EventValidator;
import com.shoppilot.backend.agent.sse.ResultCollector;
import com.shoppilot.backend.common.auth.ExecutionIdentity;
import com.shoppilot.backend.common.exception.BusinessException;
import com.shoppilot.backend.common.exception.ErrorCode;

import java.time.Clock;
import java.time.Instant;
import java.util.Objects;
import java.util.Optional;
import java.util.function.BooleanSupplier;

/**
 * 单 execution 的一次性内部协调核心。Java 调用方只为新的 StartResult 创建一次；跨调用准入留给后续批次。
 * 不创建任务或调度器，调用方分别安排 open、receive、决策、persistSelected 和 closeResources。
 */
public final class AgentExecutionCoordinator {
    public enum Stage { NEW, OPENING, STREAMING, PRE_STREAM_FAILED }
    public enum SelectedPath { UNDECIDED, NORMAL_FINISH, TIMEOUT_CONVERGENCE, TRUSTED_CANCEL_CONVERGENCE, STREAM_FAILURE_CONVERGENCE }
    public enum PersistenceOutcome { NOT_STARTED, IN_PROGRESS, COMMITTED, ROLLED_BACK, UNKNOWN, NO_FINAL_EVIDENCE }
    /** BODY_RETURNED 是接收调用的退出确认，不声称承载线程已经销毁。 */
    public enum WorkerState { NOT_STARTED, RUNNING, BODY_RETURNED }
    public record Snapshot(Stage stage, SelectedPath selectedPath, PersistenceOutcome persistenceOutcome, ErrorCode errorCode) { }
    public record Resources(AgentStreamClient.CleanupState http, WorkerState worker, boolean carrierThreadAlive) { }

    private final Object gate = new Object();
    private final ExecutionIdentity identity;
    private final AgentFinishService.ExecutionScope scope;
    private final Instant deadline;
    private final AgentStreamRequestFactory requests;
    private final AgentStreamClient client;
    private final AgentFinishService finishes;
    private final AgentResultEvidenceVerifier evidence;
    private final Clock clock;
    private final CancelHandle cancelHandle = new CancelHandle();
    private ExecutionGrantService.IssuedGrant grant;
    private volatile AgentStreamClient.Call call;
    private volatile AgentSseReceiver receiver;
    private volatile AgentHttpDelivery delivery;
    private Stage stage = Stage.NEW;
    private SelectedPath selected = SelectedPath.UNDECIDED;
    private AgentFinishService.FailureReason reason;
    private PersistenceOutcome persistence = PersistenceOutcome.NOT_STARTED;
    private ErrorCode errorCode;
    private boolean cancelRequested, resourcesStopRequested, persistenceClaimed;
    private WorkerState worker = WorkerState.NOT_STARTED;
    private Thread carrier;
    private volatile long createdNanos;
    private volatile long admissionMs = -1;
    private volatile long workerDispatchMs = -1;
    private volatile long finishMs = -1;

    // 仅由隔离验证的依赖注入启用；正式 Registry.attach 继续调用 Mock 构造器。
    AgentExecutionCoordinator(AgentExecutionRegistry.Permit permit, ExecutionIdentity identity, AgentExecutionService.StartResult started,
            AgentStreamRequestFactory requests, AgentStreamClient client, AgentFinishService finishes, Clock clock,
            AgentResultEvidenceVerifier evidence) {
        this.identity = Objects.requireNonNull(identity);
        Objects.requireNonNull(started);
        var row = Objects.requireNonNull(started.execution());
        grant = Objects.requireNonNull(started.grant());
        scope = new AgentFinishService.ExecutionScope(row.getConversationId(), row.getId(), row.getRequestId());
        deadline = Objects.requireNonNull(row.getDeadlineAt());
        if (!Objects.equals(row.getMerchantId(), identity.merchantId()) || !Objects.equals(row.getUserId(), identity.userId())
                || !Objects.equals(grant.executionId(), scope.executionId()) || !"CHAT_API".equals(row.getExecutionSource())
                || !"RUNNING".equals(row.getStatus())) throw new IllegalArgumentException("Invalid Java execution context");
        this.requests = Objects.requireNonNull(requests); this.client = Objects.requireNonNull(client);
        this.finishes = Objects.requireNonNull(finishes); this.clock = Objects.requireNonNull(clock);
        this.evidence = evidence;
        Objects.requireNonNull(permit).consume(started);
    }

    /** 只派发一次；返回原 HTTP 分类，但响应资源仍由本协调上下文持有。 */
    public AgentStreamClient.Result open() {
        synchronized (gate) {
            if (stage != Stage.NEW) throw new IllegalStateException("Execution can only open once");
            stage = Stage.OPENING;
            if (cancelRequested || resourcesStopRequested) return cancelledBeforeDispatch();
        }
        try {
            var prepared = requests.create(identity, scope);
            if (!deadline.equals(Instant.parse(prepared.request().deadlineAt()))) throw new BusinessException(ErrorCode.EXECUTION_SCOPE_DENIED);
            synchronized (gate) { if (cancelRequested || resourcesStopRequested) return cancelledBeforeDispatch(); }
            var opening = evidence == null ? client.newCall(prepared, grant) : client.newCall(prepared, grant, true);
            boolean stopOpening;
            synchronized (gate) { call = opening; stopOpening = cancelRequested || resourcesStopRequested; }
            if (stopOpening) opening.cancel();
            long dispatchStart = System.nanoTime();
            var result = opening.open();
            workerDispatchMs = Math.max(0L, java.util.concurrent.TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - dispatchStart));
            if (result instanceof AgentStreamClient.StreamResponse response) {
                var trusted = new EventValidator.TrustedContext(scope.requestId(), scope.executionId().toString(),
                        scope.conversationId().toString());
                var receiving = evidence == null ? new AgentSseReceiver(response, trusted)
                        : new AgentSseReceiver(response, trusted, this::verifyReal);
                synchronized (gate) { receiver = receiving; stage = Stage.STREAMING; choose(); }
            } else {
                synchronized (gate) { stage = Stage.PRE_STREAM_FAILED; }
            }
            return result;
        } catch (RuntimeException exception) {
            synchronized (gate) {
                stage = Stage.PRE_STREAM_FAILED;
                if (exception instanceof BusinessException business) errorCode = business.getErrorCode();
            }
            throw exception;
        } finally { grant = null; }
    }

    private AgentStreamClient.Failure cancelledBeforeDispatch() {
        stage = Stage.PRE_STREAM_FAILED; grant = null;
        return new AgentStreamClient.Failure(AgentStreamClient.FailureKind.CANCELLED, null, AgentStreamClient.CleanupState.CONFIRMED);
    }

    void recordAdmission(long startedNanos, long admissionMillis) {
        this.createdNanos = startedNanos;
        this.admissionMs = admissionMillis;
    }

    long createdNanos() { return createdNanos; }
    long admissionMs() { return admissionMs; }
    long workerDispatchMs() { return workerDispatchMs; }
    long finishMs() { return finishMs; }
    AgentFinishService.ExecutionScope scope() { return scope; }

    void attachDelivery(AgentHttpDelivery delivery) { this.delivery = delivery; }
    AgentHttpDelivery delivery() { return delivery; }

    /** 同步接收。只在接收器验证后交付事件，并且不持有决策锁。 */
    public AgentSseReceiver.Outcome receive() {
        AgentSseReceiver receiving;
        synchronized (gate) {
            if (stage != Stage.STREAMING || worker != WorkerState.NOT_STARTED) throw new IllegalStateException("Invalid receiver task lifecycle");
            worker = WorkerState.RUNNING; carrier = Thread.currentThread(); receiving = receiver;
        }
        try {
            var downstream = delivery;
            return downstream == null ? receiving.receive() : receiving.receive(downstream::publish);
        }
        finally { synchronized (gate) { worker = WorkerState.BODY_RETURNED; } }
    }

    /** 监督方只读取发布结果，不读取仍在变化的 Collector，也不从 HTTP 断开推断用户取消。 */
    public Optional<AgentSseReceiver.ProtocolOutcome> protocolOutcome() {
        var receiving = receiver;
        return receiving == null ? Optional.empty() : receiving.protocolOutcome();
    }

    public SelectedPath observe() { synchronized (gate) { return choose(); } }
    public SelectedPath deadlineSignal() { synchronized (gate) { return choose(); } }

    /** 句柄不接收 executionId、Python 身份或网络取消证明，只能影响创建它的上下文。 */
    public final class CancelHandle {
        private CancelHandle() { }
        public SelectedPath request() {
            synchronized (gate) { cancelRequested = true; return choose(); }
        }
    }
    public CancelHandle cancelHandle() { return cancelHandle; }

    private SelectedPath choose() {
        if (selected != SelectedPath.UNDECIDED || stage != Stage.STREAMING) return selected;
        Instant now = clock.instant();
        var protocol = receiver.protocolOutcome().orElse(null);
        // 唯一线性化互斥区：已发布的完整 EOF 优先；否则用本次真实 Clock 裁决。
        if (protocol != null && protocol.complete()) selected = SelectedPath.NORMAL_FINISH;
        else if (!now.isBefore(deadline)) {
            reason = AgentFinishService.FailureReason.TIMEOUT; selected = SelectedPath.TIMEOUT_CONVERGENCE;
        } else if (cancelRequested) {
            reason = AgentFinishService.FailureReason.TRUSTED_USER_CANCEL; selected = SelectedPath.TRUSTED_CANCEL_CONVERGENCE;
        } else if (protocol != null) {
            reason = switch (protocol.fault()) {
                case READ_FAILURE -> AgentFinishService.FailureReason.STREAM_DISCONNECTED;
                case MISSING_DONE -> AgentFinishService.FailureReason.MISSING_DONE;
                default -> AgentFinishService.FailureReason.STREAM_FAILURE;
            };
            selected = SelectedPath.STREAM_FAILURE_CONVERGENCE;
        }
        return selected;
    }

    /**
     * 由单独的持久化调用方显式驱动；尚无安全快照时返回 empty，不等待、不提前写入。
     * 同一上下文最多调用一次 Finish；普通异常不被伪装为回滚或 COMMIT UNKNOWN。
     */
    public Optional<AgentExecutionService.FinishResult> persistSelected() {
        AgentSseReceiver.ProtocolOutcome protocol;
        SelectedPath path;
        AgentFinishService.FailureReason failureReason;
        synchronized (gate) {
            if (worker == WorkerState.RUNNING && carrier == Thread.currentThread()) throw new IllegalStateException("Receiver task cannot persist results");
            choose();
            if (selected == SelectedPath.UNDECIDED || persistenceClaimed) return Optional.empty();
            protocol = receiver.protocolOutcome().orElse(null);
            if (protocol == null) return Optional.empty();
            persistenceClaimed = true; persistence = PersistenceOutcome.IN_PROGRESS;
            path = selected; failureReason = reason;
        }
        long finishStart = System.nanoTime();
        try {
            var result = path != SelectedPath.NORMAL_FINISH
                    ? finishes.convergeFailure(scope, failureReason, protocol.partialAnswer().orElse(null))
                    : evidence == null ? finishes.finishCollected(identity, scope, protocol.collector())
                    : finishes.finishReal(identity, scope, deadline, protocol, evidence);
            finishMs = Math.max(0L, java.util.concurrent.TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - finishStart));
            if (result == null) throw new IllegalStateException("Missing persistence evidence");
            synchronized (gate) { persistence = PersistenceOutcome.COMMITTED; }
            return Optional.of(result);
        } catch (AgentExecutionService.CommitVerificationException exception) {
            synchronized (gate) {
                persistence = exception.getOutcome() == AgentExecutionService.CommitOutcome.ROLLED_BACK
                        ? PersistenceOutcome.ROLLED_BACK : PersistenceOutcome.UNKNOWN;
                errorCode = exception.getErrorCode();
            }
            throw exception;
        } catch (RuntimeException exception) {
            synchronized (gate) {
                persistence = PersistenceOutcome.NO_FINAL_EVIDENCE;
                if (exception instanceof BusinessException business) errorCode = business.getErrorCode();
            }
            throw exception;
        }
    }

    public Optional<AgentResultEvidenceVerifier.VerifiedCandidate> verifiedCandidate() {
        synchronized (gate) {
            if (evidence == null || choose() != SelectedPath.NORMAL_FINISH) return Optional.empty();
            return receiver.protocolOutcome().flatMap(AgentSseReceiver.ProtocolOutcome::candidate);
        }
    }

    private Optional<AgentResultEvidenceVerifier.VerifiedCandidate> verifyReal(ResultCollector.RealInput input,
            BooleanSupplier stopped) {
        BooleanSupplier noLongerEligible = () -> {
            if (stopped.getAsBoolean()) return true;
            synchronized (gate) {
                return selected != SelectedPath.UNDECIDED || !clock.instant().isBefore(deadline);
            }
        };
        var result = evidence.verify(identity, scope, deadline, input, noLongerEligible);
        if (noLongerEligible.getAsBoolean()) throw new AgentResultEvidenceVerifier.EvidenceRejected();
        return result;
    }

    /** 关闭可能阻塞，必须由后续资源所有者在决策锁外、独立于接收池安排调用。 */
    public void closeResources() {
        AgentSseReceiver receiving; AgentStreamClient.Call opening;
        synchronized (gate) { resourcesStopRequested = true; receiving = receiver; opening = call; }
        if (receiving != null) receiving.stop();
        else if (opening != null) opening.cancel();
    }

    void preventDispatchAfterDisconnect() {
        synchronized (gate) { resourcesStopRequested = true; }
    }

    public Snapshot snapshot() {
        synchronized (gate) { return new Snapshot(stage, selected, persistence, errorCode); }
    }

    public Resources resources() {
        WorkerState currentWorker; Thread currentCarrier;
        synchronized (gate) { currentWorker = worker; currentCarrier = carrier; }
        var receiving = receiver; var opening = call;
        var http = receiving != null ? receiving.cleanup() : opening != null ? opening.cleanup() : AgentStreamClient.CleanupState.CONFIRMED;
        return new Resources(http, currentWorker, currentCarrier != null && currentCarrier.isAlive());
    }
}
