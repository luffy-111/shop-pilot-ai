"""Phase 11 Semantic Redesign M2 受控运行期入口（SEMANTIC_PLAN_MODE=typed）。

本模块独立于既有 legacy 路径（trusted_context.evaluate_turn），仅在显式开启功能开关
SEMANTIC_PLAN_MODE=typed 时由 AgentWorker._answer_context 调用：
- 复用同一 VerifiedTurn / ContextP01Context 可信投影验签与有界输入限制；
- 使用 Action 绑定严格线缆 Schema（typed_turn_plan_v3_*）执行 INTERPRET；
- 强制执行 REVIEW（review_plan_payload 剥离 confidence，绝不动态跳过）；
- 经确定性合并器 merge_verified_turn 输出既有 TurnDecision，完整兼容 Permit/P02/V003/Finish 与澄清状态机。
"""

from collections.abc import Callable
import json

from app.schemas import P01Context
from app.semantics.intent_json import IntentDecodeError
from app.semantics.model_session import SemanticModelSession, SemanticStage, check_cancellation
from app.semantics.output_format import TYPED_TURN_REVIEW_SCHEMA_NAME, SchemaVersion, StructuredOutputMode
from app.semantics.segments import register_source
from app.semantics.trusted_context import TurnDecision, VerifiedTurn, _input_upper_bound
from app.semantics.typed_merger import merge_verified_turn
from app.semantics.typed_plan import (
    decode_sales_plan_for_action,
    decode_typed_review,
    review_plan_payload,
    review_required,
    schema_name_for_action,
    typed_plan_messages,
)

_DENIED = TurnDecision(outcome="REJECT", relation="AMBIGUOUS")


def _canonical_json(value: object) -> str:
    return json.dumps(value, ensure_ascii=False, separators=(",", ":"), sort_keys=True)


async def evaluate_typed_turn(
    current: P01Context,
    turn: VerifiedTurn,
    session: SemanticModelSession,
    *,
    count_input_tokens: Callable[[str], int] = _input_upper_bound,
    max_projection_bytes: int = 8192,
    max_input_tokens: int = 1024,
) -> TurnDecision:
    """M2 类型化语义计划受控执行入口；Java 起送许可与 Finish 仍必须独立复核。"""
    turn.verify(current)
    action = turn.binding.action
    if action == "ABANDON" or not 0 < max_projection_bytes <= 8192 or not 0 < max_input_tokens <= 1024:
        return _DENIED
    if len(_canonical_json(turn.model_dump(mode="json")).encode("utf-8")) > max_projection_bytes:
        return _DENIED
    source_segments = register_source(current.question)
    if (
        not source_segments.quotes_balanced
        or not 1 <= len(source_segments.segments) <= 32
        or len(current.question.encode("utf-8")) > 8192
    ):
        return _DENIED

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
    inputs: dict[str, object] = {"question": current.question, "trusted": model_projection}

    async def read(stage: SemanticStage, stage_inputs: dict[str, object], schema: SchemaVersion) -> str:
        check_cancellation()
        await session.checkpoint()
        messages = typed_plan_messages(stage, action, stage_inputs, max_input_tokens=max_input_tokens)
        tokens = count_input_tokens(_canonical_json(messages))
        if type(tokens) is not int or not 0 <= tokens <= max_input_tokens:
            raise IntentDecodeError("Typed semantic input exceeds token budget")
        response = await session.complete(
            stage,
            messages,
            mode=StructuredOutputMode.JSON_SCHEMA,
            schema_version=schema,
        )
        await session.checkpoint()
        actual = response.usage.prompt_tokens
        if actual is not None and (type(actual) is not int or not 0 <= actual <= max_input_tokens):
            raise IntentDecodeError("Provider input exceeds token budget")
        if response.finish_reason != "stop" or response.tool_calls:
            raise IntentDecodeError("Typed semantic stage returned an invalid completion")
        return response.text

    invalid_fallback = TurnDecision(outcome="INVALID_ANSWER", relation="CONTINUE") if action == "ANSWER" else _DENIED
    try:
        raw_plan = await read("INTERPRET", inputs, schema_name_for_action(action))
        plan = decode_sales_plan_for_action(raw_plan, action=action)
        if not review_required(plan, action=action):
            return _DENIED
        review_inputs = {**inputs, "plan": review_plan_payload(plan)}
        raw_review = await read("REVIEW", review_inputs, TYPED_TURN_REVIEW_SCHEMA_NAME)
        review = decode_typed_review(raw_review)
        merged = merge_verified_turn(
            current=current,
            turn=turn,
            plan=plan,
            review=review,
            allow_custom_range=False,
        )
    except ValueError:
        return invalid_fallback

    check_cancellation()
    await session.checkpoint()

    if merged.disposition == "ACCEPT_SALES":
        decision = merged.decision
    elif merged.disposition == "CLARIFY":
        decision = merged.decision
    elif merged.disposition == "NON_BUSINESS":
        decision = (
            TurnDecision(outcome="INDEPENDENT", relation="INDEPENDENT")
            if action != "ANSWER"
            else invalid_fallback
        )
    else:
        decision = invalid_fallback

    if (
        decision.context is not None
        and len(_canonical_json(decision.context.model_dump(mode="json")).encode("utf-8")) > max_projection_bytes
    ):
        return _DENIED
    return decision
