"""首版经营工具的模型参数与可信结果。"""

import re
from datetime import UTC, date, datetime, time, timedelta, timezone

from openai.types.chat import ChatCompletionToolParam

from app.clients.p02_client import P02SalesSummary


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
_CHINESE_NUMBER = "零〇一二两三四五六七八九十百"
_DATE_SEPARATOR = r"\s*[-‐‑–—／/.．－]\s*"
_ENGLISH_MONTH = (
    r"Jan(?:uary)?|Feb(?:ruary)?|Mar(?:ch)?|Apr(?:il)?|May|Jun(?:e)?|Jul(?:y)?|Aug(?:ust)?|"
    r"Sep(?:t(?:ember)?)?|Oct(?:ober)?|Nov(?:ember)?|Dec(?:ember)?"
)
_TEMPORAL_FRAGMENT = re.compile(
    rf"\d{{1,4}}{_DATE_SEPARATOR}\d{{1,2}}{_DATE_SEPARATOR}\d{{1,4}}"
    r"|\d\s*[:：/／]\s*\d|[+＋\-－−]\s*\d|(?i:(?<![a-z])t\s*\d)"
    rf"|(?<![\d{_CHINESE_NUMBER}])(?:\d+|[{_CHINESE_NUMBER}]+)\s*(?:个?[年月日号周天]|小?[时時]|[点點分秒])"
    r"|凌晨|早上|上午|中午|下午|傍晚|晚上|午夜|今[明晚天日年]|昨日|昨[晚天]|[前后明]天"
    r"|[上本下这](?:一?个?(?:[月季]|星期|礼拜)|一?周)|去年|明年"
    rf"|(?ai:\b(?:(?:{_ENGLISH_MONTH})\.?\s+\d{{1,2}}|\d{{1,2}}\s+(?:{_ENGLISH_MONTH}))\b)"
    r"|(?ai:\b(?:today|yesterday|tomorrow|noon|midnight|"
    r"(?:last|next|past)\s+(?:\d+\s+)?(?:days?|weeks?|months?|years?))\b)"
    r"|\d\s*(?ai:(?:[ap]\.?m|h(?:rs?)?)\b)"
)
_TIME_ZONE = re.compile(
    r"(?ai:\b(?:UTC|GMT|Z|[ECMP][DS]T|CET|CEST|IST|JST|KST|HKT|SGT|NZST|A[EW]ST|"
    r"(?:Africa|America|Antarctica|Arctic|Asia|Atlantic|Australia|Europe|Indian|Pacific|Etc|US|Canada)"
    r"(?:/[A-Z_]+)+)\b)"
    rf"|(?:当地|本地|美[东西]|格林尼治|协调世界)时间|[东西](?:\d+|[{_CHINESE_NUMBER}]+)(?:时区|区)"
)
_ATTACHED_LEFT = re.compile(r"[A-Za-z\d_./／~～+＋\-－−]\Z")
_ATTACHED_RIGHT = re.compile(r"[A-Za-z\d_]|[.．]\d")
_RANGE_CONTINUATION = re.compile(rf"\s*(?:[/／~～]|[至到]\s*(?:\d|[{_CHINESE_NUMBER}]))")
_SHANGHAI = timezone(timedelta(hours=8))


def _has_extra_time(question: str, match: re.Match[str], *, utc: bool) -> bool:
    before, after = question[:match.start()], question[match.end():]
    if _ATTACHED_LEFT.search(before) or _ATTACHED_RIGHT.match(after) or _RANGE_CONTINUATION.match(after):
        return True
    allowed_zones = {"asia/shanghai", "utc", "gmt"} if utc else {"asia/shanghai"}
    # 候选区间之外仍有时间成分时，不能把候选子串当成完整的查询依据。
    return any(
        _TEMPORAL_FRAGMENT.search(text) or any(zone.lower() not in allowed_zones for zone in _TIME_ZONE.findall(text))
        for text in (before, after)
    )


def explicit_sales_interval(question: str) -> dict[str, str] | None:
    """只接受本轮唯一的显式区间，不从历史或当前日期推断。"""
    utc_ranges = list(_UTC_RANGE.finditer(question))
    chinese_ranges = list(_CHINESE_DATE_RANGE.finditer(question))
    iso_ranges = list(_ISO_DAY_RANGE.finditer(question))
    if len(utc_ranges) + len(chinese_ranges) + len(iso_ranges) != 1:
        return None
    match = (utc_ranges or chinese_ranges or iso_ranges)[0]
    if _has_extra_time(question, match, utc=bool(utc_ranges)):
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
            start, end = (value.isoformat(timespec="milliseconds").replace("+00:00", "Z") for value in (first, limit))
    except (ValueError, OverflowError):
        return None
    if first >= limit or limit - first > timedelta(days=366):
        return None
    return {"start_time": start, "end_time": end, "time_zone": "Asia/Shanghai"}


def sales_answer(summary: P02SalesSummary) -> str:
    interval = summary.interval
    text = (
        f"统计区间 [{interval.start_time}, {interval.end_time})（{interval.time_zone}）："
        f"销售额 {summary.sales_amount} {summary.currency}，支付订单 {summary.paid_order_count} 笔，"
        f"统计口径 {summary.basis}。"
    )
    return text if summary.has_data else f"{text}该区间没有支付订单。"
