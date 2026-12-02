package com.shoppilot.backend.context;

import java.time.Instant;
import java.util.Objects;

/** 澄清转换的纯规则，调用者必须在同一会话锁下读取并落实事实。 */
public final class ClarificationLifecycle {
    private ClarificationLifecycle() { }

    public enum Status { OPEN, CLAIMED, CONSUMED, CANCELLED, SUPERSEDED, EXPIRED }
    public enum Command { CLAIM, ABANDON, REPLACE, EXPIRE, INVALID_ANSWER, PARTIAL_ANSWER, COMPLETE, FAIL }
    public enum Evidence { UNVERIFIED, NO_DISPATCH, MAY_HAVE_DISPATCHED, VERIFIED_SUCCESSFUL_DISPATCH }
    public enum Reason {
        ANSWER_CLAIMED, USER_ABANDONED, NEW_TOPIC, WAIT_EXPIRED, INVALID_ANSWER, INVALID_LIMIT,
        PARTIAL_ANSWER, QUESTION_LIMIT, ANSWER_COMPLETED, ANSWER_FAILED
    }

    public record State(Status status, long version, long originExecutionId, int step, int invalidAnswers,
                        Instant expiresAt, Long claimant) {
        public State {
            Objects.requireNonNull(status);
            Objects.requireNonNull(expiresAt);
            if (version < 1 || originExecutionId < 1 || step < 1 || step > 2 || invalidAnswers < 0
                    || invalidAnswers > 2 || (status == Status.CLAIMED) != (claimant != null)
                    || claimant != null && claimant < 1) {
                throw new IllegalArgumentException("Invalid clarification state");
            }
        }
    }
    public record Change(State state, Reason reason, Integer successorStep, Long consumedBy) { }

    /** 空结果表示无权迁移或证据未闭合，不能据此取消或释放认领。 */
    public static Change decide(State state, long expectedVersion, Command command, Long executionId,
                                Instant now, Evidence evidence, ClarificationPolicy policy) {
        if (state.version() != expectedVersion || expectedVersion == Long.MAX_VALUE) return null;
        boolean expired = !now.isBefore(state.expiresAt());
        if (state.status() == Status.OPEN) return fromOpen(state, command, executionId, expired);
        if (state.status() != Status.CLAIMED || !Objects.equals(state.claimant(), executionId)
                || evidence == Evidence.UNVERIFIED) return null;
        return switch (command) {
            case INVALID_ANSWER -> invalid(state, expired, evidence, policy.maxInvalidAnswers());
            case PARTIAL_ANSWER -> {
                if (evidence != Evidence.NO_DISPATCH) yield change(state, Status.CANCELLED, Reason.ANSWER_FAILED);
                if (expired) yield change(state, Status.EXPIRED, Reason.WAIT_EXPIRED);
                if (state.step() >= policy.maxQuestions()) yield change(state, Status.CANCELLED, Reason.QUESTION_LIMIT);
                yield next(state, Status.CONSUMED, Reason.PARTIAL_ANSWER, state.invalidAnswers(),
                        null, state.step() + 1, executionId);
            }
            case COMPLETE -> evidence == Evidence.VERIFIED_SUCCESSFUL_DISPATCH
                    ? next(state, Status.CONSUMED, Reason.ANSWER_COMPLETED, state.invalidAnswers(), null, null, executionId)
                    : null;
            case FAIL -> change(state, evidence == Evidence.NO_DISPATCH && expired ? Status.EXPIRED : Status.CANCELLED,
                    evidence == Evidence.NO_DISPATCH && expired ? Reason.WAIT_EXPIRED : Reason.ANSWER_FAILED);
            default -> null;
        };
    }

    private static Change fromOpen(State state, Command command, Long executionId, boolean expired) {
        if (expired) return change(state, Status.EXPIRED, Reason.WAIT_EXPIRED);
        if (executionId == null || executionId < 1) return null;
        return switch (command) {
            case CLAIM -> next(state, Status.CLAIMED, Reason.ANSWER_CLAIMED, state.invalidAnswers(), executionId, null, null);
            case ABANDON -> change(state, Status.CANCELLED, Reason.USER_ABANDONED);
            case REPLACE -> change(state, Status.SUPERSEDED, Reason.NEW_TOPIC);
            default -> null;
        };
    }

    private static Change invalid(State state, boolean expired, Evidence evidence, int maxInvalid) {
        if (evidence != Evidence.NO_DISPATCH) return change(state, Status.CANCELLED, Reason.ANSWER_FAILED);
        if (expired) return change(state, Status.EXPIRED, Reason.WAIT_EXPIRED);
        int count = Math.min(2, state.invalidAnswers() + 1);
        boolean exhausted = count >= maxInvalid;
        return next(state, exhausted ? Status.CANCELLED : Status.OPEN,
                exhausted ? Reason.INVALID_LIMIT : Reason.INVALID_ANSWER, count, null, null, null);
    }

    private static Change change(State state, Status status, Reason reason) {
        return next(state, status, reason, state.invalidAnswers(), null, null, null);
    }

    private static Change next(State state, Status status, Reason reason, int invalidAnswers, Long claimant,
                               Integer successorStep, Long consumer) {
        return new Change(new State(status, state.version() + 1, state.originExecutionId(), state.step(), invalidAnswers,
                state.expiresAt(), claimant), reason, successorStep, consumer);
    }
}
