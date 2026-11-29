"""离线复演真实批次已诊断出的 v2 契约错误。"""

import json
from typing import get_args

import pytest
from pydantic import ValidationError

from app.semantics.decision import ApprovedSales, RejectedIntent, RejectionKind
from app.semantics.intent import ConstraintKind
from app.semantics.intent_json import IntentDecodeError, decode_intent_v2_json
from app.semantics.intent_v2 import ConstraintV2, StructuredIntentV2
from app.semantics.output_format import StructuredOutputMode, structured_response_format
from app.semantics.segments import register_source
from app.semantics.validator import SemanticValidator
from evals.execution import context_for
from evals.fixtures import reply
from evals.fixtures_v2 import adapt_v1_reply
from evals.schema import load_dataset
from test_semantic_coverage_v2 import candidate, evaluate, source_ref
from test_semantic_pipeline import BINDING, period
from test_semantic_provider import completed, response, run_with_provider

CASES = {case.case_id: case for case in load_dataset().cases}
MODE = StructuredOutputMode.JSON_OBJECT


def fixture(case_id):
    case = CASES[case_id]
    return case, json.loads(adapt_v1_reply(case.question, reply(case, None, 1)).text)


def trusted(case):
    return context_for(case).model_copy(update={"requestId": BINDING.request_id})


@pytest.mark.parametrize("case_id", ["H01", "H04"])
def test_review_coordinate_overrun_stays_rejected(case_id):
    case, first = fixture(case_id)
    _, second = fixture(case_id)
    second["objectives"][0]["source"]["end"] += 1
    result, session = evaluate(case.question, first, second=second, trusted=trusted(case), mode=MODE)
    assert result == RejectedIntent(RejectionKind.INVALID_MODEL_OUTPUT, "INVALID_STRUCTURED_INTENT")
    assert [call[0] for call in session.calls] == ["INTERPRET", "REVIEW"]
    decision, _ = evaluate(case.question, first, trusted=trusted(case), mode=MODE)
    assert isinstance(decision, ApprovedSales) and decision.interval == case.expected_interval


def test_unicode_half_open_coordinates_and_common_sdk_prompt():
    question = "您好🙂，昨天的销售额。"
    source = register_source(question)
    first, second = source.segments
    assert (first.start, first.end, second.start, second.end) == (0, 3, 4, 10)
    valid = candidate(question)
    too_far = candidate(question)
    too_far["objectives"][0]["source"]["end"] += 1
    with pytest.raises(IntentDecodeError):
        decode_intent_v2_json(json.dumps(too_far), source=source)
    decoded = decode_intent_v2_json(json.dumps(valid), source=source)
    assert question[decoded.primary.source.start:decoded.primary.source.end] == "昨天的销售额"

    sent = []
    correct, payload = fixture("H01")

    def handler(request):
        sent.append(json.loads(request.content))
        return response(completed(json.dumps(payload, ensure_ascii=False)))

    async def exercise(_provider, session):
        return await SemanticValidator(MODE, version=2).evaluate(trusted(correct), BINDING, session)

    result, reports, budget = run_with_provider(handler, exercise)
    assert isinstance(result, ApprovedSales) and result.interval == correct.expected_interval
    assert budget.stages == [report.stage for report in reports] == ["INTERPRET", "REVIEW"]
    prompts = [item["messages"][0]["content"] for item in sent]
    assert prompts[0].startswith("从头分解") and prompts[1].startswith("独立审查")
    policies = [prompt[prompt.index("按 Structured Intent v2"):] for prompt in prompts]
    assert policies[0] == policies[1]
    assert all([m["content"] for m in item["messages"]][1:] == [correct.question] for item in sent)
    for rule in ("片段 start ≤ start < end ≤ 片段 end", "直接复制该片段的 start 和 end", "end 不加一",
                 "只有这两类允许 object_source 为 null", "询问已付款订单是业务指标", "「的」不是独立任务",
                 "「报一下营收」「告诉我销售额」是查询并返回数值", "「生成独立销售报告」是 REPORT"):
        assert rule in policies[0]


def test_constraint_object_rules_survive_schema_projection():
    local = StructuredIntentV2.model_json_schema()
    exported = structured_response_format(StructuredOutputMode.JSON_SCHEMA, 2)
    vendor_branches = exported["json_schema"]["schema"]["properties"]["constraints"]["items"]["anyOf"]
    local_branches = local["$defs"]["ConstraintV2"]["anyOf"]
    for branches in (local_branches, vendor_branches):
        known, optional = branches
        assert set(optional["properties"]["kind"]["enum"]) == {"OTHER", "UNKNOWN"}
        assert set(known["properties"]["kind"]["enum"]) == set(get_args(ConstraintKind)) - {"OTHER"}
        assert all(branch["additionalProperties"] is False and "object_source" in branch["required"]
                   for branch in branches)
    assert "$ref" in local_branches[0]["properties"]["object_source"]
    assert vendor_branches[0]["properties"]["object_source"]["type"] == "object"
    assert {item["type"] for item in vendor_branches[1]["properties"]["object_source"]["anyOf"]} == {"null", "object"}


@pytest.mark.parametrize("case_id", ["H02", "H03", "H08"])
def test_invented_objectless_constraint_cannot_approve(case_id):
    case, payload = fixture(case_id)
    ref = payload["objectives"][0]["source"]
    payload["constraints"] = [dict(objective_id=1, kind="EXCLUSION", polarity="EXCLUDE", scope="OBJECTIVE",
                                   source=ref, object_source=None)]
    bad = evaluate(case.question, payload, trusted=trusted(case), mode=MODE)[0]
    assert bad == RejectedIntent(RejectionKind.INVALID_MODEL_OUTPUT, "INVALID_STRUCTURED_INTENT")
    payload["constraints"][0]["kind"] = "UNKNOWN"
    assert evaluate(case.question, payload, trusted=trusted(case), mode=MODE)[0] == RejectedIntent(
        RejectionKind.UNSUPPORTED, "UNSUPPORTED_V2_OBLIGATION",
    )
    _, ordinary = fixture(case_id)
    approved = evaluate(case.question, ordinary, trusted=trusted(case), mode=MODE)[0]
    assert isinstance(approved, ApprovedSales) and approved.interval == case.expected_interval


@pytest.mark.parametrize("polarity", ["INCLUDE", "EXCLUDE"])
def test_constraint_object_has_reference_and_owner(polarity):
    text = "昨天的销售额，排除员工内购"
    source = register_source(text)
    ref = source_ref(source.segments[1])
    obj = dict(ref, start=ref["start"] + 2)
    constraint = dict(objective_id=1, kind="EXCLUSION", polarity=polarity, scope="OBJECTIVE",
                      source=ref, object_source=obj)
    assert ConstraintV2.model_validate(constraint).polarity == polarity
    with pytest.raises(ValidationError):
        ConstraintV2.model_validate(dict(constraint, object_source=source_ref(source.segments[0])))
    payload = candidate(text)
    payload["constraints"] = [dict(constraint, objective_id=2)]
    with pytest.raises(IntentDecodeError):
        decode_intent_v2_json(json.dumps(payload), source=source)
    payload["constraints"] = [constraint]
    assert evaluate(text, payload, mode=MODE)[0] == RejectedIntent(RejectionKind.UNSUPPORTED, "UNSUPPORTED_V2_OBLIGATION")


def test_h05_reporting_a_value_needs_no_report_obligation():
    case, payload = fixture("H05")
    decision, _ = evaluate(case.question, payload, trusted=trusted(case), mode=MODE)
    assert isinstance(decision, ApprovedSales) and decision.interval == case.expected_interval
    index = case.question.index("报")
    payload["deliveries"] = [dict(objective_id=1, kind="REPORT", source=dict(segment_id=1, start=index, end=index + 1))]
    # 不改写不确定模型候选，真正的改进是给模型明确的契约。
    assert evaluate(case.question, payload, trusted=trusted(case), mode=MODE)[0] == RejectedIntent(
        RejectionKind.UNSUPPORTED, "UNSUPPORTED_V2_OBLIGATION",
    )


@pytest.mark.parametrize(("suffix", "kind"), [("生成独立销售报告", "REPORT"), ("导出文件", "FILE")])
def test_real_deliverable_cannot_be_ignored(suffix, kind):
    question = "昨天的销售额，" + suffix
    payload = candidate(question)
    assert evaluate(question, payload, mode=MODE)[0] == RejectedIntent(
        RejectionKind.SEMANTIC_CONFLICT, "UNRESOLVED_SOURCE_SEGMENTS",
    )
    payload["deliveries"] = [dict(objective_id=1, kind=kind, source=source_ref(register_source(question).segments[1]))]
    assert evaluate(question, payload, mode=MODE)[0] == RejectedIntent(
        RejectionKind.UNSUPPORTED, "UNSUPPORTED_V2_OBLIGATION",
    )


def test_h09_unknown_particle_between_grounded_date_and_metric():
    case, first = fixture("H09")
    _, second = fixture("H09")
    second["segments"] = [
        dict(source=dict(segment_id=1, start=0, end=3), role="TIME", objective_id=1),
        dict(source=dict(segment_id=1, start=3, end=4), role="UNKNOWN", objective_id=None),
        dict(source=dict(segment_id=1, start=4, end=7), role="METRIC", objective_id=1),
    ]
    decision, _ = evaluate(case.question, first, second=second, trusted=trusted(case), mode=MODE)
    assert isinstance(decision, ApprovedSales) and decision.interval == case.expected_interval


def test_h15_grounded_query_preface_can_be_a_separate_polite_claim():
    case, first = fixture("H15")
    _, second = fixture("H15")
    original = source_ref(register_source(case.question).segments[0])
    assert original == dict(segment_id=1, start=0, end=16)
    first["objectives"][0]["source"] = dict(original, start=2)
    first["segments"] = [
        dict(source=dict(original, end=2), role="POLITE", objective_id=None),
        dict(source=dict(original, start=2), role="PRIMARY", objective_id=1),
    ]
    second["objectives"][0]["source"] = original
    second["segments"] = [dict(source=original, role="PRIMARY", objective_id=1)]
    result, session = evaluate(case.question, first, second=second, trusted=trusted(case), mode=MODE)
    assert isinstance(result, ApprovedSales) and result.interval == case.expected_interval
    assert [call[0] for call in session.calls] == ["INTERPRET", "REVIEW"]


@pytest.mark.parametrize("text", [
    "帮我删除昨天的销售额",
    "帮我核对昨天的销售额并导出文件",
    "帮我核对昨天排除测试渠道的销售额",
    "帮我核对昨天到此刻的销售额",
])
def test_assisted_query_label_cannot_discard_business_content(text):
    payload = candidate(text)
    primary = payload["objectives"][0]
    source = register_source(text)
    primary["source"] = dict(source_ref(source.segments[0]), start=2)
    payload["segments"][0]["source"] = primary["source"]
    payload["segments"].insert(0, dict(
        source=dict(segment_id=1, start=0, end=2), role="POLITE", objective_id=None,
    ))
    decision, _ = evaluate(text, payload, mode=MODE)
    assert isinstance(decision, RejectedIntent)


def test_h18_sdk_both_stages_use_only_registered_ids_and_reject_unknown_review():
    case, valid = fixture("H18")
    _, invalid_review = fixture("H18")
    # 归档仅保存 unknown_segment 诊断，以代表性未登记段 ID 复现同一拒绝。
    invalid_review["objectives"][0]["source"]["segment_id"] = 2
    sent = []

    def handler(request):
        sent.append(json.loads(request.content))
        payload = valid if len(sent) == 1 else invalid_review
        return response(completed(json.dumps(payload, ensure_ascii=False)))

    async def exercise(_provider, session):
        return await SemanticValidator(MODE, version=2).evaluate(trusted(case), BINDING, session)

    result, reports, budget = run_with_provider(handler, exercise)
    assert result == RejectedIntent(RejectionKind.INVALID_MODEL_OUTPUT, "INVALID_STRUCTURED_INTENT")
    assert budget.stages == [report.stage for report in reports] == ["INTERPRET", "REVIEW"]
    prompts = [req["messages"][0]["content"] for req in sent]
    assert all("示例的 ID 和偏移不得沿用" in message for message in prompts)
    assert all("本轮可引用片段 ID：[1]" in message for message in prompts)
    assert prompts[0][prompts[0].index("按 Structured Intent v2"):] == prompts[1][
        prompts[1].index("按 Structured Intent v2"):]
    assert all(req["response_format"] == {"type": "json_object"} and "tools" not in req for req in sent)
    decision, _ = evaluate(case.question, valid, trusted=trusted(case), mode=MODE)
    assert isinstance(decision, ApprovedSales) and decision.interval == case.expected_interval


@pytest.mark.parametrize("case_id", ["H13", "H14", "H16", "H17", "H19", "H20"])
def test_remaining_observed_holdout_accepts_frozen_correct_candidates(case_id):
    case, valid = fixture(case_id)
    decision, _ = evaluate(case.question, valid, trusted=trusted(case), mode=MODE)
    assert isinstance(decision, ApprovedSales) and decision.interval == case.expected_interval


@pytest.mark.parametrize("substance", ["客户的", "仅退款", "排除员工内购", "导出报告"])
def test_unknown_role_never_hides_substantive_infix(substance):
    question = "昨天" + substance + "销售额"
    payload = candidate(question, date=period("YESTERDAY", "昨天"))
    middle = 2 + len(substance)
    payload["segments"] = [
        dict(source=dict(segment_id=1, start=0, end=2), role="TIME", objective_id=1),
        dict(source=dict(segment_id=1, start=2, end=middle), role="UNKNOWN", objective_id=None),
        dict(source=dict(segment_id=1, start=middle, end=len(question)), role="METRIC", objective_id=1),
    ]
    assert evaluate(question, payload, mode=MODE)[0] == RejectedIntent(
        RejectionKind.SEMANTIC_CONFLICT, "UNRESOLVED_SOURCE_SEGMENTS",
    )
