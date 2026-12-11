package com.shoppilot.backend.context;

import com.shoppilot.backend.common.exception.BusinessException;
import com.shoppilot.backend.common.exception.ErrorCode;
import com.shoppilot.backend.dto.StartExecutionCommand;
import com.shoppilot.backend.dto.TurnRequest;
import com.shoppilot.backend.entity.AgentExecution;
import com.shoppilot.backend.entity.ChatMessage;
import com.shoppilot.backend.mapper.TurnContextMapper;
import com.shoppilot.backend.mapper.TurnContextMapper.BindingRow;
import com.shoppilot.backend.mapper.TurnContextMapper.ClarificationRow;
import com.shoppilot.backend.mapper.TurnContextMapper.Scope;
import org.springframework.stereotype.Service;
import tools.jackson.core.type.TypeReference;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.SerializationFeature;
import tools.jackson.databind.json.JsonMapper;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.time.Instant;
import java.time.format.DateTimeFormatterBuilder;
import java.time.temporal.ChronoUnit;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.UUID;

/** 轮次写入与 V15 Start/Finish 共用会话事务，投影读取不改变状态。 */
@Service
public final class TurnContextService {
    private static final java.time.format.DateTimeFormatter TIME = new DateTimeFormatterBuilder().appendInstant(3).toFormatter();
    private static final String QUESTION = "请问您想查询哪个时间范围的销售额？";
    private static final String RETRY = "请补充销售额的时间范围，例如昨天。";
    public static final String ABANDONED = "已关闭本次澄清。";
    private static final Map<String, Object> SALES_GOAL = nullableGoal();
    private final TurnContextMapper turns;
    private final ClarificationPolicy policy;
    private final JsonMapper json;
    private final com.shoppilot.backend.mapper.AgentToolReceiptMapper receipts;
    private TrustedHistory history;
    private TypedSalesTurnResolver typedResolver;

    @org.springframework.beans.factory.annotation.Autowired(required = false)
    void trustedHistory(TrustedHistory service) { history = service; }

    @org.springframework.beans.factory.annotation.Autowired(required = false)
    void typedSalesTurnResolver(TypedSalesTurnResolver resolver) { typedResolver = resolver; }

    public TurnContextService(TurnContextMapper turns, ClarificationPolicy policy, JsonMapper json,
                              com.shoppilot.backend.mapper.AgentToolReceiptMapper receipts) {
        this.turns = turns;
        this.policy = policy;
        this.json = json;
        this.receipts = receipts;
    }

    public boolean enabled() { return policy.enabled(); }

    public boolean hasBinding(Scope scope, long execution) {
        return enabled() && turns.readBinding(scope, execution) != null;
    }

    public boolean sameRequest(Scope scope, long execution, StartExecutionCommand command) {
        if (!enabled()) return command.turn() == null;
        var binding = turns.readBinding(scope, execution);
        return command.turn() == null ? binding == null : binding != null
                && MessageDigest.isEqual(binding.requestFingerprint(), TurnRequest.fingerprint(command));
    }

    /** 在会话锁内判定请求归属和已看到的版本，失败在写 USER 之前返回。 */
    public ClarificationRow prepareStart(Scope scope, TurnRequest turn, Instant now) {
        if (!enabled()) {
            if (turn != null) throw new BusinessException(ErrorCode.AGENT_UNAVAILABLE);
            return null;
        }
        var active = turns.active(scope);
        if (turn == null || turn.action() == TurnRequest.Action.TURN) {
            if (active != null && ("CLAIMED".equals(active.status()) || now.isBefore(active.expiresAt()))) {
                throw new BusinessException(ErrorCode.CLARIFICATION_PENDING);
            }
            return active == null || turn == null ? null : turns.lockClarification(scope, active.id());
        }
        if (turn.action() == TurnRequest.Action.NEW_TOPIC) {
            if (active != null && "CLAIMED".equals(active.status())) throw new BusinessException(ErrorCode.CONVERSATION_BUSY);
            return active == null ? null : turns.lockClarification(scope, active.id());
        }
        var row = turns.lockClarification(scope, turn.clarification().id());
        if (row == null) throw new BusinessException(ErrorCode.RESOURCE_NOT_FOUND);
        if ("EXPIRED".equals(row.status()) || "OPEN".equals(row.status()) && !now.isBefore(row.expiresAt())) {
            throw new BusinessException(ErrorCode.CLARIFICATION_EXPIRED);
        }
        if (!"OPEN".equals(row.status()) || row.version() != turn.clarification().version() || row.version() == Long.MAX_VALUE) {
            throw new BusinessException(ErrorCode.CLARIFICATION_CONFLICT);
        }
        return row;
    }

    public void bind(Scope scope, AgentExecution execution, StartExecutionCommand command,
                     ChatMessage user, ClarificationRow active) {
        var turn = command.turn();
        var now = execution.getStartedAt();
        var previous = turns.history(scope, execution.getId(), 1);
        var cursor = new LinkedHashMap<String, Object>();
        cursor.put("user_seq", user.seqNo().toString());
        cursor.put("previous_execution_id", previous.isEmpty() ? null : Long.toString(previous.get(0).executionId()));
        cursor.put("eligible_source", null);
        var projection = new LinkedHashMap<String, Object>();
        projection.put("version", TurnRequest.PROFILE);
        projection.put("history_cursor", cursor);
        projection.put("eligible_source", null);
        projection.put("snapshots", List.of());
        if (historyEnabled() && turn.action() == TurnRequest.Action.TURN) {
            var source = history.select(scope, execution.getId(), user.seqNo(), now);
            if (source != null) {
                var reference = source.reference();
                var entry = project(source);
                cursor.put("eligible_source", reference);
                projection.put("eligible_source", reference);
                projection.put("snapshots", List.of(entry));
                // 模型候选使用一份完整快照。HTTP 投影中的重复引用用于校验，请求模型前独立核算实际输入预算。
                var modelInput = Map.of("turn_time_anchor", TIME.format(now), "snapshot", entry);
                if (utf8Length(canonical(projection)) > policy.maxProjectionBytes()
                        || utf8Length(canonical(modelInput)) > policy.maxInputTokens()) {
                    cursor.put("eligible_source", null);
                    projection.put("eligible_source", null);
                    projection.put("snapshots", List.of());
                }
            }
        }
        var ref = turn.clarification();
        Long claim = turn.action() == TurnRequest.Action.ANSWER ? Math.addExact(ref.version(), 1) : null;
        var binding = binding(turn.action().name(), user.id(), user.seqNo(), now, cursor,
                ref == null ? null : ref.id(), ref == null ? null : ref.version(), claim);
        var goal = claim == null ? null : goal(active, claim, execution.getId());
        byte[] digest = digest(scope, execution.getId(), execution.getRequestId(), user.content(), binding, projection, goal);
        var record = new TurnContextMapper.BindingRecord(execution.getId(), user.id(), user.seqNo(), turn.action().name(),
                now, TurnRequest.fingerprint(command), canonical(projection), digest, ref == null ? null : ref.id(),
                ref == null ? null : ref.version(), claim);
        require(turns.insertBinding(scope, record) == 1);
        if (active == null || turn.action() == TurnRequest.Action.ABANDON) return;
        var action = switch (turn.action()) {
            case ANSWER -> ClarificationLifecycle.Command.CLAIM;
            case ABANDON -> ClarificationLifecycle.Command.ABANDON;
            case NEW_TOPIC -> ClarificationLifecycle.Command.REPLACE;
            case TURN -> ClarificationLifecycle.Command.EXPIRE;
        };
        transition(scope, active, action, execution.getId(), user.id(), now, ClarificationLifecycle.Evidence.NO_DISPATCH);
    }

    public void abandon(Scope scope, ClarificationRow goal, long execution, long message, Instant now) {
        transition(scope, goal, ClarificationLifecycle.Command.ABANDON, execution, message, now,
                ClarificationLifecycle.Evidence.NO_DISPATCH);
        require(turns.sealTopic(scope, execution, new TurnContextMapper.TopicResult(
                "INDEPENDENT", "BARRIER", null, null, "CLARIFICATION_CLOSED")) == 1);
    }

    public record Projection(Map<String, Object> binding, Map<String, Object> projection,
                             Map<String, Object> clarification, String digest) { }

    public Projection projection(Scope scope, long execution, String request, String question) {
        return verifiedProjection(scope, execution, request, question).wire();
    }

    record VerifiedProjection(Projection wire, TrustedHistory.Source source) { }

    private VerifiedProjection verifiedProjection(Scope scope, long execution, String request, String question) {
        var row = turns.readBinding(scope, execution);
        require(row != null);
        var projection = json.readValue(row.historyProjection(), new TypeReference<Map<String, Object>>() { });
        var binding = binding(row.action(), row.userMessageId(), row.userSeq(), row.turnTimeAnchor(), projection.get("history_cursor"),
                row.clarificationId(), row.submittedVersion(), row.claimVersion());
        Map<String, Object> goal = null;
        if (row.claimVersion() != null) {
            var clarification = turns.readClarification(scope, row.clarificationId());
            require(clarification != null && "CLAIMED".equals(clarification.status())
                    && Objects.equals(row.claimVersion(), clarification.version())
                    && Objects.equals(clarification.claimedByExecutionId(), execution));
            goal = goal(clarification, row.claimVersion(), execution);
        }
        byte[] expected = digest(scope, execution, request, question, binding, projection, goal);
        require(MessageDigest.isEqual(expected, row.projectionDigest()));
        TrustedHistory.Source source = null;
        if (projection.get("eligible_source") != null) {
            require(historyEnabled() && "TURN".equals(row.action()));
            source = history.select(scope, execution, row.userSeq(), row.turnTimeAnchor());
            require(source != null && json.valueToTree(source.reference()).equals(json.valueToTree(projection.get("eligible_source")))
                    && json.valueToTree(List.of(project(source))).equals(json.valueToTree(projection.get("snapshots"))));
        }
        return new VerifiedProjection(new Projection(binding, projection, goal, HexFormat.of().formatHex(expected)), source);
    }

    private Map<String, Object> project(TrustedHistory.Source source) {
        // 既有 p11-context-v1 投影复用精简字段，完整 intent/constraints 已在 Java 验证。
        var approved = source.approved();
        return Map.of("ref", source.reference(), "approved_context", Map.of("metrics", approved.path("metrics"),
                "basis", approved.path("basis"), "interval", json.treeToValue(approved.path("interval"), Map.class)));
    }

    boolean historyEnabled() { return enabled() && history != null && history.enabled(); }

    boolean typedPlanEnabled() { return typedResolver != null && typedResolver.typedEnabled(); }

    SalesTurnPlan salesTurn(Scope scope, BindingRow row, String request, ChatMessage user) {
        require(historyEnabled() && "TURN".equals(row.action()) && row.clarificationId() == null
                && persistedMessage(scope, row, user, "USER") && user.id() == row.userMessageId() && user.seqNo() == row.userSeq());
        var projection = verifiedProjection(scope, row.executionId(), request, user.content());
        if (typedPlanEnabled()) {
            return typedResolver.resolve(row.executionId(), row.turnTimeAnchor(), user.content(),
                    projection.source(), projection.wire().digest());
        }
        return SalesTurnPlan.resolve(row.executionId(), row.turnTimeAnchor(), user.content(), projection.source(), projection.wire().digest());
    }

    public record Finalization(BindingRow binding, ClarificationRow goal, String kind, String message,
                               ClarificationLifecycle.Command command, ClarificationLifecycle.Evidence evidence) { }

    public Finalization prepareClarification(Scope scope, long execution, String request, String question,
                                              JsonNode decision, Instant now) {
        var row = turns.lockBinding(scope, execution);
        require(row != null && row.resultKind() == null && row.dispatchAttemptId() == null);
        require(decision != null && decision.isObject() && decision.propertyNames().equals(
                java.util.Set.of("binding", "projection_digest", "relation_proposal", "source_ref", "missing_slots", "confirmed_context", "reason")));
        var expected = projection(scope, execution, request, question);
        require(decision.get("projection_digest").isString() && expected.digest()
                .equals(decision.get("projection_digest").stringValue()) && decision.get("source_ref").isNull()
                && decision.get("binding").equals(json.valueToTree(expected.binding()))
                && decision.get("confirmed_context").equals(json.valueToTree(SALES_GOAL))
                && decision.get("missing_slots").equals(json.valueToTree(List.of("TIME_RANGE"))));
        String reason = decision.get("reason").stringValue();
        if ("ANSWER".equals(row.action())) {
            require("INVALID_ANSWER".equals(reason) && "CONTINUE".equals(decision.get("relation_proposal").stringValue()));
            var goal = turns.lockClarification(scope, row.clarificationId());
            require(ownedClaim(goal, row));
            require(receipts.lastSequence(execution) == 0);
            var change = decide(goal, ClarificationLifecycle.Command.INVALID_ANSWER, execution, now,
                    ClarificationLifecycle.Evidence.NO_DISPATCH);
            return new Finalization(row, goal, change.state().status() == ClarificationLifecycle.Status.OPEN
                    ? "CLARIFICATION_RETRY" : "CLARIFICATION_CLOSED", change.state().status() == ClarificationLifecycle.Status.OPEN
                    ? RETRY : "本次澄清已关闭，请重新提出查询。", ClarificationLifecycle.Command.INVALID_ANSWER,
                    ClarificationLifecycle.Evidence.NO_DISPATCH);
        }
        String input = java.text.Normalizer.normalize(question, java.text.Normalizer.Form.NFKC).strip();
        require("MISSING_TIME".equals(reason) && "INDEPENDENT".equals(decision.get("relation_proposal").stringValue())
                && input.matches("(?:请|帮我|给我|麻烦|统计|查询|看看|看一下|查查|查|看|一下|本店|的|\\s)*"
                        + "(?:销售额|销售金额)(?:是多少|有多少|多少|呢|吗|[\\s?。.!！])*")
                && turns.active(scope) == null && receipts.lastSequence(execution) == 0);
        return new Finalization(row, null, "CLARIFICATION", QUESTION, null, ClarificationLifecycle.Evidence.NO_DISPATCH);
    }

    private static boolean ownedClaim(ClarificationRow goal, BindingRow row) {
        return goal != null && "CLAIMED".equals(goal.status()) && Objects.equals(row.claimVersion(), goal.version())
                && Objects.equals(goal.claimedByExecutionId(), row.executionId());
    }

    public void saveClarification(Scope scope, Finalization finalization, long assistant, Instant now) {
        var row = finalization.binding();
        if (finalization.goal() == null) {
            String id = UUID.randomUUID().toString();
            require(turns.insertOpen(scope, new TurnContextMapper.OpenRecord(id, row.executionId(), row.userMessageId(),
                    row.executionId(), assistant, null, 1, 0, "[\"TIME_RANGE\"]", canonical(SALES_GOAL),
                    now.plus(policy.waitMinutes(), ChronoUnit.MINUTES)), now) == 1);
            require(turns.appendTransition(scope, new TurnContextMapper.Audit(id, 0, 1, null, "OPEN",
                    row.executionId(), assistant, "MISSING_TIME", now)) == 1);
        } else {
            transition(scope, finalization.goal(), finalization.command(), row.executionId(), assistant, now, finalization.evidence());
        }
        require(turns.sealTopic(scope, row.executionId(), new TurnContextMapper.TopicResult(
                finalization.goal() == null ? "INDEPENDENT" : "CONTINUE", "BARRIER", null, null, finalization.kind())) == 1);
    }

    public void saveSale(Scope scope, BindingRow row, ClarificationRow goal, ChatMessage user, ChatMessage assistant,
                         com.shoppilot.backend.dto.StatisticsQuery query, String toolEvidence, Instant now) {
        require(ownedClaim(goal, row) && user.id() == row.userMessageId() && user.seqNo() == row.userSeq()
                && persistedMessage(scope, row, user, "USER") && persistedMessage(scope, row, assistant, "ASSISTANT")
                && assistant.seqNo() > user.seqNo() && row.dispatchDigest() != null && toolEvidence != null);
        transition(scope, goal, ClarificationLifecycle.Command.COMPLETE, row.executionId(), assistant.id(), now,
                ClarificationLifecycle.Evidence.VERIFIED_SUCCESSFUL_DISPATCH);
        var approved = Map.of("intent", "BUSINESS_ANALYTICS", "constraints", List.of(),
                "metrics", List.of("GROSS_SALES_AMOUNT"), "basis", "PAID_AT_GROSS",
                "interval", Map.of("start_time", TIME.format(query.startTime()), "end_time", TIME.format(query.endTime()),
                        "time_zone", "Asia/Shanghai"));
        String approvedJson = canonical(approved);
        byte[] userDigest = sha(user.content());
        byte[] assistantDigest = sha(assistant.content());
        byte[] evidence = SnapshotEvidence.legacy(row.executionId(), goal.id(), goal.version(), approvedJson,
                row.dispatchDigest(), toolEvidence, userDigest, assistantDigest);
        require(turns.appendSnapshot(scope, new TurnContextMapper.Snapshot(row.executionId(), goal.originExecutionId(),
                user.id(), assistant.id(), user.seqNo(), null, goal.id(), 1, TurnRequest.PROFILE, "paid-at-gross-v1",
                approvedJson, evidence, userDigest, assistantDigest, now)) == 1);
        require(turns.sealTopic(scope, row.executionId(), new TurnContextMapper.TopicResult(
                "CONTINUE", "BUSINESS_HEAD", goal.originExecutionId(), null, "ANSWER")) == 1);
    }

    public TurnContextMapper.Snapshot saveSalesTurn(Scope scope, BindingRow row, SalesTurnPlan plan, ChatMessage user,
                                                     ChatMessage assistant, String toolEvidence, Instant now) {
        require(historyEnabled() && persistedMessage(scope, row, user, "USER")
                && persistedMessage(scope, row, assistant, "ASSISTANT")
                && user.id() == row.userMessageId() && user.seqNo() == row.userSeq()
                && assistant.seqNo() == user.seqNo() + 1 && row.dispatchDigest() != null && toolEvidence != null);
        String approved = canonical(plan.approved());
        byte[] userDigest = sha(user.content()), assistantDigest = sha(assistant.content());
        byte[] evidence = SnapshotEvidence.turn(json, row.executionId(), plan.root(), plan.source(), user.id(), assistant.id(),
                user.seqNo(), approved, row.dispatchDigest(), toolEvidence, userDigest, assistantDigest);
        var snapshot = new TurnContextMapper.Snapshot(row.executionId(), plan.root(), user.id(), assistant.id(), user.seqNo(),
                plan.source(), null, 1, TurnRequest.PROFILE, TrustedHistory.POLICY, approved, evidence, userDigest, assistantDigest, now);
        require(turns.appendSnapshot(scope, snapshot) == 1);
        require(turns.sealTopic(scope, row.executionId(), new TurnContextMapper.TopicResult(
                plan.relation(), "BUSINESS_HEAD", plan.root(), plan.source(), "ANSWER")) == 1);
        return snapshot;
    }

    public boolean provesSnapshot(Scope scope, AgentExecution execution, ChatMessage user, ChatMessage assistant,
                                  TurnContextMapper.Snapshot expected, Instant now) {
        if (!historyEnabled() || expected == null) return false;
        var actual = history.completed(scope, execution, user, assistant, now);
        return actual != null && Objects.equals(expected.createdAt(), actual.snapshot().createdAt())
                && MessageDigest.isEqual(expected.evidenceDigest(), actual.snapshot().evidenceDigest());
    }

    public boolean lacksSnapshot(Scope scope, long execution) { return turns.readSnapshot(scope, execution) == null; }

    private static boolean persistedMessage(Scope scope, BindingRow row, ChatMessage message, String role) {
        return message != null && message.id() != null && Objects.equals(message.merchantId(), scope.merchantId())
                && Objects.equals(message.conversationId(), scope.conversationId())
                && Objects.equals(message.executionId(), row.executionId()) && role.equals(message.role())
                && "COMPLETE".equals(message.status()) && message.content() != null;
    }

    public BindingRow lockBinding(Scope scope, long execution) { return turns.lockBinding(scope, execution); }

    public record PublicResult(String kind, Map<String, Object> clarification) { }

    public PublicResult publicResult(Scope scope, long execution, Instant now) {
        var binding = turns.readBinding(scope, execution);
        if (binding == null || binding.resultKind() == null) return new PublicResult(null, null);
        var open = turns.currentResultClarification(scope, execution, now);
        return new PublicResult(binding.resultKind(), open == null ? null : Map.of(
                "id", open.id(), "version", Long.toString(open.version()), "expires_at", TIME.format(open.expiresAt()),
                "missing_slots", json.readTree(open.missingSlots())));
    }

    public Map<String, Object> currentClarification(Scope scope, Instant now) {
        if (!enabled()) throw new BusinessException(ErrorCode.AGENT_UNAVAILABLE);
        var row = turns.active(scope);
        if (row == null) return Map.of("state", "NONE");
        if ("CLAIMED".equals(row.status())) return Map.of("state", "CLAIMED", "execution_id", row.claimedByExecutionId().toString());
        if (!now.isBefore(row.expiresAt())) return Map.of("state", "NONE");
        return Map.of("state", "OPEN", "id", row.id(), "version", Long.toString(row.version()),
                "missing_slots", json.readTree(row.missingSlots()), "expires_at", TIME.format(row.expiresAt()),
                "assistant_message_id", Long.toString(row.clarificationMessageId()));
    }

    public ClarificationRow requireClaim(Scope scope, BindingRow row) {
        require(row.clarificationId() != null);
        var goal = turns.lockClarification(scope, row.clarificationId());
        require(ownedClaim(goal, row));
        return goal;
    }

    public void failClaim(Scope scope, long execution, Instant now) {
        if (!enabled()) return;
        var binding = turns.lockBinding(scope, execution);
        if (binding == null || binding.resultKind() != null) return;
        if ("ANSWER".equals(binding.action())) {
            var goal = requireClaim(scope, binding);
            var change = decide(goal, ClarificationLifecycle.Command.FAIL, execution, now,
                    ClarificationLifecycle.Evidence.MAY_HAVE_DISPATCHED);
            require(turns.transition(scope, new TurnContextMapper.TransitionWrite(goal.id(), goal.status(), goal.version(),
                    goal.claimedByExecutionId(), change.state().status().name(), goal.invalidAnswerCount(), null, null,
                    change.reason().name()), now) == 1);
            require(turns.appendTransition(scope, new TurnContextMapper.Audit(goal.id(), goal.version(), change.state().version(),
                    goal.status(), change.state().status().name(), execution, null, change.reason().name(), now)) == 1);
        }
        require(turns.sealTopic(scope, execution, new TurnContextMapper.TopicResult("AMBIGUOUS", "BARRIER", null, null, "FAILURE")) == 1);
    }

    private ClarificationLifecycle.Change decide(ClarificationRow row, ClarificationLifecycle.Command command,
                                                 long execution, Instant now, ClarificationLifecycle.Evidence evidence) {
        var state = new ClarificationLifecycle.State(ClarificationLifecycle.Status.valueOf(row.status()), row.version(),
                row.originExecutionId(), row.stepNo(), row.invalidAnswerCount(), row.expiresAt(), row.claimedByExecutionId());
        var change = ClarificationLifecycle.decide(state, row.version(), command, execution, now, evidence, policy);
        require(change != null);
        return change;
    }

    private void transition(Scope scope, ClarificationRow row, ClarificationLifecycle.Command command,
                            long execution, long message, Instant now, ClarificationLifecycle.Evidence evidence) {
        var change = decide(row, command, execution, now, evidence);
        var next = change.state();
        String status = next.status().name();
        String reason = change.reason().name();
        require(turns.transition(scope, new TurnContextMapper.TransitionWrite(row.id(), row.status(), row.version(),
                row.claimedByExecutionId(), status, next.invalidAnswers(), next.claimant(), change.consumedBy(),
                List.of("OPEN", "CLAIMED").contains(status) ? null : reason), now) == 1);
        require(turns.appendTransition(scope, new TurnContextMapper.Audit(row.id(), row.version(), next.version(),
                row.status(), status, execution, message, reason, now)) == 1);
    }

    private static Map<String, Object> binding(String action, long userId, long seq, Instant now, Object cursor,
                                               String id, Long submitted, Long claim) {
        var values = new LinkedHashMap<String, Object>();
        values.put("version", TurnRequest.PROFILE);
        values.put("action", action);
        values.put("history_cursor", cursor);
        values.put("user_message_id", Long.toString(userId));
        values.put("user_seq", Long.toString(seq));
        values.put("turn_time_anchor", TIME.format(now));
        if (id == null) values.put("clarification_ref", null);
        else {
            var ref = new LinkedHashMap<String, Object>();
            ref.put("id", id);
            ref.put("submitted_version", submitted.toString());
            ref.put("claim_version", claim == null ? null : claim.toString());
            values.put("clarification_ref", ref);
        }
        return values;
    }

    private Map<String, Object> goal(ClarificationRow row, long version, long claimant) {
        return Map.ofEntries(Map.entry("id", row.id()), Map.entry("version", Long.toString(version)),
                Map.entry("origin_execution_id", Long.toString(row.originExecutionId())),
                Map.entry("origin_user_message_id", Long.toString(row.originUserMessageId())),
                Map.entry("asked_by_execution_id", Long.toString(row.askedByExecutionId())),
                Map.entry("clarification_message_id", Long.toString(row.clarificationMessageId())), Map.entry("step_no", row.stepNo()),
                Map.entry("missing_slots", json.readValue(row.missingSlots(), new TypeReference<List<String>>() { })),
                Map.entry("confirmed_context", json.readValue(row.confirmedContext(), new TypeReference<Map<String, Object>>() { })),
                Map.entry("expires_at", TIME.format(row.expiresAt())), Map.entry("claimed_by_execution_id", Long.toString(claimant)));
    }

    private byte[] digest(Scope scope, long execution, String request, String question, Object binding, Object projection, Object goal) {
        String bindingJson = canonical(binding);
        String projectionJson = canonical(projection);
        String goalJson = goal == null ? null : canonical(goal);
        int projectionBytes = utf8Length(projectionJson);
        // 用字节数保守限制本轮可信数据。首批投影没有历史快照。
        require(projectionBytes <= policy.maxProjectionBytes());
        if (!(projection instanceof Map<?, ?> values) || values.get("eligible_source") == null) {
            require(utf8Length(bindingJson) + projectionBytes + (goalJson == null ? 0 : utf8Length(goalJson)) <= policy.maxInputTokens());
        }
        return TurnRequest.digest("shoppilot." + TurnRequest.PROFILE, request, Long.toString(execution),
                Long.toString(scope.conversationId()), Long.toString(scope.merchantId()), Long.toString(scope.userId()),
                HexFormat.of().formatHex(sha(question)), bindingJson, projectionJson, goalJson);
    }

    private static int utf8Length(String value) { return value.getBytes(StandardCharsets.UTF_8).length; }

    private static byte[] sha(String value) {
        try { return MessageDigest.getInstance("SHA-256").digest(value.getBytes(StandardCharsets.UTF_8)); }
        catch (java.security.NoSuchAlgorithmException failure) { throw new IllegalStateException(failure); }
    }

    private String canonical(Object value) {
        return json.writer().with(SerializationFeature.ORDER_MAP_ENTRIES_BY_KEYS).writeValueAsString(value);
    }

    private static Map<String, Object> nullableGoal() {
        var values = new LinkedHashMap<String, Object>();
        values.put("metrics", List.of("GROSS_SALES_AMOUNT"));
        values.put("interval", null);
        values.put("basis", "PAID_AT_GROSS");
        return java.util.Collections.unmodifiableMap(values);
    }

    private static void require(boolean valid) {
        if (!valid) throw new BusinessException(ErrorCode.EXECUTION_SCOPE_DENIED);
    }
}
