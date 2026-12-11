package com.shoppilot.backend.context;

import com.shoppilot.backend.common.exception.BusinessException;
import com.shoppilot.backend.common.exception.ErrorCode;
import org.junit.jupiter.api.Test;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Set;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * Phase 11 Semantic Redesign M0 Java 独立时间解析、封闭词表核验与跨语言共享金标向量测试。
 */
class TypedPlanVectorTests {
    private static final JsonMapper JSON = JsonMapper.builder().build();
    private static final Path VECTORS_PATH = resolveVectorsPath();

    private static Path resolveVectorsPath() {
        Path direct = Path.of("..", "docs", "contracts", "phase11_typed_plan_vectors.json").toAbsolutePath().normalize();
        if (Files.isRegularFile(direct)) {
            return direct;
        }
        return Path.of("docs", "contracts", "phase11_typed_plan_vectors.json").toAbsolutePath().normalize();
    }

    @Test
    void periodResolverHandlesCalendarBoundariesAndDisablesCustom() {
        var yesterday = TypedPeriodResolver.resolve(TypedPeriodResolver.Period.YESTERDAY, "2026-11-04T08:15:20.123Z");
        assertThat(yesterday.startTime()).isEqualTo("2026-11-02T16:00:00.000Z");
        assertThat(yesterday.endTime()).isEqualTo("2026-11-03T16:00:00.000Z");
        assertThat(yesterday.timeZone()).isEqualTo("Asia/Shanghai");

        var lastWeek = TypedPeriodResolver.resolve(TypedPeriodResolver.Period.LAST_WEEK, "2026-11-04T08:15:20.123Z");
        assertThat(lastWeek.startTime()).isEqualTo("2026-10-25T16:00:00.000Z");
        assertThat(lastWeek.endTime()).isEqualTo("2026-11-01T16:00:00.000Z");

        var leapFeb = TypedPeriodResolver.resolve(TypedPeriodResolver.Period.LAST_MONTH, "2024-03-01T02:00:00.000Z");
        assertThat(leapFeb.startTime()).isEqualTo("2024-01-31T16:00:00.000Z");
        assertThat(leapFeb.endTime()).isEqualTo("2024-02-29T16:00:00.000Z");

        var crossYearWeek = TypedPeriodResolver.resolve(TypedPeriodResolver.Period.LAST_WEEK, "2026-01-01T01:00:00.000Z");
        assertThat(crossYearWeek.startTime()).isEqualTo("2025-12-21T16:00:00.000Z");
        assertThat(crossYearWeek.endTime()).isEqualTo("2025-12-28T16:00:00.000Z");

        assertThatThrownBy(() -> TypedPeriodResolver.resolve(TypedPeriodResolver.Period.CUSTOM, "2026-11-04T08:15:20.123Z"))
                .isInstanceOf(BusinessException.class)
                .extracting(ex -> ((BusinessException) ex).getErrorCode())
                .isEqualTo(ErrorCode.EXECUTION_SCOPE_DENIED);

        assertThatThrownBy(() -> TypedPeriodResolver.resolve(TypedPeriodResolver.Period.YESTERDAY, "1991-12-31T00:00:00.000Z"))
                .isInstanceOf(BusinessException.class);
        assertThatThrownBy(() -> TypedPeriodResolver.resolve(TypedPeriodResolver.Period.YESTERDAY, "2026-11-04T08:15:20+08:00"))
                .isInstanceOf(BusinessException.class);
    }

    @Test
    void allSharedGoldVectorsMatchIndependentJavaImplementation() throws Exception {
        assertThat(VECTORS_PATH).isRegularFile();
        JsonNode root = JSON.readTree(Files.readString(VECTORS_PATH));
        JsonNode vectors = root.get("vectors");
        assertThat(vectors.isArray()).isTrue();
        assertThat(vectors.size()).isGreaterThanOrEqualTo(40);

        Set<String> stage3Ids = new LinkedHashSet<>();
        for (JsonNode v : vectors) {
            String id = v.get("id").asString();
            if ("stage3_19".equals(v.get("category").asString())) {
                stage3Ids.add(id);
            }
            JsonNode expected = v.get("expected");
            TypedMentionVerifier.MentionResult mentions = TypedMentionVerifier.detect(v.get("question").asString());

            assertThat(mentions.metrics()).as("vector %s metrics", id)
                    .containsExactlyInAnyOrderElementsOf(stringList(expected.get("mentions_metrics")));
            assertThat(mentions.periods().stream().map(Enum::name).toList()).as("vector %s periods", id)
                    .containsExactlyInAnyOrderElementsOf(stringList(expected.get("mentions_periods")));
            assertThat(mentions.negatedPeriods().stream().map(Enum::name).toList()).as("vector %s negated", id)
                    .containsExactlyInAnyOrderElementsOf(stringList(expected.get("mentions_negated_periods")));

            JsonNode planNode = v.get("plan");
            if (planNode != null && !planNode.isNull()) {
                // typed_turn_plan_v3 契约严禁出现旧双字段、自定义日期字段、CUSTOM 枚举或 null negated_period。
                for (String forbidden : List.of("metric_op", "metric", "period_op", "period", "custom_start_date", "custom_end_date")) {
                    assertThat(planNode.has(forbidden)).as("vector %s forbids %s", id, forbidden).isFalse();
                }
                assertThat(nullableString(planNode.get("period_action"))).as("vector %s no CUSTOM period_action", id).isNotEqualTo("CUSTOM");
                assertThat(nullableString(planNode.get("negated_period"))).as("vector %s non-null negated_period", id).isNotNull();
            }
            var req = new TypedMentionVerifier.VerifyRequest(
                    v.get("action").asString(),
                    v.get("question").asString(),
                    v.get("anchor").asString(),
                    parsePlan(planNode),
                    v.get("review").isNull() ? null : v.get("review").get("verdict").asString(),
                    v.get("review").isNull() ? null : stringList(v.get("review").get("fields")),
                    parseSnapshot(v.get("inherited_snapshot")),
                    parseClarification(v.get("clarification")),
                    false
            );
            var actual = TypedMentionVerifier.verify(req);

            assertThat(actual.disposition().name()).as("vector %s disposition (reason=%s)", id, actual.reason())
                    .isEqualTo(expected.get("disposition").asString());
            if (expected.has("reason") && !expected.get("reason").isNull()) {
                assertThat(actual.reason()).as("vector %s reason", id).isEqualTo(expected.get("reason").asString());
            }
            assertThat(actual.resolvedMetric()).as("vector %s metric", id).isEqualTo(nullableString(expected.get("metric")));
            assertThat(actual.startTime()).as("vector %s start_time", id).isEqualTo(nullableString(expected.get("start_time")));
            assertThat(actual.endTime()).as("vector %s end_time", id).isEqualTo(nullableString(expected.get("end_time")));
            assertThat(actual.sourceExecutionId()).as("vector %s source_execution_id", id)
                    .isEqualTo(nullableString(expected.get("source_execution_id")));
            assertThat(actual.missingSlots()).as("vector %s missing_slots", id)
                    .containsExactlyElementsOf(stringList(expected.get("missing_slots")));
        }

        assertThat(stage3Ids).containsExactlyInAnyOrder(
                "A1", "A2", "A3", "A4",
                "B1", "B2", "B3",
                "C1", "C2", "C3",
                "D1", "D2", "D3",
                "E1", "E2", "E3",
                "F2", "F3", "F4"
        );
    }

    @Test
    void typedPlanV3RejectsCustomEnumNullNegatedAndWrongDayBeforeYesterdayMapping() {
        var customPlan = new TypedMentionVerifier.PlanInput(
                "SALES_QUERY", "NEW", "GROSS_SALES_AMOUNT",
                "CUSTOM", "NONE", List.of(), List.of(), "HIGH"
        );
        var customResult = TypedMentionVerifier.verify(new TypedMentionVerifier.VerifyRequest(
                "TURN", "昨天一共卖了多少钱？", "2026-11-04T08:15:20.123Z",
                customPlan, "SUPPORTED", List.of(), null, null, false
        ));
        assertThat(customResult.disposition()).isEqualTo(TypedMentionVerifier.Disposition.REJECT);
        assertThat(customResult.reason()).isEqualTo("INVALID_TYPED_PLAN");

        var nullNegatedPlan = new TypedMentionVerifier.PlanInput(
                "SALES_QUERY", "NEW", "GROSS_SALES_AMOUNT",
                "YESTERDAY", null, List.of(), List.of(), "HIGH"
        );
        var nullNegatedResult = TypedMentionVerifier.verify(new TypedMentionVerifier.VerifyRequest(
                "TURN", "昨天一共卖了多少钱？", "2026-11-04T08:15:20.123Z",
                nullNegatedPlan, "SUPPORTED", List.of(), null, null, false
        ));
        assertThat(nullNegatedResult.disposition()).isEqualTo(TypedMentionVerifier.Disposition.REJECT);
        assertThat(nullNegatedResult.reason()).isEqualTo("INVALID_TYPED_PLAN");

        // M1-02 A2#2 专项防线：“那前天呢？”绝不能被接受为 YESTERDAY。
        var wrongPeriodPlan = new TypedMentionVerifier.PlanInput(
                "SALES_QUERY", "FOLLOW_UP", "INHERIT",
                "YESTERDAY", "NONE", List.of(), List.of(), "HIGH"
        );
        var wrongPeriodResult = TypedMentionVerifier.verify(new TypedMentionVerifier.VerifyRequest(
                "TURN", "那前天呢？", "2026-11-04T08:15:20.123Z",
                wrongPeriodPlan, "SUPPORTED", List.of(),
                new TypedMentionVerifier.InheritedSnapshot("5076", List.of("GROSS_SALES_AMOUNT"), "2026-11-02T16:00:00.000Z", "2026-11-03T16:00:00.000Z"),
                null, false
        ));
        assertThat(wrongPeriodResult.disposition()).isEqualTo(TypedMentionVerifier.Disposition.REJECT);
        assertThat(wrongPeriodResult.reason()).isEqualTo("UNGROUNDED_OR_CONFLICTING_PERIOD_USE");
    }

    @Test
    void productionHotPathClassesDoNotReferenceM0OfflineComponents() throws Exception {
        Path contextDir = Path.of("src", "main", "java", "com", "shoppilot", "backend", "context");
        for (String prodFile : List.of("SalesTurnPlan.java", "ContextSalesPermit.java", "TurnContextService.java")) {
            String src = Files.readString(contextDir.resolve(prodFile));
            assertThat(src).doesNotContain("TypedPeriodResolver").doesNotContain("TypedMentionVerifier");
        }
    }

    private static TypedMentionVerifier.PlanInput parsePlan(JsonNode node) {
        if (node == null || node.isNull()) {
            return null;
        }
        return new TypedMentionVerifier.PlanInput(
                nullableString(node.get("intent")),
                nullableString(node.get("relation")),
                nullableString(node.get("metric_action")),
                nullableString(node.get("period_action")),
                nullableString(node.get("negated_period")),
                stringList(node.get("unsupported_conditions")),
                stringList(node.get("missing_slots")),
                nullableString(node.get("confidence"))
        );
    }

    private static TypedMentionVerifier.InheritedSnapshot parseSnapshot(JsonNode node) {
        if (node == null || node.isNull()) {
            return null;
        }
        return new TypedMentionVerifier.InheritedSnapshot(
                nullableString(node.get("execution_id")),
                stringList(node.get("metrics")),
                nullableString(node.get("start_time")),
                nullableString(node.get("end_time"))
        );
    }

    private static TypedMentionVerifier.ClarificationContext parseClarification(JsonNode node) {
        if (node == null || node.isNull()) {
            return null;
        }
        return new TypedMentionVerifier.ClarificationContext(
                stringList(node.get("missing_slots")),
                stringList(node.get("confirmed_metrics")),
                nullableString(node.get("confirmed_start_time")),
                nullableString(node.get("confirmed_end_time"))
        );
    }

    private static List<String> stringList(JsonNode arrayNode) {
        if (arrayNode == null || arrayNode.isNull() || !arrayNode.isArray()) {
            return List.of();
        }
        List<String> list = new ArrayList<>();
        for (JsonNode item : arrayNode) {
            list.add(item.asString());
        }
        return list;
    }

    private static String nullableString(JsonNode node) {
        return (node == null || node.isNull()) ? null : node.asString();
    }
}
