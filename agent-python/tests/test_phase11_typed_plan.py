"""Phase 11 Semantic Redesign M0 类型化计划、合并器、共享金标与生产隔离离线测试。"""

import hashlib
import json
from pathlib import Path

import pytest

from app.schemas import P01Context
from app.semantics import trusted_context as tc
from app.semantics.intent_json import IntentDecodeError
from app.semantics.output_format import (
    TURN_REVIEW_SCHEMA_NAME,
    TURN_SCHEMA_NAME,
    StructuredOutputMode,
    structured_response_format,
)
from app.semantics.temporal_resolver import SalesInterval, TemporalResolutionError
from app.semantics.trusted_context import (
    ClarificationProjection,
    ConfirmedContext,
    ContextProjection,
    CurrentTurnBinding,
    HistoryCursor,
    Snapshot,
    SnapshotContext,
    SnapshotReference,
    VerifiedTurn,
    projection_fingerprint,
)
from app.semantics.typed_merger import (
    adapt_intent,
    adapt_relation,
    detect_mentions,
    merge_typed_plan,
    merge_verified_turn,
    resolve_typed_period,
)
from app.semantics.typed_plan import (
    TYPED_INTERPRET_PROMPT,
    TYPED_REVIEW_PROMPT,
    TYPED_TURN_PLAN_ANSWER_SCHEMA_NAME,
    TYPED_TURN_PLAN_NEW_TOPIC_SCHEMA_NAME,
    TYPED_TURN_PLAN_SCHEMA_NAME,
    TYPED_TURN_PLAN_TURN_SCHEMA_NAME,
    TYPED_TURN_REVIEW_SCHEMA_NAME,
    SalesPlan,
    TypedPlanDecodeError,
    TypedReviewDecision,
    classify_v1_archived_plan_failure,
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

REPO_ROOT = Path(__file__).resolve().parents[2]
VECTORS_PATH = REPO_ROOT / "docs" / "contracts" / "phase11_typed_plan_vectors.json"
VECTORS_DOC = json.loads(VECTORS_PATH.read_text(encoding="utf-8"))
VECTORS = VECTORS_DOC["vectors"]


def _base_plan(**overrides: object) -> dict[str, object]:
    payload: dict[str, object] = {
        "intent": "SALES_QUERY",
        "relation": "NEW",
        "metric_action": "GROSS_SALES_AMOUNT",
        "period_action": "YESTERDAY",
        "negated_period": "NONE",
        "unsupported_conditions": [],
        "missing_slots": [],
        "confidence": "HIGH",
    }
    payload.update(overrides)
    return payload


def test_typed_schemas_are_strict_and_forbid_extra_or_privileged_fields():
    plan_rf = structured_response_format(StructuredOutputMode.JSON_SCHEMA, TYPED_TURN_PLAN_SCHEMA_NAME)
    turn_rf = structured_response_format(StructuredOutputMode.JSON_SCHEMA, TYPED_TURN_PLAN_TURN_SCHEMA_NAME)
    new_topic_rf = structured_response_format(StructuredOutputMode.JSON_SCHEMA, TYPED_TURN_PLAN_NEW_TOPIC_SCHEMA_NAME)
    answer_rf = structured_response_format(StructuredOutputMode.JSON_SCHEMA, TYPED_TURN_PLAN_ANSWER_SCHEMA_NAME)
    review_rf = structured_response_format(StructuredOutputMode.JSON_SCHEMA, TYPED_TURN_REVIEW_SCHEMA_NAME)

    assert TYPED_TURN_PLAN_SCHEMA_NAME == "typed_turn_plan_v3"
    for rf, expected_name in (
        (plan_rf, TYPED_TURN_PLAN_SCHEMA_NAME),
        (turn_rf, TYPED_TURN_PLAN_TURN_SCHEMA_NAME),
        (new_topic_rf, TYPED_TURN_PLAN_NEW_TOPIC_SCHEMA_NAME),
        (answer_rf, TYPED_TURN_PLAN_ANSWER_SCHEMA_NAME),
        (review_rf, TYPED_TURN_REVIEW_SCHEMA_NAME),
    ):
        assert rf["type"] == "json_schema"
        assert rf["json_schema"]["name"] == expected_name
        assert rf["json_schema"]["strict"] is True
        schema = rf["json_schema"]["schema"]
        assert schema["additionalProperties"] is False
        assert set(schema["required"]) == set(schema["properties"])

    # v3 彻底消除 null 联合分支，禁止旧双字段、自定义日期、CUSTOM 枚举及特权字段。
    plan_schema = plan_rf["json_schema"]["schema"]
    plan_props = set(plan_schema["properties"])
    assert plan_props == {
        "intent",
        "relation",
        "metric_action",
        "period_action",
        "negated_period",
        "unsupported_conditions",
        "missing_slots",
        "confidence",
    }
    for prop in plan_schema["properties"].values():
        assert "anyOf" not in prop and "oneOf" not in prop

    assert set(plan_schema["properties"]["metric_action"]["enum"]) == {
        "GROSS_SALES_AMOUNT", "PAID_ORDER_COUNT", "INHERIT", "NONE",
    }
    assert set(plan_schema["properties"]["period_action"]["enum"]) == {
        "YESTERDAY", "DAY_BEFORE_YESTERDAY", "LAST_WEEK", "LAST_MONTH", "RECENT_7_FULL_DAYS", "INHERIT", "NONE",
    }
    assert set(plan_schema["properties"]["negated_period"]["enum"]) == {
        "NONE", "YESTERDAY", "DAY_BEFORE_YESTERDAY", "LAST_WEEK", "LAST_MONTH", "RECENT_7_FULL_DAYS",
    }
    assert "CUSTOM" not in plan_schema["properties"]["period_action"]["enum"]

    # 验证按可信 Action 收窄的严格线缆 Schema 变体（移除冗余 missing_slots；ANSWER 另去除单值 relation）。
    assert schema_name_for_action("TURN") == TYPED_TURN_PLAN_TURN_SCHEMA_NAME
    assert schema_name_for_action("NEW_TOPIC") == TYPED_TURN_PLAN_NEW_TOPIC_SCHEMA_NAME
    assert schema_name_for_action("ANSWER") == TYPED_TURN_PLAN_ANSWER_SCHEMA_NAME
    assert "missing_slots" not in turn_rf["json_schema"]["schema"]["properties"]
    assert "missing_slots" not in new_topic_rf["json_schema"]["schema"]["properties"]
    assert "missing_slots" not in answer_rf["json_schema"]["schema"]["properties"]
    assert "relation" not in answer_rf["json_schema"]["schema"]["properties"]
    assert "INHERIT" not in answer_rf["json_schema"]["schema"]["properties"]["metric_action"]["enum"]
    assert "INHERIT" not in answer_rf["json_schema"]["schema"]["properties"]["period_action"]["enum"]
    assert set(new_topic_rf["json_schema"]["schema"]["properties"]["relation"]["enum"]) == {"NEW", "AMBIGUOUS"}
    assert "INHERIT" not in new_topic_rf["json_schema"]["schema"]["properties"]["metric_action"]["enum"]
    assert "CLARIFY_ANSWER" not in turn_rf["json_schema"]["schema"]["properties"]["relation"]["enum"]

    for bad_payload in (
        {**_base_plan(), "metric_op": "USE", "metric": "GROSS_SALES_AMOUNT"},
        {**_base_plan(), "period_op": "USE", "period": "YESTERDAY"},
        {**_base_plan(), "custom_start_date": "2026-11-03", "custom_end_date": "2026-11-03"},
        {**_base_plan(), "period_action": "CUSTOM"},
        {**_base_plan(), "negated_period": None},
        {**_base_plan(), "metric_action": None},
        {**_base_plan(), "period_action": None},
        {**_base_plan(), "merchant_id": "1"},
        {**_base_plan(), "source_execution_id": "5076"},
        {**_base_plan(), "intent": "SQL_EXEC"},
        {**_base_plan(), "extra_field": "x"},
    ):
        with pytest.raises(TypedPlanDecodeError) as exc_info:
            decode_sales_plan(json.dumps(bad_payload))
        assert exc_info.value.category == "JSON_SCHEMA_DECODE_ERROR"


@pytest.mark.parametrize(
    "bad_overrides",
    [
        {"period_action": "YESTERDAY", "negated_period": "YESTERDAY"},
        {"relation": "NEW", "metric_action": "INHERIT"},
        {"relation": "CLARIFY_ANSWER", "period_action": "INHERIT"},
        {"intent": "GENERAL_CHAT", "metric_action": "GROSS_SALES_AMOUNT", "period_action": "NONE"},
        {"intent": "UNSUPPORTED", "metric_action": "GROSS_SALES_AMOUNT", "period_action": "NONE"},
        {"intent": "UNSUPPORTED", "metric_action": "NONE", "period_action": "DAY_BEFORE_YESTERDAY"},
        {"metric_action": "GROSS_SALES_AMOUNT", "missing_slots": ["METRIC"]},
        {"period_action": "YESTERDAY", "missing_slots": ["TIME_RANGE"]},
        {"unsupported_conditions": ["PROFIT", "PROFIT"]},
    ],
)
def test_sales_plan_rejects_invalid_field_combinations(bad_overrides: dict[str, object]):
    with pytest.raises(TypedPlanDecodeError) as exc_info:
        decode_sales_plan(json.dumps(_base_plan(**bad_overrides)))
    assert exc_info.value.category == "PLAN_INVARIANT_VIOLATION"


def test_pre_review_action_compatibility_gate_blocks_illegal_combos():
    new_plan = SalesPlan.model_validate(_base_plan(relation="NEW"))
    follow_plan = SalesPlan.model_validate(_base_plan(relation="FOLLOW_UP", metric_action="INHERIT", period_action="DAY_BEFORE_YESTERDAY"))
    answer_plan = SalesPlan.model_validate(_base_plan(relation="CLARIFY_ANSWER", metric_action="NONE", period_action="YESTERDAY"))

    validate_action_plan_compatibility(new_plan, action="TURN")
    validate_action_plan_compatibility(follow_plan, action="TURN")
    validate_action_plan_compatibility(new_plan, action="NEW_TOPIC")
    validate_action_plan_compatibility(answer_plan, action="ANSWER")

    for plan, action in (
        (new_plan, "ANSWER"),
        (follow_plan, "ANSWER"),
        (follow_plan, "NEW_TOPIC"),
        (answer_plan, "NEW_TOPIC"),
        (answer_plan, "TURN"),
        (new_plan, "ABANDON"),
    ):
        with pytest.raises(TypedPlanDecodeError) as exc_info:
            validate_action_plan_compatibility(plan, action=action)
        assert exc_info.value.category == "PLAN_INVARIANT_VIOLATION"


def test_typed_review_decision_invariants_and_mandatory_policy():
    ok = decode_typed_review('{"verdict":"SUPPORTED","fields":[]}')
    assert ok.verdict == "SUPPORTED"
    assert ok.fields == ()

    conflict = decode_typed_review('{"verdict":"CONFLICT","fields":["intent","period"]}')
    assert conflict.fields == ("intent", "period")

    for bad in (
        '{"verdict":"SUPPORTED","fields":["metric"]}',
        '{"verdict":"CONFLICT","fields":[]}',
        '{"verdict":"UNCERTAIN","fields":["metric","metric"]}',
        '{"verdict":"SUPPORTED","fields":[],"extra":1}',
    ):
        with pytest.raises(IntentDecodeError):
            decode_typed_review(bad)

    # M0 阶段必须强制保留 REVIEW，不得因 confidence=HIGH 或任何 Action 跳过。
    for conf in ("HIGH", "MEDIUM", "LOW"):
        plan = SalesPlan.model_validate(_base_plan(confidence=conf))
        for action in ("TURN", "NEW_TOPIC", "ANSWER"):
            assert review_required(plan, action=action) is True


def test_typed_prompt_message_builder_and_contract_hashes():
    msgs = typed_plan_messages("INTERPRET", "TURN", {"question": "昨天一共卖了多少钱？", "trusted": {"source": None}})
    assert len(msgs) == 2
    assert msgs[0]["role"] == "system"
    assert "TYPED_INTERPRET Action=TURN." in msgs[0]["content"]
    assert "SALES_QUERY" in msgs[0]["content"]

    review_msgs = typed_plan_messages("REVIEW", "ANSWER", {"question": "昨天", "plan": _base_plan()})
    assert "TYPED_REVIEW Action=ANSWER." in review_msgs[0]["content"]

    with pytest.raises(ValueError):
        typed_plan_messages("INTERPRET", "ABANDON", {"question": "结束"})

    with pytest.raises(IntentDecodeError):
        typed_plan_messages("INTERPRET", "TURN", {"question": "a" * 2000}, max_input_tokens=1024)

    hashes = typed_contract_hashes()
    assert set(hashes) == {
        "typed_interpret_prompt",
        "typed_review_prompt",
        "typed_turn_plan_schema",
        "typed_turn_plan_turn_schema",
        "typed_turn_plan_new_topic_schema",
        "typed_turn_plan_answer_schema",
        "typed_turn_review_schema",
    }
    assert all(len(v) == 64 for v in hashes.values())


def test_adapter_mappings_preserve_v004_names():
    assert adapt_intent("SALES_QUERY") == "BUSINESS_ANALYTICS"
    assert adapt_intent("GENERAL_CHAT") == "GENERAL_CHAT"
    assert adapt_intent("KNOWLEDGE_QA") == "KNOWLEDGE_QA"
    assert adapt_intent("UNSUPPORTED") == "UNSUPPORTED"
    assert adapt_relation("NEW") == "INDEPENDENT"
    assert adapt_relation("FOLLOW_UP") == "CONTINUE"
    assert adapt_relation("CLARIFY_ANSWER") == "CONTINUE"
    assert adapt_relation("AMBIGUOUS") == "AMBIGUOUS"


def test_resolve_typed_period_bounds_and_custom_disabled():
    with pytest.raises(TemporalResolutionError):
        resolve_typed_period("CUSTOM", anchor="2026-11-04T08:15:20.123Z")
    with pytest.raises(TemporalResolutionError):
        resolve_typed_period("CUSTOM", anchor="2026-11-04T08:15:20.123Z", allow_custom_range=True)
    with pytest.raises(TemporalResolutionError):
        resolve_typed_period("YESTERDAY", anchor="1991-12-31T00:00:00.000Z")
    with pytest.raises(TemporalResolutionError):
        resolve_typed_period("YESTERDAY", anchor="2026-11-04T08:15:20+08:00")


def _build_snapshot(data: dict | None) -> tuple[SnapshotReference | None, SnapshotContext | None]:
    if data is None:
        return None, None
    ref = SnapshotReference(
        execution_id=data["execution_id"],
        user_message_id="100",
        user_seq="1",
        topic_root_execution_id=data["execution_id"],
        schema_version=1,
        policy_version="paid-at-gross-v1",
        digest="a" * 64,
    )
    ctx = SnapshotContext(
        metrics=tuple(data["metrics"]),
        interval=SalesInterval(start_time=data["start_time"], end_time=data["end_time"]),
        basis="PAID_AT_GROSS",
    )
    return ref, ctx


def _build_clarification(data: dict | None) -> ClarificationProjection | None:
    if data is None:
        return None
    interval = (
        SalesInterval(start_time=data["confirmed_start_time"], end_time=data["confirmed_end_time"])
        if data["confirmed_start_time"] is not None
        else None
    )
    return ClarificationProjection(
        id="11111111-1111-4111-8111-111111111111",
        version="2",
        origin_execution_id="5001",
        origin_user_message_id="8001",
        asked_by_execution_id="5001",
        clarification_message_id="8002",
        step_no=1,
        claimed_by_execution_id="5002",
        missing_slots=tuple(data["missing_slots"]),
        confirmed_context=ConfirmedContext(
            metrics=tuple(data["confirmed_metrics"]),
            interval=interval,
            basis="PAID_AT_GROSS",
        ),
        expires_at="2026-11-04T08:30:20.123Z",
    )


@pytest.mark.parametrize("vector", VECTORS, ids=[v["id"] for v in VECTORS])
def test_shared_gold_vectors_in_python(vector: dict):
    expected = vector["expected"]
    mentions = detect_mentions(vector["question"])
    assert set(mentions.metrics) == set(expected["mentions_metrics"])
    assert set(mentions.periods) == set(expected["mentions_periods"])
    assert set(mentions.negated_periods) == set(expected["mentions_negated_periods"])

    ref, inherited = _build_snapshot(vector["inherited_snapshot"])
    clarification = _build_clarification(vector["clarification"])
    plan = SalesPlan.model_validate(vector["plan"]) if vector["plan"] is not None else None
    review = TypedReviewDecision.model_validate(vector["review"]) if vector["review"] is not None else None

    result = merge_typed_plan(
        action=vector["action"],
        question=vector["question"],
        anchor=vector["anchor"],
        plan=plan,
        review=review,
        eligible_source=ref,
        inherited_context=inherited,
        clarification=clarification,
    )

    assert result.disposition == expected["disposition"], f"{vector['id']}: got {result.disposition} ({result.reason})"
    if "reason" in expected:
        assert result.reason == expected["reason"]
    if expected["disposition"] == "ACCEPT_SALES":
        assert result.decision.outcome == "SALES"
        assert result.decision.context is not None
        assert result.decision.context.metrics == (expected["metric"],)
        assert result.decision.context.interval is not None
        assert result.decision.context.interval.start_time == expected["start_time"]
        assert result.decision.context.interval.end_time == expected["end_time"]
        assert result.decision.source_execution_id == expected["source_execution_id"]
    elif expected["disposition"] == "CLARIFY":
        assert result.decision.outcome == "CLARIFY"
        assert list(result.decision.missing_slots) == expected["missing_slots"]
        assert result.decision.context is not None
        assert result.decision.context.metrics == (expected["metric"],)
        assert result.decision.context.interval is None
    elif expected["disposition"] == "NON_BUSINESS":
        assert result.decision.outcome == "INDEPENDENT"
    elif expected["disposition"] == "REJECT":
        assert result.decision.outcome in ("REJECT", "INVALID_ANSWER")


def test_shared_gold_vectors_cover_all_19_frozen_stage3_scenarios():
    stage3_ids = {v["id"] for v in VECTORS if v["category"] == "stage3_19"}
    expected_19 = {
        "A1", "A2", "A3", "A4",
        "B1", "B2", "B3",
        "C1", "C2", "C3",
        "D1", "D2", "D3",
        "E1", "E2", "E3",
        "F2", "F3", "F4",
    }
    assert stage3_ids == expected_19


def test_merge_verified_turn_enforces_projection_digest_and_rejects_forged_source():
    source_ref = SnapshotReference(
        execution_id="5076",
        user_message_id="8047",
        user_seq="1",
        topic_root_execution_id="5076",
        schema_version=1,
        policy_version="paid-at-gross-v1",
        digest="b" * 64,
    )
    source_ctx = SnapshotContext(
        metrics=("GROSS_SALES_AMOUNT",),
        interval=SalesInterval(start_time="2026-11-02T16:00:00.000Z", end_time="2026-11-03T16:00:00.000Z"),
        basis="PAID_AT_GROSS",
    )
    cursor = HistoryCursor(user_seq="2", previous_execution_id="5076", eligible_source=source_ref)
    binding = CurrentTurnBinding(
        version="p11-context-v1",
        action="TURN",
        user_message_id="8049",
        user_seq="2",
        turn_time_anchor="2026-11-04T08:15:20.123Z",
        history_cursor=cursor,
        clarification_ref=None,
    )
    projection = ContextProjection(
        version="p11-context-v1",
        history_cursor=cursor,
        eligible_source=source_ref,
        snapshots=(Snapshot(ref=source_ref, approved_context=source_ctx),),
    )
    current = tc.ContextP01Context(
        purpose="CHAT",
        requestId="11111111-2222-4333-8444-555555555555",
        execution_id="5077",
        conversation_id="8878",
        merchant_id="1",
        user_id="1",
        question="那前天呢？",
        allowed_actions=["context.read", "sales.read"],
        server_time="2026-11-04T08:15:20.200Z",
        deadline_at="2026-11-04T08:18:20.200Z",
        grant_expires_at="2026-11-04T08:18:50.200Z",
        time_policy=None,
        statistics_policy=None,
        context_binding=binding,
        context_projection=projection,
        clarification_projection=None,
        projection_digest="0" * 64,
    )
    valid_digest = projection_fingerprint(current, binding, projection, None)
    current = current.model_copy(update={"projection_digest": valid_digest})
    turn = current.verified_turn()

    plan = SalesPlan.model_validate(
        _base_plan(relation="FOLLOW_UP", metric_action="INHERIT", period_action="DAY_BEFORE_YESTERDAY")
    )
    review = TypedReviewDecision(verdict="SUPPORTED", fields=())

    result = merge_verified_turn(current=current, turn=turn, plan=plan, review=review)
    assert result.disposition == "ACCEPT_SALES"
    assert result.decision.source_execution_id == "5076"
    assert result.decision.context.interval.start_time == "2026-11-01T16:00:00.000Z"

    # 篡改投影摘要必须立即失败。
    tampered = VerifiedTurn(binding=binding, projection=projection, clarification=None, projection_digest="0" * 64)
    with pytest.raises(ValueError, match="Projection digest mismatch"):
        merge_verified_turn(current=current, turn=tampered, plan=plan, review=review)


def test_legacy_frozen_hashes_and_production_isolation_unchanged():
    def _sha(s: str) -> str:
        return hashlib.sha256(s.encode("utf-8")).hexdigest()

    def _sha_json(obj: object) -> str:
        return hashlib.sha256(
            json.dumps(obj, ensure_ascii=False, sort_keys=True, separators=(",", ":")).encode("utf-8")
        ).hexdigest()

    assert _sha(tc._INTERPRET_PROMPT) == "8efe8e924bbd9db9368690610987c3eda0e20eac752abca53849e855d9c1d779"
    assert _sha(tc._INTERPRET_EXAMPLES) == "cfe8e0bf22d30d511e74f9eed498fb9ab446fdb6d81cd454304afd26cbd07055"
    assert _sha(tc._REVIEW_PROMPT) == "1b1ba38148dd0d91c67e827dc3d4ceff545785c3465f8e1b51a0770d454db6a8"
    assert _sha_json(
        structured_response_format(StructuredOutputMode.JSON_SCHEMA, TURN_SCHEMA_NAME)
    ) == "5bafa0b04ab2802a2ae4b008d65759cacffd6ff79bc810b5aee3e75f2ebdda91"
    assert _sha_json(
        structured_response_format(StructuredOutputMode.JSON_SCHEMA, TURN_REVIEW_SCHEMA_NAME)
    ) == "cf0ceefe281296335e000a0468966d34416f6ae7e8088c9c47690ba09d5653aa"

    # 生产主语义文件 trusted_context.py 不得引入或调用 M0 离线类型化模块。
    trusted_src = Path(tc.__file__).read_text(encoding="utf-8")
    assert "typed_plan" not in trusted_src
    assert "typed_merger" not in trusted_src


# ---------- Task D：时间语义专项测试 ----------

# 仅用于 M0/Typed v3 独立离线覆盖的补充时间样本，严格隔离于 M1-03 七组正式配对实验。
ADDITIONAL_OFFLINE_VECTORS = (
    ("昨天销售额是多少？", "YESTERDAY", "2026-11-02T16:00:00.000Z", "2026-11-03T16:00:00.000Z"),
    ("前天销售额是多少？", "DAY_BEFORE_YESTERDAY", "2026-11-01T16:00:00.000Z", "2026-11-02T16:00:00.000Z"),
    ("上周销售额是多少？", "LAST_WEEK", "2026-10-25T16:00:00.000Z", "2026-11-01T16:00:00.000Z"),
    ("上个月销售额是多少？", "LAST_MONTH", "2026-09-30T16:00:00.000Z", "2026-10-31T16:00:00.000Z"),
    ("最近七个完整自然日销售额是多少？", "RECENT_7_FULL_DAYS", "2026-10-27T16:00:00.000Z", "2026-11-03T16:00:00.000Z"),
)


@pytest.mark.parametrize(
    ("question", "period_action", "expected_start", "expected_end"),
    ADDITIONAL_OFFLINE_VECTORS,
)
def test_temporal_semantics_all_five_relative_periods(
    question: str, period_action: str, expected_start: str, expected_end: str
):
    plan = SalesPlan.model_validate(_base_plan(period_action=period_action))
    result = merge_typed_plan(
        action="TURN",
        question=question,
        anchor="2026-11-04T08:15:20.123Z",
        plan=plan,
        review=TypedReviewDecision(verdict="SUPPORTED", fields=()),
    )
    assert result.disposition == "ACCEPT_SALES"
    assert result.decision.context.interval.start_time == expected_start
    assert result.decision.context.interval.end_time == expected_end


def test_temporal_semantics_day_before_yesterday_never_accepted_as_yesterday_and_no_anchor_fabrication():
    ref, ctx = _build_snapshot(
        {"execution_id": "5076", "metrics": ["GROSS_SALES_AMOUNT"], "start_time": "2026-11-02T16:00:00.000Z", "end_time": "2026-11-03T16:00:00.000Z"}
    )
    # 1. 前天绝不能被模型错判为 YESTERDAY（复现 M1-02 A2#2 防线）。
    wrong_a2 = SalesPlan.model_validate(_base_plan(relation="FOLLOW_UP", metric_action="INHERIT", period_action="YESTERDAY"))
    res_wrong_a2 = merge_typed_plan(
        action="TURN",
        question="那前天呢？",
        anchor="2026-11-04T08:15:20.123Z",
        plan=wrong_a2,
        review=TypedReviewDecision(verdict="SUPPORTED", fields=()),
        eligible_source=ref,
        inherited_context=ctx,
    )
    assert res_wrong_a2.disposition == "REJECT"
    assert res_wrong_a2.reason == "UNGROUNDED_OR_CONFLICTING_PERIOD_USE"

    # 2. 没有明确时间（"销售额是多少？"）时，模型若根据 anchor 编造 YESTERDAY 必须拒绝；选 NONE 则澄清。
    fabricated = SalesPlan.model_validate(_base_plan(period_action="YESTERDAY"))
    res_fab = merge_typed_plan(
        action="TURN",
        question="销售额是多少？",
        anchor="2026-11-04T08:15:20.123Z",
        plan=fabricated,
        review=TypedReviewDecision(verdict="SUPPORTED", fields=()),
    )
    assert res_fab.disposition == "REJECT"
    assert res_fab.reason == "UNGROUNDED_OR_CONFLICTING_PERIOD_USE"

    clarify_plan = SalesPlan.model_validate(_base_plan(period_action="NONE", missing_slots=["TIME_RANGE"]))
    res_clarify = merge_typed_plan(
        action="TURN",
        question="销售额是多少？",
        anchor="2026-11-04T08:15:20.123Z",
        plan=clarify_plan,
        review=TypedReviewDecision(verdict="SUPPORTED", fields=()),
    )
    assert res_clarify.disposition == "CLARIFY"
    assert res_clarify.decision.missing_slots == ("TIME_RANGE",)

    # 3. 继承时间（A3 指标纠错）与 NONE 绝不混淆：无时间明示时，INHERIT 继承旧区间，NONE 触发澄清。
    inherit_plan = SalesPlan.model_validate(_base_plan(relation="FOLLOW_UP", metric_action="PAID_ORDER_COUNT", period_action="INHERIT"))
    res_inherit = merge_typed_plan(
        action="TURN",
        question="不对，我想看付款订单数。",
        anchor="2026-11-04T08:15:20.123Z",
        plan=inherit_plan,
        review=TypedReviewDecision(verdict="SUPPORTED", fields=()),
        eligible_source=ref,
        inherited_context=ctx,
    )
    assert res_inherit.disposition == "ACCEPT_SALES"
    assert res_inherit.decision.context.interval.start_time == "2026-11-02T16:00:00.000Z"

    none_instead_of_inherit = SalesPlan.model_validate(
        _base_plan(relation="FOLLOW_UP", metric_action="PAID_ORDER_COUNT", period_action="NONE", missing_slots=["TIME_RANGE"])
    )
    res_none = merge_typed_plan(
        action="TURN",
        question="不对，我想看付款订单数。",
        anchor="2026-11-04T08:15:20.123Z",
        plan=none_instead_of_inherit,
        review=TypedReviewDecision(verdict="SUPPORTED", fields=()),
        eligible_source=ref,
        inherited_context=ctx,
    )
    assert res_none.disposition == "CLARIFY"
    assert res_none.decision.context.interval is None

    # 4. 时间纠错（"时间改成最近七天。"）与 NEW_TOPIC 隔离与 ANSWER 澄清补答。
    time_corr = SalesPlan.model_validate(_base_plan(relation="FOLLOW_UP", metric_action="INHERIT", period_action="RECENT_7_FULL_DAYS"))
    res_corr = merge_typed_plan(
        action="TURN",
        question="时间改成最近七天。",
        anchor="2026-11-04T08:15:20.123Z",
        plan=time_corr,
        review=TypedReviewDecision(verdict="SUPPORTED", fields=()),
        eligible_source=ref,
        inherited_context=ctx,
    )
    assert res_corr.disposition == "ACCEPT_SALES"
    assert res_corr.decision.context.interval.start_time == "2026-10-27T16:00:00.000Z"

    new_topic_clarify = merge_typed_plan(
        action="NEW_TOPIC",
        question="销售额是多少？",
        anchor="2026-11-04T08:15:20.123Z",
        plan=clarify_plan,
        review=TypedReviewDecision(verdict="SUPPORTED", fields=()),
    )
    assert new_topic_clarify.disposition == "CLARIFY"
    assert new_topic_clarify.decision.source_execution_id is None

    clar = _build_clarification(
        {"missing_slots": ["TIME_RANGE"], "confirmed_metrics": ["GROSS_SALES_AMOUNT"], "confirmed_start_time": None, "confirmed_end_time": None}
    )
    ans_plan = SalesPlan.model_validate(_base_plan(relation="CLARIFY_ANSWER", metric_action="NONE", period_action="YESTERDAY"))
    res_ans = merge_typed_plan(
        action="ANSWER",
        question="昨天",
        anchor="2026-11-04T08:15:20.123Z",
        plan=ans_plan,
        review=TypedReviewDecision(verdict="SUPPORTED", fields=()),
        clarification=clar,
    )
    assert res_ans.disposition == "ACCEPT_SALES"
    assert res_ans.decision.context.metrics == ("GROSS_SALES_AMOUNT",)
    assert res_ans.decision.context.interval.start_time == "2026-11-02T16:00:00.000Z"


def test_m1_04_pre_diagnostic_review_minimization_and_answer_deterministic_relation():
    """验证 M1-04 前置诊断修复：REVIEW 剥离 confidence、明确 FOLLOW_UP 合法替换规则、ANSWER 确定性绑定 relation。"""
    # 1. confidence 不同（HIGH/MEDIUM/LOW）绝不改变送入 REVIEW 的计划载荷。
    low_plan = SalesPlan.model_validate(
        _base_plan(relation="FOLLOW_UP", metric_action="INHERIT", period_action="DAY_BEFORE_YESTERDAY", confidence="LOW")
    )
    med_plan = SalesPlan.model_validate(
        _base_plan(relation="FOLLOW_UP", metric_action="INHERIT", period_action="DAY_BEFORE_YESTERDAY", confidence="MEDIUM")
    )
    high_plan = SalesPlan.model_validate(
        _base_plan(relation="FOLLOW_UP", metric_action="INHERIT", period_action="DAY_BEFORE_YESTERDAY", confidence="HIGH")
    )
    p_low = review_plan_payload(low_plan)
    p_med = review_plan_payload(med_plan)
    p_high = review_plan_payload(high_plan)
    assert "confidence" not in p_low and p_low == p_med == p_high
    assert set(p_low) == {
        "intent", "relation", "metric_action", "period_action",
        "negated_period", "unsupported_conditions", "missing_slots",
    }

    # 2. REVIEW Prompt 明确允许 FOLLOW_UP 条件替换且强制 SUPPORTED 时 fields=[]；INTERPRET Prompt 给出 confidence 与防抄指标指引。
    assert "FOLLOW_UP" in TYPED_REVIEW_PROMPT and "合法替换非CONFLICT" in TYPED_REVIEW_PROMPT
    assert "SUPPORTED且fields必为[]" in TYPED_REVIEW_PROMPT
    assert "confidence" in TYPED_INTERPRET_PROMPT and "勿抄source/confirmed" in TYPED_INTERPRET_PROMPT

    # 3. 合法时间覆盖（A2）在 REVIEW=SUPPORTED 时被接受；但真正的 REVIEW CONFLICT 仍必须安全拒绝。
    ref, ctx = _build_snapshot(
        {"execution_id": "5076", "metrics": ["GROSS_SALES_AMOUNT"], "start_time": "2026-11-02T16:00:00.000Z", "end_time": "2026-11-03T16:00:00.000Z"}
    )
    ok_a2 = merge_typed_plan(
        action="TURN",
        question="那前天呢？",
        anchor="2026-11-04T08:15:20.123Z",
        plan=low_plan,
        review=TypedReviewDecision(verdict="SUPPORTED", fields=()),
        eligible_source=ref,
        inherited_context=ctx,
    )
    assert ok_a2.disposition == "ACCEPT_SALES"
    assert ok_a2.decision.context.metrics == ("GROSS_SALES_AMOUNT",)
    assert ok_a2.decision.context.interval.start_time == "2026-11-01T16:00:00.000Z"

    real_conflict = merge_typed_plan(
        action="TURN",
        question="那前天呢？",
        anchor="2026-11-04T08:15:20.123Z",
        plan=high_plan,
        review=TypedReviewDecision(verdict="CONFLICT", fields=("period",)),
        eligible_source=ref,
        inherited_context=ctx,
    )
    assert real_conflict.disposition == "REJECT"
    assert real_conflict.reason == "REVIEW_NOT_SUPPORTED"

    # 4. ANSWER（D3）去除单值 relation 与冗余 missing_slots，由确定性层唯一锁定 CLARIFY_ANSWER；违规传额外字段或 INHERIT 必拒。
    answer_raw_ok = json.dumps({
        "intent": "SALES_QUERY",
        "metric_action": "NONE",
        "period_action": "YESTERDAY",
        "negated_period": "NONE",
        "unsupported_conditions": [],
        "confidence": "HIGH",
    })
    decoded_answer = decode_sales_plan_for_action(answer_raw_ok, action="ANSWER")
    assert decoded_answer.relation == "CLARIFY_ANSWER"
    assert decoded_answer.period_action == "YESTERDAY"
    assert decoded_answer.missing_slots == ()

    # E2 (UNSUPPORTED) 与 F2 (NEW_TOPIC 缺时间) 的 missing_slots 均由确定性推导，消除跨字段违例。
    e2_raw = json.dumps({
        "intent": "UNSUPPORTED",
        "relation": "NEW",
        "metric_action": "NONE",
        "period_action": "NONE",
        "negated_period": "NONE",
        "unsupported_conditions": ["REFUND_FILTER"],
        "confidence": "HIGH",
    })
    decoded_e2 = decode_sales_plan_for_action(e2_raw, action="TURN")
    assert decoded_e2.intent == "UNSUPPORTED" and decoded_e2.missing_slots == ()

    f2_raw = json.dumps({
        "intent": "SALES_QUERY",
        "relation": "NEW",
        "metric_action": "GROSS_SALES_AMOUNT",
        "period_action": "NONE",
        "negated_period": "NONE",
        "unsupported_conditions": [],
        "confidence": "HIGH",
    })
    decoded_f2 = decode_sales_plan_for_action(f2_raw, action="NEW_TOPIC")
    assert decoded_f2.missing_slots == ("TIME_RANGE",)

    for bad_answer_raw in (
        json.dumps({"intent": "SALES_QUERY", "relation": "NEW", "metric_action": "NONE", "period_action": "YESTERDAY", "negated_period": "NONE", "unsupported_conditions": [], "confidence": "HIGH"}),
        json.dumps({"intent": "SALES_QUERY", "metric_action": "NONE", "period_action": "YESTERDAY", "negated_period": "NONE", "unsupported_conditions": [], "missing_slots": ["TIME_RANGE"], "confidence": "HIGH"}),
        json.dumps({"intent": "SALES_QUERY", "metric_action": "INHERIT", "period_action": "YESTERDAY", "negated_period": "NONE", "unsupported_conditions": [], "confidence": "HIGH"}),
        json.dumps({"intent": "SALES_QUERY", "metric_action": "NONE", "period_action": "INHERIT", "negated_period": "NONE", "unsupported_conditions": [], "confidence": "HIGH"}),
    ):
        with pytest.raises(TypedPlanDecodeError) as exc_info:
            decode_sales_plan_for_action(bad_answer_raw, action="ANSWER")
        assert exc_info.value.category == "JSON_SCHEMA_DECODE_ERROR"

    # 5. NEW_TOPIC 即使模型返回 FOLLOW_UP/INHERIT 也被严格线缆 Schema 拦截，不得继承旧话题。
    new_topic_bad = json.dumps({
        "intent": "SALES_QUERY",
        "relation": "FOLLOW_UP",
        "metric_action": "INHERIT",
        "period_action": "NONE",
        "negated_period": "NONE",
        "unsupported_conditions": [],
        "confidence": "HIGH",
    })
    with pytest.raises(TypedPlanDecodeError) as nt_exc:
        decode_sales_plan_for_action(new_topic_bad, action="NEW_TOPIC")
    assert nt_exc.value.category == "JSON_SCHEMA_DECODE_ERROR"
