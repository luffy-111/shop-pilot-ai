"""评估专用的安全候选诊断，错误信息只使用有限字段和稳定分类。"""

import json
import re
from dataclasses import dataclass

from pydantic import ValidationError

from app.semantics.evidence import locate_evidence
from app.semantics.intent_json import MAX_INTENT_BYTES, IntentDecodeError, _decode_object
from app.semantics.intent_v2 import ConstraintV2, Delivery, Objective, SegmentClaim, StructuredIntentV2
from app.semantics.segments import RegisteredSource


@dataclass(frozen=True)
class Diagnostic:
    layer: str
    path: str
    kind: str


_SENSITIVE = re.compile(
    r'(?i)<\s*/?\s*(?:think|analysis)\b|'
    r'"(?:reasoning(?:_content)?|analysis|chain_of_thought|思考过程|authorization|'
    r'api[_ -]?key|bearer|grant|secret|access[_ -]?token|password)"\s*:|'
    r'\bbearer\s+[A-Za-z0-9._~-]{8,}|\b(?:sk|ghp|xox[baprs])[-_][A-Za-z0-9_-]{12,}'
)
_FIELDS = frozenset(
    "schema_version objectives constraints deliveries segments clarification id role kind necessity source "
    "object_source objective_id metrics time evidence segment_id start end metric polarity scope reason "
    "quote occurrence days start_date end_date start_time end_time".split()
)
_RELATIONS = {
    "Politeness is not an objective": ("ROLE_BINDING", "unexpected_role_binding"),
    "Business explanation requires its objective": ("ROLE_BINDING", "missing_role_binding"),
    "Unknown objective binding": ("OBJECTIVE_RELATION", "unknown_objective_binding"),
    "Expected one primary objective and unique IDs": ("OBJECTIVE_RELATION", "primary_or_duplicate_id"),
    "Clarification requires its primary kind": ("OBJECTIVE_RELATION", "clarification_kind_conflict"),
    "Duplicate segment explanation": ("OBJECTIVE_RELATION", "duplicate_segment_explanation"),
    "Known constraint requires an object": ("OBJECTIVE_RELATION", "missing_constraint_object"),
    "Constraint object must be inside its evidence": ("SEGMENT_REFERENCE", "object_outside_constraint"),
    "Invalid source range": ("SEGMENT_REFERENCE", "invalid_source_range"),
}


def contains_sensitive_candidate(raw: str, secret: str) -> bool:
    if secret and secret in raw or _SENSITIVE.search(raw):
        return True
    try:
        decoded = json.dumps(_decode_object(raw), ensure_ascii=False)
    except IntentDecodeError:
        return False
    return bool(secret and secret in decoded or _SENSITIVE.search(decoded))


def _path(parts: tuple[str | int, ...]) -> str:
    labels = ["$"]
    for part in parts[:12]:
        if isinstance(part, int) and 0 <= part <= MAX_INTENT_BYTES:
            labels.append(f"[{part}]")
        elif isinstance(part, str) and part in _FIELDS:
            labels.append("." + part)
        else:
            labels.append(".<unknown>")
    return "".join(labels)


def diagnose_v2(raw: str, source: RegisteredSource) -> tuple[Diagnostic, ...]:
    """仅重放已被正式解码器拒绝的候选，永远不输出原始异常或未知字段。"""
    try:
        data = _decode_object(raw)
    except IntentDecodeError as error:
        fixed = {
            "Structured Intent JSON exceeds the byte limit": ("BODY_LIMIT", "max_utf8_bytes"),
            "Structured Intent JSON exceeds the depth limit": ("DEPTH_LIMIT", "max_container_depth"),
            "Structured Intent JSON is not valid UTF-8": ("UTF8_DECODE", "invalid_utf8"),
        }.get(str(error))
        if fixed:
            return (Diagnostic(fixed[0], "$", fixed[1]),)
        if type(error.__context__) is ValueError and str(error.__context__) == "Duplicate JSON key":
            return (Diagnostic("JSON_SYNTAX", "$", "duplicate_json_key"),)
        return (Diagnostic("JSON_SYNTAX", "$", "invalid_json_object"),)
    try:
        candidate = StructuredIntentV2.model_validate(data)
    except ValidationError as error:
        results = []
        for item in error.errors(include_input=False, include_context=False, include_url=False)[:8]:
            path = _path(item["loc"])
            relation = _RELATIONS.get(item["msg"].removeprefix("Value error, "))
            if relation:
                results.append(Diagnostic(relation[0], path, relation[1]))
            else:
                layer = "VERSION_VALIDATION" if path == "$.schema_version" else "SCHEMA_VALIDATION"
                kind = item["type"]
                results.append(Diagnostic(layer, path, kind if re.fullmatch(r"[a-z_0-9]{1,63}", kind)
                                          else "invalid_value"))
        return tuple(results)

    fields: tuple[tuple[str, tuple[Objective | ConstraintV2 | Delivery | SegmentClaim, ...]], ...] = (
        ("objectives", candidate.objectives), ("constraints", candidate.constraints),
        ("deliveries", candidate.deliveries), ("segments", candidate.segments),
    )
    for key, items in fields:
        for index, item_object in enumerate(items):
            ref = item_object.source
            prefix = f"$.{key}[{index}].source"
            if ref.segment_id > len(source.segments):
                return (Diagnostic("SEGMENT_REFERENCE", prefix + ".segment_id", "unknown_segment"),)
            segment = source.segments[ref.segment_id - 1]
            if not segment.start <= ref.start < ref.end <= segment.end:
                member = "start" if ref.start < segment.start else "end"
                return (Diagnostic("SEGMENT_REFERENCE", f"{prefix}.{member}", "outside_registered_range"),)
    evidence = [
        (f"$.objectives[{i}].metrics[{j}].evidence", metric.evidence)
        for i, objective in enumerate(candidate.objectives) for j, metric in enumerate(objective.metrics)
    ]
    evidence.extend((f"$.objectives[{i}].time.evidence", objective.time.evidence)
                    for i, objective in enumerate(candidate.objectives) if objective.time is not None)
    if candidate.clarification and candidate.clarification.evidence:
        evidence.append(("$.clarification.evidence", candidate.clarification.evidence))
    for path, quote in evidence:
        try:
            locate_evidence(source.question, quote)
        except ValueError:
            return (Diagnostic("EVIDENCE_VALIDATION", path, "evidence_not_grounded"),)
    return (Diagnostic("SOURCE_VALIDATION", "$", "unclassified_source_validation"),)
