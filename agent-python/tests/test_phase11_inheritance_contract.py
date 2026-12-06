"""Phase 11 续问继承契约：REVIEW 不得把合法继承误判为遗漏。"""

import asyncio
import json

from app.clients.qwen_provider import Completion, Usage
from app.semantics.trusted_context import (
    _REVIEW_PROMPT, _input_upper_bound, _json, _turn_messages, evaluate_turn,
)
from test_context_sales import GROSS, COUNT, OLD_INTERVAL, _context, _evidence, _proposal, _snapshot
from test_phase11_archived_replay import _context_with_source


ANCHOR = "2026-11-04T08:15:20.123Z"
A2_INTERVAL = {"start_time": "2026-11-01T16:00:00.000Z", "end_time": "2026-11-02T16:00:00.000Z",
               "time_zone": "Asia/Shanghai"}
A1_INTERVAL = {"start_time": "2026-11-02T16:00:00.000Z", "end_time": "2026-11-03T16:00:00.000Z",
               "time_zone": "Asia/Shanghai"}
SUPPORTED = {"verdict": "SUPPORTED", "fields": []}


class Session:
    def __init__(self, interpret, review):
        self.interpret, self.review = interpret, review
        self.calls = []

    async def checkpoint(self):
        pass

    async def complete(self, stage, messages, *, mode, schema_version):
        self.calls.append((stage, messages))
        payload = self.interpret if stage == "INTERPRET" else self.review
        return Completion("qwen3.7-plus", "stop", Usage(250, 100), 0.0, 0.0,
                          json.dumps(payload, ensure_ascii=False), ())


def _run(current, interpret, review):
    session = Session(interpret, review)
    decision = asyncio.run(evaluate_turn(current, current.verified_turn(), session))
    return decision, session


def _source(execution, user_seq, digest):
    return {"execution_id": execution, "user_message_id": "78" + user_seq, "user_seq": user_seq,
            "topic_root_execution_id": "4945", "schema_version": 1,
            "policy_version": "paid-at-gross-v1", "digest": digest * 64}


def _approved(metric, interval):
    return {"metrics": [metric], "interval": interval, "basis": "PAID_AT_GROSS"}


def _a2_context():
    return _context_with_source("那前天呢？", ANCHOR, _source("4945", "1", "d"),
                                _approved(GROSS, A1_INTERVAL))


def _a2_candidate():
    return {"intent": "BUSINESS_ANALYTICS", "relation": "CONTINUE",
            "relation_evidence": {"quote": "前天", "occurrence": None}, "metric": None,
            "time": {"quote": "前天", "occurrence": None}, "negated_time": None,
            "has_other_conditions": False}


def test_a_archived_a2_inherits_gross_and_replaces_time_even_when_review_flags_metric():
    decision, session = _run(_a2_context(), _a2_candidate(),
                             {"verdict": "CONFLICT", "fields": ["metric"]})
    assert decision.outcome == "SALES"
    assert decision.context.metrics == (GROSS,)
    assert decision.context.interval.model_dump(mode="json") == A2_INTERVAL
    assert decision.source_execution_id == "4945"
    reviewed = json.loads(session.calls[1][1][1]["content"])["candidate"]
    assert reviewed["metric"] is None and reviewed["time"]["quote"] == "前天"
    assert reviewed["relation_evidence"] == {"quote": "那", "occurrence": None}


def test_b_a3_replaces_the_metric_and_inherits_the_a2_interval():
    current = _context_with_source("不对，我想看付款订单数。", ANCHOR, _source("4946", "3", "e"),
                                   _approved(GROSS, A2_INTERVAL), user_seq="5")
    candidate = {"intent": "BUSINESS_ANALYTICS", "relation": "CONTINUE",
                 "relation_evidence": {"quote": "不对", "occurrence": None}, "metric": {"quote": "付款订单数", "occurrence": None},
                 "time": None, "negated_time": None, "has_other_conditions": False}
    decision, session = _run(current, candidate, SUPPORTED)
    assert decision.outcome == "SALES"
    assert decision.context.metrics == (COUNT,)
    assert decision.context.interval.model_dump(mode="json") == A2_INTERVAL
    assert decision.source_execution_id == "4946"
    reviewed = json.loads(session.calls[1][1][1]["content"])["candidate"]
    assert reviewed["metric"]["quote"] == "付款订单数"


def test_c_a4_repeats_the_a3_metric_and_interval():
    current = _context_with_source("按刚才的条件重新查一下。", ANCHOR, _source("4947", "5", "f"),
                                   _approved(COUNT, A2_INTERVAL), user_seq="7")
    candidate = {"intent": "BUSINESS_ANALYTICS", "relation": "CONTINUE",
                 "relation_evidence": {"quote": "按刚才的条件", "occurrence": None}, "metric": None,
                 "time": None, "negated_time": None, "has_other_conditions": False}
    decision, _ = _run(current, candidate, SUPPORTED)
    assert decision.outcome == "SALES"
    assert decision.context.metrics == (COUNT,)
    assert decision.context.interval.model_dump(mode="json") == A2_INTERVAL
    assert decision.source_execution_id == "4947"


def test_d_continuation_without_a_trusted_snapshot_cannot_inherit():
    current = _context("那前天呢？")
    for review in (SUPPORTED, {"verdict": "CONFLICT", "fields": ["metric"]}):
        decision, _ = _run(current, _a2_candidate(), review)
        assert decision.outcome == "REJECT" and decision.context is None


def test_e_multiple_trusted_metrics_are_never_guessed():
    snapshot = _snapshot()
    snapshot["approved_context"]["metrics"] = [GROSS, COUNT]
    current = _context("那前天呢？", snapshot=snapshot)
    for review in (SUPPORTED, {"verdict": "CONFLICT", "fields": ["metric"]}):
        decision, _ = _run(current, _a2_candidate(), review)
        assert decision.outcome == "REJECT" and decision.context is None


def test_f_independent_question_does_not_inherit_the_snapshot_metric_or_interval():
    decision, _ = _run(_context("昨天销售额？", snapshot=_snapshot(metric=COUNT)),
                       _proposal(quote="销售额", time=_evidence("昨天")), SUPPORTED)
    assert decision.outcome == "SALES" and decision.source_execution_id is None
    assert decision.context.metrics == (GROSS,)
    assert decision.context.interval.model_dump(mode="json") != OLD_INTERVAL


def test_g_explicit_metric_replacement_never_falls_back_to_the_old_metric():
    current = _context_with_source("不对，我想看付款订单数。", ANCHOR, _source("4946", "3", "a"),
                                   _approved(GROSS, A2_INTERVAL), user_seq="5")
    missed = {"intent": "BUSINESS_ANALYTICS", "relation": "CONTINUE",
              "relation_evidence": {"quote": "不对", "occurrence": None}, "metric": None,
              "time": None, "negated_time": None, "has_other_conditions": False}
    decision, _ = _run(current, missed, SUPPORTED)
    assert decision.outcome == "REJECT" and decision.context is None
    decision, _ = _run(current, missed, {"verdict": "CONFLICT", "fields": ["time"]})
    assert decision.outcome == "REJECT" and decision.context is None
    wrong = {**missed, "metric": {"quote": "不对", "occurrence": None}}
    decision, _ = _run(current, wrong, SUPPORTED)
    assert decision.outcome == "REJECT" and decision.context is None


def test_h_review_conflict_outside_the_inherited_slot_still_vetoes():
    assert "续问null且source唯一即继承" in _REVIEW_PROMPT
    for review in ({"verdict": "CONFLICT", "fields": ["history"]}, {"verdict": "CONFLICT", "fields": ["relation"]},
                   {"verdict": "UNCERTAIN", "fields": ["metric"]}):
        decision, _ = _run(_a2_context(), _a2_candidate(), review)
        assert decision.outcome == "REJECT" and decision.context is None

    # 明示替换指标不是继承：候选已补全为付费订单数，REVIEW 仍可否决。
    current = _context_with_source("不对，我想看付款订单数。", ANCHOR, _source("4946", "3", "b"),
                                   _approved(GROSS, A2_INTERVAL), user_seq="5")
    candidate = {"intent": "BUSINESS_ANALYTICS", "relation": "CONTINUE",
                 "relation_evidence": {"quote": "不对", "occurrence": None},
                 "metric": {"quote": "付款订单数", "occurrence": None}, "time": None,
                 "negated_time": None, "has_other_conditions": False}
    decision, _ = _run(current, candidate, {"verdict": "CONFLICT", "fields": ["metric"]})
    assert decision.outcome == "REJECT" and decision.context is None


def test_review_message_states_the_continuation_inheritance_contract():
    inputs = {"question": "那前天呢？", "trusted": {"anchor": ANCHOR, "source": None},
              "candidate": _a2_candidate()}
    messages = _turn_messages("REVIEW", "TURN", inputs)
    assert messages[0]["role"] == "system"
    assert "续问null且source唯一即继承" in messages[0]["content"]
    assert "未提条件可留空澄清" in messages[0]["content"]
    assert "漏摘已明示条件才冲突" in messages[0]["content"]


def test_review_prompt_keeps_a2_a3_a4_within_the_input_budget():
    source = _approved(GROSS, A1_INTERVAL)
    cases = [
        ("那前天呢？", _a2_candidate()),
        ("不对，我想看付款订单数。", {"intent": "BUSINESS_ANALYTICS", "relation": "CONTINUE",
            "relation_evidence": {"quote": "不对", "occurrence": None},
            "metric": {"quote": "付款订单数", "occurrence": None}, "time": None,
            "negated_time": None, "has_other_conditions": False}),
        ("按刚才的条件重新查一下。", {"intent": "BUSINESS_ANALYTICS", "relation": "CONTINUE",
            "relation_evidence": {"quote": "按刚才的条件", "occurrence": None}, "metric": None,
            "time": None, "negated_time": None, "has_other_conditions": False}),
    ]
    for question, candidate in cases:
        messages = _turn_messages("REVIEW", "TURN",
                                  {"question": question, "trusted": {"anchor": ANCHOR, "source": source},
                                   "candidate": candidate})
        assert _input_upper_bound(_json(messages)) <= 1024
