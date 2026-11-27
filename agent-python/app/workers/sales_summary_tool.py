"""首版经营工具的模型参数与可信结果。"""

import re
from datetime import UTC, date, datetime, time, timedelta, timezone
from enum import StrEnum

from openai.types.chat import ChatCompletionToolParam

from app.clients.p02_client import P02SalesSummary, valid_p02_interval


SALES_TOOL_NAME = "get_sales_summary"
SALES_TOOL: ChatCompletionToolParam = {
    "type": "function",
    "function": {
        "name": SALES_TOOL_NAME,
        "description": "查询指定上海业务区间的销售统计。使用系统给出的 UTC 毫秒端点，区间左闭右开。",
        "parameters": {
            "type": "object",
            "properties": {
                "start_time": {"type": "string"},
                "end_time": {"type": "string"},
                "time_zone": {"type": "string", "enum": ["Asia/Shanghai"]},
            },
            "required": ["start_time", "end_time", "time_zone"],
            "additionalProperties": False,
        },
    },
}

_UTC = r"[0-9]{4}-[0-9]{2}-[0-9]{2}T[0-9]{2}:[0-9]{2}:[0-9]{2}\.[0-9]{3}Z"
_UTC_RANGE = re.compile(rf"(?<![0-9])({_UTC})\s*(?:至|到|~|～|/)\s*({_UTC})")
_CHINESE_DATE_RANGE = re.compile(
    r"(?<![0-9])([0-9]{4})\s*年\s*([0-9]{1,2})\s*月\s*([0-9]{1,2})\s*日"
    r"\s*(?:至|到|~|～)\s*(?:([0-9]{4})\s*年\s*)?(?:([0-9]{1,2})\s*月\s*)?([0-9]{1,2})\s*日"
)
_ISO_DAY_RANGE = re.compile(r"(?<![0-9])([0-9]{4}-[0-9]{2}-[0-9]{2})\s*(?:至|到|~|～|/)\s*"
                            r"([0-9]{4}-[0-9]{2}-[0-9]{2})(?![0-9T])")
# 延续显式自然日解析的现代上海时间范围（1992 年起为 UTC+08:00）。
_SHANGHAI = timezone(timedelta(hours=8))
_RELATIVE_RANGE = re.compile(r"最近\s*(?:15\s*天|十五\s*天|7\s*天|七\s*天|半\s*个\s*月)"
                             r"|今天|昨天|前天|上周|本周|上个月|本月|这个月")
_GREETING = re.compile(r"(?:你好|您好|嗨|哈喽|早上好|下午好|晚上好|你是谁|你是什么|你能做什么|hello|hi)"
                       r"[\s？?！!。\.]*", re.IGNORECASE)
_AMOUNT = r"(?:销售额|营业额|营收|销售情况|营业情况)"
_PAID_ORDER = r"(?:已支付|已付款|支付成功|付款成功|支付|付款)的?订单"
_PAID_ORDER_MENTION = re.compile(_PAID_ORDER)
_SALES_INTENT = re.compile(rf"{_AMOUNT}|{_PAID_ORDER}|销售|卖[了出]|卖多少")
_UNSUPPORTED_METRIC = re.compile(
    r"退款|退货|净销售|订单详情|[待未](?:支付|付款)|取消|关闭订单|下单|利润|毛利|成本|库存"
    r"|销量|多少件|几件|排行|排名|按(?:商品|产品)|预测|同比|环比|对比"
)
_COUNT_QUESTION = r"(?:有?多少(?:笔|单)?|是多少|有?几(?:笔|单))"
_PAID_COUNT = (
    rf"(?:{_PAID_ORDER}(?:数量|数|量|笔数)(?:\s*{_COUNT_QUESTION})?"
    rf"|{_PAID_ORDER}\s*{_COUNT_QUESTION}|{_COUNT_QUESTION}\s*{_PAID_ORDER})"
)
_AMOUNT_QUERY = rf"(?:{_AMOUNT}(?:\s*(?:是多少|有多少|多少|怎么样))?|卖(?:了|出)?\s*多少(?:钱|元)?)"
_JOINT = r"\s*(?:和|及|与|、)\s*"
_MEASURE = rf"(?:{_AMOUNT_QUERY}(?:{_JOINT}{_PAID_COUNT})?|{_PAID_COUNT}(?:{_JOINT}{_AMOUNT_QUERY})?)"
_REQUEST = r"(?:请\s*)?(?:(?:麻烦|帮我|给我)\s*)?(?:(?:查询|统计|查查|查|核对|看看|看|分析|算)(?:一下)?\s*)?"
_AMOUNT_COMPARISON = r"(?:[0-9]+(?:\.[0-9]+)?\s*(?:CNY|元)\s*是否为\s*)?"
_DAY_ZONES = r"北京时间|上海时间|Asia/Shanghai"


def _continuous_query(*, explicit: bool, utc: bool = False) -> re.Pattern[str]:
    zones = rf"(?:{_DAY_ZONES}|UTC|GMT)" if utc else rf"(?:{_DAY_ZONES})"
    zone = rf"(?:(?:{zones}|（\s*{zones}\s*）|\(\s*{zones}\s*\))\s*(?:区间\s*)?)?"
    period = r"(?:\x00|\[\s*\x00\s*\))" if utc else r"\x00"
    origin = r"(?:(?:从|自)\s*)?" if explicit else ""
    return re.compile(
        rf"\s*{_REQUEST}{_AMOUNT_COMPARISON}(?:"
        rf"{zone}{origin}{period}(?:\s*(?:的|[，,：:])?\s*(?:{_MEASURE}))?"
        rf"|(?:{_MEASURE})\s*[，,：:]?\s*{zone}{origin}{period})[\s。.!！?？]*",
        re.IGNORECASE,
    )


_RELATIVE_QUERY = _continuous_query(explicit=False)
_LOCAL_DAY_QUERY = _continuous_query(explicit=True)
_UTC_QUERY = _continuous_query(explicit=True, utc=True)


class SalesIntent(StrEnum):
    GREETING = "greeting"
    SALES = "sales"
    UNSUPPORTED = "unsupported"


def sales_intent(question: str) -> SalesIntent:
    question = question.strip()
    if _GREETING.fullmatch(question):
        return SalesIntent.GREETING
    # 保留只输入一对显式端点时的销售查询简写。
    if any(pattern.fullmatch(question) for pattern in (_UTC_RANGE, _CHINESE_DATE_RANGE, _ISO_DAY_RANGE)):
        return SalesIntent.SALES
    if "订单" in _PAID_ORDER_MENTION.sub("", question) or _UNSUPPORTED_METRIC.search(question):
        return SalesIntent.UNSUPPORTED
    if _SALES_INTENT.search(question):
        return SalesIntent.SALES
    return SalesIntent.UNSUPPORTED


def _accepts_contiguous_scope(question: str, match: re.Match[str], grammar: re.Pattern[str]) -> bool:
    # 日期提取只提供候选；整句必须被有限句式消耗。未知限定、否定及第二段日期全部拒绝。
    if "\x00" in question:
        return False
    skeleton = question[:match.start()] + "\x00" + question[match.end():]
    return grammar.fullmatch(skeleton) is not None


def explicit_sales_interval(question: str) -> dict[str, str] | None:
    """只接受本轮唯一的显式区间，不从历史或当前日期推断。"""
    utc_ranges = list(_UTC_RANGE.finditer(question))
    chinese_ranges = list(_CHINESE_DATE_RANGE.finditer(question))
    iso_ranges = list(_ISO_DAY_RANGE.finditer(question))
    if len(utc_ranges) + len(chinese_ranges) + len(iso_ranges) != 1:
        return None
    match = (utc_ranges or chinese_ranges or iso_ranges)[0]
    if not _accepts_contiguous_scope(question, match, _UTC_QUERY if utc_ranges else _LOCAL_DAY_QUERY):
        return None
    try:
        if utc_ranges:
            start, end = match.groups()
            first, limit = datetime.fromisoformat(start), datetime.fromisoformat(end)
        else:
            if chinese_ranges:
                year, month, day, end_year, end_month, end_day = match.groups()
                if end_year and not end_month:
                    return None
                first_day = date(int(year), int(month), int(day))
                last_day = date(int(end_year or year), int(end_month or month), int(end_day))
            else:
                first_day, last_day = map(date.fromisoformat, match.groups())
            # 自然日首版仅支持现代上海日期。有历史时区需求时可直接提供 UTC 端点。
            if first_day.year < 1992 or first_day > last_day:
                return None
            first = datetime.combine(first_day, time.min, _SHANGHAI).astimezone(UTC)
            limit = datetime.combine(last_day + timedelta(days=1), time.min, _SHANGHAI).astimezone(UTC)
    except (ValueError, OverflowError):
        return None
    return _canonical_interval(first, limit)


def _canonical_interval(first: datetime, limit: datetime) -> dict[str, str] | None:
    start, end = (value.astimezone(UTC).isoformat(timespec="milliseconds").replace("+00:00", "Z")
                  for value in (first, limit))
    if not valid_p02_interval(start, end):
        return None
    return {"start_time": start, "end_time": end, "time_zone": "Asia/Shanghai"}


def sales_interval(question: str, *, server_time: str) -> dict[str, str] | None:
    """以已授权 P01 的毫秒时间为锚点，只接受当前问题的唯一完整区间。"""
    ranges = list(_RELATIVE_RANGE.finditer(question))
    if not ranges:
        return explicit_sales_interval(question)
    if len(ranges) != 1:
        return None
    match, = ranges
    expression = re.sub(r"\s+", "", match.group())
    if not _accepts_contiguous_scope(question, match, _RELATIVE_QUERY):
        return None

    now = datetime.fromisoformat(server_time).astimezone(_SHANGHAI)
    today = now.replace(hour=0, minute=0, second=0, microsecond=0)
    if today.year < 1992:
        return None
    week = today - timedelta(days=today.weekday())
    month = today.replace(day=1)
    if expression == "上个月":
        first, limit = (month - timedelta(days=1)).replace(day=1), month
    else:
        first, limit = {
            "今天": (today, now),
            "昨天": (today - timedelta(days=1), today),
            "前天": (today - timedelta(days=2), today - timedelta(days=1)),
            "本周": (week, now),
            "上周": (week - timedelta(days=7), week),
            "本月": (month, now),
            "这个月": (month, now),
        }.get(expression, (today - timedelta(days=7 if expression in ("最近7天", "最近七天") else 15), today))
    return _canonical_interval(first, limit) if first.year >= 1992 else None


def sales_answer(summary: P02SalesSummary) -> str:
    interval = summary.interval
    text = (
        f"统计区间 [{interval.start_time}, {interval.end_time})（{interval.time_zone}）："
        f"销售额 {summary.sales_amount} {summary.currency}，支付订单 {summary.paid_order_count} 笔，"
        f"统计口径 {summary.basis}。"
    )
    return text if summary.has_data else f"{text}该区间没有支付订单。"
