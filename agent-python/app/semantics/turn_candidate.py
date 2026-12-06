"""可信轮次的模型候选结构，由供应商约束形状并由本地独立核验。"""

from typing import Literal, Self

from pydantic import model_validator

from app.schemas import StrictModel
from app.semantics.evidence import Evidence


Relation = Literal["CONTINUE", "INDEPENDENT", "AMBIGUOUS"]


class Candidate(StrictModel):
    intent: Literal["BUSINESS_ANALYTICS", "GENERAL_CHAT", "KNOWLEDGE_QA", "UNSUPPORTED"]
    relation: Relation
    relation_evidence: Evidence | None
    metric: Evidence | None
    time: Evidence | None
    negated_time: Evidence | None
    has_other_conditions: bool


class ReviewDecision(StrictModel):
    verdict: Literal["SUPPORTED", "CONFLICT", "UNCERTAIN"]
    fields: list[Literal[
        "intent", "relation", "relation_evidence", "metric", "time", "negated_time", "has_other_conditions", "history",
    ]]

    @model_validator(mode="after")
    def consistent_fields(self) -> Self:
        if (self.verdict == "SUPPORTED") != (not self.fields) or len(set(self.fields)) != len(self.fields):
            raise ValueError("Inconsistent review fields")
        return self
