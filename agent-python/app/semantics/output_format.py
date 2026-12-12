"""将固定候选协议投影到供应商使用的 JSON Schema 子集。"""

from enum import StrEnum
from typing import Any, Literal

from openai.types.chat.completion_create_params import ResponseFormat

from app.semantics.intent import StructuredIntent
from app.semantics.intent_v2 import StructuredIntentV2, StructuredIntentV3, Version
from app.semantics.turn_candidate import Candidate, ReviewDecision
from app.semantics.typed_plan import (
    TYPED_TURN_PLAN_ANSWER_SCHEMA_NAME,
    TYPED_TURN_PLAN_NEW_TOPIC_SCHEMA_NAME,
    TYPED_TURN_PLAN_SCHEMA_NAME,
    TYPED_TURN_PLAN_TURN_SCHEMA_NAME,
    TYPED_TURN_REVIEW_SCHEMA_NAME,
    AnswerSalesPlanSchema,
    NewTopicSalesPlanSchema,
    SalesPlan,
    TurnSalesPlanSchema,
    TypedReviewDecision,
)


class StructuredOutputMode(StrEnum):
    JSON_SCHEMA = "json_schema"
    JSON_OBJECT = "json_object"


TURN_SCHEMA_NAME = "trusted_turn_extraction"
TURN_REVIEW_SCHEMA_NAME = "trusted_turn_review"
CATALOG_PLAN_SCHEMA_NAME = "catalog_plan_v1"
CATALOG_REVIEW_SCHEMA_NAME = "catalog_review_v1"
SchemaVersion = Version | Literal[
    "trusted_turn_extraction",
    "trusted_turn_review",
    "typed_turn_plan_v3",
    "typed_turn_plan_v3_turn",
    "typed_turn_plan_v3_new_topic",
    "typed_turn_plan_v3_answer",
    "typed_turn_review_v1",
    "catalog_plan_v1",
    "catalog_review_v1",
]


def _project(node: dict[str, Any], definitions: dict[str, Any] | None) -> dict[str, Any]:
    if "$ref" in node:
        if definitions is None:
            return {"$ref": node["$ref"]}
        return _project(definitions[node["$ref"].removeprefix("#/$defs/")], definitions)
    keys = ("type", "enum", "required", "additionalProperties")
    if definitions is None:
        keys += ("minLength", "maxLength", "maxItems", "minimum", "maximum", "pattern")
    result = {key: node[key] for key in keys if key in node}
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


def structured_response_format(mode: StructuredOutputMode, version: SchemaVersion = 1) -> ResponseFormat:
    if version in (CATALOG_PLAN_SCHEMA_NAME, CATALOG_REVIEW_SCHEMA_NAME):
        if mode is StructuredOutputMode.JSON_OBJECT:
            return {"type": "json_object"}
        if mode is not StructuredOutputMode.JSON_SCHEMA:
            raise ValueError("Unsupported structured output mode")
        from app.semantics.catalog_router import CatalogPlan, CatalogReview
        model = CatalogPlan if version == CATALOG_PLAN_SCHEMA_NAME else CatalogReview
        schema = model.model_json_schema()
        projected = _project(schema, None)
        if "$defs" in schema:
            projected["$defs"] = {name: _project(value, None) for name, value in schema["$defs"].items()}
        projected["required"] = list(projected["properties"])
        return {"type": "json_schema", "json_schema": {"name": version, "strict": True, "schema": projected}}
    if version in (
        TURN_SCHEMA_NAME,
        TURN_REVIEW_SCHEMA_NAME,
        TYPED_TURN_PLAN_SCHEMA_NAME,
        TYPED_TURN_PLAN_TURN_SCHEMA_NAME,
        TYPED_TURN_PLAN_NEW_TOPIC_SCHEMA_NAME,
        TYPED_TURN_PLAN_ANSWER_SCHEMA_NAME,
        TYPED_TURN_REVIEW_SCHEMA_NAME,
    ):
        if mode is not StructuredOutputMode.JSON_SCHEMA:
            raise ValueError("Trusted turn requires strict JSON Schema")
        model = {
            TURN_SCHEMA_NAME: Candidate,
            TURN_REVIEW_SCHEMA_NAME: ReviewDecision,
            TYPED_TURN_PLAN_SCHEMA_NAME: SalesPlan,
            TYPED_TURN_PLAN_TURN_SCHEMA_NAME: TurnSalesPlanSchema,
            TYPED_TURN_PLAN_NEW_TOPIC_SCHEMA_NAME: NewTopicSalesPlanSchema,
            TYPED_TURN_PLAN_ANSWER_SCHEMA_NAME: AnswerSalesPlanSchema,
            TYPED_TURN_REVIEW_SCHEMA_NAME: TypedReviewDecision,
        }[version]
        schema = model.model_json_schema()
        projected = _project(schema, None)
        if "$defs" in schema:
            projected["$defs"] = {name: _project(value, None) for name, value in schema["$defs"].items()}
        projected["required"] = list(projected["properties"])
        return {"type": "json_schema", "json_schema": {"name": version, "strict": True, "schema": projected}}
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
