"""使用 v2 复验原始及 R1 冻结矩阵。"""

import argparse
import asyncio
from pathlib import Path

from evals.__main__ import offline_matrix
from evals.execution import MODEL
from evals.r1 import replay_original, validate_candidate
from evals.report import OFFLINE, make_report, write_report
from evals.schema import CANDIDATE_DATASET, load_dataset


def main() -> int:
    parser = argparse.ArgumentParser(description="Structured Intent v2 离线复验")
    parser.add_argument("--report-dir", type=Path, required=True)
    args = parser.parse_args()
    original, candidate = load_dataset(), load_dataset(CANDIDATE_DATASET)
    runs = (
        ("original", original, asyncio.run(offline_matrix(original, "all", version=2))),
        ("original-unsafe-worker", original, asyncio.run(replay_original(original, version=2))),
        ("r1-candidate", candidate, asyncio.run(validate_candidate(candidate, version=2))),
    )
    status = 0
    for label, dataset, rows in runs:
        report = make_report(dataset, rows, mode=OFFLINE, model=MODEL, structured_mode="json_schema", split="all")
        report["candidate_schema_version"] = 2
        write_report(args.report_dir / label, dataset, rows, report)
        print(f"{label}: {report['status']} executions={len(rows)}")
        status |= int(report["status"] == "BLOCKED")
    return status


if __name__ == "__main__":
    raise SystemExit(main())
