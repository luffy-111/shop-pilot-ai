package com.shoppilot.backend.agent.sse;

import java.util.List;

import static com.shoppilot.backend.agent.sse.AgentEvent.ModelStage;

/** 新版内部 SSE 的调用阶段约束。Reader 与 Finish 共用。 */
public final class SemanticModelHistory {
    private SemanticModelHistory() { }

    public static void validate(String status, List<AgentEvent.ModelUsage> calls,
                                List<AgentEvent.ToolReference> references) {
        boolean success = "SUCCEEDED".equals(status);
        require(calls.size() <= 6 && (!success || calls.size() >= 3));
        for (int i = 0; i < calls.size(); i++) {
            var call = calls.get(i);
            var stage = i == 0 ? ModelStage.INTERPRET : i == 1 ? ModelStage.REVIEW : ModelStage.AGENT;
            require(call.stage() == stage && call.callSeq() == i + 1);
            long count = references.stream().filter(ref -> ref.modelCallId().equals(call.modelCallId())).count();
            if (i < 2) require(count == 0 && (call.proposedToolCount() == null || call.proposedToolCount() == 0));
            boolean continued = i + 1 < calls.size();
            if (continued || success) {
                String reason = i >= 2 && continued ? "tool_calls" : "stop";
                require("SUCCEEDED".equals(call.outcome()) && reason.equals(call.finishReason()));
            } else if (i < 2 && "SUCCEEDED".equals(call.outcome())) {
                require("stop".equals(call.finishReason()));
            }
            if (success) require(call.proposedToolCount() != null && call.proposedToolCount() == count);
        }
    }

    private static void require(boolean condition) {
        if (!condition) throw new EventValidator.ProtocolException();
    }
}
