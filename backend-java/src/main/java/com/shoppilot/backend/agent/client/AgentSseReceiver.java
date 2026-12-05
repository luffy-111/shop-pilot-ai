package com.shoppilot.backend.agent.client;

import com.shoppilot.backend.agent.sse.EventValidator;
import com.shoppilot.backend.agent.sse.AgentEvent;
import com.shoppilot.backend.agent.sse.ResultCollector;
import com.shoppilot.backend.agent.sse.SseDecoder;
import com.shoppilot.backend.service.AgentResultEvidenceVerifier;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.io.IOException;
import java.util.Collections;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;
import java.util.WeakHashMap;
import java.util.function.Predicate;
import java.util.function.BooleanSupplier;
import java.util.function.BiFunction;

/**
 * 每流独占的同步接收器，不管理线程、期限或持久化。
 * 只有 receive 调用线程访问协议组件；监督方通过 stop 请求关闭，并须另行等待任务退出。
 */
public final class AgentSseReceiver {
    private static final Logger LOG = LoggerFactory.getLogger(AgentSseReceiver.class);
    private static final Set<String> EVENT_NAMES = Set.of("status", "sources", "delta", "error", "done");
    private static final long ENTITY_LIMIT = 16_777_216L;
    // 只标记响应对象的交接归属，不按 execution_id 注册执行；弱键不保留历史响应。
    private static final Set<AgentStreamClient.StreamResponse> CLAIMED = Collections.newSetFromMap(new WeakHashMap<>());

    public enum Phase { READY, READING, EOF_CHECKING, COMPLETE, INCOMPLETE }
    public enum Fault { STOPPED, LIMIT_EXCEEDED, READ_FAILURE, DECODING_FAILURE, PROTOCOL_FAILURE, MISSING_DONE, COLLECTION_FAILURE }
    /** processingFinished 不等于工作线程已终止，更不证明 Python Worker 已停止。 */
    public record Progress(Phase phase, boolean stopRequested, boolean processingFinished) { }

    /** 协议消费已经停止的只读发布；资源清理和承载任务退出由调用方分别确认。 */
    public record ProtocolOutcome(ResultCollector collector, Optional<ResultCollector.Result> result,
            Optional<ResultCollector.Answer> partialAnswer, Fault fault, boolean naturalEof,
            boolean decoderEnded, boolean collectorEnded, Optional<AgentResultEvidenceVerifier.VerifiedCandidate> candidate) {
        public boolean complete() { return naturalEof && decoderEnded && collectorEnded && fault == null && result.isPresent(); }
        @Override public String toString() { return "ProtocolOutcome[complete=" + complete() + ", fault=" + fault + "]"; }
    }

    /** 清理状态为结果形成时的快照；后续清理事实通过 Receiver.cleanup 查询。 */
    public sealed interface Outcome permits Complete, Incomplete {
        ResultCollector collector();
        long acceptedBytes();
        long readBytes();
        boolean overflowProbe();
        AgentStreamClient.CleanupState cleanup();
    }

    /** 保留本流原 Collector，供后续 Finish 复核；只在接收结束后交接，不允许跨线程并发消费。 */
    public record Complete(ResultCollector collector, ResultCollector.Result result, long acceptedBytes, long readBytes,
            boolean overflowProbe, AgentStreamClient.CleanupState cleanup) implements Outcome {
        @Override public String toString() { return "Complete[acceptedBytes=" + acceptedBytes + ", cleanup=" + cleanup + "]"; }
    }

    public record Incomplete(ResultCollector collector, Optional<ResultCollector.Answer> partialAnswer, Fault fault,
            long acceptedBytes, long readBytes, boolean overflowProbe, AgentStreamClient.CleanupState cleanup) implements Outcome {
        @Override public String toString() { return "Incomplete[fault=" + fault + ", acceptedBytes=" + acceptedBytes + ", cleanup=" + cleanup + "]"; }
    }

    private final Object stateLock = new Object();
    private final AgentStreamClient.StreamResponse response;
    private final EventValidator.TrustedContext context;
    private final EventValidator validator;
    private final ResultCollector collector;
    private final SseDecoder decoder;
    private final BiFunction<ResultCollector.RealInput, BooleanSupplier,
            Optional<AgentResultEvidenceVerifier.VerifiedCandidate>> verifyReal;
    private final byte[] buffer = new byte[8192];
    private Phase phase = Phase.READY;
    private boolean started, stopRequested, processingFinished;
    private long acceptedBytes, readBytes;
    private boolean overflowProbe;
    private boolean naturalEof, decoderEnded, collectorEnded;
    private String validatingEvent;
    private long nextSequence = 1;
    private volatile ProtocolOutcome protocolOutcome;
    private Predicate<AgentEvent> delivery;
    private Optional<AgentResultEvidenceVerifier.VerifiedCandidate> candidate = Optional.empty();

    public AgentSseReceiver(AgentStreamClient.StreamResponse response, EventValidator.TrustedContext context) {
        this(response, context, null);
    }

    public AgentSseReceiver(AgentStreamClient.StreamResponse response, EventValidator.TrustedContext context,
            BiFunction<ResultCollector.RealInput, BooleanSupplier,
                    Optional<AgentResultEvidenceVerifier.VerifiedCandidate>> verifyReal) {
        this.response = Objects.requireNonNull(response, "Missing controlled SSE response");
        this.context = context;
        this.verifyReal = verifyReal;
        validator = new EventValidator(context, verifyReal != null, response.semantic(), response.unified(), response.context());
        collector = new ResultCollector(validator);
        decoder = new SseDecoder(frame -> {
            AgentEvent publicEvent;
            synchronized (stateLock) {
                requireReceiving();
                if (!(frame instanceof SseDecoder.BusinessFrame business)) return;
                validatingEvent = EVENT_NAMES.contains(business.event()) ? business.event() : "unknown";
                publicEvent = validator.validate(business);
                collector.accept(publicEvent);
                nextSequence++;
                validatingEvent = null;
            }
            // 真实验证流没有任何公开事件出口，也不允许状态提示携带模型正文。
            if (verifyReal == null && delivery != null && (publicEvent instanceof AgentEvent.Status || publicEvent instanceof AgentEvent.Sources
                    || publicEvent instanceof AgentEvent.Delta) && !delivery.test(publicEvent)) {
                throw new ReceptionFailure(Fault.STOPPED);
            }
        });
        synchronized (CLAIMED) {
            if (!CLAIMED.add(response)) throw new IllegalStateException("SSE response already has a receiver");
        }
    }

    public Outcome receive() {
        return receive(null);
    }

    public Outcome receive(Predicate<AgentEvent> delivery) {
        synchronized (stateLock) {
            if (started) throw new IllegalStateException("SSE receiver can only start once");
            started = true;
            this.delivery = delivery;
            phase = Phase.READING;
        }
        ResultCollector.Result result = null;
        Fault fault = null;
        try {
            result = readToEnd();
            synchronized (stateLock) { phase = Phase.COMPLETE; }
        } catch (ReceptionFailure failure) {
            fault = failure.fault;
        } catch (SseDecoder.DecodingException failure) {
            fault = Fault.DECODING_FAILURE;
            logRejection(naturalEof ? "eof" : "decode", failure.rule(), failure, null, nextSequence);
        } catch (EventValidator.ProtocolException failure) {
            synchronized (stateLock) { fault = phase == Phase.EOF_CHECKING && !collector.doneReceived() ? Fault.MISSING_DONE : Fault.PROTOCOL_FAILURE; }
            logRejection(naturalEof ? "eof" : "validate", failure.rule(), failure, validatingEvent, nextSequence);
        } catch (AgentResultEvidenceVerifier.EvidenceRejected failure) {
            fault = stopped() ? Fault.STOPPED : Fault.PROTOCOL_FAILURE;
            if (fault != Fault.STOPPED) logRejection("evidence", failure.rule(), failure, "done", nextSequence - 1);
        } catch (IOException failure) {
            synchronized (stateLock) { fault = stopRequested ? Fault.STOPPED : Fault.READ_FAILURE; }
            if (fault != Fault.STOPPED) logRejection("read", fault, failure, null, nextSequence);
        } catch (RuntimeException failure) {
            fault = Fault.COLLECTION_FAILURE;
            logRejection("collect", fault, failure, validatingEvent, nextSequence);
        } finally {
            collector.discardRealText();
            this.delivery = null;
            synchronized (stateLock) { if (result == null) phase = Phase.INCOMPLETE; }
            // 此后不再修改 Collector；volatile 发布早于可能阻塞的 close，不执行外部完成回调。
            protocolOutcome = new ProtocolOutcome(collector, Optional.ofNullable(result), collector.partialAnswer(), fault,
                    naturalEof, decoderEnded, collectorEnded, result == null ? Optional.empty() : candidate);
            candidate = Optional.empty();
            closeResponse();
        }
        // 协议消费已停止；片段快照也只能由本接收线程形成，不从监督线程查询 Collector。
        Outcome outcome = result != null
                ? new Complete(collector, result, acceptedBytes, readBytes, overflowProbe, response.cleanup())
                : new Incomplete(collector, collector.partialAnswer(), fault, acceptedBytes, readBytes, overflowProbe, response.cleanup());
        synchronized (stateLock) { processingFinished = true; }
        return outcome;
    }

    private void logRejection(String stage, Enum<?> rule, Exception failure, String event, long sequence) {
        LOG.warn("Internal SSE rejected request_id={} execution_id={} stage={} rule={} exception={} event={} "
                        + "sequence={} done_accepted={}",
                context.requestId(), context.executionId(), stage, rule, failure.getClass().getSimpleName(),
                event, sequence, collector.doneReceived());
    }

    private ResultCollector.Result readToEnd() throws IOException {
        while (true) {
            synchronized (stateLock) { requireReceiving(); }
            long remaining = ENTITY_LIMIT - acceptedBytes;
            int length = remaining == 0 ? 1 : (int) Math.min(buffer.length, remaining);
            int count = response.body().read(buffer, 0, length);
            if (count == -1) {
                synchronized (stateLock) {
                    requireReceiving();
                    // 自然 EOF 与读取阶段 stop 的本地线性化点；不是业务 D3 决策门。
                    phase = Phase.EOF_CHECKING;
                    naturalEof = true;
                }
                decoder.endOfInput();
                decoderEnded = true;
                ResultCollector.Result complete = collector.endOfInput();
                if (collector.result().orElseThrow() != complete) throw new IllegalStateException("Missing original SSE collection result");
                collectorEnded = true;
                if (verifyReal != null) {
                    candidate = collector.verifyReal(input -> verifyReal.apply(input, this::stopped));
                    if ((complete.status() == ResultCollector.TerminalStatus.SUCCEEDED) != candidate.isPresent()) {
                        throw new AgentResultEvidenceVerifier.EvidenceRejected();
                    }
                    synchronized (stateLock) { requireReceiving(); }
                }
                return complete;
            }
            readBytes += count;
            synchronized (stateLock) { requireReceiving(); }
            if (count == 0) continue;
            if (remaining == 0) {
                overflowProbe = true;
                throw new ReceptionFailure(Fault.LIMIT_EXCEEDED);
            }
            acceptedBytes += count;
            decoder.accept(buffer, 0, count);
        }
    }

    /** 幂等地请求本地关闭；锁外执行网络关闭，不等待或虚报接收任务已经退出。 */
    public void stop() {
        synchronized (stateLock) { stopRequested = true; }
        closeResponse();
    }

    public Progress progress() {
        synchronized (stateLock) { return new Progress(phase, stopRequested, processingFinished); }
    }

    public AgentStreamClient.CleanupState cleanup() { return response.cleanup(); }

    /** 无回调、无隐式线程；只有发布之后才允许其他线程使用原 Collector 和不可变快照。 */
    public Optional<ProtocolOutcome> protocolOutcome() { return Optional.ofNullable(protocolOutcome); }

    private void requireReceiving() {
        if (stopRequested) throw new ReceptionFailure(Fault.STOPPED);
    }

    private boolean stopped() {
        synchronized (stateLock) { return stopRequested; }
    }

    private void closeResponse() {
        try { response.close(); }
        catch (IOException ignored) { /* 原接收结果不被关闭异常覆盖，清理状态由原 Response 保留。 */ }
    }

    private static final class ReceptionFailure extends RuntimeException {
        private static final long serialVersionUID = 1L;
        private final Fault fault;
        ReceptionFailure(Fault fault) { super("SSE reception stopped", null, false, false); this.fault = fault; }
    }
}
