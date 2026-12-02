"""原文片段的独立核验，字符掩码只用于定位剩余语义。"""

import re
import unicodedata
from dataclasses import dataclass

from app.semantics.evidence import EvidenceSpan
from app.semantics.grounding import is_social_preface, supported_source_spans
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
    rf"(?:帮我|给我)?{_QUERY_ACTION.pattern}|"
    r"(?:请|帮我)?报(?:出|数|一下)?|(?:帮我|请)?给(?:出|我|个数)?|告诉我|提个数|能查|"
    r"有多少(?:笔|张)?|几(?:笔|张)|多(?:少|来着)|怎么样|咋样|数量|数字|"
    r"(?:一共|总共|合计|累计|各是|顺便|一起|实际|收了|一下|是多少|来着)|"
    r"的|有|数|和|与|一共|吗|呀|呢|啊|是|求|把|帮我|共",
    re.IGNORECASE,
)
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


def unresolved_segments(
    source: RegisteredSource, candidate: StructuredIntentV2, *, grounded_modifiers: tuple[EvidenceSpan, ...] = (),
) -> tuple[Residual, ...]:
    """审批白名单是已能核验的语义角色；模型标签不能单独消除原文残余。"""
    primary = candidate.primary
    greeting = primary.kind == "GREETING"
    spans = supported_source_spans(source.question, greeting=greeting, grounded_modifiers=grounded_modifiers)
    independent = _NO_CONTEXT if greeting else _QUERY_CONTEXT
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
