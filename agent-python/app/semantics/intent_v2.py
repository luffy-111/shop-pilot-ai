"""独立版本的内部模型候选，结构本身没有执行权限。"""

from typing import Annotated, Any, Generic, Literal, Self, TypeVar, get_args

from pydantic import ConfigDict, Field, field_validator, model_validator

from app.schemas import StrictModel
from app.semantics.evidence import locate_evidence
from app.semantics.intent import Clarification, ConstraintKind, IntentType, MetricMention, TimeExpression
from app.semantics.segments import RegisteredSource

Version = Literal[1, 2, 3]
UnifiedKind = Literal["BUSINESS_ANALYTICS", "KNOWLEDGE_QA", "GENERAL_CHAT", "CLARIFICATION", "UNSUPPORTED"]
_Kind = TypeVar("_Kind", bound=str)
ObjectiveId = Annotated[int, Field(ge=1, le=16)]
Offset = Annotated[int, Field(ge=0, le=8192)]
SegmentRole = Literal["PRIMARY", "ADDITIONAL", "METRIC", "TIME", "FILTER", "EXCLUSION",
                      "DELIVERY", "POLITE", "QUOTATION", "UNKNOWN"]
_OPTIONAL_BINDING_ROLES = ("QUOTATION", "UNKNOWN")
_UNBOUND_ROLES = ("POLITE", *_OPTIONAL_BINDING_ROLES)
_OPTIONAL_OBJECT_KINDS = ("OTHER", "UNKNOWN")


def _segment_claim_schema(schema: dict[str, Any]) -> None:
    properties = schema.pop("properties")
    branch = {key: schema.pop(key) for key in ("type", "required", "additionalProperties")}
    nullable_id = properties["objective_id"]
    id_types = {item["type"]: item for item in nullable_id["anyOf"]}
    bound_roles = tuple(role for role in get_args(SegmentRole) if role not in _UNBOUND_ROLES)
    # 每个分支都保留严格对象契约，角色枚举互不重叠。
    schema["anyOf"] = [
        {**branch, "properties": {
            **properties, "role": {"type": "string", "enum": list(roles)}, "objective_id": objective_id,
        }}
        for roles, objective_id in (
            (("POLITE",), id_types["null"]),
            (_OPTIONAL_BINDING_ROLES, nullable_id),
            (bound_roles, id_types["integer"]),
        )
    ]


class SourceRef(StrictModel):
    segment_id: Annotated[int, Field(ge=1, le=32)]
    start: Offset
    end: Offset

    @model_validator(mode="after")
    def increasing(self) -> Self:
        if self.start >= self.end:
            raise ValueError("Invalid source range")
        return self

    def contains(self, other: "SourceRef") -> bool:
        return self.segment_id == other.segment_id and self.start <= other.start and other.end <= self.end


class _Objective(StrictModel, Generic[_Kind]):
    id: ObjectiveId
    role: Literal["PRIMARY", "ADDITIONAL"]
    kind: _Kind
    necessity: Literal["REQUIRED", "OPTIONAL", "UNKNOWN"]
    source: SourceRef
    metrics: Annotated[tuple[MetricMention, ...], Field(max_length=8)]
    time: TimeExpression | None

    @field_validator("metrics", mode="before")
    @classmethod
    def immutable_metrics(cls, value: object) -> object:
        return tuple(value) if isinstance(value, list) else value


def _constraint_schema(schema: dict[str, Any]) -> None:
    properties = schema.pop("properties")
    branch = {key: schema.pop(key) for key in ("type", "required", "additionalProperties")}
    object_ref = properties["object_source"]
    required_ref = next(item for item in object_ref["anyOf"] if "$ref" in item)
    known_kinds = [kind for kind in get_args(ConstraintKind) if kind not in _OPTIONAL_OBJECT_KINDS]
    # 两个分支按 kind 互斥，保留字段集合及额外字段限制。
    schema["anyOf"] = [
        {**branch, "properties": {
            **properties, "kind": {"type": "string", "enum": list(kinds)}, "object_source": reference,
        }}
        for kinds, reference in ((known_kinds, required_ref), (_OPTIONAL_OBJECT_KINDS, object_ref))
    ]


class ConstraintV2(StrictModel):
    model_config = ConfigDict(json_schema_extra=_constraint_schema)

    objective_id: ObjectiveId
    kind: ConstraintKind | Literal["UNKNOWN"]
    polarity: Literal["INCLUDE", "EXCLUDE", "UNSPECIFIED"]
    scope: Literal["OBJECTIVE", "UNKNOWN"]
    source: SourceRef
    object_source: SourceRef | None

    @model_validator(mode="after")
    def object_in_scope(self) -> Self:
        if self.object_source is None:
            if self.kind not in _OPTIONAL_OBJECT_KINDS:
                raise ValueError("Known constraint requires an object")
        elif not self.source.contains(self.object_source):
            raise ValueError("Constraint object must be inside its evidence")
        return self


class Delivery(StrictModel):
    objective_id: ObjectiveId
    kind: Literal["FORMAT", "CURRENCY", "UNIT", "FIELDS", "TABLE", "IMAGE", "REPORT", "FILE", "OTHER", "UNKNOWN"]
    source: SourceRef


class SegmentClaim(StrictModel):
    model_config = ConfigDict(json_schema_extra=_segment_claim_schema)

    source: SourceRef
    role: SegmentRole
    objective_id: ObjectiveId | None

    @model_validator(mode="after")
    def role_binding(self) -> Self:
        if self.role not in _UNBOUND_ROLES and self.objective_id is None:
            raise ValueError("Business explanation requires its objective")
        if self.role == "POLITE" and self.objective_id is not None:
            raise ValueError("Politeness is not an objective")
        return self


class Objective(_Objective[IntentType | Literal["UNKNOWN"]]):
    pass


class UnifiedObjective(_Objective[UnifiedKind]):
    pass


_ObjectiveType = TypeVar("_ObjectiveType", Objective, UnifiedObjective)
_SchemaVersion = TypeVar("_SchemaVersion", Literal[2], Literal[3])


class _StructuredIntent(StrictModel, Generic[_SchemaVersion, _ObjectiveType]):
    schema_version: _SchemaVersion
    objectives: Annotated[tuple[_ObjectiveType, ...], Field(min_length=1, max_length=4)]
    constraints: Annotated[tuple[ConstraintV2, ...], Field(max_length=16)]
    deliveries: Annotated[tuple[Delivery, ...], Field(max_length=8)]
    segments: Annotated[tuple[SegmentClaim, ...], Field(max_length=32)]
    clarification: Clarification | None

    @field_validator("schema_version", mode="before")
    @classmethod
    def validate_version_type(cls, value: object) -> object:
        if type(value) is not int:
            raise ValueError("Schema version must be an integer")
        return value

    @field_validator("objectives", "constraints", "deliveries", "segments", mode="before")
    @classmethod
    def immutable_arrays(cls, value: object) -> object:
        return tuple(value) if isinstance(value, list) else value

    @property
    def primary(self) -> _ObjectiveType:
        return next(item for item in self.objectives if item.role == "PRIMARY")

    @model_validator(mode="after")
    def valid_links(self) -> Self:
        ids = {item.id for item in self.objectives}
        if len(ids) != len(self.objectives) or sum(item.role == "PRIMARY" for item in self.objectives) != 1:
            raise ValueError("Expected one primary objective and unique IDs")
        if (self.primary.kind in {"CLARIFY", "CLARIFICATION"}) != (self.clarification is not None):
            raise ValueError("Clarification requires its primary kind")
        bindings: tuple[ConstraintV2 | Delivery | SegmentClaim, ...] = (*self.constraints, *self.deliveries, *self.segments)
        for item in bindings:
            if item.objective_id is not None and item.objective_id not in ids:
                raise ValueError("Unknown objective binding")
        if len(set(self.segments)) != len(self.segments):
            raise ValueError("Duplicate segment explanation")
        return self

    def verify_source(self, source: RegisteredSource) -> None:
        def verify(ref: SourceRef) -> None:
            if ref.segment_id > len(source.segments):
                raise ValueError("Unknown source segment")
            segment = source.segments[ref.segment_id - 1]
            if not segment.start <= ref.start < ref.end <= segment.end:
                raise ValueError("Source range exceeds its segment")

        items: tuple[Objective | UnifiedObjective | ConstraintV2 | Delivery | SegmentClaim, ...] = (
            *self.objectives, *self.constraints, *self.deliveries, *self.segments,
        )
        for item in items:
            verify(item.source)
        for item in self.constraints:
            if item.object_source is not None:
                verify(item.object_source)
        for objective in self.objectives:
            for metric in objective.metrics:
                locate_evidence(source.question, metric.evidence)
            if objective.time is not None:
                locate_evidence(source.question, objective.time.evidence)
        if self.clarification is not None and self.clarification.evidence is not None:
            locate_evidence(source.question, self.clarification.evidence)


class StructuredIntentV2(_StructuredIntent[Literal[2], Objective]):
    pass


class StructuredIntentV3(_StructuredIntent[Literal[3], UnifiedObjective]):
    def verify_source(self, source: RegisteredSource) -> None:
        super().verify_source(source)
        for objective in self.objectives:
            for role, evidence in (
                *(("METRIC", item.evidence) for item in objective.metrics),
                *((("TIME", objective.time.evidence),) if objective.time else ()),
            ):
                span = locate_evidence(source.question, evidence)
                owned = (claim.source for claim in self.segments
                         if claim.objective_id == objective.id and claim.role == role)
                if not any(ref.start <= span.start < span.end <= ref.end for ref in (objective.source, *owned)):
                    raise ValueError("Metric or time evidence does not belong to its objective")
