package com.shoppilot.backend.service;

import com.shoppilot.backend.common.exception.ErrorCode;

import java.text.Normalizer;
import java.util.Locale;
import java.util.Set;
import java.util.regex.Pattern;

/**
 * 简单对话快速路径与友好能力限制的 Java 侧独立复核白名单。
 * 与 Python fast_path.py 保持封闭契约一致，拒绝未核验的自由文本穿透到数据库或前端。
 */
public final class SimpleDialogFastPath {
    public static final String SUPPORTED_CAPABILITIES_SUMMARY =
            "查询店铺商品列表与商品详情、订单列表与订单详情、指定时间区间的销售额与已支付订单数，以及以「知识库：」开头的门店知识问答";
    public static final String UNSUPPORTED_CAPABILITIES_SUMMARY =
            "库存统计、利润与成本分析以及写操作暂不支持在助手中直接执行";

    public static final String SAFE_GREETING = AgentResultEvidenceVerifier.SAFE_GREETING;
    public static final String SAFE_CAPABILITY =
            "你好，我是 ShopPilot AI 经营助手。目前支持" + SUPPORTED_CAPABILITIES_SUMMARY + "。"
            + UNSUPPORTED_CAPABILITIES_SUMMARY + "。";
    public static final String SAFE_THANKS =
            "不客气，如有商品、订单、销售额统计或门店知识问答需求，欢迎随时告诉我。";

    public static final String CAPABILITY_DEFAULT_MESSAGE =
            "当前智能助手暂不支持该请求，目前支持" + SUPPORTED_CAPABILITIES_SUMMARY + "。";
    public static final String CAPABILITY_PRODUCT_MESSAGE =
            "当前智能助手暂不支持商品新增、修改或删除等写操作，目前仅支持查询商品列表与商品详情。";
    public static final String CAPABILITY_ORDER_MESSAGE =
            "当前智能助手暂不支持创建、修改、发货或退款等订单写操作，目前仅支持查询订单列表、订单详情与销售统计。";
    public static final String CAPABILITY_INVENTORY_MESSAGE =
            "当前智能助手暂不支持库存查询，商品库存能力尚未开放。";
    public static final String CAPABILITY_ANALYTICS_MESSAGE =
            "当前智能助手暂不支持利润、成本或退款明细分析，目前支持商品查询、订单查询与指定时间区间的销售额及已支付订单数统计。";
    public static final String CAPABILITY_COMPLEX_MESSAGE =
            "当前智能助手暂无法准确执行该复杂查询，请尝试简化为商品查询、订单查询、指定时间区间的销售额统计，或以「知识库：」开头查询门店文档。";
    public static final String MISSING_BUSINESS_PARAM_MESSAGE =
            "缺少必要的查询条件（如商品编号/SKU、订单编号/订单号或明确时间区间），请补充后重试。";

    private static final Set<String> ALLOWED_CAPABILITY_MESSAGES = Set.of(
            CAPABILITY_DEFAULT_MESSAGE,
            CAPABILITY_PRODUCT_MESSAGE,
            CAPABILITY_ORDER_MESSAGE,
            CAPABILITY_INVENTORY_MESSAGE,
            CAPABILITY_ANALYTICS_MESSAGE,
            CAPABILITY_COMPLEX_MESSAGE
    );

    private static final Set<String> ALLOWED_MISSING_PARAM_MESSAGES = Set.of(
            MISSING_BUSINESS_PARAM_MESSAGE
    );

    private static final int MAX_FAST_PATH_CHARS = 32;
    private static final String EDGE_PUNCT = " \t\r\n，。！？、：；,.!?:;~～\"'“”‘’()（）";
    private static final Pattern MULTI_SPACE = Pattern.compile("\\s+");
    private static final Pattern BUSINESS_OR_TIME_GUARD = Pattern.compile(
            "[0-9]|知识库|销售|营业|营收|卖[了出多少]|订单|商品|产品|sku|货品|上架|下架|库存|缺货|备货|预警"
            + "|退款|退货|利润|毛利|成本|客单|转化|净销售|文档|规则|政策|手册"
            + "|今天|今日|昨天|昨日|昨儿|前天|前日|本周|上周|本月|上月|上个月|这个月|最近|近[七半]"
            + "|查询|统计|分析|核对|帮我|给我|查一下|查查|查下|看看|看下|多少|几笔|几单|排行|排名|同比|环比|对比",
            Pattern.CASE_INSENSITIVE
    );

    private static final Set<String> GREETING_EXACT = Set.of(
            "你好", "您好", "你好呀", "您好呀", "你好啊", "您好啊",
            "嗨", "哈喽", "哈啰", "早", "早安", "早上好", "上午好", "中午好", "下午好", "晚上好",
            "hi", "hello", "hey", "hello there", "hi there"
    );
    private static final Set<String> CAPABILITY_EXACT = Set.of(
            "你是谁", "你是什么", "你是哪位", "请问你是谁", "介绍一下你自己", "自我介绍",
            "你能做什么", "你可以做什么", "你会做什么", "你能干什么", "你能干嘛",
            "你能帮我做什么", "你可以帮我做什么", "你有什么功能", "有哪些功能",
            "你支持什么", "你支持哪些功能", "支持哪些功能", "怎么使用", "怎么用", "帮助", "help"
    );
    private static final Set<String> THANKS_EXACT = Set.of(
            "谢谢", "谢谢你", "谢谢您", "多谢", "感谢", "非常感谢", "太感谢了", "辛苦了",
            "thanks", "thank you", "thx", "ty"
    );

    public enum Kind {
        GREETING(SAFE_GREETING),
        CAPABILITY(SAFE_CAPABILITY),
        THANKS(SAFE_THANKS);

        private final String reply;

        Kind(String reply) {
            this.reply = reply;
        }

        public String reply() {
            return reply;
        }

        public static Kind fromWire(String wire) {
            if (wire == null) return null;
            return switch (wire) {
                case "GREETING" -> GREETING;
                case "CAPABILITY" -> CAPABILITY;
                case "THANKS" -> THANKS;
                default -> null;
            };
        }
    }

    private SimpleDialogFastPath() { }

    /** 仅对独立简单对话返回确定类别；任何含业务/时间/数字词或控制/零宽字符的请求均返回 null。 */
    public static Kind match(String question) {
        if (question == null || containsForbiddenChars(question)) return null;
        String raw = Normalizer.normalize(question, Normalizer.Form.NFKC).strip();
        if (raw.isEmpty() || raw.length() > MAX_FAST_PATH_CHARS) return null;
        if (raw.startsWith("知识库:")) return null;
        String normalized = normalize(raw);
        if (normalized.isEmpty() || BUSINESS_OR_TIME_GUARD.matcher(normalized).find()) return null;
        String compact = normalized.replace(" ", "");
        if (GREETING_EXACT.contains(normalized) || GREETING_EXACT.contains(compact)) return Kind.GREETING;
        if (CAPABILITY_EXACT.contains(normalized) || CAPABILITY_EXACT.contains(compact)) return Kind.CAPABILITY;
        if (THANKS_EXACT.contains(normalized) || THANKS_EXACT.contains(compact)) return Kind.THANKS;
        return null;
    }

    private static boolean containsForbiddenChars(String text) {
        for (int i = 0; i < text.length(); i++) {
            char ch = text.charAt(i);
            if ((ch >= '\u200b' && ch <= '\u200f') || ch == '\u2060' || ch == '\ufeff') return true;
            if ((ch < 32 && ch != '\t' && ch != '\r' && ch != '\n') || ch == 127) return true;
        }
        return false;
    }

    /** 仅允许受控能力限制或参数缺失白名单文案进入数据库与公开 SSE，其余统一回退 ErrorCode 固定文案。 */
    public static String safeErrorMessage(ErrorCode code, String candidate) {
        if (code == null) return candidate;
        if (candidate != null) {
            if (code == ErrorCode.CAPABILITY_UNSUPPORTED && ALLOWED_CAPABILITY_MESSAGES.contains(candidate)) {
                return candidate;
            }
            if (code == ErrorCode.MISSING_BUSINESS_PARAM && ALLOWED_MISSING_PARAM_MESSAGES.contains(candidate)) {
                return candidate;
            }
        }
        return code.getMessage();
    }

    private static String normalize(String nfkcStripped) {
        String collapsed = MULTI_SPACE.matcher(nfkcStripped).replaceAll(" ");
        int start = 0;
        int end = collapsed.length();
        while (start < end && EDGE_PUNCT.indexOf(collapsed.charAt(start)) >= 0) start++;
        while (end > start && EDGE_PUNCT.indexOf(collapsed.charAt(end - 1)) >= 0) end--;
        return collapsed.substring(start, end).strip().toLowerCase(Locale.ROOT);
    }
}
