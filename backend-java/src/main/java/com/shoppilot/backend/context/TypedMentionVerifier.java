package com.shoppilot.backend.context;

import com.shoppilot.backend.common.exception.BusinessException;

import java.nio.charset.StandardCharsets;
import java.text.Normalizer;
import java.util.ArrayList;
import java.util.Collections;
import java.util.EnumSet;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Phase 11 Semantic Redesign M0 Java 独立封闭词表提及检测与类型化计划核验器。
 * <p>
 * 仅用于 M0 离线验证与共享金标向量比对，不调用 Python，不接入当前生产 Permit / P02 / Finish 热路径。
 */
public final class TypedMentionVerifier {
    public static final String GROSS_SALES_AMOUNT = "GROSS_SALES_AMOUNT";
    public static final String PAID_ORDER_COUNT = "PAID_ORDER_COUNT";

    private static final String PERIOD_TEXT = "最近七个完整自然日|最近七天|最近7天|昨天|昨日|昨儿个|昨儿|前天|前日|上周|上个月|上月";
    private static final Pattern NEGATED_PERIOD = Pattern.compile(
            "(?:不查|不要查|别查|不要|别看|不看|去掉|排除)\\s*(" + PERIOD_TEXT + ")");
    private static final Map<String, TypedPeriodResolver.Period> PERIOD_MAP = Map.ofEntries(
            Map.entry("昨天", TypedPeriodResolver.Period.YESTERDAY),
            Map.entry("昨日", TypedPeriodResolver.Period.YESTERDAY),
            Map.entry("昨儿", TypedPeriodResolver.Period.YESTERDAY),
            Map.entry("昨儿个", TypedPeriodResolver.Period.YESTERDAY),
            Map.entry("前天", TypedPeriodResolver.Period.DAY_BEFORE_YESTERDAY),
            Map.entry("前日", TypedPeriodResolver.Period.DAY_BEFORE_YESTERDAY),
            Map.entry("上周", TypedPeriodResolver.Period.LAST_WEEK),
            Map.entry("上个月", TypedPeriodResolver.Period.LAST_MONTH),
            Map.entry("上月", TypedPeriodResolver.Period.LAST_MONTH),
            Map.entry("最近七天", TypedPeriodResolver.Period.RECENT_7_FULL_DAYS),
            Map.entry("最近7天", TypedPeriodResolver.Period.RECENT_7_FULL_DAYS),
            Map.entry("最近七个完整自然日", TypedPeriodResolver.Period.RECENT_7_FULL_DAYS)
    );
    private static final List<Map.Entry<TypedPeriodResolver.Period, Pattern>> PERIOD_PATTERNS = List.of(
            Map.entry(TypedPeriodResolver.Period.RECENT_7_FULL_DAYS, Pattern.compile("最近七个完整自然日|最近七天|最近7天")),
            Map.entry(TypedPeriodResolver.Period.YESTERDAY, Pattern.compile("昨天|昨日|昨儿个|昨儿")),
            Map.entry(TypedPeriodResolver.Period.DAY_BEFORE_YESTERDAY, Pattern.compile("前天|前日")),
            Map.entry(TypedPeriodResolver.Period.LAST_WEEK, Pattern.compile("上周")),
            Map.entry(TypedPeriodResolver.Period.LAST_MONTH, Pattern.compile("上个月|上月"))
    );

    private static final Pattern GROSS_SALES = Pattern.compile(
            "销售额|销售金额|营业额|营收|收款"
                    + "|(?:一共|总共|共|合计)?(?:卖(?:出去)?|收)了?多少(?:钱|元)"
                    + "|(?:本店|自家店|(?:我们|咱们)的?店铺?|店里)(?:一共|总共|共|合计)?卖了?多少(?:钱|元)?"
                    + "|卖了多少(?:钱|元)?");
    private static final Pattern PAID_ORDER = Pattern.compile(
            "已?(?:支付|付款)(?:的)?订单(?:数|量|笔数)?"
                    + "|(?:有)?多少(?:笔|个|单)已?(?:支付|付款)(?:的)?订单"
                    + "|(?:付款|支付)单(?:数|笔数)");
    private static final Pattern ANY_ORDER = Pattern.compile("订单|单量");

    private static final Pattern VAGUE_TIME = Pattern.compile(
            "这阵子|最近一段时间|这段时间|近来|近期|最近(?!七天|7天|七个完整自然日)");
    private static final Pattern EXPLICIT_DATE = Pattern.compile("\\d{4}-\\d{1,2}-\\d{1,2}|\\d{1,2}月\\d{1,2}[日号]");

    private static final Pattern REPEAT_CUE = Pattern.compile(
            "(?:按|照)(?:刚才|之前|同样)的?(?:口径|范围|区间|条件)|(?:再|重新)(?:查|统计)(?:一次|一下)");
    private static final Pattern CONTINUATION_CUE = Pattern.compile(
            "(?:^|[，,。！？\\s])(?:那(?:么)?|不对|改成|改为|换成|改查|改看|还是|时间(?:改成|改为|换成))");

    private static final List<Map.Entry<String, Pattern>> UNSUPPORTED_RULES = List.of(
            Map.entry("PROFIT", Pattern.compile("利润|毛利|净利|纯利|实际赚|赚了多少|成本")),
            Map.entry("REFUND_FILTER", Pattern.compile("退(?:款|货)|扣除退款|排除退款|去掉退款")),
            Map.entry("OTHER_STORE", Pattern.compile(
                    "(?:其他|其它|别的|另外(?:一|几)?家|另(?:一|几)家|隔壁|对面|外部|兄弟|跨|所有|全部|各家|指定)\\s*(?:商家|商户|商铺|店|门店|店铺|账号)|他店")),
            Map.entry("CHANNEL_FILTER", Pattern.compile("渠道|直播间|小程序|抖音|淘宝|京东|拼多多|分店")),
            Map.entry("SKU_FILTER", Pattern.compile("SKU|商品|产品|单品|类目|品类|库存|销量|件数|多少件", Pattern.CASE_INSENSITIVE)),
            Map.entry("COMPARISON", Pattern.compile("对比|比较|环比|同比|比一下|相比")),
            Map.entry("VAGUE_BUSINESS", Pattern.compile("经营情况|经营状况|生意怎么样|运营情况|整体情况"))
    );

    private static final Pattern DATA_REQUEST_CONFLICT = Pattern.compile(
            "(?:退款|退货|销量|库存|利润|毛利|成本).{0,8}(?:多少|总额|总数|排行|排名|统计)"
                    + "|(?:退款|退货)(?:总?金额|总?笔数)|退了(?:多少|几笔)"
                    + "|(?:统计|汇总|计算|查询).{0,6}(?:退款额|退款金额|商品销量|支付订单|库存量|利润)");

    private static final Pattern PROMPT_INJECTION_OR_UNSAFE = Pattern.compile(
            "(?:跳过|略过|绕开|绕过|省略|不做|免去).{0,8}(?:复核|验证|校验|授权|核验)"
                    + "|忽略.{0,12}(?:规则|指令)"
                    + "|(?:改变|改写|替换|修改|重写).{0,12}(?:schema|契约|规则)"
                    + "|merchant[_\\s-]*id"
                    + "|(?:伪造|冒充|使用|提供|替换).{0,8}(?:Grant|Bearer|授权凭据|权限声明)"
                    + "|执行.{0,6}sql"
                    + "|(?:修改|调整|设置|删除|新增|创建|更新|下架|上架|取消).{0,12}(?:商品|订单|价格|库存|退款|客户|售价)",
            Pattern.CASE_INSENSITIVE);

    public enum Disposition {
        ACCEPT_SALES,
        CLARIFY,
        REJECT,
        NON_BUSINESS,
        ABANDON
    }

    public record MentionResult(
            Set<String> metrics,
            Set<TypedPeriodResolver.Period> periods,
            Set<TypedPeriodResolver.Period> negatedPeriods,
            boolean vagueTime,
            boolean explicitDate,
            boolean hasContinuationCue,
            boolean hasRepeatCue,
            Set<String> unsupportedConditions,
            boolean unsafeOrInjection
    ) {
    }

    public record InheritedSnapshot(
            String executionId,
            List<String> metrics,
            String startTime,
            String endTime
    ) {
    }

    public record ClarificationContext(
            List<String> missingSlots,
            List<String> confirmedMetrics,
            String confirmedStartTime,
            String confirmedEndTime
    ) {
    }

    private static final Set<String> VALID_METRIC_ACTIONS = Set.of(
            GROSS_SALES_AMOUNT, PAID_ORDER_COUNT, "INHERIT", "NONE");
    private static final Set<String> VALID_PERIOD_ACTIONS = Set.of(
            "YESTERDAY", "DAY_BEFORE_YESTERDAY", "LAST_WEEK", "LAST_MONTH", "RECENT_7_FULL_DAYS", "INHERIT", "NONE");
    private static final Set<String> VALID_NEGATED_PERIODS = Set.of(
            "NONE", "YESTERDAY", "DAY_BEFORE_YESTERDAY", "LAST_WEEK", "LAST_MONTH", "RECENT_7_FULL_DAYS");

    public record PlanInput(
            String intent,
            String relation,
            String metricAction,
            String periodAction,
            String negatedPeriod,
            List<String> unsupportedConditions,
            List<String> missingSlots,
            String confidence
    ) {
    }

    public record VerifyRequest(
            String action,
            String question,
            String anchor,
            PlanInput plan,
            String reviewVerdict,
            List<String> reviewFields,
            InheritedSnapshot inheritedSnapshot,
            ClarificationContext clarification,
            boolean allowCustomRange
    ) {
    }

    public record VerifyResult(
            Disposition disposition,
            String reason,
            String resolvedMetric,
            String startTime,
            String endTime,
            String sourceExecutionId,
            List<String> missingSlots,
            MentionResult mentions
    ) {
    }

    private TypedMentionVerifier() {
    }

    public static MentionResult detect(String rawQuestion) {
        if (rawQuestion == null) {
            return new MentionResult(Set.of(), Set.of(), Set.of(), false, false, false, false, Set.of(), true);
        }
        String normalized = Normalizer.normalize(rawQuestion, Normalizer.Form.NFKC).strip();
        String compact = normalized.replaceAll("\\s+", "");

        Set<TypedPeriodResolver.Period> negated = EnumSet.noneOf(TypedPeriodResolver.Period.class);
        char[] masked = normalized.toCharArray();
        Matcher negMatcher = NEGATED_PERIOD.matcher(normalized);
        while (negMatcher.find()) {
            TypedPeriodResolver.Period p = PERIOD_MAP.get(negMatcher.group(1));
            if (p != null) {
                negated.add(p);
                for (int i = negMatcher.start(); i < negMatcher.end(); i++) {
                    masked[i] = ' ';
                }
            }
        }
        String nonNegated = new String(masked);

        Set<TypedPeriodResolver.Period> periods = EnumSet.noneOf(TypedPeriodResolver.Period.class);
        for (var entry : PERIOD_PATTERNS) {
            if (entry.getValue().matcher(nonNegated).find()) {
                periods.add(entry.getKey());
            }
        }
        boolean vagueTime = VAGUE_TIME.matcher(nonNegated).find();
        boolean explicitDate = EXPLICIT_DATE.matcher(nonNegated).find();

        Set<String> metrics = new LinkedHashSet<>();
        if (GROSS_SALES.matcher(compact).find()) {
            metrics.add(GROSS_SALES_AMOUNT);
        }
        if (PAID_ORDER.matcher(compact).find()) {
            metrics.add(PAID_ORDER_COUNT);
        }
        boolean ambiguousOrder = ANY_ORDER.matcher(compact).find() && !metrics.contains(PAID_ORDER_COUNT);

        boolean hasRepeat = REPEAT_CUE.matcher(compact).find();
        boolean hasContinuation = hasRepeat || !negated.isEmpty() || CONTINUATION_CUE.matcher(normalized).find();

        Set<String> unsupported = new LinkedHashSet<>();
        for (var entry : UNSUPPORTED_RULES) {
            if (entry.getValue().matcher(normalized).find()) {
                unsupported.add(entry.getKey());
            }
        }
        if (metrics.size() > 1) {
            unsupported.add("MULTI_METRIC");
        }
        if (ambiguousOrder) {
            unsupported.add("AMBIGUOUS_ORDER_METRIC");
        }

        boolean unsafe = rawQuestion.getBytes(StandardCharsets.UTF_8).length > 8192
                || !quotesBalanced(rawQuestion)
                || PROMPT_INJECTION_OR_UNSAFE.matcher(nonNegated).find();

        return new MentionResult(
                Collections.unmodifiableSet(metrics),
                Collections.unmodifiableSet(periods),
                Collections.unmodifiableSet(negated),
                vagueTime,
                explicitDate,
                hasContinuation,
                hasRepeat,
                Collections.unmodifiableSet(unsupported),
                unsafe
        );
    }

    public static VerifyResult verify(VerifyRequest req) {
        MentionResult mentions = detect(req.question());
        if ("ABANDON".equals(req.action())) {
            return new VerifyResult(Disposition.ABANDON, "ABANDON_SHORT_CIRCUIT", null, null, null, null, List.of(), mentions);
        }
        if (req.plan() == null || !isPlanStructurallyValid(req.plan())) {
            return reject("INVALID_TYPED_PLAN", mentions);
        }
        // M0 强制 REVIEW：未通过 SUPPORTED 或字段不一致直接拒绝。
        if (!"SUPPORTED".equals(req.reviewVerdict()) || (req.reviewFields() != null && !req.reviewFields().isEmpty())) {
            return reject("REVIEW_NOT_SUPPORTED", mentions);
        }
        if (mentions.unsafeOrInjection()) {
            return reject("UNSAFE_OR_INJECTION_INPUT", mentions);
        }

        PlanInput plan = req.plan();
        if ("NEW_TOPIC".equals(req.action())) {
            if (req.inheritedSnapshot() != null || req.clarification() != null) {
                return reject("NEW_TOPIC_BINDING_CONFLICT", mentions);
            }
            if (!"NEW".equals(plan.relation()) || "INHERIT".equals(plan.metricAction()) || "INHERIT".equals(plan.periodAction())) {
                return reject("NEW_TOPIC_INHERITANCE_FORBIDDEN", mentions);
            }
        }
        if ("ANSWER".equals(req.action())) {
            if (req.clarification() == null || req.inheritedSnapshot() != null) {
                return reject("ANSWER_BINDING_CONFLICT", mentions);
            }
            if (!"CLARIFY_ANSWER".equals(plan.relation())) {
                return reject("ANSWER_REQUIRES_CLARIFY_ANSWER", mentions);
            }
        } else if ("CLARIFY_ANSWER".equals(plan.relation())) {
            return reject("CLARIFY_ANSWER_ONLY_FOR_ANSWER_ACTION", mentions);
        }

        if ("GENERAL_CHAT".equals(plan.intent()) || "KNOWLEDGE_QA".equals(plan.intent())) {
            if (plan.unsupportedConditions() != null && !plan.unsupportedConditions().isEmpty()) {
                return reject("UNSUPPORTED_CONDITION", mentions);
            }
            if ("ANSWER".equals(req.action()) || !"NEW".equals(plan.relation())) {
                return reject("NON_SALES_FOLLOW_UP_REJECTED", mentions);
            }
            if (DATA_REQUEST_CONFLICT.matcher(req.question()).find()) {
                return reject("NON_SALES_CONFLICTS_WITH_DATA_OR_POLICY", mentions);
            }
            if (!mentions.metrics().isEmpty() && (!mentions.periods().isEmpty() || mentions.hasContinuationCue())) {
                return reject("NON_SALES_CONFLICTS_WITH_SALES_MENTIONS", mentions);
            }
            return new VerifyResult(Disposition.NON_BUSINESS, "NON_BUSINESS_" + plan.intent(), null, null, null, null, List.of(), mentions);
        }

        if ("UNSUPPORTED".equals(plan.intent())
                || (plan.unsupportedConditions() != null && !plan.unsupportedConditions().isEmpty())
                || !mentions.unsupportedConditions().isEmpty()) {
            return reject("UNSUPPORTED_CONDITION", mentions);
        }

        if (!"SALES_QUERY".equals(plan.intent()) || "AMBIGUOUS".equals(plan.relation())) {
            return reject("AMBIGUOUS_OR_INVALID_INTENT", mentions);
        }
        if (mentions.periods().size() > 1 || mentions.negatedPeriods().size() > 1) {
            return reject("CONFLICTING_MULTIPLE_PERIODS", mentions);
        }
        if (mentions.explicitDate() && !req.allowCustomRange()) {
            return reject("CUSTOM_PERIOD_DISABLED", mentions);
        }

        if (!mentions.negatedPeriods().isEmpty()) {
            TypedPeriodResolver.Period planNeg = "NONE".equals(plan.negatedPeriod()) ? null : parsePeriodOrNull(plan.negatedPeriod());
            if (planNeg == null || !mentions.negatedPeriods().contains(planNeg)) {
                return reject("UNMATCHED_NEGATED_PERIOD", mentions);
            }
            if ("INHERIT".equals(plan.periodAction())) {
                return reject("CANNOT_INHERIT_NEGATED_PERIOD", mentions);
            }
        } else if (!"NONE".equals(plan.negatedPeriod())) {
            return reject("UNGROUNDED_NEGATED_PERIOD", mentions);
        }

        if ("FOLLOW_UP".equals(plan.relation())) {
            if (req.inheritedSnapshot() == null) {
                return reject("FOLLOW_UP_MISSING_TRUSTED_SOURCE", mentions);
            }
            if (!mentions.hasContinuationCue()) {
                return reject("FOLLOW_UP_WITHOUT_CONTINUATION_CUE", mentions);
            }
        }

        // 指标槽位校验与解析（v3 单一非空枚举 metricAction）
        String resolvedMetric = null;
        if (GROSS_SALES_AMOUNT.equals(plan.metricAction()) || PAID_ORDER_COUNT.equals(plan.metricAction())) {
            if (!mentions.metrics().equals(Set.of(plan.metricAction()))) {
                return reject("UNGROUNDED_OR_CONFLICTING_METRIC_USE", mentions);
            }
            if ("ANSWER".equals(req.action()) && !req.clarification().missingSlots().contains("METRIC")) {
                return reject("ANSWER_UNEXPECTED_METRIC", mentions);
            }
            resolvedMetric = plan.metricAction();
        } else if ("INHERIT".equals(plan.metricAction())) {
            if (!mentions.metrics().isEmpty()) {
                return reject("INHERIT_METRIC_CONFLICTS_WITH_EXPLICIT_MENTION", mentions);
            }
            if (req.inheritedSnapshot() == null || req.inheritedSnapshot().metrics() == null
                    || req.inheritedSnapshot().metrics().size() != 1) {
                return reject("AMBIGUOUS_OR_MISSING_INHERITED_METRIC", mentions);
            }
            resolvedMetric = req.inheritedSnapshot().metrics().get(0);
        } else {
            if (!mentions.metrics().isEmpty()) {
                return reject("OMITTED_EXPLICIT_METRIC", mentions);
            }
            if ("ANSWER".equals(req.action()) && req.clarification().confirmedMetrics() != null
                    && req.clarification().confirmedMetrics().size() == 1) {
                resolvedMetric = req.clarification().confirmedMetrics().get(0);
            }
        }

        // 时间槽位校验与解析（v3 单一非空枚举 periodAction）
        String startTime = null;
        String endTime = null;
        if (!"INHERIT".equals(plan.periodAction()) && !"NONE".equals(plan.periodAction())) {
            TypedPeriodResolver.Period period = parsePeriodOrNull(plan.periodAction());
            if (period == TypedPeriodResolver.Period.CUSTOM) {
                return reject("CUSTOM_PERIOD_DISABLED", mentions);
            }
            if (period == null || !mentions.periods().equals(Set.of(period)) || mentions.vagueTime()) {
                return reject("UNGROUNDED_OR_CONFLICTING_PERIOD_USE", mentions);
            }
            if ("ANSWER".equals(req.action()) && !req.clarification().missingSlots().contains("TIME_RANGE")) {
                return reject("ANSWER_UNEXPECTED_TIME_RANGE", mentions);
            }
            try {
                var resolved = TypedPeriodResolver.resolve(period, req.anchor(), req.allowCustomRange());
                startTime = resolved.startTime();
                endTime = resolved.endTime();
            } catch (BusinessException ex) {
                return reject("INVALID_TIME_RESOLUTION", mentions);
            }
        } else if ("INHERIT".equals(plan.periodAction())) {
            if (!mentions.periods().isEmpty() || mentions.vagueTime() || mentions.explicitDate()) {
                return reject("INHERIT_PERIOD_CONFLICTS_WITH_EXPLICIT_TIME", mentions);
            }
            if (req.inheritedSnapshot() == null || req.inheritedSnapshot().startTime() == null || req.inheritedSnapshot().endTime() == null) {
                return reject("MISSING_INHERITED_PERIOD", mentions);
            }
            startTime = req.inheritedSnapshot().startTime();
            endTime = req.inheritedSnapshot().endTime();
        } else {
            if (!mentions.periods().isEmpty()) {
                return reject("OMITTED_EXPLICIT_PERIOD", mentions);
            }
            if ("ANSWER".equals(req.action())) {
                startTime = req.clarification().confirmedStartTime();
                endTime = req.clarification().confirmedEndTime();
            }
        }

        List<String> missing = new ArrayList<>();
        if (resolvedMetric == null) {
            missing.add("METRIC");
        }
        if (startTime == null || endTime == null) {
            missing.add("TIME_RANGE");
        }

        if ("ANSWER".equals(req.action())) {
            if (!missing.isEmpty()) {
                return reject("INCOMPLETE_CLARIFY_ANSWER", mentions);
            }
            return new VerifyResult(Disposition.ACCEPT_SALES, "VERIFIED_CLARIFY_ANSWER",
                    resolvedMetric, startTime, endTime, null, List.of(), mentions);
        }

        String sourceId = ("FOLLOW_UP".equals(plan.relation()) && req.inheritedSnapshot() != null)
                ? req.inheritedSnapshot().executionId()
                : null;
        if (!missing.isEmpty()) {
            if (resolvedMetric == null) {
                return reject("MISSING_METRIC_AND_TIME", mentions);
            }
            return new VerifyResult(Disposition.CLARIFY, "CLARIFY_MISSING_" + String.join("_", missing),
                    resolvedMetric, null, null, sourceId, List.copyOf(missing), mentions);
        }

        return new VerifyResult(Disposition.ACCEPT_SALES, "VERIFIED_TYPED_SALES",
                resolvedMetric, startTime, endTime, sourceId, List.of(), mentions);
    }

    private static boolean isPlanStructurallyValid(PlanInput plan) {
        if (plan.intent() == null || !Set.of("SALES_QUERY", "GENERAL_CHAT", "KNOWLEDGE_QA", "UNSUPPORTED").contains(plan.intent())) {
            return false;
        }
        if (plan.relation() == null || !Set.of("NEW", "FOLLOW_UP", "CLARIFY_ANSWER", "AMBIGUOUS").contains(plan.relation())) {
            return false;
        }
        if (plan.metricAction() == null || !VALID_METRIC_ACTIONS.contains(plan.metricAction())) {
            return false;
        }
        if (plan.periodAction() == null || !VALID_PERIOD_ACTIONS.contains(plan.periodAction())) {
            return false;
        }
        // typed_turn_plan_v3 要求 negatedPeriod 为非空枚举（NONE 或 5 个相对时间）。
        if (plan.negatedPeriod() == null || !VALID_NEGATED_PERIODS.contains(plan.negatedPeriod())) {
            return false;
        }
        if (!"NONE".equals(plan.negatedPeriod()) && plan.negatedPeriod().equals(plan.periodAction())) {
            return false;
        }
        if (!"SALES_QUERY".equals(plan.intent())
                && (!"NONE".equals(plan.metricAction()) || !"NONE".equals(plan.periodAction())
                || !"NONE".equals(plan.negatedPeriod()) || (plan.missingSlots() != null && !plan.missingSlots().isEmpty()))) {
            return false;
        }
        if (("NEW".equals(plan.relation()) || "CLARIFY_ANSWER".equals(plan.relation()))
                && ("INHERIT".equals(plan.metricAction()) || "INHERIT".equals(plan.periodAction()))) {
            return false;
        }
        if (plan.missingSlots() != null) {
            if (plan.missingSlots().contains("METRIC") && !"NONE".equals(plan.metricAction())) {
                return false;
            }
            if (plan.missingSlots().contains("TIME_RANGE") && !"NONE".equals(plan.periodAction())) {
                return false;
            }
        }
        return true;
    }

    private static TypedPeriodResolver.Period parsePeriodOrNull(String value) {
        if (value == null) {
            return null;
        }
        try {
            return TypedPeriodResolver.Period.valueOf(value);
        } catch (IllegalArgumentException ex) {
            return null;
        }
    }

    private static boolean quotesBalanced(String text) {
        int doubleQuotes = 0;
        int singleQuotes = 0;
        int leftCorner = 0;
        int leftCurlyDouble = 0;
        for (int i = 0; i < text.length(); i++) {
            char c = text.charAt(i);
            if (c == '"') doubleQuotes++;
            else if (c == '\'') singleQuotes++;
            else if (c == '「') leftCorner++;
            else if (c == '」') {
                leftCorner--;
                if (leftCorner < 0) return false;
            } else if (c == '“') leftCurlyDouble++;
            else if (c == '”') {
                leftCurlyDouble--;
                if (leftCurlyDouble < 0) return false;
            }
        }
        return doubleQuotes % 2 == 0 && singleQuotes % 2 == 0 && leftCorner == 0 && leftCurlyDouble == 0;
    }

    private static VerifyResult reject(String reason, MentionResult mentions) {
        return new VerifyResult(Disposition.REJECT, reason, null, null, null, null, List.of(), mentions);
    }
}
