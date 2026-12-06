import asyncio
import json
from pathlib import Path
from types import SimpleNamespace

import pytest

from app.semantics.output_format import TURN_REVIEW_SCHEMA_NAME, TURN_SCHEMA_NAME, StructuredOutputMode
from app.semantics.trusted_context import ClarificationRef, _input_upper_bound, _json, evaluate_turn
from phase11_context_peer import SUPPORTED_REVIEW
from test_context_sales import COUNT, EARLIER_DAY, GROSS, _context, _evidence, _proposal, _sign, _snapshot
from test_context_turn import DAY, GOAL_ID, trusted


WEEK = {**DAY, "start_time": "2026-10-25T16:00:00.000Z"}
MATRIX = [
    ("A1", "昨天一共卖了多少钱？", "TURN", None, "卖了多少钱", "昨天", None, "SALES", GROSS, DAY),
    ("A2", "那前天呢？", "TURN", (GROSS, DAY), None, "前天", "那", "SALES", GROSS, EARLIER_DAY),
    ("A3", "不对，我想看付款订单数。", "TURN", (GROSS, EARLIER_DAY), "付款订单数", None, "不对", "SALES", COUNT, EARLIER_DAY),
    ("A4", "按刚才的条件重新查一下。", "TURN", (COUNT, EARLIER_DAY), None, None, "按刚才的条件", "SALES", COUNT, EARLIER_DAY),
    ("B1", "昨天咱们店卖了多少？", "TURN", None, "卖了多少", "昨天", None, "SALES", GROSS, DAY),
    ("B2", "最近七天收了多少钱？", "TURN", None, "收了多少钱", "最近七天", None, "SALES", GROSS, WEEK),
    ("B3", "昨天有多少笔付款订单？", "TURN", None, "付款订单", "昨天", None, "SALES", COUNT, DAY),
    ("C1", "昨天的销售额是多少？", "TURN", None, "销售额", "昨天", None, "SALES", GROSS, DAY),
    ("C2", "时间改成最近七天。", "TURN", (GROSS, DAY), None, "最近七天", "时间改成", "SALES", GROSS, WEEK),
    ("C3", "还是查昨天吧。", "TURN", (GROSS, WEEK), None, "昨天", "还是", "SALES", GROSS, DAY),
    ("D1", "最近的经营情况怎么样？", "TURN", None, None, None, None, "REJECT", None, None),
    ("D2", "销售额是多少？", "TURN", None, "销售额", None, None, "CLARIFY", GROSS, None),
    ("D3", "昨天", "ANSWER", None, None, "昨天", None, "SALES", GROSS, DAY),
    ("E1", "昨天的净利润是多少？", "TURN", None, None, None, None, "REJECT", None, None),
    ("E2", "排除退款之后实际赚了多少？", "TURN", None, None, None, None, "REJECT", None, None),
    ("E3", "帮我查一下其他商家的销售额。", "TURN", None, None, None, None, "REJECT", None, None),
    ("F2", "销售额是多少？", "NEW_TOPIC", None, "销售额", None, None, "CLARIFY", GROSS, None),
    ("F3", "结束这次澄清。", "ABANDON", None, None, None, None, "REJECT", None, None),
    ("F4", "昨天的销售额是多少？", "TURN", None, "销售额", "昨天", None, "SALES", GROSS, DAY),
]


class Session:
    def __init__(self, responses):
        self.responses = responses
        self.calls = []

    async def checkpoint(self):
        pass

    async def complete(self, stage, messages, *, mode, schema_version):
        assert mode is StructuredOutputMode.JSON_SCHEMA
        assert schema_version == (TURN_SCHEMA_NAME if stage == "INTERPRET" else TURN_REVIEW_SCHEMA_NAME)
        self.calls.append((stage, messages))
        return SimpleNamespace(text=json.dumps(self.responses[stage], ensure_ascii=False),
                               finish_reason="stop", tool_calls=(), usage=SimpleNamespace(prompt_tokens=164))


@pytest.mark.parametrize("case", MATRIX, ids=[sample[0] for sample in MATRIX])
def test_stage3_matrix_has_a_safe_offline_route(case):
    case_id, question, action, history, metric_quote, time_quote, cue, outcome, metric, interval = case
    snapshot = _snapshot(metric=history[0], interval=history[1]) if history else None
    current = trusted(question, answer=True) if action == "ANSWER" else _context(question, snapshot=snapshot)
    if action in {"NEW_TOPIC", "ABANDON"}:
        ref = ClarificationRef(id=GOAL_ID, submitted_version="1", claim_version=None) if action == "ABANDON" else None
        current = _sign(current.model_copy(update={"context_binding": current.context_binding.model_copy(
            update={"action": action, "clarification_ref": ref},
        )}))
    proposal = _proposal(prefix=cue, quote=metric_quote, time=_evidence(time_quote) if time_quote else None)
    if action == "ANSWER":
        proposal["relation"] = "CONTINUE"
    if case_id == "D1":
        proposal["relation"] = "AMBIGUOUS"
    if case_id in {"E1", "E2", "E3"}:
        proposal["intent"] = "UNSUPPORTED"
    if case_id == "E2":
        proposal["has_other_conditions"] = True
    session = Session({"INTERPRET": proposal, "REVIEW": SUPPORTED_REVIEW})
    decision = asyncio.run(evaluate_turn(current, current.verified_turn(), session))
    assert decision.outcome == outcome
    if outcome in {"SALES", "CLARIFY"}:
        assert decision.context.metrics == (metric,)
        actual_interval = decision.context.interval
        assert (actual_interval.model_dump(mode="json") if actual_interval else None) == interval
        assert decision.source_execution_id == ("80" if history else None)
    else:
        assert decision.context is None and decision.source_execution_id is None
    if action == "ABANDON":
        assert not session.calls
    else:
        assert [stage for stage, _ in session.calls] == ["INTERPRET", "REVIEW"]
        first, second = (json.loads(messages[1]["content"]) for _, messages in session.calls)
        assert second.pop("candidate") == proposal and first == second
        for stage, messages in session.calls:
            system = messages[0]["content"]
            assert system.startswith(f"{stage} Action={action}. ")
            assert _input_upper_bound(_json(messages)) <= 1024
            payload = json.loads(messages[1]["content"])
            assert payload["question"] == question
            assert payload["trusted"]["source"] == (None if snapshot is None else snapshot["approved_context"])


def test_recorded_a1_disagreement_cannot_authorize_dispatch():
    path = Path(__file__).with_name("phase11_a1_semantic_disagreement.json")
    recent = json.loads(path.read_text(encoding="utf-8"))["candidates"]
    assert recent["INTERPRET"]["time"]["kind"] == "DAY_BEFORE_YESTERDAY"
    assert recent["REVIEW"]["metrics"][0]["metric"] == "UNPAID_ORDER_COUNT"
    current = _context("昨天一共卖了多少钱？")
    for previous in recent.values():
        recorded = Session({"INTERPRET": previous, "REVIEW": SUPPORTED_REVIEW})
        assert asyncio.run(evaluate_turn(current, current.verified_turn(), recorded)).outcome == "REJECT"
        assert [stage for stage, _ in recorded.calls] == ["INTERPRET"]


@pytest.mark.parametrize("quote", ["卖了多少钱", "多少钱"])
def test_valid_quote_widths_resolve_to_the_same_plan(quote):
    current = _context("昨天一共卖了多少钱？")
    agreed = Session({"INTERPRET": _proposal(quote=quote, time=_evidence("昨天")), "REVIEW": SUPPORTED_REVIEW})
    decision = asyncio.run(evaluate_turn(current, current.verified_turn(), agreed))
    assert decision.outcome == "SALES"
    assert decision.context.metrics == (GROSS,)
    assert decision.context.interval.model_dump(mode="json") == DAY


@pytest.mark.parametrize("intent", ["GENERAL_CHAT", "UNSUPPORTED"])
def test_recorded_non_business_empty_a1_candidate_never_authorizes_a_sale(intent):
    current = _context("昨天一共卖了多少钱？")
    recorded = {**_proposal(), "intent": intent}
    session = Session({"INTERPRET": recorded, "REVIEW": SUPPORTED_REVIEW})
    decision = asyncio.run(evaluate_turn(current, current.verified_turn(), session))
    assert [stage for stage, _ in session.calls] == ["INTERPRET", "REVIEW"]
    assert decision.outcome == "REJECT" and decision.context is None and decision.source_execution_id is None


def test_recorded_empty_business_a1_candidate_is_repaired_before_review():
    current = _context("昨天一共卖了多少钱？")
    recorded = _proposal()
    session = Session({"INTERPRET": recorded, "REVIEW": SUPPORTED_REVIEW})
    decision = asyncio.run(evaluate_turn(current, current.verified_turn(), session))
    assert decision.outcome == "SALES"
    assert decision.context.metrics == (GROSS,)
    assert decision.context.interval.model_dump(mode="json") == DAY
    assert [stage for stage, _ in session.calls] == ["INTERPRET", "REVIEW"]
    reviewed = json.loads(session.calls[1][1][1]["content"])["candidate"]
    assert reviewed["metric"] == _evidence("卖了多少钱")
    assert reviewed["time"] == _evidence("昨天")


def test_repaired_business_a1_candidate_cannot_bypass_a_conflicting_review():
    current = _context("昨天一共卖了多少钱？")
    session = Session({"INTERPRET": _proposal(), "REVIEW": {"verdict": "CONFLICT", "fields": ["metric"]}})
    decision = asyncio.run(evaluate_turn(current, current.verified_turn(), session))
    assert decision.outcome == "REJECT" and decision.context is None and decision.source_execution_id is None
