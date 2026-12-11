"""Phase 11 第三阶段 19 场景全量离线语义验收与 M2 受控运行期集成测试（零真实 Provider 请求）。"""

from __future__ import annotations

import asyncio
import hashlib
import json
from pathlib import Path
from uuid import uuid4

import pytest

from app.clients.qwen_provider import Completion, ProviderError, ProviderErrorCode, Usage
from app.core.settings import ConfigurationError, SemanticPlanMode, WorkerMode
from app.semantics.output_format import (
    TYPED_TURN_PLAN_ANSWER_SCHEMA_NAME,
    TYPED_TURN_PLAN_NEW_TOPIC_SCHEMA_NAME,
    TYPED_TURN_PLAN_TURN_SCHEMA_NAME,
    TYPED_TURN_REVIEW_SCHEMA_NAME,
    StructuredOutputMode,
)
from app.semantics.temporal_resolver import SalesInterval
from app.semantics.trusted_context import ContextP01Context, SnapshotContext, projection_fingerprint
from app.semantics.typed_plan import typed_contract_hashes
from app.semantics.typed_runtime import evaluate_typed_turn

REPO_ROOT = Path(__file__).resolve().parents[2]
VECTORS = json.loads((REPO_ROOT / "docs" / "contracts" / "phase11_typed_plan_vectors.json").read_text(encoding="utf-8"))["vectors"]
STAGE3_19_IDS = (
    "A1", "A2", "A3", "A4",
    "B1", "B2", "B3",
    "C1", "C2", "C3",
    "D1", "D2", "D3",
    "E1", "E2", "E3",
    "F1", "F2", "F3", "F4",
)
# 注：phase11_typed_plan_vectors.json 中 category="stage3_19" 精确包含 19 个冻结 Stage 3 场景。
STAGE3_VECTORS = [v for v in VECTORS if v.get("category") == "stage3_19"]


def _canon(obj: object) -> str:
    return json.dumps(obj, ensure_ascii=False, separators=(",", ":"), sort_keys=True)


def _build_context_from_vector(vec: dict) -> ContextP01Context:
    anchor = vec["anchor"]
    action = vec["action"]
    execution_id = "9501"
    eligible_source = None
    snapshots: list[dict] = []
    user_seq = "1"
    prev_exec = None

    snap = vec.get("inherited_snapshot")
    if snap is not None and action == "TURN":
        snap_ctx = SnapshotContext(
            metrics=tuple(snap["metrics"]),
            interval=SalesInterval(start_time=snap["start_time"], end_time=snap["end_time"]),
            basis="PAID_AT_GROSS",
        )
        snap_digest = hashlib.sha256(_canon(snap_ctx.model_dump(mode="json")).encode("utf-8")).hexdigest()
        eligible_source = {
            "execution_id": snap["execution_id"],
            "user_message_id": "5001",
            "user_seq": "1",
            "topic_root_execution_id": snap["execution_id"],
            "schema_version": 1,
            "policy_version": "paid-at-gross-v1",
            "digest": snap_digest,
        }
        snapshots = [{"ref": eligible_source, "approved_context": snap_ctx.model_dump(mode="json")}]
        user_seq = "2"
        prev_exec = snap["execution_id"]

    clar_ref = None
    clar_proj = None
    clar = vec.get("clarification")
    if clar is not None or action == "ABANDON":
        user_seq = "2"
        prev_exec = "6010"
        cid = "33333333-3333-4333-8333-333333333333"
        clar_ref = (
            {"id": cid, "submitted_version": "1", "claim_version": "2"}
            if action == "ANSWER"
            else {"id": cid, "submitted_version": "1", "claim_version": None}
        )
        if action == "ANSWER" and clar is not None:
            interval = (
                {"start_time": clar["confirmed_start_time"], "end_time": clar["confirmed_end_time"]}
                if clar.get("confirmed_start_time") and clar.get("confirmed_end_time")
                else None
            )
            clar_proj = {
                "id": cid,
                "version": "2",
                "origin_execution_id": "6010",
                "origin_user_message_id": "6001",
                "asked_by_execution_id": "6010",
                "clarification_message_id": "6002",
                "step_no": 1,
                "claimed_by_execution_id": execution_id,
                "missing_slots": list(clar["missing_slots"]),
                "confirmed_context": {
                    "metrics": list(clar["confirmed_metrics"]),
                    "interval": interval,
                    "basis": "PAID_AT_GROSS",
                },
                "expires_at": "2026-11-04T08:30:00.000Z",
            }

    cursor = {"user_seq": user_seq, "previous_execution_id": prev_exec, "eligible_source": eligible_source}
    binding = {
        "version": "p11-context-v1",
        "action": action,
        "user_message_id": "9601",
        "user_seq": user_seq,
        "turn_time_anchor": anchor,
        "history_cursor": cursor,
        "clarification_ref": clar_ref,
    }
    projection = {
        "version": "p11-context-v1",
        "history_cursor": cursor,
        "eligible_source": eligible_source,
        "snapshots": snapshots,
    }
    request_id = str(uuid4())
    current = ContextP01Context.model_validate(
        {
            "purpose": "CHAT",
            "execution_id": execution_id,
            "merchant_id": "1",
            "user_id": "10",
            "conversation_id": "100",
            "requestId": request_id,
            "question": vec["question"],
            "allowed_actions": ["context.read", "sales.read"],
            "server_time": anchor,
            "deadline_at": "2026-11-04T08:18:20.123Z",
            "grant_expires_at": "2026-11-04T08:18:50.123Z",
            "time_policy": None,
            "statistics_policy": None,
            "context_binding": binding,
            "context_projection": projection,
            "clarification_projection": clar_proj,
            "projection_digest": "0" * 64,
        }
    )
    return current.model_copy(
        update={
            "projection_digest": projection_fingerprint(
                current,
                current.context_binding,
                current.context_projection,
                current.clarification_projection,
            )
        }
    )


def _wire_plan_from_vector(vec: dict) -> dict:
    plan = dict(vec["plan"])
    plan.pop("missing_slots", None)
    if vec["action"] == "ANSWER":
        plan.pop("relation", None)
    return plan


class _FakeTypedSession:
    def __init__(self, responses: list[str]):
        self._responses = list(responses)
        self.calls: list[tuple[str, str, list[dict]]] = []
        self.checkpoints = 0

    async def checkpoint(self) -> None:
        self.checkpoints += 1

    async def complete(self, stage, messages, *, mode, schema_version):
        assert mode is StructuredOutputMode.JSON_SCHEMA
        self.calls.append((stage, schema_version, messages))
        text = self._responses.pop(0)
        return Completion(
            model="qwen3.7-plus",
            finish_reason="stop",
            usage=Usage(prompt_tokens=260, completion_tokens=140),
            first_token_seconds=0.1,
            elapsed_seconds=0.2,
            text=text,
            tool_calls=(),
        )


def test_stage3_all_19_frozen_scenarios_through_m2_typed_runtime():
    """通过 M2 受控入口 evaluate_typed_turn 完整回归全部 19 个冻结 Stage 3 场景。"""
    assert len(STAGE3_VECTORS) == 19
    assert {v["id"] for v in STAGE3_VECTORS} <= set(STAGE3_19_IDS)

    for vec in STAGE3_VECTORS:
        current = _build_context_from_vector(vec)
        turn = current.verified_turn()
        action = vec["action"]
        exp = vec["expected"]

        if action == "ABANDON":
            session = _FakeTypedSession([])
            decision = asyncio.run(evaluate_typed_turn(current, turn, session))
            assert decision.outcome == "REJECT"
            assert session.calls == []
            continue

        wire_plan = _wire_plan_from_vector(vec)
        review = vec["review"]
        session = _FakeTypedSession([_canon(wire_plan), _canon(review)])
        decision = asyncio.run(evaluate_typed_turn(current, turn, session))

        # 验证强制 REVIEW、Action 窄化 Schema 与 REVIEW 剥离 confidence。
        expected_schema = {
            "TURN": TYPED_TURN_PLAN_TURN_SCHEMA_NAME,
            "NEW_TOPIC": TYPED_TURN_PLAN_NEW_TOPIC_SCHEMA_NAME,
            "ANSWER": TYPED_TURN_PLAN_ANSWER_SCHEMA_NAME,
        }[action]
        assert [c[0] for c in session.calls] == ["INTERPRET", "REVIEW"]
        assert session.calls[0][1] == expected_schema
        assert session.calls[1][1] == TYPED_TURN_REVIEW_SCHEMA_NAME
        review_user = json.loads(session.calls[1][2][1]["content"])
        assert "confidence" not in review_user["plan"]

        if exp["disposition"] == "ACCEPT_SALES":
            assert decision.outcome == "SALES", f"{vec['id']} failed: {decision}"
            assert decision.context is not None
            assert decision.context.metrics == (exp["metric"],)
            assert decision.context.interval is not None
            assert decision.context.interval.start_time == exp["start_time"]
            assert decision.context.interval.end_time == exp["end_time"]
            assert decision.source_execution_id == exp["source_execution_id"]
        elif exp["disposition"] == "CLARIFY":
            assert decision.outcome == "CLARIFY", f"{vec['id']} failed: {decision}"
            assert tuple(decision.missing_slots) == tuple(exp["missing_slots"])
        elif exp["disposition"] == "NON_BUSINESS":
            assert decision.outcome == "INDEPENDENT", f"{vec['id']} failed: {decision}"
        else:
            assert decision.outcome in ("REJECT", "INVALID_ANSWER"), f"{vec['id']} failed: {decision}"


def test_m2_typed_runtime_security_boundaries_and_error_propagation():
    """验证 M2 运行期安全防线：E2 误判拒收、REVIEW 非法 fields 拒收、无 sales.read 拒收、Provider 异常透传。"""
    e2_vec = next(v for v in STAGE3_VECTORS if v["id"] == "E2")
    e2_ctx = _build_context_from_vector(e2_vec)
    e2_turn = e2_ctx.verified_turn()
    # 1. 即使模型将 E2 错判为普通 SALES_QUERY，确定性合并仍安全拒绝。
    faulty_e2 = {
        "intent": "SALES_QUERY",
        "relation": "NEW",
        "metric_action": "GROSS_SALES_AMOUNT",
        "period_action": "YESTERDAY",
        "negated_period": "NONE",
        "unsupported_conditions": [],
        "confidence": "HIGH",
    }
    session_e2 = _FakeTypedSession([_canon(faulty_e2), _canon({"verdict": "SUPPORTED", "fields": []})])
    assert asyncio.run(evaluate_typed_turn(e2_ctx, e2_turn, session_e2)).outcome == "REJECT"

    # 2. A3 REVIEW 返回 SUPPORTED 但带非空 fields=["metric","period"]（复现 M1-04 A3 故障）必须 Fail-Closed 拒绝。
    a3_vec = next(v for v in STAGE3_VECTORS if v["id"] == "A3")
    a3_ctx = _build_context_from_vector(a3_vec)
    a3_turn = a3_ctx.verified_turn()
    session_bad_rev = _FakeTypedSession([
        _canon(_wire_plan_from_vector(a3_vec)),
        _canon({"verdict": "SUPPORTED", "fields": ["metric", "period"]}),
    ])
    assert asyncio.run(evaluate_typed_turn(a3_ctx, a3_turn, session_bad_rev)).outcome == "REJECT"

    # 3. 缺少 sales.read 权限时，即使是合法 A1 也必须拒绝。
    a1_vec = next(v for v in STAGE3_VECTORS if v["id"] == "A1")
    a1_no_perm = _build_context_from_vector(a1_vec).model_copy(update={"allowed_actions": []})
    session_no_perm = _FakeTypedSession([
        _canon(_wire_plan_from_vector(a1_vec)),
        _canon({"verdict": "SUPPORTED", "fields": []}),
    ])
    assert asyncio.run(evaluate_typed_turn(a1_no_perm, a1_no_perm.verified_turn(), session_no_perm)).outcome == "REJECT"

    # 4. Provider 基础设施异常必须原样透传给 AgentWorker 执行恢复链路，不能被静默吞为语义拒绝。
    class _ErrorSession(_FakeTypedSession):
        async def complete(self, stage, messages, *, mode, schema_version):
            raise ProviderError(ProviderErrorCode.TIMEOUT)

    a1_ctx = _build_context_from_vector(a1_vec)
    with pytest.raises(ProviderError) as exc_info:
        asyncio.run(evaluate_typed_turn(a1_ctx, a1_ctx.verified_turn(), _ErrorSession([])))
    assert exc_info.value.code is ProviderErrorCode.TIMEOUT


def test_m2_semantic_plan_mode_feature_flag_defaults_legacy(monkeypatch):
    """验证功能开关 SEMANTIC_PLAN_MODE 默认 legacy，禁止误启，非法值 Fail-Closed。"""
    monkeypatch.delenv("SEMANTIC_PLAN_MODE", raising=False)
    assert SemanticPlanMode.from_env(context_enabled=False, worker=WorkerMode.MOCK) is SemanticPlanMode.LEGACY

    monkeypatch.setenv("SEMANTIC_PLAN_MODE", "typed")
    assert SemanticPlanMode.from_env(context_enabled=True, worker=WorkerMode.REAL) is SemanticPlanMode.TYPED
    with pytest.raises(ConfigurationError):
        SemanticPlanMode.from_env(context_enabled=False, worker=WorkerMode.REAL)
    with pytest.raises(ConfigurationError):
        SemanticPlanMode.from_env(context_enabled=True, worker=WorkerMode.MOCK)

    monkeypatch.setenv("SEMANTIC_PLAN_MODE", "shadow_invalid")
    with pytest.raises(ConfigurationError):
        SemanticPlanMode.from_env(context_enabled=True, worker=WorkerMode.REAL)

    # 确认冻结契约哈希非空且包含全部 7 项。
    assert len(typed_contract_hashes()) == 7
