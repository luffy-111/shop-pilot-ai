"""不可变的 Structured Intent v1 候选对象。"""

from datetime import date
from typing import Annotated, Literal, Self

from pydantic import AfterValidator, Field, field_validator, model_validator

from app.schemas import StrictModel, UtcTime
from app.semantics.evidence import Evidence, EvidenceSpan, locate_evidence


def _validate_local_date(value: str) -> str:
    date.fromisoformat(value)
    return value


LocalDate = Annotated[str, Field(pattern=r"^[0-9]{4}-[0-9]{2}-[0-9]{2}$"), AfterValidator(_validate_local_date)]
IntentType = Literal["GREETING", "SALES_ANALYSIS", "CLARIFY", "BUSINESS_UNSUPPORTED", "NON_BUSINESS"]
Metric = Literal[
    "GROSS_SALES_AMOUNT", "PAID_ORDER_COUNT", "CREATED_ORDER_COUNT", "UNPAID_ORDER_COUNT", "PROFIT",
    "NET_SALES_AMOUNT", "ORDER_COUNT_UNSPECIFIED", "OTHER",
]
ConstraintKind = Literal[
    "PRODUCT_SCOPE", "ORDER_STATUS", "REFUND_POLICY", "WEEKDAY_OR_WEEKEND", "EXCLUSION",
    "MERCHANT_SCOPE", "TIME_SUBSET", "COMPARISON", "GROUP_BY", "OTHER",
]
ClarificationReason = Literal[
    "MISSING_TIME", "AMBIGUOUS_TIME", "AMBIGUOUS_METRIC", "CONFLICTING_GOALS",
    "PRIOR_CONTEXT_REFERENCE", "INSUFFICIENT_EVIDENCE",
]


class MetricMention(StrictModel):
    metric: Metric
    evidence: Evidence


class Constraint(StrictModel):
    kind: ConstraintKind
    polarity: Literal["INCLUDE", "EXCLUDE", "UNSPECIFIED"]
    evidence: Evidence


class Clarification(StrictModel):
    reason: ClarificationReason
    evidence: Evidence | None


class RelativeTime(StrictModel):
    kind: Literal[
        "TODAY_TO_ANCHOR", "YESTERDAY", "DAY_BEFORE_YESTERDAY", "THIS_WEEK_TO_ANCHOR",
        "LAST_WEEK", "THIS_MONTH_TO_ANCHOR", "LAST_MONTH",
    ]
    evidence: Evidence


class RecentFullDays(StrictModel):
    kind: Literal["RECENT_FULL_DAYS"]
    days: Annotated[int, Field(ge=1, le=366)]
    evidence: Evidence


class ShanghaiDateRange(StrictModel):
    kind: Literal["SHANGHAI_DATE_RANGE"]
    start_date: LocalDate
    end_date: LocalDate
    evidence: Evidence


class UtcInterval(StrictModel):
    kind: Literal["UTC_INTERVAL"]
    start_time: UtcTime
    end_time: UtcTime
    evidence: Evidence


class UnresolvedTime(StrictModel):
    kind: Literal["UNRESOLVED"]
    evidence: Evidence


TimeExpression = Annotated[
    RelativeTime | RecentFullDays | ShanghaiDateRange | UtcInterval | UnresolvedTime, Field(discriminator="kind"),
]


class StructuredIntent(StrictModel):
    schema_version: Literal[1]
    intent_type: IntentType
    requested_metrics: Annotated[tuple[MetricMention, ...], Field(max_length=8)]
    time_expression: TimeExpression | None
    constraints: Annotated[tuple[Constraint, ...], Field(max_length=16)]
    clarification: Clarification | None
    intent_evidence: Annotated[tuple[Evidence, ...], Field(min_length=1, max_length=4)]

    @field_validator("schema_version", mode="before")
    @classmethod
    def validate_version_type(cls, value: object) -> object:
        if type(value) is not int:
            raise ValueError("Schema version must be an integer")
        return value

    @field_validator("requested_metrics", "constraints", "intent_evidence", mode="before")
    @classmethod
    def freeze_json_arrays(cls, value: object) -> object:
        return tuple(value) if isinstance(value, list) else value

    @model_validator(mode="after")
    def validate_combination(self) -> Self:
        if (self.intent_type == "CLARIFY") != (self.clarification is not None):
            raise ValueError("Clarification requires a matching intent type")
        if self.intent_type == "GREETING" and (self.requested_metrics or self.time_expression or self.constraints):
            raise ValueError("Greeting cannot contain business fields")
        return self

    def locate_evidence_in(self, question: str) -> tuple[EvidenceSpan, ...]:
        """按意图、指标、时间、限定、澄清顺序核对全部引用。"""
        evidence = list(self.intent_evidence)
        evidence.extend(metric.evidence for metric in self.requested_metrics)
        if self.time_expression is not None:
            evidence.append(self.time_expression.evidence)
        evidence.extend(constraint.evidence for constraint in self.constraints)
        if self.clarification is not None and self.clarification.evidence is not None:
            evidence.append(self.clarification.evidence)
        return tuple(locate_evidence(question, item) for item in evidence)
