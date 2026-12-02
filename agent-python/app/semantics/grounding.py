"""在候选一致性之外核验原文指标和时序证据。"""

import re
import unicodedata
from collections.abc import Iterator
from datetime import date

from app.semantics.evidence import EvidenceSpan, locate_evidence
from app.semantics.intent import RecentFullDays, RelativeTime, ShanghaiDateRange, StructuredIntent, TimeExpression, UtcInterval
from app.semantics.request_grounding import task_context_issue, unsupported_condition

_UTC = r"[0-9]{4}-[0-9]{2}-[0-9]{2}T[0-9]{2}:[0-9]{2}:[0-9]{2}\.[0-9]{3}Z"
_ISO = r"[0-9]{4}-[0-9]{2}-[0-9]{2}"
_SEPARATOR = r"\s*(?:至|到|~|～|/|–|—)\s*"
_UTC_RANGE = re.compile(rf"(?<![0-9])({_UTC}){_SEPARATOR}({_UTC})(?![0-9])")
_ISO_RANGE = re.compile(rf"(?<![0-9])({_ISO}){_SEPARATOR}({_ISO})(?![0-9T])")
_CHINESE_RANGE = re.compile(
    r"(?<![0-9])([0-9]{4})\s*年\s*([0-9]{1,2})\s*月\s*([0-9]{1,2})\s*[日号]"
    r"\s*(?:至|到|~|～|–|—)\s*(?:([0-9]{4})\s*年\s*)?(?:([0-9]{1,2})\s*月\s*)?([0-9]{1,2})\s*[日号]",
)
_RELATIVE = {
    "TODAY_TO_ANCHOR": "今天|今日|今儿", "YESTERDAY": "昨天|昨日|昨儿个|昨个儿|昨儿|昨个",
    "DAY_BEFORE_YESTERDAY": "前天|前日", "THIS_WEEK_TO_ANCHOR": "本(?:自然周|星期|礼拜|周)|这(?:个)?(?:星期|礼拜|周)",
    "LAST_WEEK": "上(?:个)?(?:自然周|星期|礼拜|周)|上一周",
    "THIS_MONTH_TO_ANCHOR": "本月|这个月份|这个月|本自然月",
    "LAST_MONTH": "上个自然月|上个月份|上个月|上月",
}
_DAY_UNIT = r"(?:个\s*)?(?:完整\s*)?(?:自然\s*)?[天日]"
_DAY_NUMBER = r"[0-9一二两三四五六七八九十百零〇]+"
_RELATIVE_TIME = re.compile(
    "|".join(f"(?P<{kind}>{pattern})" for kind, pattern in _RELATIVE.items())
    + rf"|(?P<recent>(?:最近|过去|近)\s*(?:(?P<days>{_DAY_NUMBER})\s*{_DAY_UNIT}|半\s*个\s*月))",
)
_CURRENT_WORD = r"(?:当前(?:\s*(?:时刻|时间))?|现在|此刻|目前)"
_TIME_MODIFIER = re.compile(
    rf"(?P<CURRENT_END>(?:截至|截止到?|到|至)\s*(?:{_CURRENT_WORD}|(?:今天|今日|今儿)\s*这个\s*(?:时间|时刻))"
    rf"(?:\s*为止)?|迄今(?:为止)?|(?:以|按)\s*{_CURRENT_WORD}\s*为截点)"
    r"|(?P<FULL_WEEK>一?整(?:周|星期|礼拜))|(?P<RANGE_DAYS>这几天)"
)
_ANCHOR_END_KINDS = frozenset({"TODAY_TO_ANCHOR", "THIS_WEEK_TO_ANCHOR", "THIS_MONTH_TO_ANCHOR"})
_DATE_REMAINDER = re.compile(
    rf"{_UTC}|{_ISO}|[0-9]{{1,4}}\s*[年月日号]"
    rf"|(?:最近|过去|近)\s*{_DAY_NUMBER}(?:\.\d+)?\s*(?:{_DAY_UNIT}|[周月])"
    rf"|(?:最近|过去|近)\s*{_DAY_NUMBER}\s*(?:个\s*)?(?:周|星期|礼拜|月|小时|分钟|年)"
    r"|[0-9]{1,2}:[0-9]{2}|[0-9一二两三四五六七八九十]+\s*(?:点[钟半]?|小时)"
    r"|凌晨|上午|中午|下午|傍晚|晚上|周[一二三四五六日天]|第[0-9一二两三四五六七八九十]+\s*[天日]"
    r"|隔天|每(?:天|日|周|月)|首日|末日|往前滚动|滚动(?:窗口|时段)|明天|后天|今年|去年|前年"
    r"|下(?:个)?(?:周|星期|礼拜|月)|(?:上|下|前)半年"
    r"|(?:UTC|GMT)\s*[+-]|美东|美西|美国时间|东京时间|伦敦时间|纽约时间|洛杉矶时间|当地时间",
    re.IGNORECASE,
)
_PAYMENT = r"(?:支付成功|付款成功|完成付款|已支付|已付款|付过款|付了款|支付|付款)"
_ORDER_MEASURE = r"(?:几|多少)\s*(?:张\s*单|笔|单)"
_PAID_ORDERS = re.compile(
    rf"{_PAYMENT}的?\s*(?:订单|单|有?\s*{_ORDER_MEASURE})"
    rf"|(?:订单|{_ORDER_MEASURE})\s*{_PAYMENT}(?:的?\s*(?:订单|单))?"
)
_UNQUALIFIED_ORDERS = re.compile(r"订单|单量|(?:几|多少)\s*(?:张|个)?\s*单(?:子)?")
_SALES_AMOUNT = re.compile(r"销售额|营业额|营业收入|营收|卖了(?:多少钱|多少|几元)|销售金额")
_TIME_ONLY_REMAINDER = re.compile(r"(?:请|帮我|想|查|看|一下|的|呢|[，。！？、,.!?\s])*")
_NON_ADJACENT_PERIOD = re.compile(r"大前(?:天|日)|前前(?:天|日)|上上(?:个)?(?:周|星期|礼拜|月)")
_RELATIVE_SUBSET = re.compile(
    r"(?:上|本|这)(?:个)?(?:自然周|周|星期|礼拜)\s*[一二三四五六日天1-7](?!共|整(?:个)?(?:周|星期|礼拜))"
    r"|(?:上(?:个)?月|本月|这个月)\s*(?:初|底|末|第|最后)"
)
_BUSINESS = re.compile(r"销售|卖了|卖出|付款|支付|付过款|订单|营业|营收|经营|收益|[几多少]+(?:单|笔)|查账|统计")
_SALUTATIONS = r"(?:你|您)们?好|早(?:上)?好|中午好|下午好|晚上好|早安|午安|晚安|嗨|哈喽|哈啰|大家好|hello|hi"
_SOCIAL_ENDING = r"(?:呀|啊|哇|呢)?"
_GREETINGS = re.compile(rf"(?:{_SALUTATIONS}|(?:你|您)(?:是谁|是什么|能做什么)){_SOCIAL_ENDING}", re.IGNORECASE)
_SOCIAL_PREFACE = re.compile(rf"(?:{_SALUTATIONS}){_SOCIAL_ENDING}", re.IGNORECASE)
_NUMBERS = "零一二三四五六七八九"
_ALTERNATE_ZONE_LABEL = re.compile(r"(?<![A-Za-z])(?:UTC|GMT)(?![A-Za-z])", re.IGNORECASE)


def is_social_preface(text: str) -> bool:
    return _SOCIAL_PREFACE.fullmatch(text) is not None


def _number(raw: str, *, strict: bool) -> int | None:
    if raw.isascii() and raw.isdecimal():
        return int(raw) if len(raw) <= 3 else None
    raw = raw.replace("两", "二").replace("〇", "零")
    if raw in _NUMBERS and len(raw) == 1:
        return _NUMBERS.index(raw)
    match = re.fullmatch(r"(?:(?P<h>[一二三四五六七八九])百)?零?(?:(?P<t>[一二三四五六七八九]?)十)?(?P<u>[一二三四五六七八九])?", raw)
    if not match or not any(group is not None for group in match.groups()):
        return None
    hundreds, tens, units = match.groups()
    if strict and (
        ("零" in raw and (not hundreds or tens is not None or not units))
        or (hundreds and tens is None and units and "零" not in raw)
        or (hundreds and tens == "")
    ):
        return None
    return (100 * _NUMBERS.index(hundreds or "零")
            + 10 * (_NUMBERS.index(tens or "一") if tens is not None else 0)
            + _NUMBERS.index(units or "零"))


def utterance_issue(question: str, *, greeting: bool, metrics: frozenset[str]) -> str | None:
    text = unicodedata.normalize("NFKC", question)
    if issue := task_context_issue(text):
        return issue
    if unsupported_condition(text):
        return "UNSUPPORTED_CONDITION_OR_GOAL_IN_ORIGINAL"
    if greeting:
        # 问候可以有多个短语。其他有意义的内容不能被固定问候掩盖。
        remainder = _GREETINGS.sub("", text)
        if _BUSINESS.search(text) or any(char.isalnum() for char in remainder):
            return "QUESTION_NOT_PURE_GREETING"
        return None
    if _UNQUALIFIED_ORDERS.search(_PAID_ORDERS.sub("", text)):
        return "AMBIGUOUS_ORDER_MEASURE_IN_ORIGINAL"
    if ((_PAID_ORDERS.search(text) and "PAID_ORDER_COUNT" not in metrics)
            or (_SALES_AMOUNT.search(text) and "GROSS_SALES_AMOUNT" not in metrics)):
        return "METRIC_OMITTED_IN_CANDIDATE"
    remainder = _RELATIVE_TIME.sub("", text)
    for pattern in (_UTC_RANGE, _ISO_RANGE, _CHINESE_RANGE):
        remainder = pattern.sub("", remainder)
    if _TIME_ONLY_REMAINDER.fullmatch(remainder):
        return "MISSING_METRIC_IN_ORIGINAL"
    return None


def _absolute_mentions(question: str) -> Iterator[tuple[re.Match[str], str, tuple[str, ...]]]:
    for pattern, kind in ((_UTC_RANGE, "UTC_INTERVAL"), (_ISO_RANGE, "SHANGHAI_DATE_RANGE"),
                          (_CHINESE_RANGE, "SHANGHAI_DATE_RANGE")):
        for match in pattern.finditer(question):
            values = match.groups()
            if pattern is _CHINESE_RANGE:
                year, month, day, end_year, end_month, end_day = values
                if end_year and not end_month:
                    raise ValueError("Ambiguous explicit date")
                values = (date(int(year), int(month), int(day)).isoformat(),
                          date(int(end_year or year), int(end_month or month), int(end_day)).isoformat())
            yield match, kind, values


def _covers(span: EvidenceSpan, match: re.Match[str]) -> bool:
    return span.start <= match.start() and match.end() <= span.end


def metrics_agree(question: str, candidate: StructuredIntent) -> bool:
    for item in candidate.requested_metrics:
        pattern = _PAID_ORDERS if item.metric == "PAID_ORDER_COUNT" else _SALES_AMOUNT
        evidence = locate_evidence(question, item.evidence)
        if not any(evidence.start < match.end() and match.start() < evidence.end for match in pattern.finditer(question)):
            return False
    return True


def time_modifiers(question: str) -> tuple[tuple[str, EvidenceSpan], ...]:
    return tuple((match.lastgroup or "", EvidenceSpan(*match.span())) for match in _TIME_MODIFIER.finditer(question))


def time_agrees(question: str, expression: TimeExpression, *, strict_day_count: bool = False) -> bool:
    """核对唯一原文区间及修饰语要求的边界。"""
    evidence = locate_evidence(question, expression.evidence)
    modifiers = time_modifiers(question)
    for role, _ in modifiers:
        if role == "CURRENT_END" and expression.kind not in _ANCHOR_END_KINDS:
            return False
        if role == "FULL_WEEK" and expression.kind != "LAST_WEEK":
            return False
        if role == "RANGE_DAYS" and not isinstance(expression, (ShanghaiDateRange, UtcInterval)):
            return False
    if len({role for role, _ in modifiers}) != len(modifiers):
        return False
    # 保持原文偏移；终点里的「今天」不是第二个起点。
    date_text = list(question)
    for _, span in modifiers:
        date_text[span.start:span.end] = " " * (span.end - span.start)
    date_source = "".join(date_text)
    try:
        absolute = list(_absolute_mentions(date_source))
    except ValueError:
        return False
    relative = list(_RELATIVE_TIME.finditer(date_source))
    if len(absolute) + len(relative) > 1:
        return False
    mentions = [match for match, *_ in absolute] + relative
    remainder = date_source
    if mentions:
        mention = mentions[0]
        if not _covers(evidence, mention):
            return False
        remainder = date_source[:mention.start()] + " " + date_source[mention.end():]
    normalized = unicodedata.normalize("NFKC", question)
    if (_NON_ADJACENT_PERIOD.search(normalized) or _RELATIVE_SUBSET.search(normalized)
            or _DATE_REMAINDER.search(unicodedata.normalize("NFKC", remainder))):
        return False
    if not isinstance(expression, UtcInterval) and _ALTERNATE_ZONE_LABEL.search(remainder):
        return False
    if isinstance(expression, (ShanghaiDateRange, UtcInterval)):
        if not absolute:
            return False
        _, kind, endpoints = absolute[0]
        expected = ((expression.start_date, expression.end_date) if isinstance(expression, ShanghaiDateRange)
                    else (expression.start_time, expression.end_time))
        return expression.kind == kind and expected == endpoints
    if absolute:
        return False
    if relative:
        marker = relative[0]
        if isinstance(expression, RecentFullDays):
            return bool(marker.group("recent")) and expression.days == (
                _number(marker.group("days"), strict=strict_day_count) if marker.group("days") else 15
            )
        return isinstance(expression, RelativeTime) and expression.kind == marker.lastgroup
    return False


def supported_source_spans(
    question: str, *, greeting: bool, grounded_modifiers: tuple[EvidenceSpan, ...] = (),
) -> tuple[tuple[str, EvidenceSpan], ...]:
    """只返回程序独立识别的片段；调用方另外校验候选含义与区间。"""
    if greeting:
        groups = [("PRIMARY", _GREETINGS.finditer(question))]
    else:
        groups = [("METRIC", _PAID_ORDERS.finditer(question)), ("METRIC", _SALES_AMOUNT.finditer(question)),
                  ("TIME", (match for match in _RELATIVE_TIME.finditer(question)
                            if not any(_covers(span, match) for span in grounded_modifiers)))]
    spans = [(role, EvidenceSpan(*match.span())) for role, matches in groups for match in matches]
    if not greeting:
        try:
            spans.extend(("TIME", EvidenceSpan(*match.span())) for match, _, _ in _absolute_mentions(question))
        except ValueError:
            # 不将非法日历日期当作已经核验的时间证据。
            return ()
    return tuple(spans)
