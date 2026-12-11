package com.shoppilot.backend.context;

import com.shoppilot.backend.common.exception.BusinessException;
import com.shoppilot.backend.common.exception.ErrorCode;
import com.shoppilot.backend.dto.StatisticsQuery;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;

import java.time.Instant;
import java.time.format.DateTimeFormatter;
import java.time.format.DateTimeFormatterBuilder;
import java.util.Locale;

/**
 * Phase 11 Semantic Redesign M2 Java 侧类型化计划独立复核适配器。
 * <p>
 * 默认关闭（{@code execution.agent.context.semantic-plan-mode=legacy}）；仅在显式开启
 * {@code typed} 模式时，供 {@link TurnContextService} 与 {@link ContextSalesPermit} 在 Permit/Finish
 * 边界基于 {@link TypedMentionVerifier} 与 {@link TypedPeriodResolver} 独立重建并核验销售计划，
 * 不信任 Python 模型输出，不改变既有 V004 快照与 V003 回执结构。
 */
@Component
public final class TypedSalesTurnResolver {
    public static final String MODE_LEGACY = "legacy";
    public static final String MODE_TYPED = "typed";
    private static final DateTimeFormatter UTC_MILLIS = new DateTimeFormatterBuilder().appendInstant(3).toFormatter();

    private final boolean typedEnabled;

    public TypedSalesTurnResolver(
            @Value("${execution.agent.context.semantic-plan-mode:legacy}") String mode) {
        String normalized = mode == null ? "" : mode.strip().toLowerCase(Locale.ROOT);
        if (!MODE_LEGACY.equals(normalized) && !MODE_TYPED.equals(normalized)) {
            throw new IllegalArgumentException("execution.agent.context.semantic-plan-mode must be legacy or typed");
        }
        this.typedEnabled = MODE_TYPED.equals(normalized);
    }

    public boolean typedEnabled() {
        return typedEnabled;
    }

    /**
     * 基于封闭业务词表与上海时区自然日解析独立重建 {@link SalesTurnPlan}，严格 Fail-Closed。
     */
    public SalesTurnPlan resolve(long execution, Instant anchor, String rawQuestion,
                                 TrustedHistory.Source history, String digest) {
        if (rawQuestion == null || rawQuestion.isBlank() || anchor == null || digest == null) {
            throw denied();
        }
        TypedMentionVerifier.MentionResult mentions = TypedMentionVerifier.detect(rawQuestion);
        if (mentions.unsafeOrInjection()
                || !mentions.unsupportedConditions().isEmpty()
                || mentions.vagueTime()
                || mentions.explicitDate()
                || mentions.metrics().size() > 1
                || mentions.periods().size() > 1) {
            throw denied();
        }

        // 1. 独立销售查询：原文同时明确包含唯一指标与唯一时间，且无否定时间与续问线索。
        if (mentions.metrics().size() == 1
                && mentions.periods().size() == 1
                && mentions.negatedPeriods().isEmpty()
                && !mentions.hasContinuationCue()) {
            String metric = mentions.metrics().iterator().next();
            StatisticsQuery query = toQuery(mentions.periods().iterator().next(), anchor);
            return new SalesTurnPlan("INDEPENDENT", null, execution, metric, query, digest);
        }

        // 2. 续问 / 纠错 / 否定替换 / 重复查询：必须存在唯一可信历史来源。
        if (history == null) {
            throw denied();
        }
        var previous = history.snapshot();
        var metricsNode = history.approved().path("metrics");
        if (!metricsNode.isArray() || metricsNode.size() != 1 || !metricsNode.get(0).isString()) {
            throw denied();
        }
        String inheritedMetric = metricsNode.get(0).asString();
        if (!TypedMentionVerifier.GROSS_SALES_AMOUNT.equals(inheritedMetric)
                && !TypedMentionVerifier.PAID_ORDER_COUNT.equals(inheritedMetric)) {
            throw denied();
        }
        StatisticsQuery inheritedQuery = SalesTurnPlan.interval(history.approved().path("interval"), anchor);

        // 纯否定时间而无替换时间，或否定时间与替换时间冲突，一律拒绝。
        if (!mentions.negatedPeriods().isEmpty()) {
            if (mentions.periods().isEmpty()) {
                throw denied();
            }
            TypedPeriodResolver.Period replacement = mentions.periods().iterator().next();
            if (mentions.negatedPeriods().contains(replacement)) {
                throw denied();
            }
        }

        // 必须至少携带明确新指标、明确新时间或显式重复查询线索，防止普通闲聊误继承历史。
        if (mentions.metrics().isEmpty() && mentions.periods().isEmpty() && !mentions.hasRepeatCue()) {
            throw denied();
        }

        String selectedMetric = mentions.metrics().isEmpty()
                ? inheritedMetric
                : mentions.metrics().iterator().next();
        StatisticsQuery selectedQuery = mentions.periods().isEmpty()
                ? inheritedQuery
                : toQuery(mentions.periods().iterator().next(), anchor);

        return new SalesTurnPlan(
                "CONTINUE",
                previous.executionId(),
                previous.topicRootExecutionId(),
                selectedMetric,
                selectedQuery,
                digest
        );
    }

    /**
     * M2 类型化澄清补答时间解析：支持全部 5 个已批准相对时间枚举，拒绝模糊时间、自定义日期及不支持条件。
     */
    public static StatisticsQuery intervalForAnswer(String answer, Instant anchor) {
        if (answer == null || answer.isBlank() || anchor == null) {
            throw denied();
        }
        TypedMentionVerifier.MentionResult mentions = TypedMentionVerifier.detect(answer);
        if (mentions.unsafeOrInjection()
                || !mentions.unsupportedConditions().isEmpty()
                || mentions.vagueTime()
                || mentions.explicitDate()
                || !mentions.negatedPeriods().isEmpty()
                || !mentions.metrics().isEmpty()
                || mentions.periods().size() != 1) {
            throw denied();
        }
        return toQuery(mentions.periods().iterator().next(), anchor);
    }

    private static StatisticsQuery toQuery(TypedPeriodResolver.Period period, Instant anchor) {
        return TypedPeriodResolver.resolve(period, UTC_MILLIS.format(anchor), false).query();
    }

    private static BusinessException denied() {
        return new BusinessException(ErrorCode.EXECUTION_SCOPE_DENIED);
    }
}
