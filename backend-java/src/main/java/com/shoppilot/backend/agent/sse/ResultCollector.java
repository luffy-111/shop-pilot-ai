package com.shoppilot.backend.agent.sse;

import java.util.Objects;
import java.util.Optional;
import java.util.function.Function;

/**
 * 每条流独占、顺序调用。输入必须是所绑定 Validator 刚返回的事件，不能自行构造或跨流投递。
 * 不重做协议验证，不保留事件历史；已验证文本的候选快照不代表执行完成或已经持久化。
 */
public final class ResultCollector {
    public enum TerminalStatus { SUCCEEDED, PARTIAL, FAILED, INTERRUPTED, CLARIFY_REQUIRED }

    /** 正文与来源序号一起保留；空白前后缀不裁剪，快照不随后续累积变化。 */
    public record Answer(String text, AgentEvent.Header firstDelta, AgentEvent.Header lastDelta, long deltaCount) {
        @Override public String toString() {
            return "Answer[firstDelta=" + firstDelta + ", lastDelta=" + lastDelta + ", deltaCount=" + deltaCount + "]";
        }
    }

    /** 协议收集结果；不包含 persisted、消息 ID、消息状态或数据库提交证明。 */
    public record Result(AgentEvent.Done done, Optional<Answer> answer, Optional<AgentEvent.Sources> sources,
                         Optional<AgentEvent.Error> error) {
        public Result {
            Objects.requireNonNull(done);
            Objects.requireNonNull(answer);
            Objects.requireNonNull(sources);
            Objects.requireNonNull(error);
        }
        public TerminalStatus status() { return TerminalStatus.valueOf(done.status()); }
        @Override public String toString() { return "Result[header=" + done.header() + ", status=" + status() + "]"; }
    }

    /** 仅供完整流的证据核验；正文不能进入公开回答或部分持久化。 */
    public record RealInput(AgentEvent.Done done, String quarantinedText) {
        @Override public String toString() { return "RealInput[header=" + done.header() + "]"; }
    }

    private final EventValidator validator;
    private StringBuilder text = new StringBuilder();
    private long consumedSeq;
    private AgentEvent.Header firstDelta;
    private AgentEvent.Header lastDelta;
    private long deltaCount;
    private boolean hasAnswer;
    private AgentEvent.Status lastStatus;
    private AgentEvent.Sources sources;
    private AgentEvent.Error error;
    private AgentEvent.Done done;
    private Result result;
    private boolean failed;

    public ResultCollector(EventValidator validator) {
        if (validator == null) throw new IllegalArgumentException("Missing SSE event validator");
        this.validator = validator;
    }

    /** 调用方须将每个已验证业务事件立即且仅投递一次，心跳不进入本层。 */
    public void accept(AgentEvent event) {
        // 这是本地消费游标：防止调用方重复、漏投或重排已验证事件，不解析或修复上游协议。
        if (failed || done != null || event == null || event.header() == null || event.header().seq() != consumedSeq + 1) {
            failed = true;
            throw new IllegalStateException("Invalid SSE collector lifecycle");
        }
        if (event instanceof AgentEvent.Status status) lastStatus = status;
        else if (event instanceof AgentEvent.Sources acceptedSources) sources = acceptedSources;
        else if (event instanceof AgentEvent.Error acceptedError) {
            error = acceptedError;
            discardRealText();
        }
        else if (event instanceof AgentEvent.Done acceptedDone) done = acceptedDone;
        else if (event instanceof AgentEvent.Delta delta) {
            text.append(delta.text());
            if (firstDelta == null) firstDelta = delta.header();
            lastDelta = delta.header();
            deltaCount++;
            // 与 Validator 的有效回答定义一致；只判断候选是否存在，不改写原文。
            hasAnswer |= delta.text().codePoints().anyMatch(c -> !Character.isWhitespace(c) && !Character.isSpaceChar(c) && c != 0x85);
        }
        consumedSeq = event.header().seq();
    }

    public Optional<AgentEvent.Status> lastStatus() { return Optional.ofNullable(lastStatus); }
    public Optional<AgentEvent.Error> error() { return Optional.ofNullable(error); }
    public boolean doneReceived() { return done != null; }
    public Optional<Result> result() { return Optional.ofNullable(result); }

    /** 即使流失败也可读取此前有效片段；无有效正文时不提供助手消息候选。 */
    public Optional<Answer> partialAnswer() {
        if (validator.realValidation()) return Optional.empty();
        if (result != null) return result.answer();
        return hasAnswer ? Optional.of(new Answer(text.toString(), firstDelta, lastDelta, deltaCount)) : Optional.empty();
    }

    /**
     * 调用方先完成 Decoder.endOfInput()；本方法保留 Validator 的完成检查，不用 EOF 代替 done。
     * 重复完成只返回同一个不可变结果，不能重新生成终态或触发任何写入。
     */
    public Result endOfInput() {
        if (failed) throw new IllegalStateException("SSE result collector has failed");
        try {
            validator.endOfInput();
            if (done == null) throw new IllegalStateException("SSE done was not collected");
            if (result == null) {
                result = new Result(done, partialAnswer(), Optional.ofNullable(sources), Optional.ofNullable(error));
                if (!validator.realValidation()) text.setLength(0);
            }
            return result;
        } catch (RuntimeException exception) {
            failed = true;
            throw exception;
        }
    }

    public <T> T verifyReal(Function<RealInput, T> verify) {
        if (!validator.realValidation() || result == null || failed) {
            throw new IllegalStateException("Missing complete real stream");
        }
        try {
            return verify.apply(new RealInput(done, text == null ? "" : text.toString()));
        } finally {
            discardRealText();
        }
    }

    public void discardRealText() {
        if (validator.realValidation()) text = null;
    }
}
