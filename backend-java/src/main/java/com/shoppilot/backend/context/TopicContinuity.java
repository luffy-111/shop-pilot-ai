package com.shoppilot.backend.context;

import java.util.List;

/** 输入包括失败和旧协议轮次，禁止先过滤出有快照的执行。 */
public final class TopicContinuity {
    private TopicContinuity() { }

    public enum Relation { CONTINUE, INDEPENDENT, AMBIGUOUS }
    public enum HistoryEffect { BUSINESS_HEAD, BARRIER, TRANSPARENT_GREETING }
    public record PriorTurn(long executionId, long userSequence, HistoryEffect effect, boolean sourceVerified) { }

    public static Long sourceBefore(long currentUserSequence, List<PriorTurn> recentFirst, int inspectedLimit) {
        if (currentUserSequence < 1 || inspectedLimit < 1) throw new IllegalArgumentException("Invalid history boundary");
        long previous = currentUserSequence;
        for (int i = 0; i < Math.min(inspectedLimit, recentFirst.size()); i++) {
            var turn = recentFirst.get(i);
            if (turn.executionId() < 1 || turn.userSequence() < 1 || turn.userSequence() >= previous
                    || !turn.sourceVerified()) return null;
            previous = turn.userSequence();
            if (turn.effect() == HistoryEffect.TRANSPARENT_GREETING) continue;
            return turn.effect() == HistoryEffect.BUSINESS_HEAD ? turn.executionId() : null;
        }
        return null;
    }
}
