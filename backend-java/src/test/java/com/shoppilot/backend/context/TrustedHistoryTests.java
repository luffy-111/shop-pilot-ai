package com.shoppilot.backend.context;

import com.shoppilot.backend.common.exception.BusinessException;
import com.shoppilot.backend.entity.AgentExecution;
import com.shoppilot.backend.entity.ChatMessage;
import com.shoppilot.backend.mapper.AgentExecutionMapper;
import com.shoppilot.backend.mapper.AgentToolReceiptMapper;
import com.shoppilot.backend.mapper.ChatMessageMapper;
import com.shoppilot.backend.mapper.TurnContextMapper;
import com.shoppilot.backend.mapper.TurnContextMapper.BindingRow;
import com.shoppilot.backend.mapper.TurnContextMapper.Scope;
import com.shoppilot.backend.mapper.TurnContextMapper.Snapshot;
import com.shoppilot.backend.mapper.TurnContextMapper.TopicResult;
import com.shoppilot.backend.service.AgentResultEvidenceVerifier;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import tools.jackson.databind.json.JsonMapper;

import java.time.Instant;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.AdditionalMatchers.aryEq;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.*;

class TrustedHistoryTests {
    private static final Scope OWNER = new Scope(1, 2, 3);
    private static final Instant START = Instant.parse("2026-12-02T15:59:00Z");
    private static final Instant FINISH = START.plusSeconds(10);
    private static final Instant NEXT = START.plusSeconds(120);
    private static final String DATE_START = "2026-11-30T16:00:00.000Z";
    private static final String DATE_END = "2026-12-01T16:00:00.000Z";
    private static final String INTERVAL = """
            {"start_time":"2026-11-30T16:00:00.000Z","end_time":"2026-12-01T16:00:00.000Z","time_zone":"Asia/Shanghai"}
            """;
    private static final String APPROVED = """
            {"metrics":["GROSS_SALES_AMOUNT"],"basis":"PAID_AT_GROSS","intent":"BUSINESS_ANALYTICS","constraints":[],
             "interval":{"start_time":"2026-11-30T16:00:00.000Z","end_time":"2026-12-01T16:00:00.000Z","time_zone":"Asia/Shanghai"}}
            """;
    private static final String RESULT = """
            {"paid_order_count":"1","sales_amount":"7.25","currency":"CNY","basis":"PAID_AT_GROSS"}
            """;
    private static final byte[] DISPATCH = SnapshotEvidence.sha("dispatch");
    private final JsonMapper json = JsonMapper.builder().build();
    private final AgentExecutionMapper executions = mock(AgentExecutionMapper.class);
    private final ChatMessageMapper messages = mock(ChatMessageMapper.class);
    private final TurnContextMapper turns = mock(TurnContextMapper.class);
    private final AgentToolReceiptMapper receipts = mock(AgentToolReceiptMapper.class);
    private final TrustedHistory history = new TrustedHistory(true, executions, messages, turns, receipts, json);
    private ChatMessage user, assistant;
    private AgentExecution execution;
    private Snapshot snapshot;

    @BeforeEach void source() {
        user = message(31, 10, 1, "USER", "昨天的销售额是多少？");
        assistant = message(32, 10, 2, "ASSISTANT", "已提交：7.25 元。");
        execution = execution(10);
        String tool = SnapshotEvidence.tool(json, "c1", "get_sales_summary", "SUCCEEDED", null, 22L,
                DATE_START, DATE_END, "Asia/Shanghai", json.readTree(RESULT));
        execution.setToolCalls(canonical(tool));
        byte[] digest = SnapshotEvidence.turn(json, 10, 10, null, 31, 32, 1, APPROVED, DISPATCH,
                tool, SnapshotEvidence.sha(user.content()), SnapshotEvidence.sha(assistant.content()));
        snapshot = snapshot(10, 1, TrustedHistory.POLICY, digest, 1);
        when(messages.precedingTurn(1, 2, 3, 3)).thenReturn(List.of(assistant, user));
        when(executions.findOwned(1L, 2L, 3L, 10L)).thenReturn(execution);
        when(turns.readBinding(OWNER, 10)).thenReturn(binding(10, 31, 1));
        when(turns.readTopic(OWNER, 10)).thenReturn(new TopicResult("INDEPENDENT", "BUSINESS_HEAD", 10L, null, "ANSWER"));
        when(turns.readSnapshot(OWNER, 10)).thenReturn(snapshot);
        when(receipts.lastSequence(10L)).thenReturn(1);
        when(receipts.readCall(eq(10L), aryEq("c1".getBytes(java.nio.charset.StandardCharsets.UTF_8))))
                .thenReturn(new AgentToolReceiptMapper.Receipt(42L, 1, "get_sales_summary", INTERVAL, RESULT,
                        "SUCCEEDED", null, START, FINISH, 22L));
    }

    @Test void qualifiesOnlyTheImmediateBusinessHead() {
        var result = selected();
        assertThat(result.snapshot().executionId()).isEqualTo(10);
        assertThat(result.reference()).containsEntry("topic_root_execution_id", "10");
        assertThat(SalesTurnPlan.resolve(11, NEXT, "那前天呢", result, "digest").source()).isEqualTo(10L);
    }

    @ParameterizedTest
    @ValueSource(booleans = {true, false})
    void inheritsLegacyOnlyWhenAuthoritativeReceiptReproducesTheExactOriginalDigest(boolean reproducible) {
        long sequence = 3;
        var laterUser = message(31, 10, sequence, "USER", "昨天");
        var laterAssistant = message(32, 10, sequence + 1, "ASSISTANT", assistant.content());
        var origin = execution(9);
        origin.setStatus("CLARIFY_REQUIRED");
        when(executions.findOwned(1L, 2L, 3L, 9L)).thenReturn(origin);
        when(messages.findRole(1L, 3L, 9L, "USER")).thenReturn(message(29, 9, 1, "USER", "查销售额"));
        when(messages.precedingTurn(1, 2, 3, 5)).thenReturn(List.of(laterAssistant, laterUser));
        String goal = "legacy-goal";
        when(turns.readBinding(OWNER, 10)).thenReturn(new BindingRow(10, "ANSWER", 31, sequence, START, null, "{}",
                null, goal, 1L, 2L, "SALES_SUMMARY", "attempt", DISPATCH, START, "ANSWER"));
        when(turns.readTopic(OWNER, 10)).thenReturn(new TopicResult("CONTINUE", "BUSINESS_HEAD", 9L, null, "ANSWER"));
        when(turns.readClarification(OWNER, goal)).thenReturn(new TurnContextMapper.ClarificationRow(goal, "CONSUMED",
                3, 9, 1, 0, NEXT, null, "[\"TIME_RANGE\"]", "{}", 29, 9, 30));
        when(turns.readTransition(OWNER, goal, 2)).thenReturn(new TurnContextMapper.Audit(goal, 1, 2, "OPEN", "CLAIMED",
                10L, 31L, "CLAIMED", START));
        when(turns.readTransition(OWNER, goal, 3)).thenReturn(new TurnContextMapper.Audit(goal, 2, 3, "CLAIMED", "CONSUMED",
                10L, 32L, "COMPLETED", FINISH));
        var originalResult = json.readTree(reproducible ? RESULT
                : "{\"basis\":\"PAID_AT_GROSS\",\"currency\":\"CNY\",\"sales_amount\":\"7.25\",\"paid_order_count\":\"1\"}");
        String originalTool = SnapshotEvidence.tool(json, "c1", "get_sales_summary", "SUCCEEDED", null, 22L,
                DATE_START, DATE_END, "Asia/Shanghai", originalResult);
        byte[] userDigest = SnapshotEvidence.sha(laterUser.content()), assistantDigest = SnapshotEvidence.sha(laterAssistant.content());
        byte[] digest = SnapshotEvidence.legacy(10, goal, 2, canonical(APPROVED), DISPATCH, originalTool, userDigest, assistantDigest);
        when(turns.readSnapshot(OWNER, 10)).thenReturn(new Snapshot(10, 9, 31, 32, sequence, null, goal, 1,
                "p11-context-v1", TrustedHistory.POLICY, APPROVED, digest, userDigest, assistantDigest, FINISH));
        assertThat(history.select(OWNER, 11, 5, NEXT) != null).isEqualTo(reproducible);
        verify(messages, times(1)).precedingTurn(anyLong(), anyLong(), anyLong(), anyLong());
    }

    @ParameterizedTest
    @ValueSource(strings = {"merchant", "user", "conversation", "root", "failed", "manual-1", "snapshot", "missing-user",
            "missing-assistant", "role", "sequence", "body", "schema", "policy", "digest", "boundary", "new-topic",
            "old-protocol", "revoked", "receipt"})
    void rejectsInvalidSourceWithoutScanningEarlier(String scenario) {
        switch (scenario) {
            case "merchant" -> execution.setMerchantId(4L);
            case "user" -> execution.setUserId(4L);
            case "conversation" -> execution.setConversationId(4L);
            case "root" -> when(turns.readSnapshot(OWNER, 10)).thenReturn(snapshot(20, 1, TrustedHistory.POLICY, snapshot.evidenceDigest(), 1));
            case "failed" -> execution.setStatus("FAILED");
            case "manual-1" -> {
                var manual = execution(1);
                manual.setExecutionSource(null);
                manual.setToolCalls(null);
                when(executions.findOwned(1L, 2L, 3L, 1L)).thenReturn(manual);
                when(messages.precedingTurn(1, 2, 3, 3)).thenReturn(List.of(
                        message(32, 1, 2, "ASSISTANT", "导入旧消息"), message(31, 1, 1, "USER", "历史提问")));
            }
            case "snapshot" -> when(turns.readSnapshot(OWNER, 10)).thenReturn(null);
            case "missing-user" -> when(messages.precedingTurn(1, 2, 3, 3)).thenReturn(List.of(assistant));
            case "missing-assistant" -> when(messages.precedingTurn(1, 2, 3, 3)).thenReturn(List.of(user));
            case "role" -> when(messages.precedingTurn(1, 2, 3, 3)).thenReturn(List.of(message(32, 10, 2, "USER", assistant.content()), user));
            case "sequence" -> when(turns.readSnapshot(OWNER, 10)).thenReturn(snapshot(10, 1, TrustedHistory.POLICY, snapshot.evidenceDigest(), 2));
            case "body" -> when(messages.precedingTurn(1, 2, 3, 3)).thenReturn(List.of(message(32, 10, 2, "ASSISTANT", "已修改"), user));
            case "schema" -> when(turns.readSnapshot(OWNER, 10)).thenReturn(snapshot(10, 2, TrustedHistory.POLICY, snapshot.evidenceDigest(), 1));
            case "policy" -> when(turns.readSnapshot(OWNER, 10)).thenReturn(snapshot(10, 1, "old", snapshot.evidenceDigest(), 1));
            case "digest" -> when(turns.readSnapshot(OWNER, 10)).thenReturn(snapshot(10, 1, TrustedHistory.POLICY, new byte[32], 1));
            case "boundary" -> when(turns.readTopic(OWNER, 10)).thenReturn(new TopicResult("INDEPENDENT", "BARRIER", null, null, "ANSWER"));
            case "new-topic" -> when(turns.readTopic(OWNER, 10)).thenReturn(new TopicResult("INDEPENDENT", "BARRIER", 10L, null, "FAILURE"));
            case "old-protocol" -> when(turns.readBinding(OWNER, 10)).thenReturn(null);
            case "revoked" -> when(executions.findOwned(1L, 2L, 3L, 10L)).thenReturn(null);
            case "receipt" -> execution.setToolCalls("[]");
            default -> throw new AssertionError(scenario);
        }
        assertThat(selected()).isNull();
        verify(messages, times(1)).precedingTurn(anyLong(), anyLong(), anyLong(), anyLong());
    }

    @Test void skipsOnlyDeterministicallyProvenGreeting() {
        transparent(11, 3, AgentResultEvidenceVerifier.SAFE_GREETING);
        assertThat(history.select(OWNER, 12, 5, NEXT).snapshot().executionId()).isEqualTo(10);
        transparent(11, 3, "你好，顺带看了销售额。");
        assertThat(history.select(OWNER, 12, 5, NEXT)).isNull();
    }

    @Test void scanningStopsAtFourEvenWhenEarlierHeadExists() {
        for (int i = 0; i < 4; i++) transparent(11 + i, 3 + i * 2, AgentResultEvidenceVerifier.SAFE_GREETING);
        assertThat(history.select(OWNER, 15, 11, NEXT)).isNull();
        verify(messages, times(4)).precedingTurn(anyLong(), anyLong(), anyLong(), anyLong());
        verify(turns, never()).readSnapshot(any(), anyLong());
    }

    @Test void derivesCrossMidnightAndNoFallbackForNegatedOrUnsupportedTerms() {
        var head = selected();
        var root = SalesTurnPlan.resolve(11, START, "昨天的销售额是多少？", null, "digest");
        assertThat(root.query().startTime()).isEqualTo(Instant.parse(DATE_START));
        assertThat(root.query().endTime()).isEqualTo(Instant.parse(DATE_END));
        var week = SalesTurnPlan.resolve(11, NEXT, "那最近七天呢？", head, "digest");
        assertThat(week.query().startTime()).isEqualTo(Instant.parse("2026-11-25T16:00:00Z"));
        assertThat(week.query().endTime()).isEqualTo(Instant.parse("2026-12-02T16:00:00Z"));
        var count = SalesTurnPlan.resolve(11, NEXT, "不对，只查支付订单数", head, "digest");
        assertThat(count.metric()).isEqualTo(SalesTurnPlan.COUNT);
        assertThat(count.query()).isEqualTo(root.query());
        assertThat(SalesTurnPlan.resolve(11, NEXT, "按刚才的口径再查一次", head, "digest").query()).isEqualTo(root.query());
        assertThatThrownBy(() -> SalesTurnPlan.resolve(11, NEXT, "不查上周", head, "digest")).isInstanceOf(BusinessException.class);
        assertThatThrownBy(() -> SalesTurnPlan.resolve(11, NEXT, "那最近七天仅工作日", head, "digest")).isInstanceOf(BusinessException.class);
        assertThatThrownBy(() -> SalesTurnPlan.resolve(11, NEXT, "那前天呢", null, "digest")).isInstanceOf(BusinessException.class);
    }

    @Test void successfulDecisionMustMatchOneApprovedSourceMetricAndInterval() {
        String projection = "a".repeat(64);
        var plan = SalesTurnPlan.resolve(11, NEXT, "改查支付订单数", selected(), projection);
        var decision = json.createObjectNode().put("version", SalesTurnPlan.VERSION).put("relation", "CONTINUE")
                .put("source_execution_id", "10").put("metric", SalesTurnPlan.COUNT).put("projection_digest", projection)
                .put("start_time", DATE_START).put("end_time", DATE_END).put("time_zone", "Asia/Shanghai");
        assertThat(plan.matches(decision)).isTrue();
        assertThat(plan.matches(decision.deepCopy().put("metric", SalesTurnPlan.GROSS))).isFalse();
        assertThat(plan.matches(decision.deepCopy().put("source_execution_id", "9"))).isFalse();
        assertThat(plan.matches(decision.deepCopy().put("projection_digest", "b".repeat(64)))).isFalse();
        assertThat(plan.matches(decision.deepCopy().put("end_time", "2026-12-02T16:00:00.000Z"))).isFalse();
        assertThat(plan.matches(decision.deepCopy().put("unapproved", true))).isFalse();
        assertThat(plan.dispatchDigest("r", "c1")).isNotEqualTo(plan.dispatchDigest("r", "c2"));
    }

    @ParameterizedTest
    @ValueSource(strings = {"昨天一共卖了多少钱？", "帮我查昨日总共卖了多少元？", "昨天卖多少钱？", "昨天咱们店卖了多少？",
            "昨天总共卖出去多少钱？", "昨天销售金额有多少？"})
    void spokenSalesAmountResolvesOneIndependentGrossPlan(String question) {
        var plan = SalesTurnPlan.resolve(11, START, question, selected(), "digest");
        assertThat(plan.metric()).isEqualTo(SalesTurnPlan.GROSS);
        assertThat(plan.relation()).isEqualTo("INDEPENDENT");
        assertThat(plan.source()).isNull();
        assertThat(plan.root()).isEqualTo(11);
        assertThat(plan.query().startTime()).isEqualTo(Instant.parse(DATE_START));
        assertThat(plan.query().endTime()).isEqualTo(Instant.parse(DATE_END));
    }

    @Test void archivedA1DecisionProducesTheSameIndependentGrossPlan() {
        var anchor = Instant.parse("2026-11-04T08:15:20.123Z");
        String projection = "c".repeat(64);
        var plan = SalesTurnPlan.resolve(4937, anchor, "昨天一共卖了多少钱？", null, projection);
        assertThat(plan.metric()).isEqualTo(SalesTurnPlan.GROSS);
        assertThat(plan.relation()).isEqualTo("INDEPENDENT");
        assertThat(plan.source()).isNull();
        assertThat(plan.root()).isEqualTo(4937);
        assertThat(plan.query().startTime()).isEqualTo(Instant.parse("2026-11-02T16:00:00Z"));
        assertThat(plan.query().endTime()).isEqualTo(Instant.parse("2026-11-03T16:00:00Z"));
        var evidence = json.createObjectNode().put("version", SalesTurnPlan.VERSION).put("relation", "INDEPENDENT")
                .putNull("source_execution_id").put("metric", SalesTurnPlan.GROSS).put("projection_digest", projection)
                .put("start_time", "2026-11-02T16:00:00.000Z").put("end_time", "2026-11-03T16:00:00.000Z")
                .put("time_zone", "Asia/Shanghai");
        assertThat(plan.matches(evidence)).isTrue();
    }

    @Test void archivedA2RequiresTheSameSourceAndWholeReplacementInterval() {
        var anchor = Instant.parse("2026-11-04T08:15:20.123Z");
        String approved = """
                {"intent":"BUSINESS_ANALYTICS","basis":"PAID_AT_GROSS","metrics":["GROSS_SALES_AMOUNT"],"constraints":[],
                 "interval":{"start_time":"2026-11-02T16:00:00.000Z","end_time":"2026-11-03T16:00:00.000Z","time_zone":"Asia/Shanghai"}}
                """;
        var snapshot = new Snapshot(4947, 4947, 7858, 7859, 1, null, null, 1, "p11-context-v1", TrustedHistory.POLICY,
                approved, new byte[32], new byte[32], new byte[32], anchor);
        var source = new TrustedHistory.Source(snapshot, json.readTree(approved));
        String projection = "a".repeat(64);
        var plan = SalesTurnPlan.resolve(4948, anchor, "那前天呢？", source, projection);
        var evidence = json.createObjectNode().put("version", SalesTurnPlan.VERSION).put("projection_digest", projection)
                .put("relation", "CONTINUE").put("source_execution_id", "4947").put("metric", SalesTurnPlan.GROSS)
                .put("start_time", "2026-11-01T16:00:00.000Z").put("end_time", "2026-11-02T16:00:00.000Z")
                .put("time_zone", "Asia/Shanghai");
        assertThat(plan.root()).isEqualTo(4947);
        assertThat(plan.matches(evidence)).isTrue();
        assertThat(plan.matches(evidence.deepCopy().put("source_execution_id", "4946"))).isFalse();
        assertThat(plan.matches(evidence.deepCopy().put("end_time", "2026-11-03T16:00:00.000Z"))).isFalse();
        assertThatThrownBy(() -> SalesTurnPlan.resolve(4948, anchor, "那前天呢？", null, projection))
                .isInstanceOf(BusinessException.class);
    }

    @ParameterizedTest
    @ValueSource(strings = {"昨天其他商家一共卖了多少钱", "昨天共卖了多少钱，不含退款", "昨天共卖了多少件",
            "昨天卖了多少", "昨天咱们店卖了多少件", "时间改成最近七天且只看周末", "按刚才的条件重新查一下，不含退款",
            "昨天总共卖出去多少件", "昨天总共卖出去多少钱，一共多少单", "昨天其他商家总共卖出去多少钱"})
    void spokenSalesAmountCannotCarryOtherScopesOrMetrics(String question) {
        var head = selected();
        assertThatThrownBy(() -> SalesTurnPlan.resolve(11, START, question, head, "digest"))
                .isInstanceOf(BusinessException.class);
    }

    @Test void spokenCollectionsAndPaidOrdersUseTheirExplicitMetricAndRange() {
        var paid = SalesTurnPlan.resolve(11, START, "昨天有多少笔付款订单？", selected(), "digest");
        assertThat(paid.metric()).isEqualTo(SalesTurnPlan.COUNT);
        assertThat(paid.source()).isNull();
        assertThat(paid.query().startTime()).isEqualTo(Instant.parse(DATE_START));
        assertThat(paid.query().endTime()).isEqualTo(Instant.parse(DATE_END));
        var gross = SalesTurnPlan.resolve(11, NEXT, "最近七天收了多少钱？", selected(), "digest");
        assertThat(gross.metric()).isEqualTo(SalesTurnPlan.GROSS);
        assertThat(gross.source()).isNull();
        assertThat(gross.query().startTime()).isEqualTo(Instant.parse("2026-11-25T16:00:00Z"));
        assertThat(gross.query().endTime()).isEqualTo(Instant.parse("2026-12-02T16:00:00Z"));
    }

    @Test void followupVariantsUseOneHistorySourceWithoutMixingRanges() {
        var head = selected();
        var changedMetric = SalesTurnPlan.resolve(11, NEXT, "不对，我想看付款订单数。", head, "digest");
        assertThat(changedMetric.metric()).isEqualTo(SalesTurnPlan.COUNT);
        var repeat = SalesTurnPlan.resolve(11, NEXT, "按刚才的条件重新查一下。", head, "digest");
        assertThat(repeat.query()).isEqualTo(changedMetric.query());
        var week = SalesTurnPlan.resolve(11, NEXT, "时间改成最近七天。", head, "digest");
        assertThat(week.query().startTime()).isEqualTo(Instant.parse("2026-11-25T16:00:00Z"));
        assertThat(week.query().endTime()).isEqualTo(Instant.parse("2026-12-02T16:00:00Z"));
        var yesterday = SalesTurnPlan.resolve(11, NEXT, "还是查昨天吧。", head, "digest");
        assertThat(yesterday.query().startTime()).isEqualTo(Instant.parse("2026-12-01T16:00:00Z"));
        assertThat(yesterday.query().endTime()).isEqualTo(Instant.parse("2026-12-02T16:00:00Z"));
        for (var plan : List.of(changedMetric, repeat, week, yesterday)) {
            assertThat(plan.source()).isEqualTo(head.snapshot().executionId());
            assertThat(plan.root()).isEqualTo(head.snapshot().topicRootExecutionId());
        }
        assertThatThrownBy(() -> SalesTurnPlan.resolve(11, NEXT, "还是查昨天吧。", null, "digest"))
                .isInstanceOf(BusinessException.class);
    }

    private void transparent(long id, long seq, String reply) {
        when(messages.precedingTurn(1, 2, 3, seq + 2)).thenReturn(List.of(
                message(id * 10 + 1, id, seq + 1, "ASSISTANT", reply), message(id * 10, id, seq, "USER", "你好！")));
        when(executions.findOwned(1L, 2L, 3L, id)).thenReturn(execution(id));
        when(turns.readBinding(OWNER, id)).thenReturn(new BindingRow(id, "TURN", id * 10, seq, START, null, "{}",
                null, null, null, null, null, null, null, null, "ANSWER"));
        when(turns.readTopic(OWNER, id)).thenReturn(new TopicResult("INDEPENDENT", "TRANSPARENT_GREETING", null, null, "ANSWER"));
    }

    private TrustedHistory.Source selected() { return history.select(OWNER, 11, 3, NEXT); }
    private String canonical(String input) { return SnapshotEvidence.canonical(json, input); }

    private Snapshot snapshot(long root, int version, String policy, byte[] digest, long seq) {
        return new Snapshot(10, root, 31, 32, seq, null, null, version, "p11-context-v1", policy, APPROVED, digest,
                SnapshotEvidence.sha(user.content()), SnapshotEvidence.sha(assistant.content()), FINISH);
    }

    private static AgentExecution execution(long id) {
        var value = new AgentExecution();
        value.setId(id); value.setMerchantId(1L); value.setUserId(2L); value.setConversationId(3L);
        value.setExecutionSource("CHAT_API"); value.setStatus("SUCCEEDED");
        value.setStartedAt(START); value.setFinishedAt(FINISH); value.setDeadlineAt(START.plusSeconds(180));
        return value;
    }

    private static BindingRow binding(long id, long userId, long seq) {
        return new BindingRow(id, "TURN", userId, seq, START, null, "{}", null, null, null, null,
                "SALES_SUMMARY", "attempt", DISPATCH, START, "ANSWER");
    }

    private static ChatMessage message(long id, long execution, long seq, String role, String content) {
        return new ChatMessage(id, 1L, 3L, execution, seq, role, content, "COMPLETE", null, START, START);
    }
}
