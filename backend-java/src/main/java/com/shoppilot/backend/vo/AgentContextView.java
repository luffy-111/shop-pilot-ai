package com.shoppilot.backend.vo;

import com.fasterxml.jackson.annotation.JsonInclude;
import com.fasterxml.jackson.annotation.JsonProperty;

import java.util.List;

@JsonInclude(JsonInclude.Include.ALWAYS)
public record AgentContextView(String purpose,
        @JsonProperty("merchant_id") String merchantId, @JsonProperty("user_id") String userId,
        @JsonProperty("execution_id") String executionId, @JsonProperty("conversation_id") String conversationId,
        String requestId, String question, @JsonProperty("allowed_actions") List<String> allowedActions,
        @JsonProperty("deadline_at") String deadlineAt, @JsonProperty("grant_expires_at") String grantExpiresAt,
        @JsonProperty("server_time") String serverTime, @JsonProperty("time_policy") Object timePolicy,
        @JsonProperty("statistics_policy") Object statisticsPolicy,
        @JsonProperty("demo_limits") @JsonInclude(JsonInclude.Include.NON_NULL)
        com.shoppilot.backend.service.DemoPolicy.Limits demoLimits) {
    public AgentContextView(String purpose, String merchantId, String userId, String executionId, String conversationId,
            String requestId, String question, List<String> allowedActions, String deadlineAt, String grantExpiresAt,
            String serverTime, Object timePolicy, Object statisticsPolicy) {
        this(purpose, merchantId, userId, executionId, conversationId, requestId, question, allowedActions,
                deadlineAt, grantExpiresAt, serverTime, timePolicy, statisticsPolicy, null);
    }
}
