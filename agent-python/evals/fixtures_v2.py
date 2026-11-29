"""将冻结的离线候选转成 v2；只使用候选已报告的语义。"""

import json

from app.semantics.evidence import Evidence, locate_evidence
from app.semantics.intent import StructuredIntent
from app.semantics.intent_json import IntentDecodeError, _decode_object
from app.semantics.intent_v2 import SourceRef
from app.semantics.segments import Segment, register_source
from evals.fixtures import CompletionFixture


def adapt_v1_reply(question: str, fixture: CompletionFixture) -> CompletionFixture:
    if fixture.finish != "stop":
        return fixture
    try:
        intent = StructuredIntent.model_validate(_decode_object(fixture.text))
    except (IntentDecodeError, ValueError):
        return fixture
    source = register_source(question)

    def reference(item: Evidence) -> SourceRef:
        span = locate_evidence(question, item)
        segment = next(segment for segment in source.segments if span.start < segment.end and segment.start < span.end)
        return SourceRef(segment_id=segment.id, start=max(span.start, segment.start), end=min(span.end, segment.end))

    def whole(segment: Segment) -> dict[str, int]:
        return {"segment_id": segment.id, "start": segment.start, "end": segment.end}

    try:
        # 业务义务只来自原候选。宽泛的原文证据仍然是宽泛声明，供覆盖检查拒绝遗漏。
        supplied = tuple(metric.evidence for metric in intent.requested_metrics)
        if intent.time_expression is not None:
            supplied += (intent.time_expression.evidence,)
        supplied += intent.intent_evidence
        spans = [locate_evidence(question, item) for item in supplied]
        primary = reference(supplied[0]).model_dump()
        constraints = []
        for item in intent.constraints:
            obj = reference(item.evidence)
            constraints.append({"objective_id": 1, "kind": item.kind, "polarity": item.polarity,
                                "scope": "OBJECTIVE", "source": whole(source.segments[obj.segment_id - 1]),
                                "object_source": obj.model_dump()})
    except (ValueError, StopIteration, IndexError):
        # 错误原文证据转换为新协议中的越界引用，不能用原文补造合法证据。
        primary = {"segment_id": 32, "start": 8191, "end": 8192}
        constraints = []
        spans = []
    original = intent.model_dump(mode="json")
    body = {
        "schema_version": 2,
        "objectives": [{"id": 1, "role": "PRIMARY", "kind": intent.intent_type, "necessity": "REQUIRED",
                        "source": primary, "metrics": original["requested_metrics"], "time": original["time_expression"]}],
        "constraints": constraints,
        "deliveries": [],
        "segments": [{"source": whole(segment), "role": "PRIMARY", "objective_id": 1}
                     for segment in source.segments
                     if any(span.start < segment.end and segment.start < span.end for span in spans)],
        "clarification": original["clarification"],
    }
    return CompletionFixture(json.dumps(body, ensure_ascii=False))
