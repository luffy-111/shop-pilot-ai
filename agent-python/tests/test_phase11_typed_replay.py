"""Batch 01 / Batch 02 / Batch 03 历史失败样本的离线三类回归测试。

严格区分三类回归：
A. Legacy 历史重放：验证原有安全防线无回归；
B. Typed 非法输入测试：验证旧契约响应与非法类型化输入被拒绝；
C. Typed 金标计划测试：以人工独立定义的合法类型化计划验证新合并器（绝不计入真实模型准确率）。
"""

import json
from pathlib import Path

import pytest

from app.schemas import P01Context
from app.semantics.intent_json import IntentDecodeError
from app.semantics.temporal_resolver import SalesInterval
from app.semantics.trusted_context import (
    ContextP01Context,
    ContextProjection,
    CurrentTurnBinding,
    HistoryCursor,
    Snapshot,
    SnapshotContext,
    SnapshotReference,
    VerifiedTurn,
    _candidate,
    _complete_terms_evidence,
    _ground_turn_candidate,
    _turn_terms,
    projection_fingerprint,
)
from app.semantics.typed_merger import merge_typed_plan
from app.semantics.typed_plan import (
    SalesPlan,
    TypedPlanDecodeError,
    TypedReviewDecision,
    classify_v1_archived_plan_failure,
    decode_sales_plan,
    project_v2_response_to_v3_equivalent,
)

TESTS_DIR = Path(__file__).resolve().parent
BATCH01_FIXTURE = json.loads((TESTS_DIR / "phase11_stage3_replay.json").read_text(encoding="utf-8"))
BATCH02_A1_FIXTURE = json.loads((TESTS_DIR / "phase11_stage3_batch02_a1.json").read_text(encoding="utf-8"))
BATCH03_A2_FIXTURE = json.loads((TESTS_DIR / "phase11_stage3_batch03_a2.json").read_text(encoding="utf-8"))


def _a2_verified_turn() -> tuple[P01Context, VerifiedTurn, SnapshotReference, SnapshotContext]:
    src = BATCH03_A2_FIXTURE["source_approved_context"]
    ref = SnapshotReference(
        execution_id=BATCH03_A2_FIXTURE["source_execution_id"],
        user_message_id="8047",
        user_seq="1",
        topic_root_execution_id=BATCH03_A2_FIXTURE["source_execution_id"],
        schema_version=1,
        policy_version="paid-at-gross-v1",
        digest="c" * 64,
    )
    ctx = SnapshotContext(
        metrics=tuple(src["metrics"]),
        interval=SalesInterval(start_time=src["interval"]["start_time"], end_time=src["interval"]["end_time"]),
        basis="PAID_AT_GROSS",
    )
    cursor = HistoryCursor(user_seq="2", previous_execution_id=ref.execution_id, eligible_source=ref)
    binding = CurrentTurnBinding(
        version="p11-context-v1",
        action="TURN",
        user_message_id="8049",
        user_seq="2",
        turn_time_anchor=BATCH03_A2_FIXTURE["anchor"],
        history_cursor=cursor,
        clarification_ref=None,
    )
    proj = ContextProjection(
        version="p11-context-v1",
        history_cursor=cursor,
        eligible_source=ref,
        snapshots=(Snapshot(ref=ref, approved_context=ctx),),
    )
    current = ContextP01Context(
        purpose="CHAT",
        requestId="22222222-3333-4444-8555-666666666666",
        execution_id="5077",
        conversation_id="8878",
        merchant_id="1",
        user_id="1",
        question=BATCH03_A2_FIXTURE["question"],
        allowed_actions=["context.read", "sales.read"],
        server_time="2026-11-04T08:15:20.200Z",
        deadline_at="2026-11-04T08:18:20.200Z",
        grant_expires_at="2026-11-04T08:18:50.200Z",
        time_policy=None,
        statistics_policy=None,
        context_binding=binding,
        context_projection=proj,
        clarification_projection=None,
        projection_digest="0" * 64,
    )
    digest = projection_fingerprint(current, binding, proj, None)
    current = current.model_copy(update={"projection_digest": digest})
    return current, current.verified_turn(), ref, ctx


# ---------- A. Legacy 历史重放 ----------

def test_legacy_replay_batch03_a2_general_chat_is_still_rejected():
    """重放 Batch 03 A2（0f2857e6）真实响应：GENERAL_CHAT + CONTINUE 仍被原有安全边界拒绝。"""
    current, turn, _, _ = _a2_verified_turn()
    raw_candidate = _candidate(BATCH03_A2_FIXTURE["legacy_interpret_raw_response"])
    assert raw_candidate.intent == "GENERAL_CHAT"
    assert raw_candidate.relation == "CONTINUE"

    terms = _turn_terms(current.question)
    assert terms is not None
    # 确定性补全绝不静默改写 GENERAL_CHAT 为 BUSINESS_ANALYTICS。
    after_complete = _complete_terms_evidence(raw_candidate, current.question, terms)
    assert after_complete == raw_candidate
    with pytest.raises(ValueError, match="Unsupported sales relationship"):
        _ground_turn_candidate(after_complete, current, turn, terms)


# ---------- B. Typed 非法输入测试 ----------

def test_typed_decoder_rejects_all_legacy_free_text_archived_responses():
    """旧自由文本引文契约的真实响应（Batch 01 / 02 / 03）必须全部被 Typed Schema 拒绝。"""
    legacy_payloads = [
        BATCH03_A2_FIXTURE["legacy_interpret_raw_response"],
        BATCH03_A2_FIXTURE["legacy_review_raw_response"],
        BATCH02_A1_FIXTURE["responses"]["INTERPRET"]["text"],
        BATCH02_A1_FIXTURE["responses"]["REVIEW"]["text"],
    ]
    for case in BATCH01_FIXTURE.values():
        if isinstance(case, dict) and "interpret_raw" in case and isinstance(case["interpret_raw"], str):
            legacy_payloads.append(case["interpret_raw"])

    assert len(legacy_payloads) >= 3
    for raw in legacy_payloads:
        with pytest.raises(IntentDecodeError):
            decode_sales_plan(raw)


def test_typed_merger_rejects_batch03_a2_semantic_degradation_without_silent_rewrite():
    """将 Batch 03 A2 的退化语义（GENERAL_CHAT + FOLLOW_UP）输入新合并器，仍严格拒绝且不改写意图。"""
    _, _, ref, ctx = _a2_verified_turn()
    degraded_plan = SalesPlan.model_validate(
        {
            "intent": "GENERAL_CHAT",
            "relation": "FOLLOW_UP",
            "metric_action": "NONE",
            "period_action": "NONE",
            "negated_period": "NONE",
            "unsupported_conditions": [],
            "missing_slots": [],
            "confidence": "HIGH",
        }
    )
    result = merge_typed_plan(
        action="TURN",
        question=BATCH03_A2_FIXTURE["question"],
        anchor=BATCH03_A2_FIXTURE["anchor"],
        plan=degraded_plan,
        review=TypedReviewDecision(verdict="SUPPORTED", fields=()),
        eligible_source=ref,
        inherited_context=ctx,
    )
    assert result.disposition == "REJECT"
    assert result.reason == "NON_SALES_FOLLOW_UP_REJECTED"
    assert result.decision.outcome == "REJECT"


# ---------- C. Typed 金标计划测试（人工独立定义，不计入真实模型准确率） ----------

def test_typed_gold_plan_resolves_a1_a2_batch02_and_batch03_questions():
    """用人工独立定义的合法类型化计划验证新合并器对同类问题的正确处理。"""
    # Batch 02/03 A1 问题
    a1_plan = SalesPlan.model_validate(
        {
            "intent": "SALES_QUERY",
            "relation": "NEW",
            "metric_action": "GROSS_SALES_AMOUNT",
            "period_action": "YESTERDAY",
            "negated_period": "NONE",
            "unsupported_conditions": [],
            "missing_slots": [],
            "confidence": "HIGH",
        }
    )
    a1_result = merge_typed_plan(
        action="TURN",
        question="昨天一共卖了多少钱？",
        anchor="2026-11-04T08:15:20.123Z",
        plan=a1_plan,
        review=TypedReviewDecision(verdict="SUPPORTED", fields=()),
    )
    assert a1_result.disposition == "ACCEPT_SALES"
    assert a1_result.decision.context.metrics == ("GROSS_SALES_AMOUNT",)
    assert a1_result.decision.context.interval.start_time == "2026-11-02T16:00:00.000Z"
    assert a1_result.decision.context.interval.end_time == "2026-11-03T16:00:00.000Z"

    # Batch 01/03 A2 问题（独立人工金标计划）
    _, _, ref, ctx = _a2_verified_turn()
    a2_gold = SalesPlan.model_validate(BATCH03_A2_FIXTURE["independent_gold_typed_plan"])
    a2_result = merge_typed_plan(
        action="TURN",
        question=BATCH03_A2_FIXTURE["question"],
        anchor=BATCH03_A2_FIXTURE["anchor"],
        plan=a2_gold,
        review=TypedReviewDecision(verdict="SUPPORTED", fields=()),
        eligible_source=ref,
        inherited_context=ctx,
    )
    assert a2_result.disposition == "ACCEPT_SALES"
    assert a2_result.decision.source_execution_id == "5076"
    assert a2_result.decision.context.metrics == ("GROSS_SALES_AMOUNT",)
    assert a2_result.decision.context.interval.start_time == "2026-11-01T16:00:00.000Z"
    assert a2_result.decision.context.interval.end_time == "2026-11-02T16:00:00.000Z"


def test_m1_01_and_m1_02_a1_archived_responses_v3_strict_rejection_and_compatible_replay():
    """复盘 M1-01/M1-02 A1 历史真实响应：v3 严格拒绝旧 v1/v2 原始格式，同时通过独立兼容投影验证等价语义。"""
    m1_01_a1_raw = (
        '{"intent": "SALES_QUERY", "relation": "NEW", "metric_op": "USE", "metric": "GROSS_SALES_AMOUNT", '
        '"period_op": "USE", "period": "YESTERDAY", "custom_start_date": "2026-11-03", '
        '"custom_end_date": "2026-11-03", "negated_period": null, "unsupported_conditions": [], '
        '"missing_slots": [] , "confidence": "HIGH"}'
    )
    m1_02_a1_v2_raw = (
        '{"intent": "SALES_QUERY", "relation": "NEW", "metric_op": "USE", "metric": "GROSS_SALES_AMOUNT", '
        '"period_op": "USE", "period": "YESTERDAY", "negated_period": null, "unsupported_conditions": [], '
        '"missing_slots": [], "confidence": "HIGH"}'
    )
    # 1. M1-01 v1 历史归档不变量分类保留。
    assert classify_v1_archived_plan_failure(m1_01_a1_raw) == "PLAN_INVARIANT_VIOLATION"

    # 2. v3 严格解码不得为旧 v1 或旧 v2 响应放宽 Schema，两者均被拒绝。
    for legacy_typed_raw in (m1_01_a1_raw, m1_02_a1_v2_raw):
        with pytest.raises(TypedPlanDecodeError) as exc_info:
            decode_sales_plan(legacy_typed_raw)
        assert exc_info.value.category == "JSON_SCHEMA_DECODE_ERROR"

    # 3. 经独立兼容投影工具将 M1-02 合法 A1 v2 响应映射为 v3 等价对象，验证完整通过 v3 解码、合并、REVIEW 与金标核验。
    v3_equiv = project_v2_response_to_v3_equivalent(m1_02_a1_v2_raw)
    v3_plan = decode_sales_plan(json.dumps(v3_equiv, ensure_ascii=False))
    assert v3_plan.intent == "SALES_QUERY"
    assert v3_plan.relation == "NEW"
    assert v3_plan.metric_action == "GROSS_SALES_AMOUNT"
    assert v3_plan.period_action == "YESTERDAY"
    assert v3_plan.negated_period == "NONE"

    merged = merge_typed_plan(
        action="TURN",
        question="昨天一共卖了多少钱？",
        anchor="2026-11-04T08:15:20.123Z",
        plan=v3_plan,
        review=TypedReviewDecision(verdict="SUPPORTED", fields=()),
    )
    assert merged.disposition == "ACCEPT_SALES"
    assert merged.decision.context.metrics == ("GROSS_SALES_AMOUNT",)
    assert merged.decision.context.interval.start_time == "2026-11-02T16:00:00.000Z"
    assert merged.decision.context.interval.end_time == "2026-11-03T16:00:00.000Z"
    assert merged.decision.source_execution_id is None
