import hashlib
import json
import re
from pathlib import Path
from typing import get_args

import pytest
from pydantic import ValidationError

from app.semantics.decision import ApprovedGreeting, ApprovedSales, RejectedIntent, RejectionKind
from app.semantics.intent_json import IntentDecodeError, decode_intent_v2_json
from app.semantics.intent_v2 import SegmentClaim, SegmentRole
from app.semantics.output_format import StructuredOutputMode, structured_response_format
from app.semantics.segments import register_source
from app.semantics.validator import SemanticValidator
from test_semantic_coverage_v2 import candidate, evaluate
from test_semantic_pipeline import BINDING, context
from test_semantic_provider import completed, response, run_with_provider

_D1 = Path(__file__).with_name("semantic_v2_d1_invalid_greeting.json")
_EXAMPLE = re.compile(r"^示例原文：(.+)\n示例候选：(.+)$", re.MULTILINE)


def d1_candidate():
    return json.loads(_D1.read_bytes())


@pytest.mark.parametrize("mode", list(StructuredOutputMode))
@pytest.mark.parametrize("rejected_stage", ["INTERPRET", "REVIEW"])
def test_d1_failure_remains_invalid_at_either_stage(mode, rejected_stage):
    frozen = _D1.read_bytes()
    assert hashlib.sha256(frozen).hexdigest() == "d416fff4bb196605334ebfa260175ab20fe4393d5fd747880e6c66f01a49f39d"
    with pytest.raises(IntentDecodeError):
        decode_intent_v2_json(frozen, source=register_source("你好"))

    valid = d1_candidate()
    valid["segments"][0]["role"] = "PRIMARY"
    sent = []

    def handler(request):
        sent.append(json.loads(request.content))
        stage = "INTERPRET" if len(sent) == 1 else "REVIEW"
        text = frozen.decode() if stage == rejected_stage else json.dumps(valid, ensure_ascii=False)
        return response(completed(text))

    async def exercise(_provider, session):
        return await SemanticValidator(mode, version=2).evaluate(context("你好"), BINDING, session)

    decision, _, budget = run_with_provider(handler, exercise)
    assert decision == RejectedIntent(RejectionKind.INVALID_MODEL_OUTPUT, "INVALID_STRUCTURED_INTENT")
    stages = ["INTERPRET"] if rejected_stage == "INTERPRET" else ["INTERPRET", "REVIEW"]
    assert budget.stages == stages and len(sent) == len(stages)
    assert all(request["response_format"] == structured_response_format(mode, 2) for request in sent)


def test_null_binding_alone_cannot_turn_the_d1_candidate_into_a_greeting():
    value = d1_candidate()
    value["segments"][0]["objective_id"] = None
    decode_intent_v2_json(json.dumps(value), source=register_source("你好"))
    decision, session = evaluate("你好", value)
    assert decision == RejectedIntent(RejectionKind.SEMANTIC_CONFLICT, "UNRESOLVED_SOURCE_SEGMENTS")
    assert [call[0] for call in session.calls] == ["INTERPRET", "REVIEW"]


@pytest.mark.parametrize("mode", list(StructuredOutputMode))
def test_provider_sends_shared_v2_role_contract_and_independent_review(mode):
    valid = d1_candidate()
    valid["objectives"][0]["id"] = 7
    valid["segments"][0].update(role="PRIMARY", objective_id=7)
    bodies = []

    def handler(request):
        bodies.append(json.loads(request.content))
        return response(completed(json.dumps(valid, ensure_ascii=False)))

    async def exercise(_provider, session):
        return await SemanticValidator(mode, version=2).evaluate(context("你好"), BINDING, session)

    decision, reports, budget = run_with_provider(handler, exercise)
    assert decision == ApprovedGreeting(BINDING)
    assert budget.stages == [report.stage for report in reports] == ["INTERPRET", "REVIEW"]
    first, second = (body["messages"][0]["content"] for body in bodies)
    assert first.startswith("从头分解") and second.startswith("独立审查")
    shared = first[first.index("按 Structured Intent v2"):]
    assert second[second.index("按 Structured Intent v2"):] == shared
    assert "纯问候的主体用 PRIMARY，关联 GREETING 目标" in shared
    assert "POLITE" in shared and "objective_id 必须为 null" in shared
    assert "QUOTATION 和 UNKNOWN 可使用 null 或关联目标" in shared
    assert "时间（含日期终点）、限定和交付都不能标为 POLITE" in shared
    for body in bodies:
        assert body["response_format"] == structured_response_format(mode, 2)
        assert body["stream"] is True and "tools" not in body
        assert [m["role"] for m in body["messages"]] == ["system", "user"]
        assert body["messages"][1]["content"] == "你好"
        assert '"objective_id":7' not in body["messages"][0]["content"]
    examples = _EXAMPLE.findall(shared)
    assert [question for question, _ in examples] == ["你好", "您好，帮我查一下昨天的销售额。"]
    for (question, raw), expected in zip(examples, (ApprovedGreeting, ApprovedSales), strict=True):
        decoded = decode_intent_v2_json(raw, source=register_source(question))
        decision, _ = evaluate(question, json.loads(raw))
        assert isinstance(decision, expected)
        if isinstance(decision, ApprovedSales):
            assert decoded.segments[0].role == "POLITE" and decoded.segments[0].objective_id is None
            assert decision.interval.start_time == "2026-11-02T16:00:00.000Z"
            assert decision.interval.end_time == "2026-11-03T16:00:00.000Z"


@pytest.mark.parametrize("role", (*get_args(SegmentRole), "UNKNOWN_ROLE"))
@pytest.mark.parametrize("objective_id", [None, 1])
def test_runtime_role_binding_matrix(role, objective_id):
    payload = {"source": {"segment_id": 1, "start": 0, "end": 2}, "role": role, "objective_id": objective_id}
    allowed = ((role == "POLITE" and objective_id is None)
               or role in {"QUOTATION", "UNKNOWN"}
               or (role in get_args(SegmentRole) and role != "POLITE" and objective_id is not None))
    if allowed:
        assert SegmentClaim.model_validate(payload).model_dump() == payload
    else:
        with pytest.raises(ValidationError):
            SegmentClaim.model_validate(payload)


def test_compound_greeting_and_unknown_objective_binding():
    question = "您好，早安！"
    value = candidate(question, kind="GREETING", quote="您好")
    assert evaluate(question, value)[0] == ApprovedGreeting(BINDING)
    value["segments"][1]["objective_id"] = 2
    result, session = evaluate(question, value)
    assert result == RejectedIntent(RejectionKind.INVALID_MODEL_OUTPUT, "INVALID_STRUCTURED_INTENT")
    assert len(session.calls) == 1


@pytest.mark.parametrize(("suffix", "expected"), [
    ("别算补录的订单", "UNRESOLVED_SOURCE_SEGMENTS"),
    ("附一张走势图", "UNRESOLVED_SOURCE_SEGMENTS"),
    ("截至此刻", "TIME_EVIDENCE_CONFLICT"),
])
@pytest.mark.parametrize("role", ["POLITE", "PRIMARY"])
def test_substantive_obligations_cannot_be_discarded_as_politeness(suffix, expected, role):
    question = "昨天销售额，" + suffix
    value = candidate(question)
    value["segments"][1].update(role=role, objective_id=None if role == "POLITE" else 1)
    decision, session = evaluate(question, value)
    assert decision == RejectedIntent(RejectionKind.SEMANTIC_CONFLICT, expected)
    assert [call[0] for call in session.calls] == ["INTERPRET", "REVIEW"]
