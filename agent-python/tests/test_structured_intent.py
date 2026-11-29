import json
from dataclasses import FrozenInstanceError

import pytest
from pydantic import ValidationError

from app.semantics.evidence import Evidence, EvidenceSpan, locate_evidence
from app.semantics.intent import RecentFullDays
from app.semantics.intent_json import MAX_INTENT_BYTES, IntentDecodeError, decode_intent_json


QUESTION = "最近十五天只查工作日的销售额"
METRICS = (
    "GROSS_SALES_AMOUNT", "PAID_ORDER_COUNT", "CREATED_ORDER_COUNT", "UNPAID_ORDER_COUNT",
    "PROFIT", "NET_SALES_AMOUNT", "ORDER_COUNT_UNSPECIFIED", "OTHER",
)
CONDITIONS = (
    "PRODUCT_SCOPE", "ORDER_STATUS", "REFUND_POLICY", "WEEKDAY_OR_WEEKEND", "EXCLUSION",
    "MERCHANT_SCOPE", "TIME_SUBSET", "COMPARISON", "GROUP_BY", "OTHER",
)


def quote(text, occurrence=None):
    return {"quote": text, "occurrence": occurrence}


def payload():
    return {
        "schema_version": 1,
        "intent_type": "SALES_ANALYSIS",
        "requested_metrics": [{"metric": "GROSS_SALES_AMOUNT", "evidence": quote("销售额")}],
        "time_expression": {"kind": "RECENT_FULL_DAYS", "days": 15, "evidence": quote("最近十五天")},
        "constraints": [{"kind": "WEEKDAY_OR_WEEKEND", "polarity": "INCLUDE", "evidence": quote("只查工作日")}],
        "clarification": None,
        "intent_evidence": [quote(QUESTION)],
    }


def decode(value, question=QUESTION):
    return decode_intent_json(json.dumps(value, ensure_ascii=False), question=question)


def test_candidate_retains_conditions_and_locates_all_evidence():
    intent = decode(payload())
    assert intent.requested_metrics[0].metric == "GROSS_SALES_AMOUNT"
    assert isinstance(intent.time_expression, RecentFullDays) and intent.time_expression.days == 15
    assert (intent.constraints[0].kind, intent.constraints[0].polarity) == ("WEEKDAY_OR_WEEKEND", "INCLUDE")
    assert [QUESTION[span.start:span.end] for span in intent.locate_evidence_in(QUESTION)] == [
        QUESTION, "销售额", "最近十五天", "只查工作日",
    ]
    assert json.loads(intent.model_dump_json()) == payload()


@pytest.mark.parametrize("metric", METRICS)
def test_metrics_stay_candidates_without_substitution(metric):
    value = payload()
    value["requested_metrics"][0]["metric"] = metric
    assert decode(value).requested_metrics[0].metric == metric


def test_mixed_metrics_keep_distinct_evidence_and_requested_order():
    value = payload()
    value["requested_metrics"].extend([
        {"metric": "PAID_ORDER_COUNT", "evidence": quote("支付订单数")},
        {"metric": "CREATED_ORDER_COUNT", "evidence": quote("新建订单数")},
    ])
    intent = decode(value, f"{QUESTION}、支付订单数和新建订单数")
    assert [(item.metric, item.evidence.quote) for item in intent.requested_metrics] == [
        ("GROSS_SALES_AMOUNT", "销售额"),
        ("PAID_ORDER_COUNT", "支付订单数"),
        ("CREATED_ORDER_COUNT", "新建订单数"),
    ]


@pytest.mark.parametrize("kind", CONDITIONS)
def test_conditions_are_preserved(kind):
    value = payload()
    value["constraints"][0].update(kind=kind, polarity="EXCLUDE")
    condition = decode(value).constraints[0]
    assert (condition.kind, condition.polarity, condition.evidence.quote) == (kind, "EXCLUDE", "只查工作日")


@pytest.mark.parametrize(("intent_type", "question", "reason"), [
    ("GREETING", "你好", None),
    ("NON_BUSINESS", "今天天气如何", None),
    ("BUSINESS_UNSUPPORTED", "昨天新建了多少订单", None),
    ("CLARIFY", "那上个月呢", "PRIOR_CONTEXT_REFERENCE"),
    ("CLARIFY", "昨天或前天销售额", "AMBIGUOUS_TIME"),
    ("CLARIFY", "看看销售额", "MISSING_TIME"),
    ("CLARIFY", "订单有几单", "AMBIGUOUS_METRIC"),
    ("CLARIFY", "销售额和库存都要", "CONFLICTING_GOALS"),
    ("CLARIFY", "看看这个", "INSUFFICIENT_EVIDENCE"),
])
def test_other_intents_and_clarification_reasons(intent_type, question, reason):
    value = {
        "schema_version": 1,
        "intent_type": intent_type,
        "requested_metrics": [],
        "time_expression": None,
        "constraints": [],
        "clarification": None if reason is None else {"reason": reason, "evidence": quote(question)},
        "intent_evidence": [quote(question)],
    }
    if intent_type == "BUSINESS_UNSUPPORTED":
        value["requested_metrics"] = [{"metric": "CREATED_ORDER_COUNT", "evidence": quote("新建了多少订单")}]
    intent = decode(value, question)
    assert intent.intent_type == intent_type
    if reason is not None:
        assert intent.clarification.reason == reason
    if intent_type == "BUSINESS_UNSUPPORTED":
        assert intent.requested_metrics[0].metric == "CREATED_ORDER_COUNT"


@pytest.mark.parametrize("field", tuple(payload()))
def test_every_top_level_field_is_required(field):
    value = payload()
    del value[field]
    with pytest.raises(IntentDecodeError):
        decode(value)


@pytest.mark.parametrize(("field", "replacement"), [
    ("schema_version", 2), ("schema_version", True), ("schema_version", 1.0), ("schema_version", "1"),
    ("intent_type", "GENERAL"), ("intent_type", ["SALES_ANALYSIS"]),
    ("time_expression", {"kind": "SPLIT_INTERVAL", "evidence": quote("工作日")}),
    ("time_expression", {"kind": "YESTERDAY", "time_zone": "UTC", "evidence": quote("最近十五天")}),
    ("time_expression", {"kind": "RECENT_FULL_DAYS", "days": "15", "evidence": quote("最近十五天")}),
    ("time_expression", {"kind": "RECENT_FULL_DAYS", "days": 15}),
    ("time_expression", {"kind": "RECENT_FULL_DAYS", "days": 15, "evidence": {"quote": "最近十五天"}}),
    ("requested_metrics", [{"metric": "TURNOVER", "evidence": quote("销售额")}]),
    ("requested_metrics", [{"metric": "PROFIT", "evidence": quote("销售额"), "amount": "100.00"}]),
    ("constraints", [{"kind": "EXCLUSION", "polarity": "NOT", "evidence": quote("只查工作日")}]),
    ("constraints", [{"kind": "NEW_CONSTRAINT", "polarity": "EXCLUDE", "evidence": quote("只查工作日")}]),
    ("clarification", {"reason": "WRONG", "evidence": None}),
    ("intent_evidence", []), ("intent_evidence", [quote("销售额", True)]),
])
def test_strict_shape_rejects_wrong_types_enums_and_per_variant_fields(field, replacement):
    with pytest.raises(IntentDecodeError):
        decode({**payload(), field: replacement})


@pytest.mark.parametrize("field", ["tenant", "merchant_id", "grant", "tool_url", "sql", "tool_result", "succeeded"])
def test_candidate_rejects_execution_and_identity_fields(field):
    with pytest.raises(IntentDecodeError):
        decode({**payload(), field: "injected"})


@pytest.mark.parametrize("intent_type", ["GREETING", "CLARIFY"])
def test_invalid_greeting_or_clarification_field_combination(intent_type):
    with pytest.raises(IntentDecodeError):
        decode({**payload(), "intent_type": intent_type})


@pytest.mark.parametrize(("field", "count"), [
    ("requested_metrics", 8), ("constraints", 16), ("intent_evidence", 4),
])
def test_collection_limits_are_inclusive(field, count):
    value = payload()
    value[field] *= count
    assert len(getattr(decode(value), field)) == count
    value[field].append(value[field][0])
    with pytest.raises(IntentDecodeError):
        decode(value)


def test_nested_candidate_state_and_collections_are_immutable():
    intent = decode(payload())
    for collection in (intent.requested_metrics, intent.constraints, intent.intent_evidence):
        assert isinstance(collection, tuple)
    for obj, name in [
        (intent, "intent_type"),
        (intent.requested_metrics[0], "metric"),
        (intent.constraints[0], "polarity"),
        (intent.constraints[0].evidence, "quote"),
        (intent.time_expression, "days"),
    ]:
        with pytest.raises(ValidationError, match="frozen"):
            setattr(obj, name, None)


@pytest.mark.parametrize("invalid", [
    lambda valid: "~~~json\n" + valid + "\n~~~",
    lambda valid: "\x60" * 3 + "json\n" + valid + "\n" + "\x60" * 3,
    lambda valid: valid + " 完成",
    lambda valid: valid + valid,
    lambda valid: valid[:-1],
    lambda valid: "[" + valid + "]",
    lambda valid: valid.replace('"schema_version": 1', '"schema_version": 1,"schema_version": 1'),
    lambda valid: valid.replace('"occurrence": null', '"occurrence": null,"occurrence": null', 1),
    lambda valid: valid.replace('"occurrence": null', '"occurrence": NaN', 1),
    lambda valid: valid.replace('"occurrence": null', '"occurrence": Infinity', 1),
    lambda valid: valid.replace('"occurrence": null', '"occurrence": -Infinity', 1),
    lambda valid: valid.replace('"occurrence": null', '"occurrence": 1e400', 1),
    lambda valid: valid.replace('"销售额"', '"\\ud83d"', 1),
    lambda valid: "\ufeff" + valid,
])
def test_complete_strict_json_and_sanitized_errors(invalid):
    encoded = json.dumps(payload(), ensure_ascii=False)
    with pytest.raises(IntentDecodeError) as failure:
        decode_intent_json(invalid(encoded), question=QUESTION)
    assert QUESTION not in str(failure.value)
    assert encoded not in str(failure.value)


def test_utf8_byte_limit_before_parsing():
    raw = json.dumps(payload(), ensure_ascii=False).encode()
    limit = raw.ljust(MAX_INTENT_BYTES, b" ")
    assert decode_intent_json(limit, question=QUESTION).schema_version == 1
    for oversized in (limit + b" ", "验" * (MAX_INTENT_BYTES // 3 + 1)):
        with pytest.raises(IntentDecodeError, match="byte limit"):
            decode_intent_json(oversized, question=QUESTION)
    with pytest.raises(IntentDecodeError, match="UTF-8"):
        decode_intent_json(b"\xff", question=QUESTION)


def test_depth_limit_applies_only_to_json_containers():
    # 根对象加十一层数组允许进入 schema 校验。第十二层数组在解码前拒绝。
    candidate = json.dumps(payload())[:-1] + ', "extra": '
    with pytest.raises(IntentDecodeError, match="schema or evidence"):
        decode_intent_json(candidate + "[" * 11 + "0" + "]" * 11 + "}", question=QUESTION)
    with pytest.raises(IntentDecodeError, match="depth limit"):
        decode_intent_json(candidate + "[" * 12 + "0" + "]" * 12 + "}", question=QUESTION)
    question = '括号"\\' + "[{]" * 30
    value = {**payload(), "intent_evidence": [quote(question)]}
    assert decode(value, QUESTION + question).intent_evidence[0].quote == question


@pytest.mark.parametrize(("question", "text", "occurrence", "expected"), [
    ("不要周末，只查工作日", "不要周末", None, (0, 4)),
    ("不要周末，只查工作日", "只查工作日", None, (5, 10)),
    ("周末，排除周末", "周末", 2, (5, 7)),
    ("哈哈哈", "哈哈", 2, (1, 3)),
    ("🙂e\u0301𠮷周末", "𠮷周末", None, (3, 6)),
])
def test_evidence_uses_unicode_code_point_offsets_and_preserves_negation(question, text, occurrence, expected):
    span = locate_evidence(question, Evidence(quote=text, occurrence=occurrence))
    assert span == EvidenceSpan(*expected)
    assert question[span.start:span.end] == text
    with pytest.raises(FrozenInstanceError):
        setattr(span, "start", 0)


@pytest.mark.parametrize(("question", "text", "occurrence"), [
    ("工作日", "周末", None), ("周末，周末", "周末", None), ("周末，周末", "周末", 3),
    ("e\u0301", "é", None), ("全角：", "全角:", None), ("哈哈哈", "哈哈", None),
])
def test_nonexistent_ambiguous_or_unicode_normalized_evidence_is_rejected(question, text, occurrence):
    with pytest.raises(ValueError):
        locate_evidence(question, Evidence(quote=text, occurrence=occurrence))


@pytest.mark.parametrize(("text", "occurrence"), [("", None), (" ", None), ("周末", 0), ("周末", -1),
                                                  ("周末", True), ("周末", "1"), ("周末", 1.0), ("周" * 257, None)])
def test_invalid_evidence_shape(text, occurrence):
    with pytest.raises(ValidationError):
        Evidence(quote=text, occurrence=occurrence)


def test_quote_length_in_unicode_code_points():
    quote_text = "节" * 256
    assert locate_evidence(quote_text, Evidence(quote=quote_text, occurrence=None)) == EvidenceSpan(0, 256)


@pytest.mark.parametrize("field", ["requested_metrics", "constraints", "time_expression", "clarification"])
def test_decoder_also_checks_nested_evidence(field):
    value = payload()
    if field == "clarification":
        value.update(intent_type="CLARIFY", clarification={"reason": "MISSING_TIME", "evidence": quote("不存在")})
    else:
        item = value[field][0] if isinstance(value[field], list) else value[field]
        item["evidence"] = quote("不存在")
    with pytest.raises(IntentDecodeError, match="evidence"):
        decode(value)
