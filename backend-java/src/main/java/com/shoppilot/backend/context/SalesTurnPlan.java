package com.shoppilot.backend.context;

import com.shoppilot.backend.common.exception.BusinessException;
import com.shoppilot.backend.common.exception.ErrorCode;
import com.shoppilot.backend.dto.StatisticsQuery;
import com.shoppilot.backend.dto.TurnRequest;
import tools.jackson.databind.JsonNode;

import java.text.Normalizer;
import java.time.Clock;
import java.time.Instant;
import java.time.LocalDate;
import java.time.ZoneOffset;
import java.time.format.DateTimeFormatterBuilder;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.regex.Pattern;

/** Java 对 Stage 2 候选实施独立复核；未接地的表达没有派发计划。 */
public record SalesTurnPlan(String relation, Long source, long root, String metric,
                            StatisticsQuery query, String projectionDigest) {
    public static final String VERSION = "p11-sales-evidence-v1";
    public static final String GROSS = "GROSS_SALES_AMOUNT";
    public static final String COUNT = "PAID_ORDER_COUNT";
    private static final java.time.format.DateTimeFormatter TIME = new DateTimeFormatterBuilder().appendInstant(3).toFormatter();
    private static final String DAY = "昨天|昨日|前天|前日|上个月|上月|最近七天|最近7天|最近七个完整自然日";
    private static final String PAID_ORDER = "已?(?:支付|付款)(?:的)?订单";
    private static final String METRIC = "销售额|销售金额|" + PAID_ORDER + "数";
    private static final String QUERY_PREFIX = "(?:请|帮我|给我|统计|查询|查|看|一下)*";
    private static final Pattern FIRST = Pattern.compile(
            QUERY_PREFIX + "(" + DAY + ")(?:的)?(" + METRIC + ")(?:是?多少|有多少|呢|吗)?");
    private static final String TOTAL = "(?:一共|总共|共|合计)?";
    private static final String OWN_STORE = "(?:本店|自家店|(?:我们|咱们)的?店)";
    private static final Pattern FIRST_SPOKEN = Pattern.compile(QUERY_PREFIX + "(" + DAY + ")("
            + TOTAL + "(?:卖(?:出去)?|收)了?多少(?:钱|元)|" + OWN_STORE + TOTAL + "卖了?多少(?:钱|元)?"
            + "|(?:有)?多少(?:笔|个|单)?" + PAID_ORDER + ")");
    private static final Pattern FOLLOW_TIME = Pattern.compile("那(?:么)?(" + DAY + ")(?:呢|的呢|怎么样)?");
    private static final Pattern EDIT_TIME = Pattern.compile("(?:时间(?:改成|改为|换成)|还是)(?:查)?(" + DAY + ")(?:吧|呢)?");
    private static final Pattern REPLACE_TIME = Pattern.compile("不查(?:上周|昨天|前天|上个月),查(" + DAY + ")");
    private static final Pattern REPLACE_METRIC = Pattern.compile(
            "(?:不对,|那|改查|只查)(?:只查|(?:我)?(?:想|要)(?:查询|查|看|统计))?(" + METRIC + ")(?:呢|是多少)?");
    private static final Pattern REPEAT = Pattern.compile("按(?:刚才|同样)的(?:口径|范围|条件)(?:再|重新)查(?:一次|一下)");
    private static final Set<String> EVIDENCE_FIELDS = Set.of("version", "projection_digest", "relation",
            "source_execution_id", "metric", "start_time", "end_time", "time_zone");

    static SalesTurnPlan resolve(long execution, Instant anchor, String raw, TrustedHistory.Source history, String digest) {
        if (raw == null || raw.length() > 256) throw denied();
        String question = Normalizer.normalize(raw, Normalizer.Form.NFKC).strip()
                .replaceAll("\\s+", "").replaceFirst("[。.!?]+$", "");
        var first = FIRST.matcher(question);
        if (first.matches()) {
            return new SalesTurnPlan("INDEPENDENT", null, execution, metric(first.group(2)), dates(first.group(1), anchor), digest);
        }
        var spoken = FIRST_SPOKEN.matcher(question);
        if (spoken.matches()) {
            return new SalesTurnPlan("INDEPENDENT", null, execution, metric(spoken.group(2)), dates(spoken.group(1), anchor), digest);
        }
        if (history == null) throw denied();
        var previous = history.snapshot();
        String selected = history.approved().path("metrics").get(0).asString();
        StatisticsQuery query = interval(history.approved().path("interval"), anchor);
        var newer = FOLLOW_TIME.matcher(question);
        var edit = EDIT_TIME.matcher(question);
        var replacement = REPLACE_TIME.matcher(question);
        var switched = REPLACE_METRIC.matcher(question);
        if (newer.matches()) query = dates(newer.group(1), anchor);
        else if (edit.matches()) query = dates(edit.group(1), anchor);
        else if (replacement.matches()) query = dates(replacement.group(1), anchor);
        else if (switched.matches()) selected = metric(switched.group(1));
        else if (!REPEAT.matcher(question).matches()) throw denied();
        return new SalesTurnPlan("CONTINUE", previous.executionId(), previous.topicRootExecutionId(), selected, query, digest);
    }

    private static String metric(String text) { return text.contains("订单") ? COUNT : GROSS; }

    private static StatisticsQuery dates(String expression, Instant anchor) {
        var date = anchor.atZone(StatisticsQuery.BUSINESS_ZONE).toLocalDate();
        if (date.getYear() < 1992) throw denied();
        return switch (expression) {
            case "昨天", "昨日" -> range(date.minusDays(1), date);
            case "前天", "前日" -> range(date.minusDays(2), date.minusDays(1));
            case "上个月", "上月" -> range(date.withDayOfMonth(1).minusMonths(1), date.withDayOfMonth(1));
            default -> range(date.minusDays(7), date);
        };
    }

    private static StatisticsQuery range(LocalDate start, LocalDate end) {
        var zone = StatisticsQuery.BUSINESS_ZONE;
        return new StatisticsQuery(start.atStartOfDay(zone).toInstant(), end.atStartOfDay(zone).toInstant());
    }

    static StatisticsQuery interval(JsonNode node, Instant anchor) {
        String start = node.path("start_time").asString(), end = node.path("end_time").asString();
        String zone = node.path("time_zone").asString();
        try {
            var query = StatisticsQuery.parse(start, end, zone, Clock.fixed(anchor, ZoneOffset.UTC));
            if (!TIME.format(query.startTime()).equals(start) || !TIME.format(query.endTime()).equals(end)) throw denied();
            return query;
        } catch (BusinessException invalid) {
            throw denied();
        }
    }

    Map<String, Object> approved() {
        return Map.of("intent", "BUSINESS_ANALYTICS", "metrics", List.of(metric), "basis", "PAID_AT_GROSS",
                "constraints", List.of(), "interval", Map.of("start_time", start(), "end_time", end(), "time_zone", "Asia/Shanghai"));
    }

    byte[] dispatchDigest(String request, String callId) {
        return TurnRequest.digest(VERSION, request, callId, projectionDigest, relation,
                source == null ? null : source.toString(), Long.toString(root), metric, start(), end(), "Asia/Shanghai");
    }

    public static boolean evidenceShape(JsonNode value) {
        if (value == null || !value.isObject() || !value.propertyNames().equals(EVIDENCE_FIELDS)
                || EVIDENCE_FIELDS.stream().filter(name -> !name.equals("source_execution_id"))
                .anyMatch(name -> !value.path(name).isString())
                || !VERSION.equals(value.path("version").asString())) return false;
        var source = value.path("source_execution_id");
        String relation = value.path("relation").asString();
        if (!("INDEPENDENT".equals(relation) && source.isNull()
                || "CONTINUE".equals(relation) && source.isString() && source.asString().matches("[1-9][0-9]{0,18}"))) return false;
        if (!value.path("projection_digest").asString().matches("[a-f0-9]{64}")
                || !Set.of(GROSS, COUNT).contains(value.path("metric").asString())) return false;
        try {
            interval(value, Instant.EPOCH);
            return true;
        } catch (BusinessException invalid) {
            return false;
        }
    }

    public boolean matches(JsonNode value) {
        return evidenceShape(value) && relation.equals(value.path("relation").asString())
                && (source == null ? value.path("source_execution_id").isNull() : source.toString().equals(value.path("source_execution_id").asString()))
                && metric.equals(value.path("metric").asString()) && projectionDigest.equals(value.path("projection_digest").asString())
                && start().equals(value.path("start_time").asString()) && end().equals(value.path("end_time").asString());
    }

    private String start() { return TIME.format(query.startTime()); }
    private String end() { return TIME.format(query.endTime()); }
    private static BusinessException denied() { return new BusinessException(ErrorCode.EXECUTION_SCOPE_DENIED); }
}
