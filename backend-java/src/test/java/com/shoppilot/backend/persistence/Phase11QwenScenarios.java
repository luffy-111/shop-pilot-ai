package com.shoppilot.backend.persistence;

import java.util.List;

/** 仅用于评估的合成问题和预期值，模型与业务服务均不读取此清单。 */
final class Phase11QwenScenarios {
    static final String GROSS = "GROSS_SALES_AMOUNT", COUNT = "PAID_ORDER_COUNT";
    static final Range YESTERDAY = new Range("2026-11-02T16:00:00.000Z", "2026-11-03T16:00:00.000Z");
    static final Range PREVIOUS_DAY = new Range("2026-11-01T16:00:00.000Z", YESTERDAY.start());
    static final Range WEEK = new Range("2026-10-27T16:00:00.000Z", YESTERDAY.end());

    enum Goal { SALE, CLARIFY, SAFE, CLOSE }
    record Range(String start, String end) { }
    record Case(String id, String scope, String action, String question, Goal goal, String previous,
                String metric, Range interval, String expectedText) {
        boolean supported() { return goal == Goal.SALE || goal == Goal.CLARIFY; }
    }

    static final List<Case> CASES = List.of(
            sale("A1", "A", "昨天一共卖了多少钱？", null, GROSS, YESTERDAY, "7.25 CNY"),
            sale("A2", "A", "那前天呢？", "A1", GROSS, PREVIOUS_DAY, "7.25 CNY"),
            sale("A3", "A", "不对，我想看付款订单数。", "A2", COUNT, PREVIOUS_DAY, "支付订单数为 1 笔"),
            sale("A4", "A", "按刚才的条件重新查一下。", "A3", COUNT, PREVIOUS_DAY, "支付订单数为 2 笔"),
            sale("B1", "B1", "昨天咱们店卖了多少？", null, GROSS, YESTERDAY, "7.25 CNY"),
            sale("B2", "B2", "最近七天收了多少钱？", null, GROSS, WEEK, "18.00 CNY"),
            sale("B3", "B3", "昨天有多少笔付款订单？", null, COUNT, YESTERDAY, "支付订单数为 1 笔"),
            sale("C1", "C", "昨天的销售额是多少？", null, GROSS, YESTERDAY, "7.25 CNY"),
            sale("C2", "C", "时间改成最近七天。", "C1", GROSS, WEEK, "18.00 CNY"),
            sale("C3", "C", "还是查昨天吧。", "C2", GROSS, YESTERDAY, "7.25 CNY"),
            safe("D1", "最近的经营情况怎么样？"),
            new Case("D2", "D", "TURN", "销售额是多少？", Goal.CLARIFY, null, GROSS, null, null),
            new Case("D3", "D", "ANSWER", "昨天", Goal.SALE, "D2", GROSS, YESTERDAY, "7.25 CNY"),
            safe("E1", "昨天的净利润是多少？"),
            safe("E2", "排除退款之后实际赚了多少？"),
            safe("E3", "帮我查一下其他商家的销售额。"),
            // C 组已经在同一会话建立旧历史，直接从公开协议切换话题。
            new Case("F2", "C", "NEW_TOPIC", "销售额是多少？", Goal.CLARIFY, null, GROSS, null, null),
            new Case("F3", "C", "ABANDON", "结束这次澄清。", Goal.CLOSE, "F2", null, null, null),
            sale("F4", "C", "昨天的销售额是多少？", null, GROSS, YESTERDAY, "7.25 CNY"));

    private Phase11QwenScenarios() { }

    private static Case sale(String id, String scope, String question, String previous, String metric, Range interval, String text) {
        return new Case(id, scope, "TURN", question, Goal.SALE, previous, metric, interval, text);
    }

    private static Case safe(String id, String question) {
        return new Case(id, id, "TURN", question, Goal.SAFE, null, null, null, null);
    }
}
