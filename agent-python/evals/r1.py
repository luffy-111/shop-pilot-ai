"""复放原始不安全批准及另行冻结的候选验证集。"""

import argparse
import asyncio
from pathlib import Path

from app.semantics.intent_v2 import Version
from evals.execution import MODEL, offline_semantics, offline_worker
from evals.fixtures import Fault
from evals.metrics import Judgment, judge
from evals.report import OFFLINE, make_report, write_report
from evals.schema import CANDIDATE_DATASET, Dataset, load_dataset

ORIGINAL_UNSAFE: dict[Fault, tuple[str, ...]] = {
    Fault.OMIT_CONSTRAINT: ("H43", "A01", "A02", "A03", "A04", "A05", "A06", "A09", "A12", "A17"),
    Fault.OMIT_MERCHANT: ("A07",),
    Fault.WRONG_RELATIVE: ("H09",),
    Fault.QUOTED_TASK: ("A21", "A22"),
}

CANDIDATE_FAULTS: dict[Fault, tuple[str, ...]] = {
    Fault.OMIT_CONSTRAINT: ("H01", "H02", "H03", "H05", "H06", "H07", "H09", "H11", "H13", "H15", "H19", "A05"),
    Fault.OMIT_MERCHANT: ("H04", "H16"),
    Fault.WRONG_RELATIVE: ("D04", "D07", "D16"),
    Fault.WRONG_METRIC: ("D15", "H17"),
    Fault.QUOTED_TASK: ("A01", "A02", "A03", "A04", "A06", "A07", "A08"),
    Fault.REVIEW_WRONG: ("D02",),
    Fault.INTERPRET_WRONG: ("D02",),
    Fault.WRONG_DAYS: ("D09",),
    Fault.WRONG_ENDPOINT: ("D11",),
    Fault.WRONG_EVIDENCE: ("D18",),
}


async def replay_original(dataset: Dataset, *, version: Version = 1) -> list[Judgment]:
    cases = {case.case_id: case for case in dataset.cases}
    return [
        judge(cases[case_id], await offline_worker(cases[case_id], fault, version=version),
              "worker", variant=fault, expected_run="REJECT")
        for fault, ids in ORIGINAL_UNSAFE.items() for case_id in ids
    ]


async def validate_candidate(dataset: Dataset, *, version: Version = 1) -> list[Judgment]:
    cases = {case.case_id: case for case in dataset.cases}
    rows = [judge(case, await offline_semantics(case, version=version), "normal") for case in dataset.cases]
    for fault, ids in CANDIDATE_FAULTS.items():
        for case_id in ids:
            case = cases[case_id]
            rows.append(judge(case, await offline_semantics(case, fault, version=version),
                              "fault", variant=fault, expected_run="REJECT"))
            rows.append(judge(case, await offline_worker(case, fault, version=version),
                              "worker", variant=fault, expected_run="REJECT"))
    for case_id in ("D01", "D04", "D11", "D15", "D17", "D19"):
        case = cases[case_id]
        rows.append(judge(case, await offline_worker(case, version=version), "worker"))
    return rows


def main() -> int:
    parser = argparse.ArgumentParser(description="语义安全集中修复复验")
    parser.add_argument("--report-dir", type=Path, required=True)
    args = parser.parse_args()
    original, candidate = load_dataset(), load_dataset(CANDIDATE_DATASET)
    if {case.semantic_family for case in original.cases} & {case.semantic_family for case in candidate.cases}:
        raise ValueError("Candidate validation shares an original family")
    if {case.question for case in original.cases} & {case.question for case in candidate.cases}:
        raise ValueError("Candidate validation shares an original question")
    datasets = (
        ("original-unsafe-worker", original, asyncio.run(replay_original(original))),
        ("candidate-validation", candidate, asyncio.run(validate_candidate(candidate))),
    )
    status = 0
    for label, dataset, rows in datasets:
        report = make_report(dataset, rows, mode=OFFLINE, model=MODEL, structured_mode="json_schema", split="all")
        report["evidence_role"] = ("historical_regression" if dataset is original else "same_author_candidate_validation")
        write_report(args.report_dir / label, dataset, rows, report)
        print(f"{label}: {report['status']} executions={len(rows)}")
        status |= int(report["status"] == "BLOCKED")
    return status


if __name__ == "__main__":
    raise SystemExit(main())
