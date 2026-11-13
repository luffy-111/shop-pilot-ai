package com.shoppilot.backend.agent.sse;

import com.shoppilot.backend.common.exception.ErrorCode;

import java.time.Instant;
import java.util.List;

/** 已验证的当前 Mock 事件投影，不保留可变 JSON 树，不表示发送或持久化成功。 */
public sealed interface AgentEvent permits AgentEvent.Status, AgentEvent.Delta, AgentEvent.Sources,
        AgentEvent.Error, AgentEvent.Done {
    Header header();

    record Header(String requestId, String executionId, String conversationId, long seq, Instant timestamp) { }

    record Status(Header header, String stage, String message) implements AgentEvent {
        @Override public String toString() { return "Status[header=" + header + ", stage=" + stage + "]"; }
    }

    record Delta(Header header, String text) implements AgentEvent {
        @Override public String toString() { return "Delta[header=" + header + "]"; }
    }

    // 当前 Mock 的来源与调用数组只能为空；Void 不引入尚未支持的来源或工具结构。
    record Sources(Header header, List<Void> items) implements AgentEvent {
        public Sources { items = List.copyOf(items); }
    }

    record Error(Header header, ErrorCode code, String message, boolean retryable) implements AgentEvent {
        @Override public String toString() { return "Error[header=" + header + ", code=" + code + ", retryable=" + retryable + "]"; }
    }

    record Done(Header header, String status, MockExecutionResult executionResult) implements AgentEvent { }

    /** 九字段保留协议含义；前七项只接收已校验的 null 或不可变空数组。 */
    record MockExecutionResult(String modelProvider, String modelName, String promptTokens, String completionTokens,
                               List<Void> modelUsage, List<Void> toolCalls, Void resolvedContext,
                               ErrorCode errorCode, String errorMessage) {
        public MockExecutionResult {
            modelUsage = List.copyOf(modelUsage);
            toolCalls = List.copyOf(toolCalls);
        }
        @Override public String toString() { return "MockExecutionResult[errorCode=" + errorCode + "]"; }
    }
}
