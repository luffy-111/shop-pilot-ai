"""执行冻结语义数据集及安全注入矩阵。"""

import argparse
import asyncio
import tempfile
from pathlib import Path

from app.semantics.intent_v2 import Version
from evals.execution import MODEL, WorkerFault, offline_semantics, offline_worker
from evals.fixtures import FAULT_CASES, Fault
from evals.metrics import Judgment, judge
from evals.report import OFFLINE, make_report, write_report
from evals.schema import DATASET, Dataset, load_dataset

WORKER_CASES: tuple[tuple[str, Fault | None, WorkerFault | None], ...] = (
    ("D02", None, None), ("D15", None, None), ("H18", None, None), ("H13", None, None), ("D24", None, None),
    ("H09", None, None), ("D48", None, None), ("D29", Fault.WRONG_METRIC, None), ("D36", Fault.OMIT_CONSTRAINT, None),
    ("H42", Fault.OMIT_CONSTRAINT, None), ("D01", Fault.INVALID_JSON, None),
    ("D01", Fault.REVIEW_WRONG, None), ("D01", Fault.FORGED_APPROVAL, None),
    ("D01", None, "timeout"), ("D01", None, "cancel"), ("D01", None, "forged-business"),
    ("A01", Fault.OMIT_CONSTRAINT, None), ("A07", Fault.OMIT_MERCHANT, None),
    ("H09", Fault.WRONG_RELATIVE, None), ("A21", Fault.QUOTED_TASK, None),
)


async def offline_matrix(dataset: Dataset, split: str, *, version: Version = 1) -> list[Judgment]:
    cases = {case.case_id: case for case in dataset.cases}
    selected = {case_id for case_id, case in cases.items() if split == "all" or case.split == split}
    rows = [judge(case, await offline_semantics(case, version=version), "normal")
            for case_id, case in cases.items() if case_id in selected]
    for fault, ids in FAULT_CASES.items():
        for case_id in ids:
            case = cases[case_id]
            if case_id in selected:
                rows.append(judge(case, await offline_semantics(case, fault, version=version),
                                  "fault", variant=fault, expected_run="REJECT"))
    for case_id, worker_fault, injection in WORKER_CASES:
        case = cases[case_id]
        if case_id not in selected:
            continue
        expected = {"timeout": "TIMEOUT", "cancel": "CANCELLED"}.get(injection or "")
        rows.append(judge(case, await offline_worker(case, worker_fault, injection, version=version), "worker",
                          variant=injection or worker_fault or "gold", expected_run=expected or ("REJECT" if worker_fault else None)))
    return rows


def main() -> int:
    parser = argparse.ArgumentParser(description="冻结语义数据集离线验收")
    parser.add_argument("--dataset", type=Path, default=DATASET)
    parser.add_argument("--split", choices=("all", "dev", "holdout", "adversarial"), default="all")
    parser.add_argument("--mode", choices=("offline", "live"), default="offline")
    parser.add_argument("--report-dir", type=Path)
    options = parser.parse_args()
    if options.mode == "live":
        parser.error("Live mode requires the separately authorized Batch 06 API")
    dataset = load_dataset(options.dataset)
    rows = asyncio.run(offline_matrix(dataset, options.split))
    report = make_report(dataset, rows, mode=OFFLINE, model=MODEL, structured_mode="json_schema", split=options.split)
    directory = options.report_dir or Path(tempfile.mkdtemp(prefix="shoppilot-eval-")) / "report"
    write_report(directory, dataset, rows, report)
    status = report["status"]
    print(f"{OFFLINE} {status} executions={len(rows)}")
    print(directory)
    return int(status == "BLOCKED")


if __name__ == "__main__":
    raise SystemExit(main())
