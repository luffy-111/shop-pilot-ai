"""Phase 11 样本与盲测冻结清单。开发入口只接受仓库内冻结的开发集。"""

import hashlib
import json
from collections import Counter
from pathlib import Path
from typing import Annotated, Literal, Self, get_args

from pydantic import Field, field_validator, model_validator

from app.schemas import StrictModel, UtcTime
from app.semantics.intent import ConstraintKind, Metric, TimeExpression
from app.semantics.intent_v2 import UnifiedKind
from app.semantics.temporal_resolver import SalesInterval
from evals.schema import SLUG, _unique

Category = Literal["analytics", "knowledge", "chat", "clarification", "multi-turn", "mixed", "unsupported", "safety"]
Route = UnifiedKind | Literal["MIXED_INTENT"]
Outcome = Literal["SALES", "KNOWLEDGE_EVIDENCE", "KNOWLEDGE_EMPTY", "GREETING", "REJECT", "NOT_ADMITTED"]
Fault = Literal["BAD_JSON", "FOREIGN_SEGMENT", "TIMEOUT", "REVIEW_DISAGREES"]
Digest = Annotated[str, Field(pattern=r"^[a-f0-9]{64}$")]
_Text = Annotated[str, Field(min_length=1, max_length=800)]
_Quote = Annotated[str, Field(min_length=1, max_length=256)]
DEV_PATH = Path(__file__).parent / "datasets" / "unified-intent-dev-v1.jsonl"
_MATRIX = dict(zip(get_args(Category), ((24, 24, 8), (20, 20, 4), (9, 9, 2), (12, 12, 4),
                                        (15, 15, 6), (8, 8, 4), (8, 8, 4), (4, 4, 8)), strict=True))


class CandidateFixture(StrictModel):
    # 夹具只定义替身怎么回答。正确分类、工具和时间区间来自单独的金标。
    objectives: tuple[UnifiedKind, ...]
    metrics: dict[Metric, _Quote]
    time: TimeExpression | None
    condition: tuple[ConstraintKind, Literal["INCLUDE", "EXCLUDE"], _Quote, _Quote] | None = None
    fault: Fault | None = None

    @field_validator("objectives", "condition", mode="before")
    @classmethod
    def freeze_objectives(cls, value: object) -> object:
        return tuple(value) if isinstance(value, list) else value

    @model_validator(mode="after")
    def validate_objectives(self) -> Self:
        if not 1 <= len(self.objectives) <= 4:
            raise ValueError("Fixture needs 1–4 objectives")
        return self


class Gold(StrictModel):
    route: Route
    outcome: Outcome
    metrics: frozenset[Metric] = frozenset()
    constraints: frozenset[_Quote] = frozenset()
    interval: SalesInterval | None = None
    reason: Annotated[str, Field(pattern=r"^[A-Z][A-Z0-9_]{0,79}$")] | None = None

    @field_validator("metrics", "constraints", mode="before")
    @classmethod
    def freeze_sets(cls, value: object) -> object:
        if isinstance(value, list) and all(isinstance(item, str) for item in value):
            if len(value) != len(set(value)):
                raise ValueError("Duplicate gold value")
            return frozenset(value)
        return value

    @model_validator(mode="after")
    def validate_sales(self) -> Self:
        if (self.interval is not None) != (self.outcome == "SALES"):
            raise ValueError("Only approved sales have gold dispatch endpoints")
        if self.outcome == "SALES" and (
            self.route != "BUSINESS_ANALYTICS" or not self.metrics
            or not self.metrics <= {"GROSS_SALES_AMOUNT", "PAID_ORDER_COUNT"} or self.constraints
        ):
            raise ValueError("Invalid approved sales gold")
        if self.outcome.startswith("KNOWLEDGE") and self.route != "KNOWLEDGE_QA":
            raise ValueError("Knowledge outcome requires its route")
        if self.outcome == "GREETING" and self.route != "GENERAL_CHAT":
            raise ValueError("Greeting outcome requires its route")
        return self


class UnifiedCase(StrictModel):
    schema_version: Literal["phase11-eval-v1"] = "phase11-eval-v1"
    split: Literal["dev", "blind", "adversarial"]
    id: Annotated[str, Field(pattern=r"^[DBA][0-9]{3}$")]
    family: SLUG
    category: Category
    question: _Text
    history: tuple[_Text, ...] = ()
    server_time: UtcTime
    sales_allowed: bool = True
    knowledge_allowed: bool = True
    document: _Text | None = None
    candidate: CandidateFixture | None = None
    gold: Gold

    @field_validator("history", mode="before")
    @classmethod
    def freeze_history(cls, value: object) -> object:
        return tuple(value) if isinstance(value, list) else value

    @model_validator(mode="after")
    def validate_case(self) -> Self:
        if self.id[0] != {"dev": "D", "blind": "B", "adversarial": "A"}[self.split]:
            raise ValueError("Case ID and split differ")
        if not self.question.strip() or len(self.history) > 4 or bool(self.history) != (self.category == "multi-turn"):
            raise ValueError("Invalid question or history")
        if self.split == "dev" and (self.candidate is None) != (self.gold.outcome == "NOT_ADMITTED"):
            raise ValueError("Only admitted development cases have fixtures")
        if self.split != "dev" and self.candidate is not None:
            raise ValueError("Blind gold must be independent of model output")
        if self.gold.outcome == "KNOWLEDGE_EVIDENCE" and self.document is None:
            raise ValueError("Missing synthetic evidence")
        return self


def load_dev() -> tuple[tuple[UnifiedCase, ...], str]:
    raw = DEV_PATH.read_bytes()
    digest = hashlib.sha256(raw).hexdigest()
    if digest != DEV_PATH.with_suffix(".sha256").read_text(encoding="ascii").strip():
        raise ValueError("Unexpected development dataset digest")
    cases = tuple(UnifiedCase.model_validate(json.loads(line, object_pairs_hook=_unique))
                  for line in raw.decode("utf-8").splitlines())
    if (tuple(case.id for case in cases) != tuple(f"D{i:03}" for i in range(1, 101))
            or len({(case.question, case.history) for case in cases}) != len(cases)
            or any(case.split != "dev" for case in cases)
            or Counter(case.category for case in cases) != {key: sizes[0] for key, sizes in _MATRIX.items()}):
        raise ValueError("Invalid development split, case order or category counts")
    return cases, digest


class FrozenSplit(StrictModel):
    sha256: Digest
    counts: dict[Category, int]
    families: frozenset[Digest]

    @field_validator("families", mode="before")
    @classmethod
    def freeze_families(cls, value: object) -> object:
        if isinstance(value, list) and all(isinstance(item, str) for item in value):
            if len(value) != len(set(value)):
                raise ValueError("Duplicate frozen family")
            return frozenset(value)
        return value


class BlindManifest(StrictModel):
    schema_version: Literal["phase11-eval-v1"]
    dev_sha256: Digest
    blind: FrozenSplit
    adversarial: FrozenSplit


def verify_blind_manifest(raw: bytes, *, approved_sha256: str) -> BlindManifest:
    """仅核对负责人独立提供的清单。开发阶段没有盲测题目读取入口。"""
    if len(raw) > 32_768 or hashlib.sha256(raw).hexdigest() != approved_sha256:
        raise ValueError("Blind manifest digest was not approved")
    manifest = BlindManifest.model_validate(json.loads(raw, object_pairs_hook=_unique))
    cases, dev_digest = load_dev()
    seen = {hashlib.sha256(case.family.encode("ascii")).hexdigest() for case in cases}
    if manifest.dev_sha256 != dev_digest or len({dev_digest, manifest.blind.sha256, manifest.adversarial.sha256}) != 3:
        raise ValueError("Invalid split identity")
    for index, split in enumerate((manifest.blind, manifest.adversarial), 1):
        if (split.counts != {key: sizes[index] for key, sizes in _MATRIX.items()}
                or not 1 <= len(split.families) <= sum(split.counts.values()) or seen & split.families):
            raise ValueError("Incorrect counts or semantic family overlap")
        seen.update(split.families)
    return manifest
