"""向现有指标、时间和历史评估接口投影。投影不授予执行权限。"""

from app.semantics.evidence import Evidence
from app.semantics.intent import Constraint, StructuredIntent
from app.semantics.intent_v2 import SourceRef, StructuredIntentV2
from app.semantics.segments import RegisteredSource


def legacy_projection(candidate: StructuredIntentV2, source: RegisteredSource) -> StructuredIntent:
    def evidence(ref: SourceRef) -> Evidence:
        quote = source.question[ref.start:ref.end][:256].strip()
        if not quote:
            raise ValueError("Empty projected evidence")
        # 使用有效引用，仅用于已兼容的 v1 证据结构和评估。
        offset = source.question.index(quote, ref.start)
        occurrence = 0
        position = source.question.find(quote)
        while 0 <= position <= offset:
            occurrence += 1
            position = source.question.find(quote, position + 1)
        return Evidence(quote=quote, occurrence=occurrence if position >= 0 or occurrence > 1 else None)

    primary = candidate.primary
    return StructuredIntent(
        schema_version=1, intent_type=primary.kind if primary.kind != "UNKNOWN" else "BUSINESS_UNSUPPORTED",
        requested_metrics=primary.metrics, time_expression=primary.time,
        constraints=tuple(
            Constraint(kind=item.kind if item.kind != "UNKNOWN" else "OTHER", polarity=item.polarity,
                       evidence=evidence(item.object_source or item.source))
            for item in candidate.constraints
        ) + tuple(Constraint(kind="OTHER", polarity="INCLUDE", evidence=evidence(item.source))
                  for item in candidate.deliveries),
        clarification=candidate.clarification, intent_evidence=(evidence(primary.source),),
    )
