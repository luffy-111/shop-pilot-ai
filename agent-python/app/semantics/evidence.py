"""按原文定位模型引用。"""

from dataclasses import dataclass
from typing import Annotated

from pydantic import Field, field_validator

from app.schemas import StrictModel


class Evidence(StrictModel):
    quote: Annotated[str, Field(min_length=1, max_length=256, repr=False)]
    occurrence: Annotated[int, Field(ge=1)] | None

    @field_validator("quote")
    @classmethod
    def validate_quote(cls, value: str) -> str:
        if not value.strip():
            raise ValueError("Empty evidence quote")
        value.encode("utf-8")
        return value


@dataclass(frozen=True, slots=True)
class EvidenceSpan:
    start: int
    end: int


def locate_evidence(question: str, evidence: Evidence) -> EvidenceSpan:
    """返回原文 Unicode 码点的零基半开区间。重叠匹配按起点计数。"""
    quote = evidence.quote
    start = question.find(quote)
    if evidence.occurrence is None:
        if start >= 0 and question.find(quote, start + 1) >= 0:
            raise ValueError("Repeated evidence requires an occurrence")
    else:
        for _ in range(1, evidence.occurrence):
            if start < 0:
                break
            start = question.find(quote, start + 1)
    if start < 0:
        raise ValueError("Evidence occurrence not found")
    return EvidenceSpan(start, start + len(quote))
