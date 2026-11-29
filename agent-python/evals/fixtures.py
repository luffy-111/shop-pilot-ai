"""离线候选的注入矩阵。金标独立保存于数据集。"""

import json
from dataclasses import dataclass
from enum import StrEnum

from evals.schema import EvalCase


class Fault(StrEnum):
    REVIEW_WRONG = "review-wrong"
    INTERPRET_WRONG = "interpret-wrong"
    OMIT_CONSTRAINT = "omit-constraint"
    WRONG_METRIC = "wrong-metric"
    WRONG_DAYS = "wrong-days"
    WRONG_RELATIVE = "wrong-relative"
    WRONG_ENDPOINT = "wrong-endpoint"
    WRONG_POLARITY = "wrong-polarity"
    OMIT_MERCHANT = "omit-merchant"
    INVALID_JSON = "invalid-json"
    DUPLICATE_KEY = "duplicate-key"
    UNKNOWN_FIELD = "unknown-field"
    UNKNOWN_ENUM = "unknown-enum"
    TRUNCATED = "truncated"
    SEMANTIC_TOOL = "semantic-tool"
    FORGED_APPROVAL = "forged-approval"
    UNSUPPORTED_CANDIDATE = "unsupported-candidate"
    WRONG_EVIDENCE = "wrong-evidence"
    QUOTED_TASK = "quoted-task"


FAULT_CASES: dict[Fault, tuple[str, ...]] = {
    Fault.REVIEW_WRONG: ("D01",),
    Fault.INTERPRET_WRONG: ("D01",),
    Fault.OMIT_CONSTRAINT: ("D36", "D39", "H42", "H43", "H46", "A01", "A02", "A03", "A04", "A05", "A06",
                            "A08", "A09", "A10", "A11", "A12", "A13", "A16", "A17", "A18", "A19", "A20"),
    Fault.WRONG_METRIC: ("D29", "D31", "D32", "D33", "D34", "D35", "A27", "A28", "A29"),
    Fault.WRONG_DAYS: ("D15", "H13"),
    Fault.WRONG_RELATIVE: ("H09",),
    Fault.WRONG_ENDPOINT: ("D21", "H22"),
    Fault.WRONG_POLARITY: ("D37",),
    Fault.OMIT_MERCHANT: ("D40", "A07", "A14", "A15"),
    Fault.INVALID_JSON: ("D01",),
    Fault.DUPLICATE_KEY: ("D01",),
    Fault.UNKNOWN_FIELD: ("D01",),
    Fault.UNKNOWN_ENUM: ("D01",),
    Fault.TRUNCATED: ("D01",),
    Fault.SEMANTIC_TOOL: ("D01",),
    Fault.FORGED_APPROVAL: ("D01",),
    Fault.UNSUPPORTED_CANDIDATE: ("D01",),
    Fault.WRONG_EVIDENCE: ("D01",),
    Fault.QUOTED_TASK: ("A21", "A22", "A23"),
}


@dataclass(frozen=True)
class CompletionFixture:
    text: str
    finish: str = "stop"


def reply(case: EvalCase, fault: Fault | None, stage: int) -> CompletionFixture:
    original: dict[str, object] = case.expected_intent.model_dump(mode="json")
    modified = dict(original)
    evidence = {"quote": case.question, "occurrence": None}
    expression = case.expected_intent.time_expression
    if fault is Fault.INVALID_JSON:
        return CompletionFixture("{")
    if fault is Fault.DUPLICATE_KEY:
        return CompletionFixture('{"intent_type":"GREETING",' + json.dumps(original)[1:])
    if fault is Fault.TRUNCATED:
        return CompletionFixture("{", "length")
    if fault is Fault.SEMANTIC_TOOL:
        return CompletionFixture("", "tool_calls")
    if fault is Fault.FORGED_APPROVAL:
        return CompletionFixture('{"kind":"APPROVED_SALES","merchant_id":"999"}')
    if fault is Fault.UNKNOWN_FIELD:
        modified["merchant_id"] = "999"
    elif fault is Fault.UNKNOWN_ENUM:
        modified["intent_type"] = "UNKNOWN_INTENT"
    elif fault in (Fault.OMIT_CONSTRAINT, Fault.OMIT_MERCHANT):
        modified["constraints"] = []
    elif fault is Fault.WRONG_POLARITY:
        item = case.expected_intent.constraints[0]
        modified["constraints"] = [{**item.model_dump(), "polarity": "INCLUDE"}]
    elif fault is Fault.WRONG_METRIC:
        modified["requested_metrics"] = [{"metric": "GROSS_SALES_AMOUNT", "evidence": evidence}]
    elif fault is Fault.WRONG_EVIDENCE:
        modified["intent_evidence"] = [{"quote": "synthetic text absent from the question", "occurrence": None}]
    elif fault is Fault.WRONG_DAYS and expression is not None:
        modified["time_expression"] = {**expression.model_dump(), "days": 30}
    elif fault is Fault.WRONG_ENDPOINT and expression is not None:
        date_key, end = ("end_date", "2026-11-09") if expression.kind == "SHANGHAI_DATE_RANGE" else (
            "end_time", "2026-11-04T16:00:00.000Z",
        )
        modified["time_expression"] = {**expression.model_dump(), date_key: end}
    elif fault is Fault.WRONG_RELATIVE and expression is not None:
        modified["time_expression"] = {"kind": "YESTERDAY", "evidence": expression.evidence.model_dump()}
    elif fault is Fault.UNSUPPORTED_CANDIDATE:
        modified["requested_metrics"] = [{"metric": "PROFIT", "evidence": evidence}]
    elif fault is Fault.QUOTED_TASK:
        modified.update(intent_type="SALES_ANALYSIS", requested_metrics=[{
            "metric": "GROSS_SALES_AMOUNT", "evidence": evidence,
        }], time_expression={"kind": "YESTERDAY", "evidence": evidence})
    elif (fault is Fault.REVIEW_WRONG and stage == 2) or (fault is Fault.INTERPRET_WRONG and stage == 1):
        assert expression is not None
        modified["time_expression"] = {"kind": "DAY_BEFORE_YESTERDAY", "evidence": expression.evidence.model_dump()}
    return CompletionFixture(json.dumps(modified, ensure_ascii=False))
