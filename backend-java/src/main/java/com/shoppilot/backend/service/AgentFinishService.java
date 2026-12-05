package com.shoppilot.backend.service;

import com.shoppilot.backend.agent.client.AgentSseReceiver;
import com.shoppilot.backend.agent.sse.AgentEvent;
import com.shoppilot.backend.agent.sse.ResultCollector;
import com.shoppilot.backend.common.auth.ExecutionIdentity;
import com.shoppilot.backend.common.exception.BusinessException;
import com.shoppilot.backend.common.exception.ErrorCode;
import com.shoppilot.backend.dto.FinishExecutionCommand;
import org.springframework.stereotype.Service;

import java.nio.CharBuffer;
import java.nio.charset.CharacterCodingException;
import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.util.regex.Pattern;

/** Java 内部正常 Finish 与无合法 done 的受控中断协调；不接收外部原始帧或自报结果。 */
@Service
public class AgentFinishService {
    private static final Pattern REQUEST_ID = Pattern.compile("[0-9a-f]{8}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{12}");
    private final AgentExecutionService executions;

    /** 从 Java 创建执行时的上下文捕获；商家、用户和原登录快照继续由 ExecutionIdentity 提供。 */
    public record ExecutionScope(Long conversationId, Long executionId, String requestId) {
        public ExecutionScope {
            if (conversationId == null || conversationId <= 0 || executionId == null || executionId <= 0
                    || requestId == null || !REQUEST_ID.matcher(requestId).matches()) {
                throw new IllegalArgumentException("Invalid Java finish scope");
            }
        }
    }

    /** 仅由 Java 根据可信执行信号选择；客户端断开不等于用户主动取消。 */
    public enum FailureReason {
        TIMEOUT, TRUSTED_USER_CANCEL, STREAM_DISCONNECTED, MISSING_DONE, STREAM_FAILURE;

        ErrorCode errorCode() { return this == TIMEOUT ? ErrorCode.AGENT_TIMEOUT : ErrorCode.AGENT_EXECUTION_FAILED; }
    }

    public AgentFinishService(AgentExecutionService executions) {
        this.executions = executions;
    }

    /**
     * 调用方持有原流的 Collector，并已先完成 Decoder.endOfInput() 和 Collector.endOfInput()。
     * 仅从其完成缓存取得 Result，不把可自行构造的 Result record 当成完整流的证明。
     */
    public AgentExecutionService.FinishResult finishCollected(ExecutionIdentity identity, ExecutionScope scope, ResultCollector collector) {
        if (identity == null || scope == null) throw new IllegalArgumentException("Missing Java finish context");
        if (collector == null || collector.result().isEmpty()) throw new BusinessException(ErrorCode.UPSTREAM_PROTOCOL_ERROR);
        ResultCollector.Result collected;
        try {
            // 缓存存在仍需复核 Validator 和 Collector 未失败；不自动完成尚未完成的流。
            collected = collector.endOfInput();
        } catch (IllegalArgumentException | IllegalStateException exception) {
            throw new BusinessException(ErrorCode.UPSTREAM_PROTOCOL_ERROR);
        }
        var done = collected.done();
        if (!(done.executionResult() instanceof AgentEvent.MockExecutionResult model)) {
            throw new BusinessException(ErrorCode.UPSTREAM_PROTOCOL_ERROR);
        }
        var header = done.header();
        if (!scope.requestId().equals(header.requestId()) || !scope.executionId().toString().equals(header.executionId())
                || !scope.conversationId().toString().equals(header.conversationId())) {
            throw new BusinessException(ErrorCode.UPSTREAM_PROTOCOL_ERROR);
        }
        String content = collected.answer().map(ResultCollector.Answer::text).orElse(null);
        String messageStatus = content == null ? null : switch (collected.status()) {
            case SUCCEEDED, PARTIAL -> "COMPLETE";
            case FAILED, INTERRUPTED -> "PARTIAL";
            case CLARIFY_REQUIRED -> throw protocolFailure();
        };
        // 当前 Validator 只支持 Mock 的空来源/调用数组和 null 经营上下文，不扩展工具事实。
        var command = new FinishExecutionCommand(scope.conversationId(), scope.executionId(), collected.status().name(), content,
                messageStatus, collected.sources().isPresent() ? "[]" : null, model.modelProvider(), model.modelName(),
                "[]", "[]", null, model.errorCode() == null ? null : model.errorCode().name(), model.errorMessage());
        // 正常认证、数据库期限及事务异常原样交给既有 Finish，不降级为免认证失败收敛。
        return executions.finishBound(identity, command, scope.requestId());
    }

    AgentExecutionService.FinishResult finishReal(ExecutionIdentity identity, ExecutionScope scope, Instant deadline,
            AgentSseReceiver.ProtocolOutcome protocol, AgentResultEvidenceVerifier evidence) {
        var collected = protocol.result().orElseThrow(AgentFinishService::protocolFailure);
        var done = collected.done();
        var header = done.header();
        if (!protocol.complete() || protocol.collector().result().orElse(null) != collected
                || !(done.executionResult() instanceof AgentEvent.RealExecutionResult)
                || !scope.requestId().equals(header.requestId()) || !scope.executionId().toString().equals(header.executionId())
                || !scope.conversationId().toString().equals(header.conversationId())
                || ("SUCCEEDED".equals(done.status()) != protocol.candidate().isPresent())
                || protocol.candidate().filter(candidate -> !scope.equals(candidate.scope())).isPresent()) {
            throw protocolFailure();
        }
        return executions.finishReal(identity, scope, deadline, done, evidence);
    }

    private static BusinessException protocolFailure() {
        return new BusinessException(ErrorCode.UPSTREAM_PROTOCOL_ERROR);
    }

    /**
     * 仅供 Java 确认没有合法 done 的分支调用；有合法 done 时必须使用 finishCollected。
     * partialAnswer 只能取自原流 Collector.partialAnswer()，不接受外部正文或身份。
     * 返回数据库结果不证明 Python 任务、连接或缓冲已经终止，调用方仍持有资源所有权。
     */
    public AgentExecutionService.FinishResult convergeFailure(ExecutionScope scope, FailureReason reason, ResultCollector.Answer partialAnswer) {
        if (scope == null || reason == null) throw new IllegalArgumentException("Missing Java failure context");
        return executions.convergeFailure(scope, reason, validatePartial(scope, partialAnswer));
    }

    private static ResultCollector.Answer validatePartial(ExecutionScope scope, ResultCollector.Answer answer) {
        if (answer == null) return null;
        var first = answer.firstDelta(); var last = answer.lastDelta();
        if (first == null || last == null || answer.text() == null
                || !scope.requestId().equals(first.requestId()) || !scope.requestId().equals(last.requestId())
                || !scope.executionId().toString().equals(first.executionId()) || !scope.executionId().toString().equals(last.executionId())
                || !scope.conversationId().toString().equals(first.conversationId()) || !scope.conversationId().toString().equals(last.conversationId())
                || first.timestamp() == null || last.timestamp() == null || first.seq() <= 0 || last.seq() < first.seq()
                || answer.deltaCount() <= 0 || answer.deltaCount() > last.seq() - first.seq() + 1 || answer.text().length() > 64 * 1024) {
            throw new IllegalArgumentException("Invalid Java partial answer");
        }
        try {
            if (StandardCharsets.UTF_8.newEncoder().encode(CharBuffer.wrap(answer.text())).remaining() > 64 * 1024) {
                throw new IllegalArgumentException("Invalid Java partial answer");
            }
        } catch (CharacterCodingException exception) {
            throw new IllegalArgumentException("Invalid Java partial answer");
        }
        // 与原 Validator/Collector 的有效正文定义一致；不裁剪或拼接其他字段。
        return answer.text().codePoints().anyMatch(c -> !Character.isWhitespace(c) && !Character.isSpaceChar(c) && c != 0x85) ? answer : null;
    }
}
