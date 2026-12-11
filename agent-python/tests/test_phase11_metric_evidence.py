"""开发用语义证据回归集。所有模型响应均来自本地夹具。"""

import asyncio
import json

import pytest

from app.semantics.trusted_context import _input_upper_bound, _json, evaluate_turn
from phase11_context_peer import SUPPORTED_REVIEW
from test_context_sales import COUNT, EARLIER_DAY, GROSS, _context, _evidence, _proposal, _sign, _snapshot
from test_context_turn import DAY
from test_phase11_stage3_matrix import Session


def _evaluate(current, proposal, review=SUPPORTED_REVIEW):
    session = Session({"INTERPRET": proposal, "REVIEW": review})
    decision = asyncio.run(evaluate_turn(current, current.verified_turn(), session))
    reviewed = None
    for stage, messages in session.calls:
        assert _input_upper_bound(_json(messages)) <= 1024
        if stage == "REVIEW":
            reviewed = json.loads(messages[1]["content"])["candidate"]
    return decision, reviewed


@pytest.mark.parametrize(("question", "short", "full", "metric"), [
    ("昨天一共卖了多少钱？", "卖", "一共卖了多少钱", GROSS),
    ("昨天卖了多少钱？", "卖了", "卖了多少钱", GROSS),
    ("昨天的销售额是多少？", "销售", "销售额", GROSS),
    ("昨天销售金额有多少？", "销售", "销售金额", GROSS),
    ("昨天一共卖了多少元？", "卖", "一共卖了多少元", GROSS),
    ("昨天总共卖出去多少钱？", "卖出去", "总共卖出去多少钱", GROSS),
    ("昨天有多少笔付款订单？", "付款", "有多少笔付款订单", COUNT),
])
def test_unique_metric_expands_only_within_its_own_original_span(question, short, full, metric):
    raw = _proposal(quote=short, time=_evidence("昨天"))
    decision, reviewed = _evaluate(_context(question), raw)
    assert raw["metric"] == _evidence(short)
    assert reviewed == {**raw, "metric": _evidence(full)}
    assert decision.outcome == "SALES" and decision.relation == "INDEPENDENT"
    assert decision.source_execution_id is None and decision.context.metrics == (metric,)
    assert decision.context.interval.model_dump(mode="json") == DAY


@pytest.mark.parametrize(("question", "quote", "time", "occurrence"), [
    ("昨天卖了多少件？", "卖", "昨天", None),
    ("昨天卖了多少？", "卖", "昨天", None),
    ("昨天卖了多少钱，一共多少单？", "卖", "昨天", None),
    ("昨天不要查销售额，改查付款订单数。", "销售", "昨天", None),
    ("昨天销售金额和销售额是多少？", "销售", "昨天", None),
    ("昨天卖了多少钱？", "销售额", "昨天", None),
    ("昨天卖了多少钱？", "昨天卖", "昨天", None),
    ("昨天卖了多少钱？", "卖", "昨天", 2),
    ("昨天卖了多少钱？", "卖", "前天", None),
    ("昨天卖了多少钱？", "卖", "昨", None),
    ("昨天有多少笔付款订单？", "多少", "昨天", None),
    ("昨天卖了多少钱，不含退款。", "卖", "昨天", None),
    ("昨天的净利润是多少？", "利润", "昨天", None),
    ("昨天其他商家卖了多少钱？", "卖", "昨天", None),
    ("昨天卖了多少钱，但是要按渠道分组。", "卖", "昨天", None),
    ("昨天卖了多少钱，比前天多吗？", "卖", "昨天", None),
])
def test_inexact_or_unsupported_source_cannot_be_made_executable(question, quote, time, occurrence):
    raw = _proposal(quote=quote, time=_evidence(time))
    raw["metric"] = _evidence(quote, occurrence)
    decision, reviewed = _evaluate(_context(question), raw)
    assert decision.outcome == "REJECT" and decision.context is None
    if reviewed is not None:
        assert reviewed["time"] == raw["time"]


@pytest.mark.parametrize("verdict", ["CONFLICT", "UNCERTAIN"])
def test_repaired_quote_remains_subject_to_review(verdict):
    raw = _proposal(quote="卖", time=_evidence("昨天"))
    decision, reviewed = _evaluate(_context("昨天卖了多少钱？"), raw, {"verdict": verdict, "fields": ["metric"]})
    assert reviewed["metric"] == _evidence("卖了多少钱")
    assert decision.outcome == "REJECT" and decision.context is None


def test_inaccurate_review_cannot_authorize_an_insufficient_quote():
    raw = _proposal(quote="昨天卖", time=_evidence("昨天"))
    decision, reviewed = _evaluate(_context("昨天卖了多少钱？"), raw)
    assert reviewed == raw
    assert decision.outcome == "REJECT" and decision.context is None


def test_replacement_can_expand_order_count_but_cannot_fall_back_to_gross():
    current = _context("不对，我想看付款订单数。", snapshot=_snapshot(interval=EARLIER_DAY))
    decision, reviewed = _evaluate(current, _proposal(prefix="不对", quote="付款订单"))
    assert reviewed["metric"] == _evidence("付款订单数")
    assert decision.outcome == "SALES" and decision.context.metrics == (COUNT,)
    assert decision.source_execution_id == "80" and decision.context.interval.model_dump(mode="json") == EARLIER_DAY
    decision, reviewed = _evaluate(current, _proposal(prefix="不对", quote="销售额"))
    assert reviewed is None and decision.outcome == "REJECT"


def test_time_evidence_mixed_with_the_followup_cue_stays_invalid():
    current = _context("那前天呢？", snapshot=_snapshot())
    decision, reviewed = _evaluate(current, _proposal(prefix="前天", time=_evidence("那前天")))
    assert reviewed["relation_evidence"] == _evidence("那") and reviewed["time"] == _evidence("那前天")
    assert decision.outcome == "REJECT" and decision.context is None


def test_new_topic_cannot_reuse_the_previous_topic_cue():
    current = _context("按刚才的条件重新查一下。")
    current = _sign(current.model_copy(update={"context_binding": current.context_binding.model_copy(
        update={"action": "NEW_TOPIC"},
    )}))
    decision, _ = _evaluate(current, _proposal(prefix="按刚才的条件"))
    assert decision.outcome == "REJECT" and decision.source_execution_id is None
