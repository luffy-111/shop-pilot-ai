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

    record Done(Header header, String status, ExecutionResult executionResult,
                tools.jackson.databind.JsonNode contextDecision) implements AgentEvent {
        public Done(Header header, String status, ExecutionResult executionResult) {
            this(header, status, executionResult, null);
        }
        @Override public String toString() { return "Done[header=" + header + ", status=" + status + "]"; }
    }

    sealed interface ExecutionResult permits MockExecutionResult, RealExecutionResult {
        String modelProvider();
        String modelName();
        String promptTokens();
        String completionTokens();
        List<?> modelUsage();
        List<?> toolCalls();
        Void resolvedContext();
        ErrorCode errorCode();
        String errorMessage();
    }

    /** 九字段保留协议含义；前七项只接收已校验的 null 或不可变空数组。 */
    record MockExecutionResult(String modelProvider, String modelName, String promptTokens, String completionTokens,
                               List<Void> modelUsage, List<Void> toolCalls, Void resolvedContext,
                               ErrorCode errorCode, String errorMessage) implements ExecutionResult {
        public MockExecutionResult {
            modelUsage = List.copyOf(modelUsage);
            toolCalls = List.copyOf(toolCalls);
        }
        @Override public String toString() { return "MockExecutionResult[errorCode=" + errorCode + "]"; }
    }

    enum ModelStage { INTERPRET, REVIEW, AGENT }

    record ModelUsage(String modelCallId, int callSeq, String provider, String model, String finishReason,
                      Long promptTokens, Long completionTokens, String outcome, Integer proposedToolCount, ModelStage stage) {
        public ModelUsage(String modelCallId, int callSeq, String provider, String model, String finishReason,
                          Long promptTokens, Long completionTokens, String outcome, Integer proposedToolCount) {
            this(modelCallId, callSeq, provider, model, finishReason, promptTokens, completionTokens, outcome, proposedToolCount, null);
        }
    }

    record SalesArguments(String startTime, String endTime, String timeZone) { }

    record ToolReference(String toolCallId, int toolSeq, String toolName, SalesArguments arguments,
                         String modelCallId, String rawArgumentsJson) {
        public ToolReference(String toolCallId, int toolSeq, String toolName, SalesArguments arguments, String modelCallId) {
            this(toolCallId, toolSeq, toolName, arguments, modelCallId, null);
        }
    }

    record KnowledgeQuote(long documentId, String chunkId, long indexAttempt, String indexConfigId,
                          Integer page, String heading, String excerpt) {
        @Override public String toString() { return "KnowledgeQuote[documentId=" + documentId + "]"; }
    }

    record KnowledgeReport(String toolCallId, String query, List<KnowledgeQuote> quotes, String proof, int proofVersion) {
        public KnowledgeReport {
            if (proofVersion != 1 && proofVersion != 2) throw new IllegalArgumentException("Unknown knowledge proof");
            quotes = List.copyOf(quotes);
        }
        public KnowledgeReport(String toolCallId, String query, List<KnowledgeQuote> quotes, String proof) {
            this(toolCallId, query, quotes, proof, 1);
        }
        @Override public String toString() { return "KnowledgeReport[quoteCount=" + quotes.size() + "]"; }
    }

    record RealExecutionResult(String modelProvider, String modelName, String promptTokens, String completionTokens,
                               List<ModelUsage> modelUsage, List<ToolReference> toolCalls, Void resolvedContext,
                               ErrorCode errorCode, String errorMessage, boolean semantic, KnowledgeReport knowledge,
                               String fastPath) implements ExecutionResult {
        public RealExecutionResult(String modelProvider, String modelName, String promptTokens, String completionTokens,
                                   List<ModelUsage> modelUsage, List<ToolReference> toolCalls, Void resolvedContext,
                                   ErrorCode errorCode, String errorMessage, boolean semantic, KnowledgeReport knowledge) {
            this(modelProvider, modelName, promptTokens, completionTokens, modelUsage, toolCalls, resolvedContext,
                    errorCode, errorMessage, semantic, knowledge, null);
        }
        public RealExecutionResult(String modelProvider, String modelName, String promptTokens, String completionTokens,
                                   List<ModelUsage> modelUsage, List<ToolReference> toolCalls, Void resolvedContext,
                                   ErrorCode errorCode, String errorMessage, boolean semantic) {
            this(modelProvider, modelName, promptTokens, completionTokens, modelUsage, toolCalls, resolvedContext,
                    errorCode, errorMessage, semantic, null, null);
        }
        public RealExecutionResult(String modelProvider, String modelName, String promptTokens, String completionTokens,
                                   List<ModelUsage> modelUsage, List<ToolReference> toolCalls, Void resolvedContext,
                                   ErrorCode errorCode, String errorMessage) {
            this(modelProvider, modelName, promptTokens, completionTokens, modelUsage, toolCalls, resolvedContext,
                    errorCode, errorMessage, false, null, null);
        }
        public RealExecutionResult {
            modelUsage = List.copyOf(modelUsage);
            toolCalls = List.copyOf(toolCalls);
        }
        @Override public String toString() { return "RealExecutionResult[errorCode=" + errorCode + "]"; }
    }
}
