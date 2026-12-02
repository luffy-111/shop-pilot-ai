package com.shoppilot.backend.context;

import org.springframework.boot.context.properties.ConfigurationProperties;

/** 产品参数不得放宽本期的持久化和投影边界。 */
@ConfigurationProperties(prefix = "execution.agent.context")
public record ClarificationPolicy(boolean enabled, Integer waitMinutes, Integer maxQuestions,
        Integer maxInvalidAnswers, Integer maxSnapshots, Integer maxProjectionBytes, Integer maxInputTokens) {
    public ClarificationPolicy {
        waitMinutes = bounded(waitMinutes, 15, "wait-minutes");
        maxQuestions = bounded(maxQuestions, 2, "max-questions");
        maxInvalidAnswers = bounded(maxInvalidAnswers, 2, "max-invalid-answers");
        maxSnapshots = bounded(maxSnapshots, 4, "max-snapshots");
        maxProjectionBytes = bounded(maxProjectionBytes, 8192, "max-projection-bytes");
        maxInputTokens = bounded(maxInputTokens, 1024, "max-input-tokens");
    }

    private static int bounded(Integer value, int limit, String name) {
        if (value == null) return limit;
        if (value < 1 || value > limit) throw new IllegalArgumentException("Invalid context parameter: " + name);
        return value;
    }
}
