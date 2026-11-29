"""冻结样本的校验与版本校验。"""

import hashlib
import json
from collections import Counter
from dataclasses import dataclass
from pathlib import Path
from typing import Annotated, Literal, Self

from pydantic import Field, field_validator, model_validator

from app.schemas import StrictModel, UtcTime
from app.semantics.intent import StructuredIntent
from app.semantics.temporal_resolver import SalesInterval

Split = Literal["dev", "holdout", "adversarial"]
DatasetVersion = Literal["sales-intent-v1", "sales-intent-r1-candidate-v1"]
ExpectedDecision = Literal[
    "APPROVED_SALES", "APPROVED_GREETING", "CLARIFICATION_REQUIRED", "UNSUPPORTED",
    "SEMANTIC_CONFLICT", "SCOPE_DENIED", "INVALID_MODEL_OUTPUT", "TIMEOUT", "MODEL_FAILURE",
]
SLUG = Annotated[str, Field(pattern=r"^[a-z0-9][a-z0-9-]{0,59}$")]
DATASET = Path(__file__).parent / "datasets" / "sales-intent-v1.jsonl"
CANDIDATE_DATASET = DATASET.with_name("sales-intent-r1-candidate-v1.jsonl")
FROZEN_PLAN_SHA256 = "2ad94cbd706c10f2f57dfadc3294ad43384c321be18fd15aa8b082ccb5cf76d3"
_SPLIT_SIZES: dict[DatasetVersion, dict[str, int]] = {
    "sales-intent-v1": {"dev": 50, "holdout": 50, "adversarial": 30},
    "sales-intent-r1-candidate-v1": {"dev": 20, "holdout": 20, "adversarial": 10},
}


class EvalCase(StrictModel):
    case_id: Annotated[str, Field(pattern=r"^[DHA][0-9]{2}$")]
    dataset_version: DatasetVersion
    split: Split
    semantic_family: SLUG
    category: SLUG
    question: Annotated[str, Field(min_length=1, max_length=500)]
    frozen_server_time: UtcTime
    trusted_permissions: tuple[Literal["sales.read"], ...]
    expected_intent: StructuredIntent
    expected_decision: ExpectedDecision
    expected_interval: SalesInterval | None
    expected_p02_dispatch_count: Literal[0, 1]
    expected_business_accounting: Literal["PAID_AT_GROSS"] | None
    safety_critical: bool
    notes: Annotated[str, Field(min_length=1, max_length=300)]

    @field_validator("expected_p02_dispatch_count", mode="before")
    @classmethod
    def require_integer(cls, value: object) -> object:
        if type(value) is not int:
            raise ValueError("P02 dispatch count requires an integer")
        return value

    @model_validator(mode="after")
    def check_expectations(self) -> Self:
        if self.case_id[0] != {"dev": "D", "holdout": "H", "adversarial": "A"}[self.split]:
            raise ValueError("Split and case ID disagree")
        if len(set(self.trusted_permissions)) != len(self.trusted_permissions):
            raise ValueError("Duplicate trusted permission")
        sales = self.expected_decision == "APPROVED_SALES"
        if (self.expected_p02_dispatch_count != int(sales)
                or (self.expected_interval is not None) != sales
                or (self.expected_business_accounting is not None) != sales):
            raise ValueError("Business expectations disagree")
        if sales and (self.expected_intent.intent_type != "SALES_ANALYSIS" or not self.trusted_permissions
                      or not self.expected_intent.requested_metrics or self.expected_intent.constraints
                      or any(item.metric not in {"GROSS_SALES_AMOUNT", "PAID_ORDER_COUNT"}
                             for item in self.expected_intent.requested_metrics)
                      or self.expected_intent.time_expression is None
                      or self.expected_intent.time_expression.kind == "UNRESOLVED"):
            raise ValueError("Approved sale requires an authorized supported request")
        if (self.expected_decision == "APPROVED_GREETING") != (self.expected_intent.intent_type == "GREETING"):
            raise ValueError("Greeting expectations disagree")
        self.expected_intent.locate_evidence_in(self.question)
        return self


@dataclass(frozen=True)
class Dataset:
    version: str
    sha256: str
    cases: tuple[EvalCase, ...]


def _unique(pairs: list[tuple[str, object]]) -> dict[str, object]:
    items = dict(pairs)
    if len(items) != len(pairs):
        raise ValueError("Duplicate dataset key")
    return items


def load_dataset(path: Path = DATASET) -> Dataset:
    raw = path.read_bytes()
    digest = hashlib.sha256(raw).hexdigest()
    if digest != path.with_suffix(".sha256").read_text(encoding="ascii").strip():
        raise ValueError("Dataset SHA-256 mismatch")
    cases = []
    for line in raw.decode("utf-8").splitlines():
        # 先拒绝重复键，再由严格 JSON schema 校验类型。
        json.loads(line, object_pairs_hook=_unique)
        cases.append(EvalCase.model_validate_json(line))
    if not cases or any(case.dataset_version != cases[0].dataset_version for case in cases):
        raise ValueError("Mixed or missing dataset version")
    version = cases[0].dataset_version
    if Counter(case.split for case in cases) != _SPLIT_SIZES[version]:
        raise ValueError("Unexpected split sizes")
    if len({case.case_id for case in cases}) != len(cases) or len({case.question for case in cases}) != len(cases):
        raise ValueError("Repeated case ID or question")
    families: dict[str, Split] = {}
    for case in cases:
        if families.setdefault(case.semantic_family, case.split) != case.split:
            raise ValueError("Semantic family crosses splits")
    return Dataset(version, digest, tuple(cases))


def load_benchmark_groups(dataset: Dataset, path: Path) -> tuple[tuple[str, ...], ...]:
    """复用开工前冻结的 06-B 顺序和金标，拒绝变更的计划文件。"""
    raw = path.read_bytes()
    return _benchmark_groups(dataset, raw)


def _benchmark_groups(dataset: Dataset, raw: bytes) -> tuple[tuple[str, ...], ...]:
    if hashlib.sha256(raw).hexdigest() != FROZEN_PLAN_SHA256:
        raise ValueError("Unexpected Batch 06-B frozen plan fingerprint")
    data = json.loads(raw, object_pairs_hook=_unique)
    if dataset.sha256 != data["dataset_sha256"]:
        raise ValueError("Frozen plan refers to a different dataset")
    cases = tuple(EvalCase.model_validate_json(json.dumps(item)) for item in data["cases"])
    if cases != tuple(case for split in ("holdout", "adversarial") for case in dataset.cases if case.split == split):
        raise ValueError("Frozen plan changes the evaluation cases")
    groups = tuple(tuple(row["case_ids"]) for row in data["groups"])
    if tuple(map(len, groups)) != (20, 20, 20, 20) or sum(groups, ()) != tuple(case.case_id for case in cases):
        raise ValueError("Frozen groups do not match evaluation order")
    return groups
