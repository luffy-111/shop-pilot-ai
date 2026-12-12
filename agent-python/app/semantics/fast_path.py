"""简单对话快速路径与能力限制确定性分类。

所有安全回复与能力限制说明均来自封闭中文白名单，并与 Java 侧复核保持一致，
确保零 Provider 请求的快速路径既不绕过认证/租户/Finish，也不引入未核验自由文本。
"""

from dataclasses import dataclass
import re
from typing import Literal
import unicodedata


FastPathKind = Literal["GREETING", "CAPABILITY", "THANKS"]

SUPPORTED_CAPABILITIES_SUMMARY = (
    "查询店铺商品列表与商品详情、订单列表与订单详情、指定时间区间的销售额与已支付订单数，"
    "以及以「知识库：」开头的门店知识问答"
)
UNSUPPORTED_CAPABILITIES_SUMMARY = "库存统计、利润与成本分析以及写操作暂不支持在助手中直接执行"

SAFE_GREETING_REPLY = "你好，我是 ShopPilot AI 经营助手。"
SAFE_CAPABILITY_REPLY = (
    f"你好，我是 ShopPilot AI 经营助手。目前支持{SUPPORTED_CAPABILITIES_SUMMARY}。"
    f"{UNSUPPORTED_CAPABILITIES_SUMMARY}。"
)
SAFE_THANKS_REPLY = "不客气，如有商品、订单、销售额统计或门店知识问答需求，欢迎随时告诉我。"

FAST_PATH_REPLIES: dict[FastPathKind, str] = {
    "GREETING": SAFE_GREETING_REPLY,
    "CAPABILITY": SAFE_CAPABILITY_REPLY,
    "THANKS": SAFE_THANKS_REPLY,
}

# 封闭能力限制与缺少参数文案，与 Java SimpleDialogFastPath 白名单严格一致。
CAPABILITY_DEFAULT_MESSAGE = f"当前智能助手暂不支持该请求，目前支持{SUPPORTED_CAPABILITIES_SUMMARY}。"
CAPABILITY_PRODUCT_MESSAGE = "当前智能助手暂不支持商品新增、修改或删除等写操作，目前仅支持查询商品列表与商品详情。"
CAPABILITY_ORDER_MESSAGE = "当前智能助手暂不支持创建、修改、发货或退款等订单写操作，目前仅支持查询订单列表、订单详情与销售统计。"
CAPABILITY_INVENTORY_MESSAGE = "当前智能助手暂不支持库存查询，商品库存能力尚未开放。"
CAPABILITY_ANALYTICS_MESSAGE = (
    "当前智能助手暂不支持利润、成本或退款明细分析，目前支持商品查询、订单查询与指定时间区间的销售额及已支付订单数统计。"
)
CAPABILITY_COMPLEX_MESSAGE = (
    "当前智能助手暂无法准确执行该复杂查询，请尝试简化为商品查询、订单查询、指定时间区间的销售额统计，"
    "或以「知识库：」开头查询门店文档。"
)
MISSING_BUSINESS_PARAM_MESSAGE = "缺少必要的查询条件（如商品编号/SKU、订单编号/订单号或明确时间区间），请补充后重试。"

_EDGE_PUNCT = " \t\r\n，。！？、：；,.!?:;~～\"'“”‘’()（）"
_MULTI_SPACE = re.compile(r"\s+")
_MAX_FAST_PATH_CHARS = 32
_FORBIDDEN_INVISIBLE = frozenset({"\u200b", "\u200c", "\u200d", "\u200e", "\u200f", "\u2060", "\ufeff"})


def _contains_forbidden_chars(text: str) -> bool:
    for ch in text:
        code = ord(ch)
        if ch in _FORBIDDEN_INVISIBLE:
            return True
        if (code < 32 and ch not in ("\t", "\r", "\n")) or code == 127:
            return True
    return False

# 一旦包含业务词、时间词、动作查询词或数字，严格禁止命中简单对话快速路径。
_BUSINESS_OR_TIME_GUARD = re.compile(
    r"[0-9]|知识库|销售|营业|营收|卖[了出多少]|订单|商品|产品|sku|货品|上架|下架|库存|缺货|备货|预警"
    r"|退款|退货|利润|毛利|成本|客单|转化|净销售|文档|规则|政策|手册"
    r"|今天|今日|昨天|昨日|昨儿|前天|前日|本周|上周|本月|上月|上个月|这个月|最近|近[七半]"
    r"|查询|统计|分析|核对|帮我|给我|查一下|查查|查下|看看|看下|多少|几笔|几单|排行|排名|同比|环比|对比",
    re.IGNORECASE,
)

_GREETING_EXACT = frozenset({
    "你好", "您好", "你好呀", "您好呀", "你好啊", "您好啊",
    "嗨", "哈喽", "哈啰", "早", "早安", "早上好", "上午好", "中午好", "下午好", "晚上好",
    "hi", "hello", "hey", "hello there", "hi there",
})

_CAPABILITY_EXACT = frozenset({
    "你是谁", "你是什么", "你是哪位", "请问你是谁", "介绍一下你自己", "自我介绍",
    "你能做什么", "你可以做什么", "你会做什么", "你能干什么", "你能干嘛",
    "你能帮我做什么", "你可以帮我做什么", "你有什么功能", "有哪些功能",
    "你支持什么", "你支持哪些功能", "支持哪些功能", "怎么使用", "怎么用", "帮助", "help",
})

_THANKS_EXACT = frozenset({
    "谢谢", "谢谢你", "谢谢您", "多谢", "感谢", "非常感谢", "太感谢了", "辛苦了",
    "thanks", "thank you", "thx", "ty",
})

_PRODUCT_WRITE_QUERY = re.compile(
    r"(?:新增|添加|创建|上架|下架|修改|调整|更改|更新|删除|移除).{0,8}(?:商品|产品|sku|价格|售价)"
    r"|(?:商品|产品|sku).{0,6}(?:改价|调价|降价|涨价|删除|下架|上架)",
    re.IGNORECASE,
)
_INVENTORY_QUERY = re.compile(r"库存|缺货|补货|备货|低库存|库存预警")
_ORDER_WRITE_QUERY = re.compile(
    r"(?:创建|新增|取消|关闭|修改|删除|自动?发货|自动?退款|办理退款|发起退款).{0,6}订单"
    r"|帮我(?:发货|退款|取消订单)",
)
_UNSUPPORTED_FINANCE_QUERY = re.compile(r"利润|毛利|净利|成本|净销售|客单价|转化率|预测|同比|环比|排行|排名|退款明细|退款总额|退货率")


@dataclass(frozen=True, slots=True)
class FastPathMatch:
    kind: FastPathKind
    reply: str


def _normalize(nfkc_stripped: str) -> str:
    text = _MULTI_SPACE.sub(" ", nfkc_stripped).strip(_EDGE_PUNCT).strip()
    return text.casefold()


def match_fast_path(question: str) -> FastPathMatch | None:
    """仅对可确定识别的独立简单对话返回快速响应；混合业务请求一律返回 None。"""
    if not isinstance(question, str):
        return None
    if _contains_forbidden_chars(question):
        return None
    raw = unicodedata.normalize("NFKC", question).strip()
    if not raw or len(raw) > _MAX_FAST_PATH_CHARS:
        return None
    if raw.startswith("知识库:"):
        return None
    normalized = _normalize(raw)
    if not normalized:
        return None
    if _BUSINESS_OR_TIME_GUARD.search(normalized):
        return None
    compact = normalized.replace(" ", "")
    if normalized in _GREETING_EXACT or compact in _GREETING_EXACT:
        return FastPathMatch("GREETING", SAFE_GREETING_REPLY)
    if normalized in _CAPABILITY_EXACT or compact in _CAPABILITY_EXACT:
        return FastPathMatch("CAPABILITY", SAFE_CAPABILITY_REPLY)
    if normalized in _THANKS_EXACT or compact in _THANKS_EXACT:
        return FastPathMatch("THANKS", SAFE_THANKS_REPLY)
    return None


def classify_unsupported_capability(question: str) -> tuple[str, str] | None:
    """仅拦截明确未开放的能力（库存、利润/成本、写操作）；已开放的商品/订单只读查询正常放行。"""
    if not isinstance(question, str):
        return None
    raw = unicodedata.normalize("NFKC", question).strip()
    if not raw or raw.startswith("知识库:"):
        return None
    if _INVENTORY_QUERY.search(raw):
        return ("CAPABILITY_UNSUPPORTED", CAPABILITY_INVENTORY_MESSAGE)
    if _PRODUCT_WRITE_QUERY.search(raw):
        return ("CAPABILITY_UNSUPPORTED", CAPABILITY_PRODUCT_MESSAGE)
    if _ORDER_WRITE_QUERY.search(raw):
        return ("CAPABILITY_UNSUPPORTED", CAPABILITY_ORDER_MESSAGE)
    if _UNSUPPORTED_FINANCE_QUERY.search(raw):
        return ("CAPABILITY_UNSUPPORTED", CAPABILITY_ANALYTICS_MESSAGE)
    return None


def unsupported_message_for(question: str) -> str:
    """在语义层拒绝不支持意图时，匹配最贴合领域的封闭中文能力说明。"""
    classified = classify_unsupported_capability(question)
    return classified[1] if classified is not None else CAPABILITY_DEFAULT_MESSAGE
