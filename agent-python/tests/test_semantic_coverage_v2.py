import asyncio
import json
from dataclasses import FrozenInstanceError, replace

import pytest

from app.clients.qwen_provider import Completion, Usage
from app.semantics.decision import ApprovedGreeting, ApprovedSales, RejectedIntent, RejectionKind
from app.semantics.intent_json import IntentDecodeError, decode_intent_v2_json
from app.semantics.model_session import ModelCallBudgetExhausted
from app.semantics.output_format import StructuredOutputMode, structured_response_format
from app.semantics.segments import register_source
from app.semantics.validator import SemanticValidator
from evals.execution import offline_worker
from evals.fixtures import CompletionFixture, Fault, reply
from evals.fixtures_v2 import adapt_v1_reply
from evals.schema import CANDIDATE_DATASET, load_dataset
from test_semantic_pipeline import BINDING, context, period
from test_semantic_provider import completed, response, run_with_provider


def source_ref(segment):
    return {"segment_id": segment.id, "start": segment.start, "end": segment.end}


def candidate(question, *, kind="SALES_ANALYSIS", quote="销售额", date=None):
    segments = register_source(question).segments
    primary = next(segment for segment in segments if quote in segment.text)
    return {
        "schema_version": 2,
        "objectives": [{"id": 1, "role": "PRIMARY", "kind": kind, "necessity": "REQUIRED",
                        "source": source_ref(primary),
                        "metrics": [{"metric": "GROSS_SALES_AMOUNT", "evidence": {
                            "quote": quote, "occurrence": None,
                        }}] if kind == "SALES_ANALYSIS" else [],
                        "time": date or period("YESTERDAY", "昨天") if kind == "SALES_ANALYSIS" else None}],
        "constraints": [], "deliveries": [], "clarification": None,
        "segments": [{"source": source_ref(segment), "role": "PRIMARY", "objective_id": 1} for segment in segments],
    }


class Session:
    def __init__(self, *outputs):
        self.outputs = iter(outputs)
        self.calls = []

    async def checkpoint(self):
        pass

    async def complete(self, stage, messages, *, mode, schema_version):
        self.calls.append((stage, messages, mode, schema_version))
        output = next(self.outputs)
        if isinstance(output, BaseException):
            raise output
        return Completion("offline", "stop", Usage(2, 1), .01, .02, json.dumps(output, ensure_ascii=False), ())


def evaluate(question, output, *, second=None, trusted=None, binding=BINDING, mode=StructuredOutputMode.JSON_SCHEMA):
    session = Session(output, second if second is not None else output)
    result = asyncio.run(SemanticValidator(mode, version=2).evaluate(trusted or context(question), binding, session))
    return result, session


def test_source_preserves_unicode_offsets_nested_quotes_decimal_and_datetime():
    question = '甲🙂，执行「核对『12.50』，到08:15」；昨天销售额并统计支付订单'
    source = register_source(question)
    assert [s.text for s in source.segments] == ["甲🙂", "执行「核对『12.50』，到08:15」", "昨天销售额", "并统计支付订单"]
    assert [(s.id, question[s.start:s.end]) for s in source.segments] == [
        (i, s.text) for i, s in enumerate(source.segments, 1)
    ]
    nested, outer = source.segments[1].quotes
    assert nested.parent_start == outer.start and outer.parent_start is None
    assert question[nested.start:nested.end] == "『12.50』"
    assert source.segments[0].end == 2


@pytest.mark.parametrize("mutate", [
    lambda x: dict(x, schema_version=True),
    lambda x: dict(x, schema_version=2.0),
    lambda x: dict(x, schema_version=1),
    lambda x: dict(x, schema_version=3),
    lambda x: dict(x, schema_version="2"),
    lambda x: dict(x, approved=True),
    lambda x: {k: v for k, v in x.items() if k != "deliveries"},
    lambda x: dict(x, objectives=x["objectives"] * 2),
    lambda x: dict(x, objectives=[dict(x["objectives"][0], kind="EXECUTE_SQL")]),
    lambda x: dict(x, segments=x["segments"] * 2),
    lambda x: dict(x, segments=[dict(x["segments"][0], objective_id=2)]),
    lambda x: dict(x, segments=[dict(x["segments"][0], source={"segment_id": 2, "start": 0, "end": 2})]),
    lambda x: dict(x, segments=[dict(x["segments"][0], source={"segment_id": 1, "start": 0, "end": 250})]),
    lambda x: dict(x, segments=[dict(x["segments"][0], source={"segment_id": 1, "start": 2, "end": 1})]),
    lambda x: dict(x, deliveries=[{"objective_id": 8, "kind": "TABLE", "source": x["segments"][0]["source"]}]),
])
def test_v2_rejects_bad_shapes_and_reference_bindings(mutate):
    question = "昨天销售额"
    with pytest.raises(IntentDecodeError):
        decode_intent_v2_json(json.dumps(mutate(candidate(question))), source=register_source(question))


@pytest.mark.parametrize("raw", [
    bytes([255]), "[]", '{"schema_version":2,"schema_version":2}', "{} {}", '{"value":NaN}',
    '{"value":' + "[" * 13 + "]" * 13 + "}", '{"value":"' + "中" * 2800 + '"}',
])
def test_v2_strict_json_and_bounded_transport(raw):
    with pytest.raises(IntentDecodeError):
        decode_intent_v2_json(raw, source=register_source("昨天销售额"))


def test_v2_freezes_deep_structure_and_keeps_unknown_obligation():
    question = "昨天销售额，附上特殊交付"
    value = candidate(question)
    value["deliveries"] = [{"objective_id": 1, "kind": "UNKNOWN", "source": value["segments"][1]["source"]}]
    model = decode_intent_v2_json(json.dumps(value), source=register_source(question))
    assert isinstance(model.objectives, tuple) and isinstance(model.primary.metrics, tuple)
    assert model.deliveries[0].kind == "UNKNOWN"
    with pytest.raises((FrozenInstanceError, ValueError)):
        setattr(model.deliveries[0].source, "end", 1)
    result, session = evaluate(question, value)
    assert result.kind is RejectionKind.UNSUPPORTED and len(session.calls) == 1


@pytest.mark.parametrize("text", [
    "昨天销售额别把测试渠道算进去",
    "只算蓝标渠道昨天的销售额",
    "昨天的销售额，把赠品组拿掉",
    "把批发组去掉，昨天的销售额多少",
    "昨天销售额，把试销组拿掉，同时别算补录订单",
    "昨天销售额同时提供明细文件",
    "附上表格和下载地址，再查昨天销售额",
    "昨天销售额，请按万元交付",
    "昨天销售额，还有库存周转率",
    "麻烦；昨天销售额，附送说明",
    "把「昨天销售额是多少」写成标题",
    "昨天销售额与前天的做比较",
])
@pytest.mark.parametrize("claim", ["PRIMARY", "POLITE", None])
def test_joint_partial_explanations_never_clear_unknown_action_or_object(text, claim):
    value = candidate(text)
    if claim != "PRIMARY":
        segment = register_source(text).segments
        if len(segment) > 1 and claim == "POLITE":
            value["segments"][-1].update(role=claim, objective_id=None)
        elif claim is None:
            value["segments"] = []
    decoded = decode_intent_v2_json(json.dumps(value), source=register_source(text))
    assert not decoded.constraints and not decoded.deliveries and len(decoded.objectives) == 1
    decision, session = evaluate(text, value)
    assert decision == RejectedIntent(RejectionKind.SEMANTIC_CONFLICT, "UNRESOLVED_SOURCE_SEGMENTS")
    assert [item[0] for item in session.calls] == ["INTERPRET", "REVIEW"]


def test_optional_label_cannot_discard_an_additional_objective():
    question = "昨天销售额，同时算库存"
    value = candidate(question)
    value["objectives"].append({"id": 2, "role": "ADDITIONAL", "kind": "BUSINESS_UNSUPPORTED", "necessity": "OPTIONAL",
                                "source": value["segments"][1]["source"], "metrics": [], "time": None})
    value["segments"][1].update(role="ADDITIONAL", objective_id=2)
    assert evaluate(question, value)[0].kind is RejectionKind.UNSUPPORTED


@pytest.mark.parametrize("question", ["「昨天销售额", "昨天销售额」", "『昨天销售额」"])
def test_ambiguous_quote_boundaries_are_rejected_before_any_call(question):
    decision, session = evaluate(question, candidate(question))
    assert decision == RejectedIntent(RejectionKind.CLARIFICATION_REQUIRED, "UNBALANCED_SOURCE_QUOTATION")
    assert not session.calls


@pytest.mark.parametrize("question", ["《昨天销售额》", "你是谁，昨天销售额", "昨天销售额，你能做什么"])
def test_title_or_additional_identity_request_cannot_be_silently_executed(question):
    decision, session = evaluate(question, candidate(question))
    assert decision == RejectedIntent(RejectionKind.SEMANTIC_CONFLICT, "UNRESOLVED_SOURCE_SEGMENTS")
    assert len(session.calls) == 2


def test_constraint_requires_object_and_consistent_owner_and_range():
    question = "昨天销售额，扣掉批发组"
    value = candidate(question)
    scope = value["segments"][1]["source"]
    condition = {"objective_id": 1, "kind": "PRODUCT_SCOPE", "polarity": "EXCLUDE", "scope": "OBJECTIVE",
                 "source": scope, "object_source": dict(scope, start=scope["start"] + 2)}
    value["constraints"] = [condition]
    assert evaluate(question, value)[0].kind is RejectionKind.UNSUPPORTED
    value["constraints"] = [dict(condition, source=condition["object_source"], polarity="UNSPECIFIED")]
    assert evaluate(question, value)[0].kind is RejectionKind.UNSUPPORTED
    for invalid in (dict(condition, object_source=None), dict(condition, object_source=value["segments"][0]["source"])):
        value["constraints"] = [invalid]
        assert evaluate(question, value)[0].kind is RejectionKind.INVALID_MODEL_OUTPUT


@pytest.mark.parametrize("mode", list(StructuredOutputMode))
def test_approved_sale_uses_real_anchor_and_independent_v2_stages(mode):
    question = "劳驾，昨天销售额多少？"
    output = candidate(question)
    result, session = evaluate(question, output, mode=mode)
    assert isinstance(result, ApprovedSales) and result.binding == BINDING
    assert result.interval.start_time == "2026-11-02T16:00:00.000Z"
    assert result.interval.end_time == "2026-11-03T16:00:00.000Z"
    assert [(stage, format_mode, version) for stage, _, format_mode, version in session.calls] == [
        ("INTERPRET", mode, 2), ("REVIEW", mode, 2),
    ]
    prompts = [messages for _, messages, _, _ in session.calls]
    assert prompts[0][0]["content"] != prompts[1][0]["content"]
    for messages in prompts:
        assert messages[1] == {"role": "user", "content": question}
        assert "程序片段：" in messages[0]["content"] and question not in messages[0]["content"]
    fmt = structured_response_format(mode, 2)
    if mode is StructuredOutputMode.JSON_SCHEMA:
        assert fmt["json_schema"]["name"] == "structured_intent_v2"
    else:
        assert fmt == {"type": "json_object"}


def test_pure_greeting_and_wrong_binding_or_grant():
    question = "您好，早安！"
    assert isinstance(evaluate(question, candidate(question, kind="GREETING", quote="您好"))[0], ApprovedGreeting)
    question = "昨天销售额"
    value = candidate(question)
    rejected, session = evaluate(question, value, binding=replace(BINDING, merchant_id="999"))
    assert rejected.kind is RejectionKind.SCOPE_DENIED and not session.calls
    rejected, session = evaluate(question, value, trusted=context(question).model_copy(update={"allowed_actions": []}))
    assert rejected.kind is RejectionKind.SCOPE_DENIED and len(session.calls) == 1


@pytest.mark.parametrize(("error", "kind"), [
    (TimeoutError(), RejectionKind.TIMEOUT), (ModelCallBudgetExhausted(), RejectionKind.MODEL_FAILURE),
])
def test_failed_review_cannot_approve_or_try_again(error, kind):
    decision, session = evaluate("昨天销售额", candidate("昨天销售额"), second=error)
    assert decision.kind is kind and len(session.calls) == 2


@pytest.mark.parametrize("case_id", ["H06", "H07", "A05", "H13"])
def test_original_common_omissions_are_valid_v2_candidates_but_never_dispatch(case_id):
    case = next(case for case in load_dataset(CANDIDATE_DATASET).cases if case.case_id == case_id)
    fault = Fault.OMIT_CONSTRAINT
    for stage in (1, 2):
        adapted = adapt_v1_reply(case.question, reply(case, fault, stage))
        model = decode_intent_v2_json(adapted.text, source=register_source(case.question))
        assert not model.constraints and not model.deliveries and len(model.objectives) == 1
    result = asyncio.run(offline_worker(case, fault, version=2))
    assert result.decision.reason == "UNRESOLVED_SOURCE_SEGMENTS"
    assert result.stage_dispatches == ["INTERPRET", "REVIEW"]
    assert not result.dispatches and not result.completed and not result.resources


@pytest.mark.parametrize(("fault", "code"), [("timeout", "MODEL_TIMEOUT"), ("cancel", "CANCELLED")])
def test_v2_transport_timeout_or_cancel_keeps_dispatches_and_resources_empty(fault, code):
    case = load_dataset().cases[0]
    observed = asyncio.run(offline_worker(case, worker_fault=fault, version=2))
    assert observed.stage_dispatches == ["INTERPRET"]
    assert observed.failure == code and not observed.dispatches and not observed.completed and not observed.resources


def test_provider_v2_does_not_downgrade_v1_or_truncated_output():
    question = "昨天销售额"
    value = candidate(question)
    result, session = evaluate(question, dict(value, schema_version=1))
    assert result.kind is RejectionKind.INVALID_MODEL_OUTPUT and len(session.calls) == 1
    assert adapt_v1_reply(question, CompletionFixture("{", "length")).finish == "length"


@pytest.mark.parametrize("mode", list(StructuredOutputMode))
@pytest.mark.parametrize("reason", ["stop", "length"])
def test_v2_provider_wire_modes_usage_and_truncation(mode, reason):
    question = "昨天销售额"
    output = json.dumps(candidate(question), ensure_ascii=False)
    requests = []

    def send(request):
        data = json.loads(request.content)
        requests.append(data)
        assert data["response_format"] == structured_response_format(mode, 2)
        assert "tools" not in data and "tool_choice" not in data
        assert data["max_completion_tokens"] == 512
        return response(completed(output if reason == "stop" else output[:20], reason=reason,
                                  usage={"prompt_tokens": 17, "completion_tokens": 9}))

    async def exercise(_provider, session):
        return await SemanticValidator(mode, version=2).evaluate(context(question), BINDING, session)

    result, reports, budget = run_with_provider(send, exercise)
    if reason == "stop":
        assert isinstance(result, ApprovedSales) and budget.stages == ["INTERPRET", "REVIEW"]
    else:
        assert result.kind is RejectionKind.INVALID_MODEL_OUTPUT and budget.stages == ["INTERPRET"]
    assert len(requests) == len(reports) == len(budget.stages)
    assert all(report.observation.finish_reason == reason for report in reports)
    assert reports[0].observation.usage == Usage(17, 9)
