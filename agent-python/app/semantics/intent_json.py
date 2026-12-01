"""模型候选输出的严格 JSON 入口。"""

import json

from app.semantics.intent import StructuredIntent
from app.semantics.intent_v2 import StructuredIntentV2, StructuredIntentV3
from app.semantics.segments import RegisteredSource

MAX_INTENT_BYTES = 8 * 1024
MAX_INTENT_DEPTH = 12


class IntentDecodeError(ValueError):
    """仅携带固定诊断，不暴露候选正文或原始问题。"""


def _check_depth(text: str) -> None:
    # 在解码器递归前限制容器层数，字符串内的括号不参与计数。
    depth = 0
    in_string = escaped = False
    for character in text:
        if in_string:
            if escaped:
                escaped = False
            elif character == "\\":
                escaped = True
            elif character == '"':
                in_string = False
        elif character == '"':
            in_string = True
        elif character in "[{":
            depth += 1
            if depth > MAX_INTENT_DEPTH:
                raise IntentDecodeError("Structured Intent JSON exceeds the depth limit")
        elif character in "]}":
            depth -= 1
            if depth < 0:
                raise IntentDecodeError("Invalid Structured Intent JSON")


def _unique_object(pairs: list[tuple[str, object]]) -> dict[str, object]:
    result: dict[str, object] = {}
    for key, value in pairs:
        if key in result:
            raise ValueError("Duplicate JSON key")
        result[key] = value
    return result


def _reject_constant(_value: str) -> None:
    raise ValueError("Non-standard JSON constant")


def _decode_object(raw: str | bytes) -> dict[str, object]:
    if len(raw) > MAX_INTENT_BYTES:
        raise IntentDecodeError("Structured Intent JSON exceeds the byte limit")
    try:
        if isinstance(raw, str) and len(raw.encode("utf-8")) > MAX_INTENT_BYTES:
            raise IntentDecodeError("Structured Intent JSON exceeds the byte limit")
        text = raw.decode("utf-8") if isinstance(raw, bytes) else raw
    except UnicodeError:
        raise IntentDecodeError("Structured Intent JSON is not valid UTF-8") from None

    _check_depth(text)
    try:
        data = json.loads(text, object_pairs_hook=_unique_object, parse_constant=_reject_constant)
        if not isinstance(data, dict):
            raise ValueError("Expected one JSON object")
    except ValueError:
        raise IntentDecodeError("Invalid Structured Intent JSON") from None
    return data


def decode_intent_json(raw: str | bytes, *, question: str) -> StructuredIntent:
    """解码完整的 v1 候选对象，并核对引用是否来自本轮原文。"""
    data = _decode_object(raw)
    try:
        intent = StructuredIntent.model_validate(data)
        intent.locate_evidence_in(question)
    except ValueError:
        raise IntentDecodeError("Invalid Structured Intent JSON, schema or evidence") from None
    return intent


def decode_intent_v2_json(raw: str | bytes, *, source: RegisteredSource) -> StructuredIntentV2:
    data = _decode_object(raw)
    try:
        intent = StructuredIntentV2.model_validate(data)
        intent.verify_source(source)
    except ValueError:
        raise IntentDecodeError("Invalid v2 Structured Intent schema or source reference") from None
    return intent


def decode_intent_v3_json(raw: str | bytes, *, source: RegisteredSource) -> StructuredIntentV3:
    try:
        intent = StructuredIntentV3.model_validate(_decode_object(raw))
        intent.verify_source(source)
    except ValueError:
        raise IntentDecodeError("Invalid v3 Structured Intent schema or source reference") from None
    return intent
