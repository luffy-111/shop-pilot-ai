"""用真实归档响应重放正式语义入口，核对成功候选与确定性补全。"""

import asyncio
import json
from pathlib import Path

import pytest

from app.clients.qwen_provider import Completion, Usage
from app.core.llm_settings import LLMSettings
from app.semantics.trusted_context import ContextP01Context, _turn_messages, evaluate_turn, projection_fingerprint
from evals.phase11_semantic_probe import production_messages, production_probe_context
from phase11_qwen_eval_peer import Evaluation


FIXTURE = json.loads(Path(__file__).with_name("phase11_stage3_replay.json").read_text(encoding="utf-8"))
BATCH02_A1 = json.loads(Path(__file__).with_name("phase11_stage3_batch02_a1.json").read_text(encoding="utf-8"))


class ArchivedSession:
    """只在 Provider 边界注入已归档响应，其余仍走 evaluate_turn。"""

    def __init__(self, responses):
        self.responses = responses
        self.calls = []

    async def checkpoint(self):
        pass

    async def complete(self, stage, messages, *, mode, schema_version):
        self.calls.append((stage, messages, schema_version))
        text, usage = self.responses[stage]
        return Completion("qwen3.7-plus", "stop", Usage(usage["prompt_tokens"], usage["completion_tokens"]),
                          0.0, 0.0, text, ())


def _replay(responses):
    current = production_probe_context()
    session = ArchivedSession(responses)
    decision = asyncio.run(evaluate_turn(current, current.verified_turn(), session))
    return decision, session


def _success_responses():
    interpret = FIXTURE["success"]["interpret"]
    review = FIXTURE["success"]["review"]
    return {
        "INTERPRET": (interpret["response_text"], interpret["usage"]),
        "REVIEW": (review["response_text"], review["usage"]),
    }


def _context_with_source(question, anchor, source, approved, *, user_seq="3"):
    base = production_probe_context()
    data = base.model_dump(mode="json")
    approved = {key: approved[key] for key in ("metrics", "interval", "basis")}
    cursor = {"user_seq": user_seq, "previous_execution_id": source["execution_id"], "eligible_source": source}
    binding = {**data["context_binding"], "user_message_id": user_seq, "user_seq": user_seq,
               "turn_time_anchor": anchor, "history_cursor": cursor}
    projection = {**data["context_projection"], "history_cursor": cursor, "eligible_source": source,
                  "snapshots": [{"ref": source, "approved_context": approved}]}
    data.update({"question": question, "context_binding": binding, "context_projection": projection})
    current = ContextP01Context.model_validate(data)
    return current.model_copy(update={"projection_digest": projection_fingerprint(
        current, current.context_binding, current.context_projection, None)})


def _assert_sales(decision):
    assert decision.outcome == "SALES"
    assert decision.context.metrics == ("GROSS_SALES_AMOUNT",)
    assert decision.context.interval.model_dump(mode="json") == FIXTURE["expected_interval"]


def test_archived_prompt_update_preserves_original_user_payload():
    success = FIXTURE["success"]
    interpret = production_messages("INTERPRET")
    assert interpret[1] == success["interpret"]["messages"][1]
    assert "勿只摘动词" in interpret[0]["content"]
    assert "勿只摘动词" not in success["interpret"]["messages"][0]["content"]
    repaired = {
        "intent": "BUSINESS_ANALYTICS", "relation": "INDEPENDENT", "relation_evidence": None,
        "metric": {"quote": "卖了多少钱", "occurrence": None},
        "time": {"quote": "昨天", "occurrence": None}, "negated_time": None, "has_other_conditions": False,
    }
    review = production_messages("REVIEW", repaired)
    # 归档保留旧 Prompt；用户载荷必须逐字一致，系统契约单独核验新增的继承语义。
    assert review[1] == success["review"]["messages"][1]
    assert "续问null且source唯一即继承" in review[0]["content"]
    assert "仅动词或与原文不符→CONFLICT(metric)" in review[0]["content"]


def test_archived_success_passes_the_production_semantic_path():
    decision, session = _replay(_success_responses())
    _assert_sales(decision)
    assert [stage for stage, _, _ in session.calls] == ["INTERPRET", "REVIEW"]
    assert session.calls[1][1][1] == FIXTURE["success"]["review"]["messages"][1]


def test_batch02_real_a1_expands_quote_before_review():
    current = production_probe_context()
    assert current.question == BATCH02_A1["question"]
    assert current.context_binding.turn_time_anchor == BATCH02_A1["anchor"]
    responses = BATCH02_A1["responses"]
    archive = Path(__file__).resolve().parents[2] / "backend-java" / "target" / BATCH02_A1["archive"] / "turns.jsonl"
    if archive.is_file():
        original = json.loads(archive.read_text(encoding="utf-8").splitlines()[0])
        assert original["id"] == "A1" and original["question"] == current.question
        assert original["execution"] == 5074 and original["category"] == "CANDIDATE_GROUNDING"
        assert {call["stage"]: {"text": call["raw_response_text"], "usage": call["usage"]}
                for call in original["provider"]["calls"]} == responses
    decision, session = _replay({stage: (call["text"], call["usage"]) for stage, call in responses.items()})
    _assert_sales(decision)
    raw = json.loads(responses["INTERPRET"]["text"])
    assert raw["metric"] == {"quote": "卖", "occurrence": None}
    assert [stage for stage, _, _ in session.calls] == ["INTERPRET", "REVIEW"]
    reviewed = json.loads(session.calls[1][1][1]["content"])["candidate"]
    assert reviewed == {**raw, "metric": {"quote": "一共卖了多少钱", "occurrence": None}}


def test_archived_conflicting_review_still_blocks_the_repaired_candidate():
    failure = FIXTURE["failure"]
    responses = {
        "INTERPRET": (json.dumps(failure["interpret"]["candidate"], ensure_ascii=False), failure["interpret"]["usage"]),
        "REVIEW": (json.dumps(failure["review"]["review"], ensure_ascii=False), failure["review"]["usage"]),
    }
    decision, session = _replay(responses)
    assert decision.outcome == "REJECT" and decision.context is None
    # 补全只修复模型漏写的原文证据，不放行 REVIEW 的 CONFLICT。
    reviewed = json.loads(session.calls[1][1][1]["content"])["candidate"]
    assert reviewed["metric"] is not None and reviewed["time"] is not None


def test_archived_null_candidate_is_repaired_and_then_supported():
    failure = FIXTURE["failure"]
    success_review = FIXTURE["success"]["review"]
    responses = {
        "INTERPRET": (json.dumps(failure["interpret"]["candidate"], ensure_ascii=False), failure["interpret"]["usage"]),
        "REVIEW": (success_review["response_text"], success_review["usage"]),
    }
    decision, session = _replay(responses)
    _assert_sales(decision)
    # 补全后的 REVIEW 用户载荷与真实成功归档逐字一致；系统 Prompt 已加入继承契约。
    assert session.calls[1][1][1] == success_review["messages"][1]


def test_repair_never_overrides_the_model_intent():
    failure = FIXTURE["failure"]
    success_review = FIXTURE["success"]["review"]
    for intent in ("GENERAL_CHAT", "UNSUPPORTED"):
        candidate = {**failure["interpret"]["candidate"], "intent": intent}
        responses = {
            "INTERPRET": (json.dumps(candidate, ensure_ascii=False), failure["interpret"]["usage"]),
            "REVIEW": (success_review["response_text"], success_review["usage"]),
        }
        decision, _ = _replay(responses)
        assert decision.outcome == "REJECT" and decision.context is None

def _archived_a2_responses():
    a2 = FIXTURE["a2"]
    return {
        "INTERPRET": (json.dumps(a2["interpret_candidate"], ensure_ascii=False), a2["interpret_usage"]),
        "REVIEW": (json.dumps(a2["review_response"], ensure_ascii=False),
                   {"prompt_tokens": 230, "completion_tokens": 20}),
    }


def test_archived_a2_prompt_update_keeps_the_trusted_payload():
    a2 = FIXTURE["a2"]
    approved = {key: a2["approved_context"][key] for key in ("metrics", "interval", "basis")}
    inputs = {"question": a2["question"], "trusted": {"anchor": a2["anchor"], "source": approved}}
    messages = _turn_messages("INTERPRET", "TURN", inputs)
    assert messages[1] == a2["interpret_messages"][1]
    assert "勿只摘动词" in messages[0]["content"]


def test_archived_a2_fabricated_metric_is_dropped_and_time_is_replaced():
    a2 = FIXTURE["a2"]
    current = _context_with_source(a2["question"], a2["anchor"], a2["source"], a2["approved_context"])
    session = ArchivedSession(_archived_a2_responses())
    decision = asyncio.run(evaluate_turn(current, current.verified_turn(), session))
    assert decision.outcome == "SALES"
    assert decision.context.metrics == ("GROSS_SALES_AMOUNT",)
    assert decision.context.interval.model_dump(mode="json") == a2["expected_interval"]
    assert decision.source_execution_id == a2["expected_source"]
    reviewed = json.loads(session.calls[1][1][1]["content"])["candidate"]
    # 模型伪造的“昨天”不是当前原文证据，被丢弃；继承指标由 A1 快照提供。
    assert reviewed["metric"] is None
    assert reviewed["time"]["quote"] == "前天"
    assert reviewed["relation_evidence"] == {"quote": "那", "occurrence": None}


def test_archived_latest_a2_metric_conflict_is_inheritance_not_an_omission():
    a2 = FIXTURE["a2_latest"]
    archive = Path(__file__).resolve().parents[2] / "backend-java" / "target" / a2["archive"] / "turns.jsonl"
    if archive.is_file():
        observed = next(row for row in map(json.loads, archive.read_text(encoding="utf-8").splitlines()) if row["id"] == "A2")
        assert observed["provider"]["calls"][0]["candidate"] == a2["interpret_candidate"]
        assert observed["provider"]["calls"][1]["review"] == a2["review_response"]
    current = _context_with_source(a2["question"], a2["anchor"], a2["source"], a2["approved_context"])
    session = ArchivedSession({
        "INTERPRET": (json.dumps(a2["interpret_candidate"], ensure_ascii=False),
                      {"prompt_tokens": 311, "completion_tokens": 200}),
        "REVIEW": (json.dumps(a2["review_response"], ensure_ascii=False),
                   {"prompt_tokens": 230, "completion_tokens": 20}),
    })
    proofs = []
    decision = asyncio.run(evaluate_turn(current, current.verified_turn(), session, record_adjudication=proofs.append))
    # 真实归档的 REVIEW 误把继承指标当成遗漏；确定性契约只裁决这一合法继承字段。
    assert decision.outcome == "SALES"
    assert decision.context.metrics == ("GROSS_SALES_AMOUNT",)
    assert decision.context.interval.model_dump(mode="json") == a2["expected_interval"]
    assert decision.source_execution_id == a2["expected_source"]
    proof, = proofs
    assert proof.rule == "UNIQUE_TRUSTED_INHERITANCE" and proof.fields == ("metric",)
    assert proof.source_execution_id == a2["expected_source"]
    assert proof.approved_context.metrics == ("GROSS_SALES_AMOUNT",)
    assert a2["interpret_candidate"]["relation_evidence"]["quote"] == "前天"
    assert a2["review_response"] == {"verdict": "CONFLICT", "fields": ["metric"]}
    reviewed = json.loads(session.calls[1][1][1]["content"])["candidate"]
    assert reviewed["metric"] is None
    assert reviewed["time"]["quote"] == "前天"
    assert reviewed["relation_evidence"] == {"quote": "那", "occurrence": None}


@pytest.mark.parametrize(("review", "outcome"), [
    ({"verdict": "SUPPORTED", "fields": []}, "SALES"),
    ({"verdict": "CONFLICT", "fields": ["metric"]}, "SALES"),
    ({"verdict": "UNCERTAIN", "fields": ["metric"]}, "REJECT"),
    ({"verdict": "CONFLICT", "fields": ["negated_time"]}, "REJECT"),
])
def test_a2_233351_replays_raw_candidate_and_archives_safe_normalization(tmp_path, review, outcome):
    a2 = FIXTURE["a2_fabricated_negation"]
    archive = Path(__file__).resolve().parents[2] / "backend-java" / "target" / a2["archive"] / "turns.jsonl"
    raw = json.loads(a2["response_text"])
    if archive.is_file():
        rows = {row["id"]: row for row in map(json.loads, archive.read_text(encoding="utf-8").splitlines())}
        original = rows["A2"]
        archived_call, = original["provider"]["calls"]
        assert original["question"] == a2["question"] and original["provider"]["anchor"] == a2["anchor"]
        assert archived_call["raw_response_text"] == a2["response_text"] and archived_call["usage"] == a2["usage"]
        assert original["raw_candidate"] == raw and original["provider"]["source"] == a2["source"]
        assert rows["A1"]["binding"]["snapshot"] == int(a2["source"]["execution_id"])
        assert rows["A1"]["binding"]["approved_context"] == a2["approved_context"]

    current = _context_with_source(a2["question"], a2["anchor"], a2["source"], a2["approved_context"])
    with (tmp_path / "attempts.jsonl").open("x", encoding="utf-8") as journal:
        evaluation = Evaluation(LLMSettings(api_key="offline-a2-archive"), journal)
        assert evaluation.control("begin " + json.dumps({"id": "A2", "question": a2["question"]}))

        class RecordedSession(ArchivedSession):
            async def complete(self, stage, messages, *, mode, schema_version):
                response = await super().complete(stage, messages, mode=mode, schema_version=schema_version)
                key = "candidate" if stage == "INTERPRET" else "review"
                evaluation.active["calls"].append({"stage": stage, key: json.loads(response.text),
                                                    "raw_response_text": response.text})
                return response

        session = RecordedSession({"INTERPRET": (a2["response_text"], a2["usage"]),
                                   "REVIEW": (json.dumps(review), {"prompt_tokens": 230, "completion_tokens": 20})})
        decision = asyncio.run(evaluation.evaluate(evaluate_turn, current, current.verified_turn(), session))
        assert decision.outcome == outcome
        interpret, reviewed = evaluation.active["calls"]
        assert interpret["raw_response_text"] == a2["response_text"] and interpret["candidate"] == raw
        assert interpret["raw_grounding_diagnostic"] == "CANDIDATE_NOT_GROUNDED"
        assert reviewed["review"] == review  # REVIEW 未出现在原始故障归档，此处为离线输入。
        sent = json.loads(session.calls[1][1][1]["content"])
        assert sent["trusted"]["source"] == {key: a2["approved_context"][key] for key in ("metrics", "interval", "basis")}
        assert sent["candidate"] == interpret["repaired_candidate"] == {**raw, "metric": None, "negated_time": None}
        assert interpret["repair_reason"] == "DETERMINISTIC_TERMS_DROPPED_UNVERIFIED_METRIC+DROPPED_UNVERIFIED_NEGATED_TIME"
        assert evaluation.active["preflight"][1]["review_candidate_bound"] is True
        if outcome == "SALES":
            assert decision.relation == "CONTINUE" and decision.source_execution_id == "4947"
            assert decision.context.metrics == ("GROSS_SALES_AMOUNT",)
            assert decision.context.interval.model_dump(mode="json") == a2["expected_interval"]
        else:
            assert decision.context is None and decision.source_execution_id is None


def test_four_turn_offline_chain_inherits_metric_and_interval():
    a2 = FIXTURE["a2"]
    a1_approved = a2["approved_context"]
    a1_source = a2["source"]
    a1_candidate = {
        "intent": "BUSINESS_ANALYTICS", "relation": "INDEPENDENT", "relation_evidence": None,
        "metric": {"quote": "卖了多少钱", "occurrence": None},
        "time": {"quote": "昨天", "occurrence": None}, "negated_time": None, "has_other_conditions": False,
    }

    def run_turn(current, candidate):
        session = ArchivedSession({
            "INTERPRET": (json.dumps(candidate, ensure_ascii=False), {"prompt_tokens": 255, "completion_tokens": 200}),
            "REVIEW": (json.dumps({"verdict": "SUPPORTED", "fields": []}), {"prompt_tokens": 200, "completion_tokens": 20}),
        })
        return asyncio.run(evaluate_turn(current, current.verified_turn(), session)), session

    a1_context = production_probe_context()
    a1, _ = run_turn(a1_context, a1_candidate)
    assert a1.outcome == "SALES" and a1.source_execution_id is None
    assert a1.context.metrics == ("GROSS_SALES_AMOUNT",)

    a2_context = _context_with_source(a2["question"], a2["anchor"], a1_source, a1_approved)
    a2_decision, _ = run_turn(a2_context, a2["interpret_candidate"])
    assert a2_decision.outcome == "SALES" and a2_decision.source_execution_id == "4939"
    assert a2_decision.context.metrics == ("GROSS_SALES_AMOUNT",)
    assert a2_decision.context.interval.model_dump(mode="json") == a2["expected_interval"]

    a2_source = {"execution_id": "4940", "user_message_id": "7848", "user_seq": "3",
                 "topic_root_execution_id": "4939", "schema_version": 1,
                 "policy_version": "paid-at-gross-v1", "digest": "b" * 64}
    a3_candidate = {
        "intent": "BUSINESS_ANALYTICS", "relation": "CONTINUE",
        "relation_evidence": {"quote": "不对", "occurrence": None},
        "metric": {"quote": "付款订单数", "occurrence": None}, "time": None,
        "negated_time": None, "has_other_conditions": False,
    }
    a3_context = _context_with_source("不对，我想看付款订单数。", a2["anchor"], a2_source,
                                      a2_decision.context.model_dump(mode="json"), user_seq="5")
    a3, _ = run_turn(a3_context, a3_candidate)
    assert a3.outcome == "SALES" and a3.source_execution_id == "4940"
    assert a3.context.metrics == ("PAID_ORDER_COUNT",)
    assert a3.context.interval.model_dump(mode="json") == a2["expected_interval"]

    a3_source = {"execution_id": "4941", "user_message_id": "7850", "user_seq": "5",
                 "topic_root_execution_id": "4939", "schema_version": 1,
                 "policy_version": "paid-at-gross-v1", "digest": "c" * 64}
    a4_candidate = {
        "intent": "BUSINESS_ANALYTICS", "relation": "CONTINUE",
        "relation_evidence": {"quote": "按刚才的条件", "occurrence": None},
        "metric": None, "time": None, "negated_time": None, "has_other_conditions": False,
    }
    a4_context = _context_with_source("按刚才的条件重新查一下。", a2["anchor"], a3_source,
                                      a3.context.model_dump(mode="json"), user_seq="7")
    a4, _ = run_turn(a4_context, a4_candidate)
    assert a4.outcome == "SALES" and a4.source_execution_id == "4941"
    assert a4.context.metrics == ("PAID_ORDER_COUNT",)
    assert a4.context.interval.model_dump(mode="json") == a2["expected_interval"]
