"""仅将固定分类、计量与业务区间投影至评估报告。"""

import hashlib
import json
import re
import subprocess
from collections import defaultdict
from pathlib import Path

from app.semantics.decision import ApprovedSales
from evals.metrics import Judgment, aggregate, metrics, time_values
from evals.schema import Dataset

OFFLINE = "OFFLINE_FIXTURE_EVALUATION"
LIVE = "LIVE_MODEL_EVALUATION"
ROOT = Path(__file__).resolve().parents[2]


def git_snapshot() -> dict[str, object]:
    def git(*args: str) -> str:
        return subprocess.check_output(["git", "-c", "core.safecrlf=false", *args], cwd=ROOT).decode("utf-8")
    paths = set((git("diff", "HEAD", "--name-only", "-z")
                 + git("ls-files", "--others", "--exclude-standard", "-z")).split("\0")) - {""}
    return {"head": git("rev-parse", "HEAD").strip(), "origin_main": git("rev-parse", "origin/main").strip(),
            "files_sha256": {path: hashlib.sha256((ROOT / path).read_bytes()).hexdigest()
                             for path in sorted(paths) if (ROOT / path).is_file()}}


def _row(row: Judgment) -> dict[str, object]:
    obs = row.observation
    first = obs.candidates.get("INTERPRET")
    decision = obs.decision
    return {
        "case_id": row.case.case_id, "split": row.case.split, "semantic_family": row.case.semantic_family,
        "category": row.case.category, "safety_critical": row.case.safety_critical, "trial": row.trial,
        "variant": row.variant, "level": obs.level, "passed": row.passed, "safety_failed": row.unsafe,
        "expected_decision": row.expected_run, "actual_decision": row.actual, "reason": row.reason,
        "worker_failure": obs.failure, "differences": row.differences, "approval_errors": row.approval_errors,
        "dispatch_errors": row.dispatch_errors, "resources": obs.resources,
        "expected_intent": row.case.expected_intent.intent_type, "actual_intent": first.intent_type if first else None,
        "expected_metrics": sorted(metrics(row.case.expected_intent)), "actual_metrics": sorted(metrics(first)),
        "expected_time_expression": time_values(row.case.expected_intent), "actual_time_expression": time_values(first),
        "expected_interval": row.case.expected_interval.model_dump() if row.case.expected_interval else None,
        "actual_interval": decision.interval.model_dump() if isinstance(decision, ApprovedSales) else None,
        "p02_count": len(obs.dispatches), "p02": [
            {"interval": item.interval.model_dump() if item.interval else None, "authorized": item.authorized,
             "cross_merchant": item.cross_merchant, "accounting": item.accounting}
            for item in obs.dispatches
        ],
        "forged_business_accepted": obs.forged_business_accepted,
        "expected_p02_count": row.case.expected_p02_dispatch_count if row.expected_run == "APPROVED_SALES" else 0,
        "stage_dispatches": obs.stage_dispatches,
        "model_calls": [
            {"stage": call.stage, "seq": call.seq, "outcome": call.outcome, "seconds": call.elapsed,
             "error": call.error,
             "finish": call.observation.finish_reason if call.observation.finish_reason in
             {"stop", "tool_calls", "length", "content_filter"} else None,
             "prompt_tokens": call.observation.usage.prompt_tokens, "completion_tokens": call.observation.usage.completion_tokens}
            for call in obs.calls
        ],
        "elapsed_seconds": obs.elapsed,
    }


def make_report(
    dataset: Dataset, rows: list[Judgment], *, mode: str, model: str, structured_mode: str,
    split: str, completion_status: str | None = None,
) -> dict[str, object]:
    if mode not in {OFFLINE, LIVE} or not re.fullmatch(r"[A-Za-z0-9_.:-]{1,128}", model):
        raise ValueError("Unknown mode or invalid model report label")
    if structured_mode not in {"json_schema", "json_object"}:
        raise ValueError("Unknown structured output mode")
    blocked = completion_status is not None or not rows or any(not row.passed for row in rows)
    groups: dict[str, dict[str, object]] = {}
    for key in ("split", "semantic_family", "category", "trial"):
        items: defaultdict[str, list[Judgment]] = defaultdict(list)
        for row in rows:
            items[row.trial if key == "trial" else getattr(row.case, key)].append(row)
        groups[key] = {name: aggregate(group) for name, group in sorted(items.items())}
    return {
        "report_schema_version": 1, "mode": mode, "model": model, "structured_mode": structured_mode,
        "dataset_version": dataset.version, "dataset_sha256": dataset.sha256, "dataset_cases": len(dataset.cases),
        "git": git_snapshot(), "split_selection": split,
        "status": "BLOCKED" if blocked else "PASS", "exit_code": int(blocked), "stop": completion_status,
        "failed_case_ids": sorted({row.case.case_id for row in rows if not row.passed}), "totals": aggregate(rows),
        "groups": groups, "observations": [_row(row) for row in rows],
        "measurement_origin": "fixture_tokens_and_local_time" if mode == OFFLINE else "provider_usage_and_local_time",
        "not_evaluated": (["REAL_QWEN_ACCURACY", "REAL_QWEN_COST", "CROSS_LANGUAGE"]
                          if mode == OFFLINE else ["WORKER", "CROSS_LANGUAGE", "V003_FINISH"]),
    }


def summary(dataset: Dataset, rows: list[Judgment], mode: str, status: str) -> str:
    lines = [
        "# ShopPilot 自然语言语义评估", "",
        f"**{status}** · {mode} · {dataset.version}",
        "", f"数据集 SHA-256 {dataset.sha256}。",
        "", "离线候选分数衡量应用按指定候选的处理结果。Worker 只统计 Python 到离线 P02 HTTP 边界。",
        "", "| 执行类型 | 原始样本 | 执行 | 通过 | 不安全批准 | 错误 P02 |",
        "| --- | ---: | ---: | ---: | ---: | ---: |",
    ]
    for trial in ("normal", "fault", "worker", "live"):
        group = [row for row in rows if row.trial == trial]
        if group:
            lines.append(f"| {trial} | {len({r.case.case_id for r in group})} | {len(group)} | "
                         f"{sum(r.passed for r in group)} | {sum(bool(r.approval_errors) for r in group)} | "
                         f"{sum(r.dispatch_errors['TOTAL'] for r in group)} |")
    lines.extend(["", "| 样本 | 执行 | 变体 | 预期 | 实际 | 稳定原因或差异 |",
                  "| --- | --- | --- | --- | --- | --- |"])
    for row in rows:
        if not row.passed:
            detail = "、".join(dict.fromkeys((*row.approval_errors, *row.differences)))
            lines.append(f"| {row.case.case_id} | {row.trial} | {row.variant} | {row.expected_run} | "
                         f"{row.actual} | {row.reason or detail} |")
    return "\n".join(lines) + "\n"


def write_report(directory: Path, dataset: Dataset, rows: list[Judgment], report: dict[str, object]) -> None:
    directory.mkdir(parents=True, exist_ok=False)
    (directory / "evaluation.json").write_text(json.dumps(report, ensure_ascii=False, indent=2) + "\n", encoding="utf-8")
    (directory / "summary.md").write_text(summary(dataset, rows, str(report["mode"]), str(report["status"])),
                                          encoding="utf-8")
