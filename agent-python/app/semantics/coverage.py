"""原文片段的独立核验，字符掩码只用于定位剩余语义。"""

import re
import unicodedata
from dataclasses import dataclass

from app.semantics.evidence import EvidenceSpan
from app.semantics.grounding import _PAID_ORDERS, _SALES_AMOUNT, is_social_preface, supported_source_spans
from app.semantics.intent_v2 import SourceRef, StructuredIntentV2
from app.semantics.segments import RegisteredSource

# 局部话语结构，不接收任意动作、对象、否定词或交付物。
_POLITENESS = re.compile(r"劳驾|劳烦|麻烦|请问|多谢|谢谢|辛苦了|呃|嗯|请")
_QUERY_ACTION = re.compile(r"(?:核算|核对|统计|算算|查查|看看|翻|算|查|看)(?:出来|一下|出|下)?")
_QUERY_CONTEXT = re.compile(
    r"(?:当前|往期|本期|当期)报表(?:要|需)补一项|"
    r"(?:系统|日历)(?:刚|已)跨年|到了正月|假期(?:前后|之前|之后)核账|"
    r"(?:上海|北京时间)(?:自然日)?|(?:UTC\s*)?半开区间|核账区间|"
    r"执行这(?:个|条)查询|运行这(?:个|条)统计|"
    rf"(?:顺便\s*)?(?:帮我|给我)?{_QUERY_ACTION.pattern}|"
    r"(?:请|帮我|顺便\s*)?报(?:出|数|一下)?|(?:帮我|请)?给(?:出|我|个数)?|告诉我|提个数|能查|"
    r"多来着|数字|"
    r"(?:一共|总共|合计|累计|一下|来着)|"
    r"的|有|一共|吗|呀|呢|啊|是|求|把|帮我|共",
    re.IGNORECASE,
)
# 统一模式沿用原有残余词合同。普通 V2 的金额修饰和量词必须先绑定原文指标。
_UNIFIED_CONTEXT = re.compile(
    r"有多少(?:笔|张)?|几(?:笔|张)|数量|实际|收了|数字|数|各是|是多少|多少|和|与|"
    r"一起|怎么样|咋样|" + _QUERY_CONTEXT.pattern,
    re.IGNORECASE,
)
_JOINT_DELIVERY = re.compile(
    rf"一起\s*(?:给我|给出|告诉我|报一下|报出|{_QUERY_ACTION.pattern})\s*$"
)
_COUNT_LABEL = re.compile(r"\s*(?:的\s*)?数(?:量)?")
_SUMMARY_TAIL = re.compile(r"\s*(?:怎么样|咋样)\s*(?:顺便统计一下\s*)?")
_QUESTION_PREFIX = re.compile(r"有?多少\s*$")
_QUESTION_TAIL = re.compile(
    r"\s*(?:(?:一共|总共|合计|累计)\s*)?(?:(?P<lead>各是|是|有)\s*)?多少"
    r"(?:来着)?[吗呀呢啊]?\s*(?:顺便统计一下\s*)?[」』”’》\"']*\s*"
)
_PAID_SUFFIX = re.compile(
    r"\s*(?:的\s*)?(?:(?:数量|数)\s*)?(?:(?:一共|总共|合计|共)\s*)?(?:有\s*)?(?:几|多少)\s*[笔张]"
    r"|\s*(?:的\s*)?数(?:量)?"
)
_GROSS_PREFIX = re.compile(r"实际\s*收了\s*多少\s*$")
_PUNCTUATION = frozenset("，。！？：；、,.!?;:「」『』“”‘’《》[]()（）\"'〈〉【】")
_NO_CONTEXT = re.compile(r"(?!)")
_QUOTED_EXECUTION = re.compile(
    r"(?:请|麻烦|劳驾)?\s*(?:执行|运行)\s*(?:这(?:个|条)|下面(?:的)?|如下)?\s*(?:查询|统计)\s*[：:]?\s*",
)


@dataclass(frozen=True, slots=True)
class Residual:
    segment_id: int
    reason: str


def _unexplained(text: str, claims: re.Pattern[str]) -> bool:
    text = unicodedata.normalize("NFKC", text)
    offset = 0
    while offset < len(text):
        if text[offset].isspace() or text[offset] in _PUNCTUATION:
            offset += 1
        elif match := _POLITENESS.match(text, offset) or claims.match(text, offset):
            offset = match.end()
        else:
            return True
    return False


def _owns(ref: SourceRef, span: EvidenceSpan) -> bool:
    return ref.start <= span.start and span.end <= ref.end


def standalone_politeness(text: str) -> bool:
    return not _unexplained(text, _NO_CONTEXT) or is_social_preface(text)


def _bind_sales_words(text: str, start: int, end: int, residual: list[str]) -> None:
    # 使用程序定位的完整锚点，不能凭模型给出的宽泛 PRIMARY 消除相邻业务条件。
    metric = text[start:end]
    if _PAID_ORDERS.fullmatch(metric):
        suffix = _PAID_SUFFIX.match(text, end)
        if suffix:
            residual[end:suffix.end()] = " " * (suffix.end() - end)
    elif _SALES_AMOUNT.fullmatch(metric):
        # “实际收了多少销售额”明确问毛额；“销售额实际收了多少”另问实收。
        prefix = _GROSS_PREFIX.search(text, 0, start)
        if prefix:
            residual[prefix.start():start] = " " * (start - prefix.start())


def _bind_sales_query(text: str, metrics: list[EvidenceSpan], residual: list[str]) -> None:
    if not metrics:
        return
    # 连接词只连接同段的两个不同指标。付款订单的“数”等后缀已被等长掩码。
    left, right = metrics[0], metrics[-1]
    paired = len(metrics) == 2 and (
        bool(_PAID_ORDERS.fullmatch(text[left.start:left.end]))
        != bool(_PAID_ORDERS.fullmatch(text[right.start:right.end]))
    )
    remaining = "".join(residual)
    if paired and remaining[left.end:right.start].strip() in {"和", "与"}:
        residual[left.end:right.start] = " " * (right.start - left.end)

    # 联合查询必须有同段双指标和明确动作。
    if paired:
        joint = _JOINT_DELIVERY.search(remaining, 0, left.start)
        if not joint:
            joint = _JOINT_DELIVERY.search(remaining, right.end)
        if joint:
            residual[joint.start():joint.end()] = " " * (joint.end() - joint.start())

    # 只能消耗一次前置或后置疑问。悬空连接、重复疑问及新增业务条件仍交给残余检查拒绝。
    prefix = _QUESTION_PREFIX.search(remaining, 0, left.start)
    if prefix:
        residual[prefix.start():left.start] = " " * (left.start - prefix.start())
        return
    # 只接受紧随明确指标的概括问法。检查原文，避免掩码把其他条件或重复疑问吞掉。
    if len(metrics) == 1 or paired:
        metric = text[right.start:right.end]
        end = right.end
        if _PAID_ORDERS.fullmatch(metric):
            if suffix := _COUNT_LABEL.match(text, end):
                end = suffix.end()
        if not metric.startswith("卖了") and _SUMMARY_TAIL.fullmatch(text, end):
            residual[end:] = " " * (len(text) - end)
            return
    tail = _QUESTION_TAIL.fullmatch(remaining, right.end)
    if tail and (tail["lead"] != "各是" or paired):
        residual[right.end:] = " " * (len(text) - right.end)


def unresolved_segments(
    source: RegisteredSource, candidate: StructuredIntentV2, *, grounded_modifiers: tuple[EvidenceSpan, ...] = (),
    unified: bool = False,
) -> tuple[Residual, ...]:
    """审批白名单是已能核验的语义角色；模型标签不能单独消除原文残余。"""
    primary = candidate.primary
    greeting = primary.kind == "GREETING"
    spans = supported_source_spans(source.question, greeting=greeting, grounded_modifiers=grounded_modifiers)
    independent = _NO_CONTEXT if greeting else (_UNIFIED_CONTEXT if unified else _QUERY_CONTEXT)
    unresolved = []
    if not any(primary.source.start < span.end and span.start < primary.source.end for _, span in spans):
        unresolved.append(Residual(primary.source.segment_id, "OBJECTIVE_WITHOUT_EVIDENCE"))

    for segment in source.segments:
        claims = [claim for claim in candidate.segments if claim.source.segment_id == segment.id]
        anchored = [(role, span) for role, span in spans if segment.start <= span.start and span.end <= segment.end]
        if any(not any(claim.objective_id == primary.id and claim.role in ("PRIMARY", role)
                       and _owns(claim.source, span) for claim in claims)
               for role, span in anchored):
            unresolved.append(Residual(segment.id, "UNCLAIMED_BUSINESS_EVIDENCE"))
        for claim in claims:
            ref = claim.source
            if claim.role == "POLITE":
                phrase = source.question[ref.start:ref.end]
                valid = standalone_politeness(phrase)
                if not valid and not greeting and phrase in {"帮我", "给我"}:
                    # 仅承认当前段开头、直接修饰查数动作的代词短语，业务证据继续独立核验。
                    action = _QUERY_ACTION.match(source.question, ref.end, segment.end)
                    valid = (action is not None
                             and not _unexplained(source.question[segment.start:ref.start], _NO_CONTEXT)
                             and any(action.end() <= span.start for _, span in anchored))
            elif claim.role == "QUOTATION":
                valid = any(quote.start <= ref.start and ref.end <= quote.end for quote in segment.quotes)
            elif claim.role == "PRIMARY":
                valid = claim.objective_id == primary.id
            elif claim.role in {"METRIC", "TIME"}:
                valid = claim.objective_id == primary.id and any(
                    role == claim.role and _owns(ref, span) for role, span in anchored
                )
            elif claim.role == "UNKNOWN" and not greeting:
                # 只接受被相邻时间与指标证据夹住的单字助词。其余未知内容仍须独立解释。
                valid = (claim.objective_id in (None, primary.id) and source.question[ref.start:ref.end] == "的"
                         and any(role == "TIME" and span.end == ref.start for role, span in anchored)
                         and any(role == "METRIC" and span.start == ref.end for role, span in anchored))
            else:
                valid = False
            if not valid:
                unresolved.append(Residual(segment.id, "UNVERIFIED_SEGMENT_ROLE"))
        residual = list(segment.text)
        explained = [span for _, span in anchored]
        explained.extend(span for span in grounded_modifiers if segment.start <= span.start and span.end <= segment.end)
        for span in explained:
            residual[span.start - segment.start:span.end - segment.start] = " " * (span.end - span.start)
        if not unified and not greeting:
            metrics = sorted(
                (EvidenceSpan(span.start - segment.start, span.end - segment.start)
                 for role, span in anchored if role == "METRIC"),
                key=lambda span: span.start,
            )
            for metric in metrics:
                _bind_sales_words(segment.text, metric.start, metric.end, residual)
            _bind_sales_query(segment.text, metrics, residual)
        if not greeting:
            for quote in segment.quotes:
                if (quote.parent_start is None and any(quote.start < span.start and span.end < quote.end
                                                       for span in explained)
                        and not _QUOTED_EXECUTION.fullmatch(source.question[:quote.start].strip())):
                    unresolved.append(Residual(segment.id, "UNBOUND_QUOTED_EVIDENCE"))
        if not (not greeting and not anchored and is_social_preface(segment.text)) and _unexplained(
            "".join(residual), independent,
        ):
            unresolved.append(Residual(segment.id, "SUBSTANTIVE_SOURCE_RESIDUE"))
    return tuple(unresolved)
