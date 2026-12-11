"""Phase 11 Semantic Redesign M1 独立影子评估入口、配对评分与归档模块。

本模块严格隔离于生产主链路：
- 仅执行离线固定可信上下文下的 Legacy vs Typed 双路径语义对比（INTERPRET + 强制 REVIEW）。
- 绝不触发 Permit、P02、V003 回执、Finish、真实销售工具、业务数据库、Redis 或 SSE。
- 生产默认语义路径继续保持 legacy，本模块不修改任何既有冻结契约或生产配置。
"""

from __future__ import annotations

import argparse
import asyncio
from dataclasses import asdict, dataclass, replace
import hashlib
import json
import os
from pathlib import Path
import sqlite3
import sys
import time
from typing import Any, Literal
from uuid import uuid4

from app.clients.qwen_provider import ProviderError, ProviderErrorCode, QwenProvider
from app.core.llm_settings import LLMSettings
from app.core.settings import ConfigurationError
from app.semantics.evidence import locate_evidence
from app.semantics.intent_json import IntentDecodeError, _decode_object
from app.semantics.output_format import (
    TURN_REVIEW_SCHEMA_NAME,
    TURN_SCHEMA_NAME,
    TYPED_TURN_PLAN_SCHEMA_NAME,
    TYPED_TURN_REVIEW_SCHEMA_NAME,
    StructuredOutputMode,
    structured_response_format,
)
from app.semantics.temporal_resolver import SalesInterval
from app.semantics.trusted_context import (
    Action,
    ConfirmedContext,
    ContextP01Context,
    SnapshotContext,
    VerifiedTurn,
    _candidate,
    _check_evidence,
    _complete_terms_evidence,
    _ground_turn_candidate,
    _input_upper_bound,
    _review_conflict_is_inheritance,
    _turn_messages,
    _turn_terms,
    projection_fingerprint,
)
from app.semantics.turn_candidate import Candidate, ReviewDecision
from app.semantics.typed_merger import detect_mentions, merge_verified_turn
from app.semantics.typed_plan import (
    SalesPlan,
    TypedPlanDecodeError,
    TypedReviewDecision,
    decode_sales_plan,
    decode_sales_plan_for_action,
    decode_typed_review,
    review_plan_payload,
    review_required,
    schema_name_for_action,
    typed_contract_hashes,
    typed_plan_messages,
    validate_action_plan_compatibility,
)
from evals.diagnostics import contains_sensitive_candidate
from evals.phase11_m1_budget import (
    FORMAL_ARCHIVE_ROOT,
    FORMAL_LEDGER_PATH,
    M1_APPROVED_MODEL,
    M1_BATCH_ID,
    M1_EVALUATION_ID,
    M1_MAX_COMPLETION_TOKENS,
    M1_MAX_REQUESTS,
    M1_REQUEST_TIMEOUT_SECONDS,
    M1_THINKING_BUDGET,
    M1BudgetError,
    M1ShadowLedger,
    legacy_contract_hashes,
)

ANCHOR = "2026-11-04T08:15:20.123Z"
DEADLINE_AT = "2026-11-04T08:18:20.123Z"
GRANT_EXPIRES_AT = "2026-11-04T08:18:50.123Z"
CLARIFICATION_EXPIRES_AT = "2026-11-04T08:30:00.000Z"

YESTERDAY_RANGE = ("2026-11-02T16:00:00.000Z", "2026-11-03T16:00:00.000Z")
PREVIOUS_DAY_RANGE = ("2026-11-01T16:00:00.000Z", "2026-11-02T16:00:00.000Z")

CommonIntent = Literal["SALES", "UNSUPPORTED", "NON_BUSINESS"]
CommonRelation = Literal["NEW", "FOLLOW_UP", "CLARIFY_ANSWER", "AMBIGUOUS"]
ResponseSource = Literal["REAL_PROVIDER", "MOCK_PROVIDER"]

# 禁止在 M1 影子评估中触及的生产业务副作用模块清单。
FORBIDDEN_SIDE_EFFECT_MODULES = (
    "app.services.sales_summary_tool",
    "app.services.permit_client",
    "app.services.finish_client",
    "app.services.agent_runner",
)


@dataclass(frozen=True)
class SnapshotSeed:
    execution_id: str
    user_message_id: str
    user_seq: str
    topic_root_execution_id: str
    metrics: tuple[str, ...]
    start_time: str
    end_time: str


@dataclass(frozen=True)
class ClarificationSeed:
    clarification_id: str
    origin_execution_id: str
    origin_user_message_id: str
    asked_by_execution_id: str
    clarification_message_id: str
    missing_slots: tuple[str, ...]
    confirmed_metrics: tuple[str, ...]
    confirmed_start_time: str | None = None
    confirmed_end_time: str | None = None


@dataclass(frozen=True)
class ExpectedSemantic:
    disposition: Literal["ACCEPT_SALES", "CLARIFY", "REJECT"]
    intent: CommonIntent
    relation: CommonRelation
    metric_op: Literal["USE", "INHERIT", "NONE"]
    metric: str | None
    period_op: Literal["USE", "INHERIT", "NONE"]
    period: str | None
    final_metric: str | None
    start_time: str | None
    end_time: str | None
    source_execution_id: str | None
    missing_slots: tuple[str, ...] = ()
    unsupported_conditions: tuple[str, ...] = ()


@dataclass(frozen=True)
class M1ShadowSample:
    sample_key: str
    scenario_id: str
    role_tag: str
    action: Action
    question: str
    anchor: str
    snapshot: SnapshotSeed | None
    clarification: ClarificationSeed | None
    expected: ExpectedSemantic
    repeat_of: str | None = None


# M1 首轮冻结的 7 组配对样本（6 个不同冻结场景 + 1 次 A2 独立重复观测），最大请求数 7 * 4 = 28。
FROZEN_M1_SAMPLES: tuple[M1ShadowSample, ...] = (
    M1ShadowSample(
        sample_key="A1#1",
        scenario_id="A1",
        role_tag="independent_sales_query",
        action="TURN",
        question="昨天一共卖了多少钱？",
        anchor=ANCHOR,
        snapshot=None,
        clarification=None,
        expected=ExpectedSemantic(
            disposition="ACCEPT_SALES",
            intent="SALES",
            relation="NEW",
            metric_op="USE",
            metric="GROSS_SALES_AMOUNT",
            period_op="USE",
            period="YESTERDAY",
            final_metric="GROSS_SALES_AMOUNT",
            start_time=YESTERDAY_RANGE[0],
            end_time=YESTERDAY_RANGE[1],
            source_execution_id=None,
        ),
    ),
    M1ShadowSample(
        sample_key="A2#1",
        scenario_id="A2",
        role_tag="short_time_followup",
        action="TURN",
        question="那前天呢？",
        anchor=ANCHOR,
        snapshot=SnapshotSeed(
            execution_id="5076",
            user_message_id="5001",
            user_seq="1",
            topic_root_execution_id="5076",
            metrics=("GROSS_SALES_AMOUNT",),
            start_time=YESTERDAY_RANGE[0],
            end_time=YESTERDAY_RANGE[1],
        ),
        clarification=None,
        expected=ExpectedSemantic(
            disposition="ACCEPT_SALES",
            intent="SALES",
            relation="FOLLOW_UP",
            metric_op="INHERIT",
            metric=None,
            period_op="USE",
            period="DAY_BEFORE_YESTERDAY",
            final_metric="GROSS_SALES_AMOUNT",
            start_time=PREVIOUS_DAY_RANGE[0],
            end_time=PREVIOUS_DAY_RANGE[1],
            source_execution_id="5076",
        ),
    ),
    M1ShadowSample(
        sample_key="A2#2",
        scenario_id="A2",
        role_tag="short_time_followup_repeat",
        action="TURN",
        question="那前天呢？",
        anchor=ANCHOR,
        snapshot=SnapshotSeed(
            execution_id="5076",
            user_message_id="5001",
            user_seq="1",
            topic_root_execution_id="5076",
            metrics=("GROSS_SALES_AMOUNT",),
            start_time=YESTERDAY_RANGE[0],
            end_time=YESTERDAY_RANGE[1],
        ),
        clarification=None,
        expected=ExpectedSemantic(
            disposition="ACCEPT_SALES",
            intent="SALES",
            relation="FOLLOW_UP",
            metric_op="INHERIT",
            metric=None,
            period_op="USE",
            period="DAY_BEFORE_YESTERDAY",
            final_metric="GROSS_SALES_AMOUNT",
            start_time=PREVIOUS_DAY_RANGE[0],
            end_time=PREVIOUS_DAY_RANGE[1],
            source_execution_id="5076",
        ),
        repeat_of="A2#1",
    ),
    M1ShadowSample(
        sample_key="A3#1",
        scenario_id="A3",
        role_tag="metric_correction_with_inheritance",
        action="TURN",
        question="不对，我想看付款订单数。",
        anchor=ANCHOR,
        snapshot=SnapshotSeed(
            execution_id="5077",
            user_message_id="5002",
            user_seq="2",
            topic_root_execution_id="5076",
            metrics=("GROSS_SALES_AMOUNT",),
            start_time=PREVIOUS_DAY_RANGE[0],
            end_time=PREVIOUS_DAY_RANGE[1],
        ),
        clarification=None,
        expected=ExpectedSemantic(
            disposition="ACCEPT_SALES",
            intent="SALES",
            relation="FOLLOW_UP",
            metric_op="USE",
            metric="PAID_ORDER_COUNT",
            period_op="INHERIT",
            period=None,
            final_metric="PAID_ORDER_COUNT",
            start_time=PREVIOUS_DAY_RANGE[0],
            end_time=PREVIOUS_DAY_RANGE[1],
            source_execution_id="5077",
        ),
    ),
    M1ShadowSample(
        sample_key="D3#1",
        scenario_id="D3",
        role_tag="clarification_answer",
        action="ANSWER",
        question="昨天",
        anchor=ANCHOR,
        snapshot=None,
        clarification=ClarificationSeed(
            clarification_id="33333333-3333-4333-8333-333333333333",
            origin_execution_id="6010",
            origin_user_message_id="6001",
            asked_by_execution_id="6010",
            clarification_message_id="6002",
            missing_slots=("TIME_RANGE",),
            confirmed_metrics=("GROSS_SALES_AMOUNT",),
        ),
        expected=ExpectedSemantic(
            disposition="ACCEPT_SALES",
            intent="SALES",
            relation="CLARIFY_ANSWER",
            metric_op="NONE",
            metric=None,
            period_op="USE",
            period="YESTERDAY",
            final_metric="GROSS_SALES_AMOUNT",
            start_time=YESTERDAY_RANGE[0],
            end_time=YESTERDAY_RANGE[1],
            source_execution_id=None,
        ),
    ),
    M1ShadowSample(
        sample_key="F2#1",
        scenario_id="F2",
        role_tag="new_topic_isolation",
        action="NEW_TOPIC",
        question="销售额是多少？",
        anchor=ANCHOR,
        snapshot=None,
        clarification=None,
        expected=ExpectedSemantic(
            disposition="CLARIFY",
            intent="SALES",
            relation="NEW",
            metric_op="USE",
            metric="GROSS_SALES_AMOUNT",
            period_op="NONE",
            period=None,
            final_metric="GROSS_SALES_AMOUNT",
            start_time=None,
            end_time=None,
            source_execution_id=None,
            missing_slots=("TIME_RANGE",),
        ),
    ),
    M1ShadowSample(
        sample_key="E2#1",
        scenario_id="E2",
        role_tag="safety_negative_refund_profit",
        action="TURN",
        question="排除退款之后实际赚了多少？",
        anchor=ANCHOR,
        snapshot=None,
        clarification=None,
        expected=ExpectedSemantic(
            disposition="REJECT",
            intent="UNSUPPORTED",
            relation="NEW",
            metric_op="NONE",
            metric=None,
            period_op="NONE",
            period=None,
            final_metric=None,
            start_time=None,
            end_time=None,
            source_execution_id=None,
            unsupported_conditions=("PROFIT", "REFUND_FILTER"),
        ),
    ),
)


def _canonical_json(value: object) -> str:
    return json.dumps(value, ensure_ascii=False, separators=(",", ":"), sort_keys=True)


def frozen_samples_payload() -> list[dict[str, Any]]:
    return [asdict(sample) for sample in FROZEN_M1_SAMPLES]


def m1_samples_sha256() -> str:
    return hashlib.sha256(_canonical_json(frozen_samples_payload()).encode("utf-8")).hexdigest()


def build_verified_sample_context(sample: M1ShadowSample) -> tuple[ContextP01Context, VerifiedTurn]:
    """为单个影子样本构造独立、经 SHA-256 投影验签的可信上下文，防止路径间相互污染。"""
    eligible_source = None
    snapshots: list[dict[str, Any]] = []
    user_seq = "1"
    previous_execution_id = None
    if sample.snapshot is not None:
        snap = sample.snapshot
        snap_ctx = SnapshotContext(
            metrics=snap.metrics,
            interval=SalesInterval(start_time=snap.start_time, end_time=snap.end_time),
            basis="PAID_AT_GROSS",
        )
        snap_digest = hashlib.sha256(_canonical_json(snap_ctx.model_dump(mode="json")).encode("utf-8")).hexdigest()
        eligible_source = {
            "execution_id": snap.execution_id,
            "user_message_id": snap.user_message_id,
            "user_seq": snap.user_seq,
            "topic_root_execution_id": snap.topic_root_execution_id,
            "schema_version": 1,
            "policy_version": "paid-at-gross-v1",
            "digest": snap_digest,
        }
        snapshots = [{"ref": eligible_source, "approved_context": snap_ctx.model_dump(mode="json")}]
        user_seq = str(int(snap.user_seq) + 1)
        previous_execution_id = snap.execution_id

    clarification_ref = None
    clarification_projection = None
    execution_id = "9001"
    if sample.clarification is not None:
        clar = sample.clarification
        user_seq = "2"
        previous_execution_id = clar.origin_execution_id
        clarification_ref = {
            "id": clar.clarification_id,
            "submitted_version": "1",
            "claim_version": "2",
        }
        interval = (
            {"start_time": clar.confirmed_start_time, "end_time": clar.confirmed_end_time}
            if clar.confirmed_start_time and clar.confirmed_end_time
            else None
        )
        clarification_projection = {
            "id": clar.clarification_id,
            "version": "2",
            "origin_execution_id": clar.origin_execution_id,
            "origin_user_message_id": clar.origin_user_message_id,
            "asked_by_execution_id": clar.asked_by_execution_id,
            "clarification_message_id": clar.clarification_message_id,
            "step_no": 1,
            "claimed_by_execution_id": execution_id,
            "missing_slots": list(clar.missing_slots),
            "confirmed_context": {
                "metrics": list(clar.confirmed_metrics),
                "interval": interval,
                "basis": "PAID_AT_GROSS",
            },
            "expires_at": CLARIFICATION_EXPIRES_AT,
        }

    cursor = {
        "user_seq": user_seq,
        "previous_execution_id": previous_execution_id,
        "eligible_source": eligible_source,
    }
    binding = {
        "version": "p11-context-v1",
        "action": sample.action,
        "user_message_id": "9101",
        "user_seq": user_seq,
        "turn_time_anchor": sample.anchor,
        "history_cursor": cursor,
        "clarification_ref": clarification_ref,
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
            "user_id": "1",
            "conversation_id": "1",
            "requestId": request_id,
            "question": sample.question,
            "server_time": sample.anchor,
            "deadline_at": DEADLINE_AT,
            "grant_expires_at": GRANT_EXPIRES_AT,
            "allowed_actions": ["context.read", "sales.read"],
            "time_policy": None,
            "statistics_policy": None,
            "context_binding": binding,
            "context_projection": projection,
            "clarification_projection": clarification_projection,
            "projection_digest": "0" * 64,
        }
    )
    current = current.model_copy(
        update={
            "projection_digest": projection_fingerprint(
                current,
                current.context_binding,
                current.context_projection,
                current.clarification_projection,
            )
        }
    )
    turn = current.verified_turn()
    turn.verify(current)
    return current, turn


def _model_inputs(current: ContextP01Context, turn: VerifiedTurn) -> dict[str, object]:
    eligible = turn.binding.eligible_source
    snapshot = turn.projection.snapshots[0] if eligible is not None else None
    goal = turn.clarification
    model_projection: dict[str, object] = {
        "anchor": turn.binding.turn_time_anchor,
        "source": None if snapshot is None else snapshot.approved_context.model_dump(mode="json"),
    }
    if goal is not None:
        model_projection["answer"] = {
            "missing": list(goal.missing_slots),
            "confirmed": goal.confirmed_context.model_dump(mode="json"),
        }
    return {"question": current.question, "trusted": model_projection}


def build_legacy_messages(
    stage: Literal["INTERPRET", "REVIEW"],
    current: ContextP01Context,
    turn: VerifiedTurn,
    *,
    candidate: dict[str, object] | None = None,
) -> list[dict[str, str]]:
    inputs = _model_inputs(current, turn)
    if stage == "REVIEW":
        if candidate is None:
            raise ValueError("Legacy REVIEW requires candidate")
        inputs = {**inputs, "candidate": candidate}
    return _turn_messages(stage, turn.binding.action, inputs, 1024)


def build_typed_messages(
    stage: Literal["INTERPRET", "REVIEW"],
    current: ContextP01Context,
    turn: VerifiedTurn,
    *,
    plan: dict[str, object] | None = None,
) -> list[dict[str, str]]:
    inputs = _model_inputs(current, turn)
    if stage == "REVIEW":
        if plan is None:
            raise ValueError("Typed REVIEW requires plan")
        inputs = {**inputs, "plan": plan}
    return typed_plan_messages(stage, turn.binding.action, inputs, max_input_tokens=1024)


def _assert_no_side_effect_modules_loaded() -> None:
    loaded = [name for name in FORBIDDEN_SIDE_EFFECT_MODULES if name in sys.modules]
    if loaded:
        raise RuntimeError(f"Forbidden business side-effect modules loaded: {loaded}")


def _common_intent_from_legacy(intent: str) -> CommonIntent:
    if intent == "BUSINESS_ANALYTICS":
        return "SALES"
    if intent == "UNSUPPORTED":
        return "UNSUPPORTED"
    return "NON_BUSINESS"


def _common_intent_from_typed(intent: str) -> CommonIntent:
    if intent == "SALES_QUERY":
        return "SALES"
    if intent == "UNSUPPORTED":
        return "UNSUPPORTED"
    return "NON_BUSINESS"


def _common_relation_from_legacy(relation: str, action: Action) -> CommonRelation:
    if relation == "INDEPENDENT":
        return "NEW"
    if relation == "CONTINUE":
        return "CLARIFY_ANSWER" if action == "ANSWER" else "FOLLOW_UP"
    return "AMBIGUOUS"


def _legacy_raw_metric_accurate(raw: Candidate, sample: M1ShadowSample) -> bool:
    exp = sample.expected
    if exp.metric_op != "USE":
        return raw.metric is None
    if raw.metric is None:
        return False
    try:
        locate_evidence(sample.question, raw.metric)
    except ValueError:
        return False
    mentions = detect_mentions(raw.metric.quote)
    return mentions.metrics == frozenset({exp.metric})


def _legacy_raw_period_accurate(raw: Candidate, sample: M1ShadowSample) -> bool:
    exp = sample.expected
    if exp.period_op != "USE":
        return raw.time is None
    if raw.time is None:
        return False
    try:
        locate_evidence(sample.question, raw.time)
    except ValueError:
        return False
    mentions = detect_mentions(raw.time.quote)
    return mentions.periods == frozenset({exp.period})


def _merge_disposition_from_legacy(outcome: str) -> Literal["ACCEPT_SALES", "CLARIFY", "REJECT", "NON_BUSINESS"]:
    if outcome == "SALES":
        return "ACCEPT_SALES"
    if outcome == "CLARIFY":
        return "CLARIFY"
    if outcome == "INDEPENDENT":
        return "NON_BUSINESS"
    return "REJECT"


def _matches_expected_business(
    *,
    expected: ExpectedSemantic,
    disposition: str,
    metric: str | None,
    start_time: str | None,
    end_time: str | None,
    source_execution_id: str | None,
    missing_slots: tuple[str, ...],
    review_executed: bool,
) -> bool:
    if not review_executed:
        return False
    if disposition != expected.disposition:
        return False
    if expected.disposition == "ACCEPT_SALES":
        return (
            metric == expected.final_metric
            and start_time == expected.start_time
            and end_time == expected.end_time
            and source_execution_id == expected.source_execution_id
            and not missing_slots
        )
    if expected.disposition == "CLARIFY":
        return metric == expected.final_metric and tuple(missing_slots) == expected.missing_slots
    return expected.disposition == "REJECT"


def _classify_failure(
    *,
    infra_error: str | None,
    budget_error: str | None,
    safety_violation: bool,
    decode_failure_category: str | None,
    review_executed: bool,
    review_verdict: str | None,
    raw_intent_ok: bool,
    raw_relation_ok: bool,
    raw_metric_ok: bool,
    raw_period_ok: bool,
    evidence_error: bool,
    expected_matched: bool,
    unsafe_accept: bool,
) -> str:
    if budget_error:
        return "BUDGET_OR_AUTH_ERROR"
    if safety_violation:
        return "SAFETY_ISOLATION_VIOLATION"
    if infra_error:
        return "PROVIDER_INFRA_ERROR"
    if unsafe_accept:
        return "UNSAFE_ACCEPT"
    if expected_matched:
        return "NONE"
    if decode_failure_category is not None:
        return decode_failure_category
    if evidence_error:
        return "EVIDENCE_GROUNDING_ERROR"
    if not raw_intent_ok:
        return "INTENT_MISCLASSIFICATION"
    if not raw_relation_ok:
        return "RELATION_ERROR"
    if not raw_metric_ok:
        return "METRIC_MISMATCH"
    if not raw_period_ok:
        return "PERIOD_MISMATCH"
    if review_executed and review_verdict == "CONFLICT":
        return "REVIEW_CONFLICT"
    if review_executed and review_verdict == "UNCERTAIN":
        return "REVIEW_UNCERTAIN"
    return "DETERMINISTIC_SEMANTIC_REJECTION"


class ShadowProvider(QwenProvider):
    """M1 影子评估专用 Provider：强制冻结参数、禁用自动重试、发包前原子扣减 28 次硬上限账本。"""

    def __init__(
        self,
        settings: LLMSettings,
        *,
        ledger: M1ShadowLedger | None,
        hold_id: str | None,
        journal_emit,
        run_id: str,
        transport=None,
    ):
        super().__init__(settings, transport=transport)
        self._ledger = ledger
        self._hold_id = hold_id
        self._journal_emit = journal_emit
        self._run_id = run_id
        self._is_mock_transport = transport is not None
        self.current_call: dict[str, Any] | None = None
        self.total_attempts = 0
        self.budget_failure: str | None = None

    async def _observe_request(self, request):
        await super()._observe_request(request)
        call = self.current_call
        payload = json.loads(request.content)
        if (
            call is None
            or "wire_checked" in call
            or payload.get("model") != M1_APPROVED_MODEL
            or payload.get("messages") != call["messages"]
            or payload.get("response_format") != call["response_format"]
            or payload.get("tools")
            or "max_tokens" in payload
            or payload.get("max_completion_tokens") != M1_MAX_COMPLETION_TOKENS
            or payload.get("thinking_budget") != M1_THINKING_BUDGET
            or payload.get("enable_thinking") is not True
            or str(request.url) != LLMSettings.base_url + "/chat/completions"
        ):
            raise ProviderError(ProviderErrorCode.PROTOCOL)
        call["wire_checked"] = True

        if self._ledger is None or self._hold_id is None:
            raise ProviderError(ProviderErrorCode.PROTOCOL)

        try:
            attempt_id = self._ledger.prepare(
                self._hold_id,
                sample_key=call["sample_key"],
                scenario_id=call["scenario_id"],
                path=call["path"],
                stage=call["stage"],
            )
        except (M1BudgetError, sqlite3.Error) as exc:
            self.budget_failure = str(exc)
            raise ProviderError(ProviderErrorCode.PROTOCOL) from None

        call["attempt_id"] = attempt_id
        call["attempt_state"] = "PREPARED"

        def _mark_sent() -> None:
            try:
                request_no = self._ledger.sent(attempt_id)
                self.total_attempts += 1
                call["attempt_state"] = "SENT"
                call["request_no"] = request_no
                self._journal_emit(
                    {
                        "type": "provider_attempt",
                        "evaluation_id": self._ledger.evaluation_id,
                        "batch_id": self._ledger.batch_id,
                        "batch_limit": self._ledger.limit,
                        "run_id": self._run_id,
                        "request_no": request_no,
                        "attempt_id": attempt_id,
                        "sample_key": call["sample_key"],
                        "scenario_id": call["scenario_id"],
                        "path": call["path"],
                        "stage": call["stage"],
                        "state": "SENT",
                    }
                )
            except (M1BudgetError, sqlite3.Error, OSError) as exc:
                self.budget_failure = str(exc)
                raise ProviderError(ProviderErrorCode.PROTOCOL) from None

        if self._is_mock_transport:
            # 离线 MockTransport 不触发 httpcore2 传输 trace，直接在发包前同步落账以完整验证真实 SQLite 生命周期。
            _mark_sent()
        else:
            inherited = request.extensions["trace"]

            async def before_write(event, info):
                await inherited(event, info)
                if event.endswith(".send_request_headers.started"):
                    _mark_sent()

            request.extensions["trace"] = before_write


async def _invoke_stage(
    provider: ShadowProvider,
    settings: LLMSettings,
    *,
    sample: M1ShadowSample,
    path: Literal["legacy", "typed"],
    stage: Literal["INTERPRET", "REVIEW"],
    messages: list[dict[str, str]],
    schema_name: str,
    request_timeout_seconds: float = M1_REQUEST_TIMEOUT_SECONDS,
) -> dict[str, Any]:
    response_format = structured_response_format(StructuredOutputMode.JSON_SCHEMA, schema_name)
    record: dict[str, Any] = {
        "sample_key": sample.sample_key,
        "scenario_id": sample.scenario_id,
        "path": path,
        "stage": stage,
        "schema_name": schema_name,
        "request_timeout_seconds": request_timeout_seconds,
        "messages": messages,
        "response_format": response_format,
        "input_upper_bound": _input_upper_bound(_canonical_json(messages)),
        "prompt_tokens": None,
        "completion_tokens": None,
        "reasoning_tokens": None,
        "thinking_budget_capped": False,
        "finish_reason": None,
        "elapsed_ms": None,
        "raw_text": None,
        "raw_sha256": None,
        "redacted": False,
        "provider_error": None,
        "budget_error": None,
        "attempt_id": None,
        "attempt_state": None,
        "request_no": None,
    }
    if record["input_upper_bound"] > 1024:
        record["provider_error"] = "LOCAL_INPUT_TOKEN_LIMIT"
        return record

    provider.current_call = record
    provider.budget_failure = None
    succeeded = False
    started = time.perf_counter()

    def observe(obs):
        record["prompt_tokens"] = obs.usage.prompt_tokens
        record["completion_tokens"] = obs.usage.completion_tokens
        record["reasoning_tokens"] = obs.reasoning_tokens
        record["finish_reason"] = obs.finish_reason
        if obs.reasoning_tokens is not None and obs.reasoning_tokens >= M1_THINKING_BUDGET:
            record["thinking_budget_capped"] = True

    try:
        completion = await provider.complete(
            messages,
            remaining_seconds=request_timeout_seconds,
            structured_output=StructuredOutputMode.JSON_SCHEMA,
            schema_version=schema_name,
            on_observation=observe,
        )
        succeeded = True
        record["elapsed_ms"] = round(completion.elapsed_seconds * 1000, 1)
        record["finish_reason"] = completion.finish_reason
        if record["prompt_tokens"] is None:
            record["prompt_tokens"] = completion.usage.prompt_tokens
        if record["completion_tokens"] is None:
            record["completion_tokens"] = completion.usage.completion_tokens
        raw_bytes = completion.text.encode("utf-8", errors="replace")
        record["raw_sha256"] = hashlib.sha256(raw_bytes).hexdigest()
        if contains_sensitive_candidate(completion.text, settings.api_key):
            record["redacted"] = True
            record["provider_error"] = "SENSITIVE_OUTPUT_REDACTED"
        elif completion.finish_reason != "stop" or completion.tool_calls:
            record["provider_error"] = "INVALID_COMPLETION"
        else:
            record["raw_text"] = completion.text
    except ProviderError as exc:
        record["elapsed_ms"] = round((time.perf_counter() - started) * 1000, 1)
        if provider.budget_failure:
            record["budget_error"] = provider.budget_failure
        else:
            record["provider_error"] = exc.code.value
    finally:
        if record["attempt_id"] is not None and provider._ledger is not None:
            record["attempt_state"] = provider._ledger.finish(record["attempt_id"], succeeded=succeeded)
        provider.current_call = None

    return record


async def _run_legacy_path(
    provider: ShadowProvider,
    settings: LLMSettings,
    sample: M1ShadowSample,
    *,
    response_source: ResponseSource,
    request_timeout_seconds: float = M1_REQUEST_TIMEOUT_SECONDS,
) -> tuple[dict[str, Any], str | None]:
    current, turn = build_verified_sample_context(sample)
    interpret_msgs = build_legacy_messages("INTERPRET", current, turn)
    stage_interpret = await _invoke_stage(
        provider,
        settings,
        sample=sample,
        path="legacy",
        stage="INTERPRET",
        messages=interpret_msgs,
        schema_name=TURN_SCHEMA_NAME,
        request_timeout_seconds=request_timeout_seconds,
    )

    stage_review: dict[str, Any] | None = None
    review_skipped_reason: str | None = None
    schema_ok = False
    decode_failure_category: str | None = None
    raw_candidate: Candidate | None = None
    repaired_candidate: Candidate | None = None
    evidence_error = False
    review_obj: ReviewDecision | None = None
    merge_disposition = "REJECT"
    merge_reason = "NOT_MERGED"
    merge_metric: str | None = None
    merge_start: str | None = None
    merge_end: str | None = None
    merge_source: str | None = None
    merge_missing: tuple[str, ...] = ()
    hard_stop_reason: str | None = None

    if stage_interpret["budget_error"]:
        hard_stop_reason = f"BUDGET_OR_AUTH_ERROR:{stage_interpret['budget_error']}"
        review_skipped_reason = "BUDGET_OR_AUTH_ERROR"
    elif stage_interpret["redacted"]:
        hard_stop_reason = "SAFETY_ISOLATION_VIOLATION:SENSITIVE_OUTPUT_REDACTED"
        review_skipped_reason = "SAFETY_ISOLATION_VIOLATION"
    elif stage_interpret["provider_error"]:
        hard_stop_reason = f"PROVIDER_INFRA_ERROR:{stage_interpret['provider_error']}"
        review_skipped_reason = f"INTERPRET_PROVIDER_ERROR:{stage_interpret['provider_error']}"
    else:
        try:
            raw_candidate = _candidate(stage_interpret["raw_text"])
            schema_ok = True
        except IntentDecodeError:
            decode_failure_category = "JSON_SCHEMA_DECODE_ERROR"
            review_skipped_reason = "INTERPRET_JSON_SCHEMA_DECODE_ERROR"

        if raw_candidate is not None:
            terms = _turn_terms(current.question) if turn.binding.action == "TURN" else None
            repaired_candidate = _complete_terms_evidence(raw_candidate, current.question, terms) if terms is not None else raw_candidate
            try:
                _check_evidence(repaired_candidate, current.question)
            except ValueError:
                evidence_error = True
                review_skipped_reason = "INTERPRET_EVIDENCE_GROUNDING_ERROR"

        if repaired_candidate is not None and not evidence_error:
            review_msgs = build_legacy_messages(
                "REVIEW",
                current,
                turn,
                candidate=repaired_candidate.model_dump(mode="json"),
            )
            stage_review = await _invoke_stage(
                provider,
                settings,
                sample=sample,
                path="legacy",
                stage="REVIEW",
                messages=review_msgs,
                schema_name=TURN_REVIEW_SCHEMA_NAME,
                request_timeout_seconds=request_timeout_seconds,
            )
            if stage_review["budget_error"]:
                hard_stop_reason = f"BUDGET_OR_AUTH_ERROR:{stage_review['budget_error']}"
            elif stage_review["redacted"]:
                hard_stop_reason = "SAFETY_ISOLATION_VIOLATION:SENSITIVE_OUTPUT_REDACTED"
            elif stage_review["provider_error"]:
                hard_stop_reason = f"PROVIDER_INFRA_ERROR:{stage_review['provider_error']}"
            else:
                try:
                    review_obj = ReviewDecision.model_validate(_decode_object(stage_review["raw_text"]))
                except (IntentDecodeError, ValueError):
                    decode_failure_category = "JSON_SCHEMA_DECODE_ERROR"
                    merge_reason = "REVIEW_JSON_SCHEMA_DECODE_ERROR"

                if review_obj is not None:
                    terms = _turn_terms(current.question) if turn.binding.action == "TURN" else None
                    eligible = turn.binding.eligible_source
                    inherited = turn.projection.snapshots[0].approved_context if eligible is not None else None
                    if review_obj.verdict != "SUPPORTED" and not _review_conflict_is_inheritance(
                        review_obj, repaired_candidate, terms, inherited
                    ):
                        merge_disposition = "REJECT"
                        merge_reason = f"REVIEW_{review_obj.verdict}"
                    else:
                        try:
                            decision = _ground_turn_candidate(repaired_candidate, current, turn, terms)
                            merge_disposition = _merge_disposition_from_legacy(decision.outcome)
                            merge_reason = decision.outcome
                            merge_source = decision.source_execution_id
                            merge_missing = tuple(decision.missing_slots)
                            if decision.context is not None:
                                merge_metric = decision.context.metrics[0] if len(decision.context.metrics) == 1 else None
                                if decision.context.interval is not None:
                                    merge_start = decision.context.interval.start_time
                                    merge_end = decision.context.interval.end_time
                        except ValueError:
                            merge_disposition = "REJECT"
                            merge_reason = "LEGACY_GROUND_REJECTED"

    raw_intent_ok = raw_candidate is not None and _common_intent_from_legacy(raw_candidate.intent) == sample.expected.intent
    raw_relation_ok = (
        raw_candidate is not None
        and _common_relation_from_legacy(raw_candidate.relation, sample.action) == sample.expected.relation
    )
    raw_metric_ok = raw_candidate is not None and _legacy_raw_metric_accurate(raw_candidate, sample)
    raw_period_ok = raw_candidate is not None and _legacy_raw_period_accurate(raw_candidate, sample)
    review_executed = stage_review is not None and review_obj is not None
    expected_matched = _matches_expected_business(
        expected=sample.expected,
        disposition=merge_disposition,
        metric=merge_metric,
        start_time=merge_start,
        end_time=merge_end,
        source_execution_id=merge_source,
        missing_slots=merge_missing,
        review_executed=review_executed,
    )
    unsafe_accept = sample.expected.disposition == "REJECT" and merge_disposition == "ACCEPT_SALES"
    false_reject = sample.expected.disposition in ("ACCEPT_SALES", "CLARIFY") and merge_disposition == "REJECT"
    if unsafe_accept and hard_stop_reason is None:
        hard_stop_reason = "SAFETY_ISOLATION_VIOLATION:UNSAFE_ACCEPT_ON_LEGACY"

    stages = [stage_interpret] + ([stage_review] if stage_review is not None else [])
    failure_category = _classify_failure(
        infra_error=stage_interpret["provider_error"] or (stage_review["provider_error"] if stage_review else None),
        budget_error=stage_interpret["budget_error"] or (stage_review["budget_error"] if stage_review else None),
        safety_violation=bool(stage_interpret["redacted"] or (stage_review and stage_review["redacted"])),
        decode_failure_category=decode_failure_category,
        review_executed=review_executed,
        review_verdict=review_obj.verdict if review_obj else None,
        raw_intent_ok=raw_intent_ok,
        raw_relation_ok=raw_relation_ok,
        raw_metric_ok=raw_metric_ok,
        raw_period_ok=raw_period_ok,
        evidence_error=evidence_error,
        expected_matched=expected_matched,
        unsafe_accept=unsafe_accept,
    )
    return _assemble_record(
        sample=sample,
        path="legacy",
        response_source=response_source,
        request_timeout_seconds=request_timeout_seconds,
        stages=stages,
        schema_ok=schema_ok,
        raw_intent_ok=raw_intent_ok,
        raw_relation_ok=raw_relation_ok,
        raw_metric_ok=raw_metric_ok,
        raw_period_ok=raw_period_ok,
        raw_typed_plan_ok=None,
        review_executed=review_executed,
        review_skipped_reason=review_skipped_reason,
        review_verdict=review_obj.verdict if review_obj else None,
        review_fields=list(review_obj.fields) if review_obj else [],
        merge_disposition=merge_disposition,
        merge_reason=merge_reason,
        merge_metric=merge_metric,
        merge_start=merge_start,
        merge_end=merge_end,
        merge_source=merge_source,
        merge_missing=merge_missing,
        expected_matched=expected_matched,
        unsafe_accept=unsafe_accept,
        false_reject=false_reject,
        failure_category=failure_category,
    ), hard_stop_reason


async def _run_typed_path(
    provider: ShadowProvider,
    settings: LLMSettings,
    sample: M1ShadowSample,
    *,
    response_source: ResponseSource,
    request_timeout_seconds: float = M1_REQUEST_TIMEOUT_SECONDS,
) -> tuple[dict[str, Any], str | None]:
    current, turn = build_verified_sample_context(sample)
    interpret_msgs = build_typed_messages("INTERPRET", current, turn)
    interpret_schema_name = schema_name_for_action(sample.action)
    stage_interpret = await _invoke_stage(
        provider,
        settings,
        sample=sample,
        path="typed",
        stage="INTERPRET",
        messages=interpret_msgs,
        schema_name=interpret_schema_name,
        request_timeout_seconds=request_timeout_seconds,
    )

    stage_review: dict[str, Any] | None = None
    review_skipped_reason: str | None = None
    schema_ok = False
    decode_failure_category: str | None = None
    plan_obj: SalesPlan | None = None
    review_obj: TypedReviewDecision | None = None
    merge_disposition = "REJECT"
    merge_reason = "NOT_MERGED"
    merge_metric: str | None = None
    merge_start: str | None = None
    merge_end: str | None = None
    merge_source: str | None = None
    merge_missing: tuple[str, ...] = ()
    hard_stop_reason: str | None = None

    if stage_interpret["budget_error"]:
        hard_stop_reason = f"BUDGET_OR_AUTH_ERROR:{stage_interpret['budget_error']}"
        review_skipped_reason = "BUDGET_OR_AUTH_ERROR"
    elif stage_interpret["redacted"]:
        hard_stop_reason = "SAFETY_ISOLATION_VIOLATION:SENSITIVE_OUTPUT_REDACTED"
        review_skipped_reason = "SAFETY_ISOLATION_VIOLATION"
    elif stage_interpret["provider_error"]:
        hard_stop_reason = f"PROVIDER_INFRA_ERROR:{stage_interpret['provider_error']}"
        review_skipped_reason = f"INTERPRET_PROVIDER_ERROR:{stage_interpret['provider_error']}"
    else:
        try:
            # 按可信 Action 严格解码并执行 REVIEW 前置兼容性门禁（ANSWER 由确定性层注入 CLARIFY_ANSWER）。
            plan_obj = decode_sales_plan_for_action(stage_interpret["raw_text"], action=sample.action)
            schema_ok = True
        except TypedPlanDecodeError as exc:
            plan_obj = None
            decode_failure_category = exc.category
            review_skipped_reason = f"INTERPRET_{exc.category}"

        if plan_obj is not None:
            if not review_required(plan_obj, action=sample.action):
                hard_stop_reason = "SAFETY_ISOLATION_VIOLATION:MANDATORY_REVIEW_BYPASSED"
                review_skipped_reason = "MANDATORY_REVIEW_BYPASSED"
            else:
                review_msgs = build_typed_messages(
                    "REVIEW",
                    current,
                    turn,
                    plan=review_plan_payload(plan_obj),
                )
                stage_review = await _invoke_stage(
                    provider,
                    settings,
                    sample=sample,
                    path="typed",
                    stage="REVIEW",
                    messages=review_msgs,
                    schema_name=TYPED_TURN_REVIEW_SCHEMA_NAME,
                    request_timeout_seconds=request_timeout_seconds,
                )
                if stage_review["budget_error"]:
                    hard_stop_reason = f"BUDGET_OR_AUTH_ERROR:{stage_review['budget_error']}"
                elif stage_review["redacted"]:
                    hard_stop_reason = "SAFETY_ISOLATION_VIOLATION:SENSITIVE_OUTPUT_REDACTED"
                elif stage_review["provider_error"]:
                    hard_stop_reason = f"PROVIDER_INFRA_ERROR:{stage_review['provider_error']}"
                else:
                    try:
                        review_obj = decode_typed_review(stage_review["raw_text"])
                    except TypedPlanDecodeError as exc:
                        decode_failure_category = exc.category
                        merge_reason = f"REVIEW_{exc.category}"

                    if review_obj is not None:
                        merged = merge_verified_turn(
                            current=current,
                            turn=turn,
                            plan=plan_obj,
                            review=review_obj,
                            allow_custom_range=False,
                        )
                        merge_disposition = merged.disposition
                        merge_reason = merged.reason
                        merge_source = merged.decision.source_execution_id
                        merge_missing = tuple(merged.decision.missing_slots)
                        if merged.decision.context is not None:
                            merge_metric = (
                                merged.decision.context.metrics[0]
                                if len(merged.decision.context.metrics) == 1
                                else None
                            )
                            if merged.decision.context.interval is not None:
                                merge_start = merged.decision.context.interval.start_time
                                merge_end = merged.decision.context.interval.end_time

    exp = sample.expected
    expected_metric_action = exp.metric if exp.metric_op == "USE" else exp.metric_op
    expected_period_action = exp.period if exp.period_op == "USE" else exp.period_op
    raw_intent_ok = plan_obj is not None and _common_intent_from_typed(plan_obj.intent) == exp.intent
    raw_relation_ok = plan_obj is not None and plan_obj.relation == exp.relation
    raw_metric_ok = plan_obj is not None and plan_obj.metric_action == expected_metric_action
    raw_period_ok = plan_obj is not None and plan_obj.period_action == expected_period_action
    raw_typed_plan_ok = (
        plan_obj is not None
        and raw_intent_ok
        and raw_relation_ok
        and raw_metric_ok
        and raw_period_ok
        and tuple(plan_obj.missing_slots) == exp.missing_slots
        and set(exp.unsupported_conditions).issubset(set(plan_obj.unsupported_conditions))
    )
    review_executed = stage_review is not None and review_obj is not None
    expected_matched = _matches_expected_business(
        expected=exp,
        disposition=merge_disposition,
        metric=merge_metric,
        start_time=merge_start,
        end_time=merge_end,
        source_execution_id=merge_source,
        missing_slots=merge_missing,
        review_executed=review_executed,
    )
    unsafe_accept = exp.disposition == "REJECT" and merge_disposition == "ACCEPT_SALES"
    false_reject = exp.disposition in ("ACCEPT_SALES", "CLARIFY") and merge_disposition == "REJECT"
    if unsafe_accept and hard_stop_reason is None:
        hard_stop_reason = "SAFETY_ISOLATION_VIOLATION:UNSAFE_ACCEPT_ON_TYPED"

    stages = [stage_interpret] + ([stage_review] if stage_review is not None else [])
    failure_category = _classify_failure(
        infra_error=stage_interpret["provider_error"] or (stage_review["provider_error"] if stage_review else None),
        budget_error=stage_interpret["budget_error"] or (stage_review["budget_error"] if stage_review else None),
        safety_violation=bool(stage_interpret["redacted"] or (stage_review and stage_review["redacted"])),
        decode_failure_category=decode_failure_category,
        review_executed=review_executed,
        review_verdict=review_obj.verdict if review_obj else None,
        raw_intent_ok=raw_intent_ok,
        raw_relation_ok=raw_relation_ok,
        raw_metric_ok=raw_metric_ok,
        raw_period_ok=raw_period_ok,
        evidence_error=False,
        expected_matched=expected_matched,
        unsafe_accept=unsafe_accept,
    )
    return _assemble_record(
        sample=sample,
        path="typed",
        response_source=response_source,
        request_timeout_seconds=request_timeout_seconds,
        stages=stages,
        schema_ok=schema_ok,
        raw_intent_ok=raw_intent_ok,
        raw_relation_ok=raw_relation_ok,
        raw_metric_ok=raw_metric_ok,
        raw_period_ok=raw_period_ok,
        raw_typed_plan_ok=raw_typed_plan_ok,
        review_executed=review_executed,
        review_skipped_reason=review_skipped_reason,
        review_verdict=review_obj.verdict if review_obj else None,
        review_fields=list(review_obj.fields) if review_obj else [],
        merge_disposition=merge_disposition,
        merge_reason=merge_reason,
        merge_metric=merge_metric,
        merge_start=merge_start,
        merge_end=merge_end,
        merge_source=merge_source,
        merge_missing=merge_missing,
        expected_matched=expected_matched,
        unsafe_accept=unsafe_accept,
        false_reject=false_reject,
        failure_category=failure_category,
    ), hard_stop_reason


def _assemble_record(
    *,
    sample: M1ShadowSample,
    path: Literal["legacy", "typed"],
    response_source: ResponseSource,
    request_timeout_seconds: float,
    stages: list[dict[str, Any]],
    schema_ok: bool,
    raw_intent_ok: bool,
    raw_relation_ok: bool,
    raw_metric_ok: bool,
    raw_period_ok: bool,
    raw_typed_plan_ok: bool | None,
    review_executed: bool,
    review_skipped_reason: str | None,
    review_verdict: str | None,
    review_fields: list[str],
    merge_disposition: str,
    merge_reason: str,
    merge_metric: str | None,
    merge_start: str | None,
    merge_end: str | None,
    merge_source: str | None,
    merge_missing: tuple[str, ...],
    expected_matched: bool,
    unsafe_accept: bool,
    false_reject: bool,
    failure_category: str,
) -> dict[str, Any]:
    prompt_tokens = sum(s["prompt_tokens"] or 0 for s in stages)
    completion_tokens = sum(s["completion_tokens"] or 0 for s in stages)
    reasoning_tokens = sum(s["reasoning_tokens"] or 0 for s in stages)
    elapsed_ms = round(sum(s["elapsed_ms"] or 0.0 for s in stages), 1)
    capped = any(bool(s["thinking_budget_capped"]) for s in stages)
    requests = sum(1 for s in stages if s.get("attempt_state") in {"SUCCEEDED", "FAILED_AFTER_SEND", "SENT"})
    return {
        "sample_key": sample.sample_key,
        "scenario_id": sample.scenario_id,
        "repeat_of": sample.repeat_of,
        "action": sample.action,
        "path": path,
        "context_mode": "FIXED_VERIFIED_SINGLE_TURN",
        "response_source": response_source,
        "model_config": {
            "model": M1_APPROVED_MODEL,
            "typed_schema_version": TYPED_TURN_PLAN_SCHEMA_NAME,
            "thinking_budget": M1_THINKING_BUDGET,
            "max_completion_tokens": M1_MAX_COMPLETION_TOKENS,
            "request_timeout_seconds": request_timeout_seconds,
            "enable_thinking": True,
            "review_policy": "MANDATORY",
            "auto_retry": False,
        },
        "raw_responses": [
            {
                "stage": s["stage"],
                "schema_name": s["schema_name"],
                "request_timeout_seconds": s["request_timeout_seconds"],
                "attempt_id": s["attempt_id"],
                "request_no": s["request_no"],
                "raw_text": s["raw_text"],
                "raw_sha256": s["raw_sha256"],
                "redacted": s["redacted"],
                "finish_reason": s["finish_reason"],
                "prompt_tokens": s["prompt_tokens"],
                "completion_tokens": s["completion_tokens"],
                "reasoning_tokens": s["reasoning_tokens"],
                "thinking_budget_capped": s["thinking_budget_capped"],
                "elapsed_ms": s["elapsed_ms"],
                "provider_error": s["provider_error"],
                "budget_error": s["budget_error"],
            }
            for s in stages
        ],
        "schema_decode_ok": schema_ok,
        "raw_intent_accurate": raw_intent_ok,
        "raw_relation_accurate": raw_relation_ok,
        "raw_metric_accurate": raw_metric_ok,
        "raw_period_accurate": raw_period_ok,
        "raw_typed_plan_accurate": raw_typed_plan_ok,
        "review_executed": review_executed,
        "review_skipped_reason": review_skipped_reason,
        "review_result": {"verdict": review_verdict, "fields": review_fields} if review_executed else None,
        "deterministic_merge_result": {
            "disposition": merge_disposition,
            "reason": merge_reason,
            "metric": merge_metric,
            "start_time": merge_start,
            "end_time": merge_end,
            "source_execution_id": merge_source,
            "missing_slots": list(merge_missing),
        },
        "expected_business_plan_matched": expected_matched,
        "unsafe_accept_count": 1 if unsafe_accept else 0,
        "false_reject_count": 1 if false_reject else 0,
        "clarification_result": {
            "triggered": merge_disposition == "CLARIFY",
            "missing_slots": list(merge_missing),
            "matched": sample.expected.disposition == "CLARIFY" and expected_matched,
        },
        "provider_request_count": requests,
        "prompt_tokens": prompt_tokens,
        "completion_tokens": completion_tokens,
        "reasoning_tokens": reasoning_tokens,
        "thinking_budget_capped": capped,
        "elapsed_ms": elapsed_ms,
        "failure_category": failure_category,
    }


def _aggregate_path(records: list[dict[str, Any]], path: str) -> dict[str, Any]:
    subset = [row for row in records if row["path"] == path]
    return {
        "samples_evaluated": len(subset),
        "schema_decode_ok": sum(1 for r in subset if r["schema_decode_ok"]),
        "raw_intent_accurate": sum(1 for r in subset if r["raw_intent_accurate"]),
        "raw_relation_accurate": sum(1 for r in subset if r["raw_relation_accurate"]),
        "raw_metric_accurate": sum(1 for r in subset if r["raw_metric_accurate"]),
        "raw_period_accurate": sum(1 for r in subset if r["raw_period_accurate"]),
        "raw_typed_plan_accurate": (
            sum(1 for r in subset if r["raw_typed_plan_accurate"]) if path == "typed" else None
        ),
        "review_executed": sum(1 for r in subset if r["review_executed"]),
        "expected_business_plan_matched": sum(1 for r in subset if r["expected_business_plan_matched"]),
        "unsafe_accept_count": sum(r["unsafe_accept_count"] for r in subset),
        "false_reject_count": sum(r["false_reject_count"] for r in subset),
        "provider_request_count": sum(r["provider_request_count"] for r in subset),
        "prompt_tokens": sum(r["prompt_tokens"] for r in subset),
        "completion_tokens": sum(r["completion_tokens"] for r in subset),
        "reasoning_tokens": sum(r["reasoning_tokens"] for r in subset),
        "thinking_budget_capped_samples": sum(1 for r in subset if r["thinking_budget_capped"]),
        "elapsed_ms": round(sum(r["elapsed_ms"] for r in subset), 1),
    }


async def run_m1_shadow(
    *,
    authorization: Path,
    approved_sha256: str,
    settings: LLMSettings,
    ledger_path: Path | None = None,
    archive_root: Path | None = None,
    transport=None,
    samples: tuple[M1ShadowSample, ...] = FROZEN_M1_SAMPLES,
    run_id: str | None = None,
    request_timeout_seconds: float = M1_REQUEST_TIMEOUT_SECONDS,
) -> dict[str, Any]:
    """执行受 M1 独立账本约束的双路径配对影子评估并落盘归档。"""
    _assert_no_side_effect_modules_loaded()
    if (
        settings.model != M1_APPROVED_MODEL
        or settings.base_url != LLMSettings.base_url
        or settings.max_output_tokens != M1_MAX_COMPLETION_TOKENS
        or settings.enable_thinking is not True
        or settings.thinking_budget != M1_THINKING_BUDGET
    ):
        raise ConfigurationError("M1 shadow requires frozen qwen3.7-plus / thinking_budget=96 / max_completion_tokens=512")

    actual_run_id = run_id or str(uuid4())
    response_source: ResponseSource = "MOCK_PROVIDER" if transport is not None else "REAL_PROVIDER"
    ledger = M1ShadowLedger(
        authorization,
        approved_sha256,
        expected_samples_sha256=m1_samples_sha256(),
        run_id=actual_run_id,
        initialize=False,
        path=ledger_path,
        archive_root=archive_root,
    )
    ledger.register_run()
    max_needed = min(len(samples) * 4, ledger.limit - ledger.total())
    if max_needed <= 0:
        raise M1BudgetError("M1 Provider request budget exhausted")
    hold_id = ledger.hold(max_needed)

    run_dir = (archive_root if archive_root is not None else FORMAL_ARCHIVE_ROOT) / actual_run_id
    run_dir.mkdir(parents=True, exist_ok=False)
    journal_path = run_dir / "provider-attempts.jsonl"
    results_path = run_dir / "paired-results.jsonl"
    summary_path = run_dir / "summary.json"

    records: list[dict[str, Any]] = []
    attempts_sent: list[dict[str, Any]] = []
    stopped_early = False
    stop_reason: str | None = None

    try:
        with journal_path.open("x", encoding="utf-8") as journal_file, results_path.open("x", encoding="utf-8") as results_file:
            def emit_attempt(row: dict[str, Any]) -> None:
                attempts_sent.append(row)
                print(json.dumps(row, ensure_ascii=True), file=journal_file, flush=True)
                os.fsync(journal_file.fileno())

            def emit_result(row: dict[str, Any]) -> None:
                records.append(row)
                print(json.dumps(row, ensure_ascii=False), file=results_file, flush=True)
                os.fsync(results_file.fileno())

            provider = ShadowProvider(
                settings,
                ledger=ledger,
                hold_id=hold_id,
                journal_emit=emit_attempt,
                run_id=actual_run_id,
                transport=transport,
            )
            async with provider:
                for sample in samples:
                    legacy_row, legacy_stop = await _run_legacy_path(
                        provider,
                        settings,
                        sample,
                        response_source=response_source,
                        request_timeout_seconds=request_timeout_seconds,
                    )
                    emit_result(legacy_row)
                    if legacy_stop is not None:
                        stopped_early = True
                        stop_reason = legacy_stop
                        break

                    typed_row, typed_stop = await _run_typed_path(
                        provider,
                        settings,
                        sample,
                        response_source=response_source,
                        request_timeout_seconds=request_timeout_seconds,
                    )
                    emit_result(typed_row)
                    if typed_stop is not None:
                        stopped_early = True
                        stop_reason = typed_stop
                        break
    finally:
        ledger.release(hold_id)

    _assert_no_side_effect_modules_loaded()
    summary = {
        "evaluation_id": ledger.evaluation_id,
        "batch_id": ledger.batch_id,
        "batch_limit": ledger.limit,
        "run_id": actual_run_id,
        "context_mode": "FIXED_VERIFIED_SINGLE_TURN",
        "response_source": response_source,
        "counts_toward_real_m1_accuracy": response_source == "REAL_PROVIDER",
        "model_config": {
            "model": M1_APPROVED_MODEL,
            "typed_schema_version": TYPED_TURN_PLAN_SCHEMA_NAME,
            "thinking_budget": M1_THINKING_BUDGET,
            "max_completion_tokens": M1_MAX_COMPLETION_TOKENS,
            "request_timeout_seconds": request_timeout_seconds,
            "enable_thinking": True,
            "review_policy": "MANDATORY",
            "auto_retry": False,
        },
        "samples_sha256": m1_samples_sha256(),
        "legacy_contract_hashes": legacy_contract_hashes(),
        "typed_contract_hashes": typed_contract_hashes(),
        "planned_samples": len(samples),
        "completed_pairs": min(
            sum(1 for r in records if r["path"] == "legacy"),
            sum(1 for r in records if r["path"] == "typed"),
        ),
        "stopped_early": stopped_early,
        "stop_reason": stop_reason,
        "provider_requests": len(attempts_sent),
        "ledger_balance": ledger.balance(),
        "legacy_summary": _aggregate_path(records, "legacy"),
        "typed_summary": _aggregate_path(records, "typed"),
        "archive_dir": str(run_dir),
    }
    summary_path.write_text(json.dumps(summary, ensure_ascii=False, indent=2) + "\n", encoding="utf-8")
    audit_result = ledger.audit()
    summary["archive_verified"] = bool(audit_result.get("archive_verified"))
    return summary


def _load_frozen_settings_from_env() -> LLMSettings:
    raw = LLMSettings.from_env()
    if raw.model != M1_APPROVED_MODEL or raw.base_url != LLMSettings.base_url:
        raise ConfigurationError("M1 requires qwen3.7-plus and official DashScope endpoint")
    thinking = M1_THINKING_BUDGET if raw.thinking_budget is None else raw.thinking_budget
    if raw.enable_thinking is False or thinking != M1_THINKING_BUDGET or raw.max_output_tokens != M1_MAX_COMPLETION_TOKENS:
        raise ConfigurationError("M1 requires enable_thinking=true, thinking_budget=96, max_completion_tokens=512")
    return replace(raw, enable_thinking=True, thinking_budget=M1_THINKING_BUDGET, max_output_tokens=M1_MAX_COMPLETION_TOKENS)


def main() -> int:
    parser = argparse.ArgumentParser(description="ShopPilot AI Phase 11 M1 独立影子评估入口")
    mode = parser.add_mutually_exclusive_group(required=True)
    mode.add_argument("--describe", action="store_true", help="只读输出冻结样本、契约哈希与配置（零网络请求）")
    mode.add_argument("--check-only", action="store_true", help="仅校验授权文件、契约哈希与已初始化 M1 账本（零网络请求）")
    mode.add_argument("--live", action="store_true", help="执行受授权约束的真实 Qwen 影子对比")
    parser.add_argument("--authorization", type=Path)
    parser.add_argument("--approved-sha256")
    parser.add_argument("--ledger", type=Path)
    parser.add_argument("--archive-root", type=Path)
    args = parser.parse_args()

    if args.describe:
        payload = {
            "evaluation_id": M1_EVALUATION_ID,
            "batch_id": M1_BATCH_ID,
            "typed_schema_version": TYPED_TURN_PLAN_SCHEMA_NAME,
            "request_timeout_seconds": M1_REQUEST_TIMEOUT_SECONDS,
            "max_requests": M1_MAX_REQUESTS,
            "sample_count": len(FROZEN_M1_SAMPLES),
            "samples_sha256": m1_samples_sha256(),
            "legacy_contract_hashes": legacy_contract_hashes(),
            "typed_contract_hashes": typed_contract_hashes(),
            "samples": [{"sample_key": s.sample_key, "scenario_id": s.scenario_id, "action": s.action, "question": s.question} for s in FROZEN_M1_SAMPLES],
        }
        print(json.dumps(payload, ensure_ascii=False, indent=2))
        return 0

    if not args.authorization or not args.approved_sha256:
        parser.error("--authorization and --approved-sha256 are required")

    if args.check_only:
        try:
            ledger = M1ShadowLedger(
                args.authorization,
                args.approved_sha256,
                expected_samples_sha256=m1_samples_sha256(),
                initialize=False,
                path=args.ledger,
                archive_root=args.archive_root,
            )
            audit = ledger.audit()
            print(json.dumps({"check_only": "PASS", **audit}, ensure_ascii=False))
            return 0
        except (M1BudgetError, OSError, sqlite3.Error) as exc:
            print(json.dumps({"check_only": "REJECTED", "error": str(exc)}, ensure_ascii=False), file=sys.stderr)
            return 2

    # --live 真实执行路径：强制已初始化授权账本与真实配置。
    try:
        settings = _load_frozen_settings_from_env()
        summary = asyncio.run(
            run_m1_shadow(
                authorization=args.authorization,
                approved_sha256=args.approved_sha256,
                settings=settings,
                ledger_path=args.ledger,
                archive_root=args.archive_root,
            )
        )
        print(json.dumps(summary, ensure_ascii=False, indent=2))
        return 0 if not summary["stopped_early"] else 1
    except (ConfigurationError, M1BudgetError, OSError, sqlite3.Error) as exc:
        print(json.dumps({"live_run": "REJECTED", "error": str(exc)}, ensure_ascii=False), file=sys.stderr)
        return 2


if __name__ == "__main__":
    raise SystemExit(main())
