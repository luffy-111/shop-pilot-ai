"""严格 JSON 对象解析工具：拒绝任意嵌套层级重复字段与非标准数值常量。"""

import json


def reject_duplicate_keys(pairs: list[tuple[str, object]]) -> dict[str, object]:
    """拒绝同一 JSON 对象内出现重复键。"""
    result = dict(pairs)
    if len(result) != len(pairs):
        raise ValueError("Duplicate JSON property")
    return result


def reject_invalid_constant(_value: str) -> object:
    """拒绝 NaN、Infinity、-Infinity 等非标准 JSON 数值常量。"""
    raise ValueError("Invalid JSON constant")


def parse_strict_json_object(data: str | bytes) -> dict[str, object]:
    """严格解析顶层 JSON 对象，对完整响应树拒绝重复键和非标准常量。"""
    value = json.loads(data, object_pairs_hook=reject_duplicate_keys, parse_constant=reject_invalid_constant)
    if not isinstance(value, dict):
        raise ValueError("Expected JSON object")
    return value
