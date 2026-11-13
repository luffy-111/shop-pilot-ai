package com.shoppilot.backend.service;

import com.shoppilot.backend.agent.sse.ResultCollector;
import com.shoppilot.backend.common.auth.ExecutionIdentity;
import com.shoppilot.backend.common.exception.BusinessException;
import com.shoppilot.backend.common.exception.ErrorCode;
import com.shoppilot.backend.dto.FinishExecutionCommand;
import org.springframework.stereotype.Service;

import java.util.regex.Pattern;

/** 只适配 Java 内部已经完成的 Collector，不接收原始帧、外部结果或失败收敛请求。 */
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
        var header = done.header();
        if (!scope.requestId().equals(header.requestId()) || !scope.executionId().toString().equals(header.executionId())
                || !scope.conversationId().toString().equals(header.conversationId())) {
            throw new BusinessException(ErrorCode.UPSTREAM_PROTOCOL_ERROR);
        }
        String content = collected.answer().map(ResultCollector.Answer::text).orElse(null);
        String messageStatus = content == null ? null : switch (collected.status()) {
            case SUCCEEDED, PARTIAL -> "COMPLETE";
            case FAILED, INTERRUPTED -> "PARTIAL";
        };
        var model = done.executionResult();
        // 当前 Validator 只支持 Mock 的空来源/调用数组和 null 经营上下文，不扩展工具事实。
        var command = new FinishExecutionCommand(scope.conversationId(), scope.executionId(), collected.status().name(), content,
                messageStatus, collected.sources().isPresent() ? "[]" : null, model.modelProvider(), model.modelName(),
                "[]", "[]", null, model.errorCode() == null ? null : model.errorCode().name(), model.errorMessage());
        // 正常认证、数据库期限及事务异常原样交给既有 Finish，不降级为免认证失败收敛。
        return executions.finishBound(identity, command, scope.requestId());
    }
}
