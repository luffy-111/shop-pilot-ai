"""将固定候选协议投影到供应商使用的 JSON Schema 子集。"""

from enum import StrEnum
from typing import Any

from openai.types.chat.completion_create_params import ResponseFormat

from app.semantics.intent import StructuredIntent
from app.semantics.intent_v2 import StructuredIntentV2, StructuredIntentV3, Version


class StructuredOutputMode(StrEnum):
    JSON_SCHEMA = "json_schema"
    JSON_OBJECT = "json_object"


def _project(node: dict[str, Any], definitions: dict[str, Any]) -> dict[str, Any]:
    if "$ref" in node:
        return _project(definitions[node["$ref"].removeprefix("#/$defs/")], definitions)
    result = {key: node[key] for key in ("type", "enum", "required", "additionalProperties") if key in node}
    if "const" in node:
        result["enum"] = [node["const"]]
    if "properties" in node:
        result["properties"] = {name: _project(value, definitions) for name, value in node["properties"].items()}
    if "items" in node:
        result["items"] = _project(node["items"], definitions)
    if "anyOf" in node or "oneOf" in node:
        # 时间分支的 kind 彼此互斥。送出 anyOf，统一由本地判别联合复核。
        branches = node["anyOf"] if "anyOf" in node else node["oneOf"]
        result["anyOf"] = [_project(branch, definitions) for branch in branches]
    return result


def structured_response_format(mode: StructuredOutputMode, version: Version = 1) -> ResponseFormat:
    if type(version) is not int or version not in (1, 2, 3):
        raise ValueError("Unknown structured output version")
    if mode is StructuredOutputMode.JSON_OBJECT:
        return {"type": "json_object"}
    if mode is not StructuredOutputMode.JSON_SCHEMA:
        raise ValueError("Unsupported structured output mode")
    schema = {1: StructuredIntent, 2: StructuredIntentV2, 3: StructuredIntentV3}[version].model_json_schema()
    return {
        "type": "json_schema",
        "json_schema": {
            "name": f"structured_intent_v{version}",
            "strict": True,
            "schema": _project(schema, schema["$defs"]),
        },
    }
