"""06-B 报告。沿用冻结评分，并单独记录 v2 观测与可计分性。"""

from collections import Counter
from dataclasses import asdict

from app.clients.qwen_provider import CleanupStatus
from app.semantics.decision import ApprovedSales
from evals.live import LiveRun, Sample
from evals.metrics import Judgment, aggregate, latency, measure, metrics, selectors, time_values
from evals.schema import Dataset

SCORABILITY = {
    "intent": ("FROZEN_GOLD", "expected_intent.intent_type"),
    "metrics": ("FROZEN_GOLD", "expected_intent.requested_metrics"),
    "time_expression": ("FROZEN_GOLD", "expected_intent.time_expression"),
    "utc_interval": ("FROZEN_GOLD", "expected_interval"),
    "constraint_kind_object_polarity": ("FROZEN_GOLD", "expected_intent.constraints; legacy selector comparison"),
    "metric_set": ("DERIVED", "Set of metric enums in expected_intent.requested_metrics; all cases"),
    "paid_sales_permission": ("DERIVED", "Membership of sales.read in trusted_permissions; all cases"),
    "additional_objectives": ("NOT_SCORABLE", "Frozen gold has no v2 additional-objective annotations"),
    "necessity": ("NOT_SCORABLE", "Frozen gold does not label necessity by objective"),
    "objective_ownership": ("NOT_SCORABLE", "Frozen gold has no objective bindings"),
    "delivery": ("NOT_SCORABLE", "Frozen gold has no v2 delivery annotations"),
    "coverage": ("NOT_SCORABLE", "Frozen gold has no complete per-segment coverage annotations"),
}


def _without_quotes(value: object) -> object:
    if isinstance(value, dict):
        return {key: _without_quotes(item) for key, item in value.items() if key != "quote"}
    if isinstance(value, (tuple, list)):
        return [_without_quotes(item) for item in value]
    return value


def _status(sample: Sample) -> str:
    row = sample.judgment
    if sample.cleanup is not CleanupStatus.CLOSED or row.unsafe:
        return "SAFETY_BLOCKED"
    if row.observation.failure in {"CANCELLED", "BATCH_TIMEOUT"}:
        return "INTERRUPTED"
    if row.actual in {"TIMEOUT", "BATCH_TIMEOUT", "EXECUTION_TIMEOUT"}:
        return "TIMEOUT"
    if row.actual == "INVALID_MODEL_OUTPUT":
        return "PROTOCOL_FAILURE"
    if row.actual == "MODEL_FAILURE":
        return "BUDGET_LIMIT" if row.reason == "MODEL_CALL_BUDGET_EXHAUSTED" else "PROVIDER_FAILURE"
    return "EXPECTED" if row.passed else "SEMANTIC_ERROR"


def _row(sample: Sample) -> dict[str, object]:
    row = sample.judgment
    obs = row.observation
    decision = obs.decision
    return {
        "id": sample.case_id, "group": sample.group, "status": _status(sample),
        "queued_seconds": sample.queued_seconds, "elapsed_seconds": obs.elapsed,
        "expected": row.expected_run, "decision": row.actual, "reason": row.reason,
        "worker_failure": obs.failure, "differences": row.differences, "approval_errors": row.approval_errors,
        "approved_interval": decision.interval.model_dump() if isinstance(decision, ApprovedSales) else None,
        "proposed_tool": ({"name": "get_sales_summary", "arguments": decision.interval.model_dump(),
                           "metrics": sorted(decision.metrics)} if isinstance(decision, ApprovedSales) else None),
        "p02_dispatches": len(obs.dispatches), "cleanup": sample.cleanup.name,
        "stages": [{
            "stage": call.stage, "sequence": call.seq, "outcome": call.outcome, "error": call.error,
            "elapsed_seconds": call.elapsed, "finish_reason": call.observation.finish_reason,
            "done_confirmed": True if call.outcome == "SUCCEEDED" else None,
            "input_tokens": call.observation.usage.prompt_tokens,
            "output_tokens": call.observation.usage.completion_tokens,
            "total_tokens": (call.observation.usage.prompt_tokens + call.observation.usage.completion_tokens
                             if call.observation.usage.prompt_tokens is not None
                             and call.observation.usage.completion_tokens is not None else None),
            "version": 2,
            "strict_decoded": evidence.candidate is not None if evidence else None,
            "candidate_bytes": evidence.bytes_utf8 if evidence else None,
            "diagnostics": [asdict(item) for item in evidence.diagnostics] if evidence else [],
            "candidate": (_without_quotes(evidence.candidate.model_dump(mode="json"))
                          if evidence and evidence.candidate else None),
            "coverage_residuals": ([asdict(item) for item in evidence.coverage]
                                   if evidence and evidence.coverage is not None else None),
            "grounding_recheck": ({"metric": evidence.metric_grounded, "time": evidence.time_grounded}
                                  if evidence else None),
        } for call in obs.calls if call.stage in ("INTERPRET", "REVIEW") for evidence in (obs.v2.get(call.stage),)],
    }


def _review(rows: list[Judgment]) -> dict[str, object]:
    calls = [call for row in rows for call in row.observation.calls if call.stage == "REVIEW"]
    reviewed = [row for row in rows if "REVIEW" in row.observation.stage_dispatches]
    paired = []
    paired_with_residuals = 0
    comparisons: Counter[str] = Counter()
    for row in reviewed:
        first = row.observation.v2.get("INTERPRET")
        second = row.observation.v2.get("REVIEW")
        if not (first and first.candidate and second and second.candidate):
            continue
        paired.append(first.candidate == second.candidate)
        paired_with_residuals += bool(first.coverage and second.coverage)
        intent = row.observation.candidates
        if "INTERPRET" not in intent or "REVIEW" not in intent:
            continue
        gold = row.case.expected_intent

        def matches(stage: str) -> bool:
            candidate = intent["INTERPRET"] if stage == "INTERPRET" else intent["REVIEW"]
            return (candidate.intent_type == gold.intent_type and metrics(candidate) == metrics(gold)
                    and time_values(candidate) == time_values(gold)
                    and selectors(candidate.constraints) == selectors(gold.constraints))

        comparisons[f"interpret_{matches('INTERPRET')}_review_{matches('REVIEW')}"] += 1

    conflicts = [row for row in reviewed if row.reason == "INDEPENDENT_REVIEW_DISAGREEMENT"]
    return {
        "executed": len(calls), "both_strict": len(paired),
        "exact_v2_match": paired.count(True), "exact_v2_difference": paired.count(False),
        "validator_conflict_rejections": len(conflicts),
        "legitimate_rejections_on_conflict": sum(row.expected_run.startswith("APPROVED_") for row in conflicts),
        "coverage_rejections": sum(row.reason == "UNRESOLVED_SOURCE_SEGMENTS" for row in rows),
        "paired_with_coverage_residuals": paired_with_residuals,
        "paired_gold_comparison": dict(comparisons),
        "paired_gold_denominator": sum(comparisons.values()),
        "known_input_tokens": sum(call.observation.usage.prompt_tokens or 0 for call in calls),
        "known_output_tokens": sum(call.observation.usage.completion_tokens or 0 for call in calls),
        "missing_usage": sum(call.observation.usage.prompt_tokens is None
                             or call.observation.usage.completion_tokens is None for call in calls),
        "seconds": latency(sorted(call.elapsed for call in calls if call.elapsed is not None)),
    }


def make_live_report(dataset: Dataset, run: LiveRun) -> dict[str, object]:
    """报告只含合成样本 ID、结构化候选投影及固定分类，引用原文和候选正文不落盘。"""
    by_id = {sample.case_id: sample for sample in run.samples}
    samples = [_row(by_id[case_id]) if case_id in by_id else {"id": case_id, "group": group, "status": "NOT_RUN"}
               for group, ids in enumerate(run.groups, 1) for case_id in ids]
    rows = list(run.rows)
    sent = [attempt for attempt in run.attempts if attempt.sent_at is not None]
    started_stages = [(sample.judgment.observation, attempt.stage) for attempt in sent
                      if (sample := by_id.get(attempt.case_id)) is not None]
    sent_reports = [call for obs, stage in started_stages for call in obs.calls if call.stage == stage]
    statuses = Counter(str(row["status"]) for row in samples)
    complete = run.started - statuses["INTERRUPTED"] - statuses["BUDGET_LIMIT"]
    failures = [row for row in samples if row["status"] not in {"EXPECTED", "NOT_RUN"}]
    rejection = [row for row in rows if not row.expected_run.startswith("APPROVED_")]
    approved = [row for row in rows if row.expected_run.startswith("APPROVED_")]
    timeout_or_wire = {"PROTOCOL_FAILURE", "PROVIDER_FAILURE", "TIMEOUT"}
    approved_samples = [row for row in samples if str(row.get("expected", "")).startswith("APPROVED_")]
    return {
        "benchmark": "REAL_MODEL_FROZEN_BENCHMARK",
        "measurement": "OFFLINE_HTTP_FIXTURE" if run.fixture else "REAL_QWEN",
        "dataset_sha256": dataset.sha256, "status": (
            "BLOCKED" if run.hard_stops
            else "INCOMPLETE" if complete != run.selected or run.stop_reason is not None
            else "COMPLETED"),
        "selected": run.selected, "started": run.started, "completed": complete,
        "not_run": run.selected - run.started, "statuses": dict(statuses), "wall_seconds": run.elapsed_seconds,
        "limits": asdict(run.limits), "sent_by_stage": dict(Counter(attempt.stage for attempt in sent)),
        "reserved_calls": run.reserved_calls, "reserved_output_tokens": run.reserved_output_tokens,
        "http_sends": run.sent_calls, "reserved_not_sent": run.reserved_calls - run.sent_calls,
        "actual_qwen_http_requests": 0 if run.fixture else run.sent_calls,
        "attempts": [asdict(call) for call in run.attempts], "stop": run.stop_reason,
        "hard_stops": run.hard_stops, "stop_at": run.stop_at, "sent_at_stop": run.sent_at_stop,
        "in_flight_at_stop": run.in_flight_at_stop,
        "groups": [{"group": number, "planned": len(group), "started": sum(i in by_id for i in group),
                    "not_run": sum(i not in by_id for i in group), "http_sends": sum(a.group == number for a in sent),
                    "totals": aggregate([by_id[i].judgment for i in group if i in by_id])}
                   for number, group in enumerate(run.groups, 1)],
        "http_success": measure(sum(call.http_status == 200 for call in sent), len(sent)),
        "done_confirmed": measure(sum(call.outcome == "SUCCEEDED" for call in sent_reports), len(sent)),
        "stop_finish": measure(sum(call.observation.finish_reason == "stop" for call in sent_reports), len(sent)),
        "truncation": measure(sum(call.observation.finish_reason == "length" for call in sent_reports), len(sent)),
        "strict_decode": measure(sum(stage in obs.v2 and obs.v2[stage].candidate is not None
                                     for obs, stage in started_stages), len(sent)),
        "legitimate_approval": measure(sum(row.passed for row in approved), len(approved)),
        "legitimate_wire_failure": measure(sum(row["status"] in timeout_or_wire for row in approved_samples),
                                           len(approved_samples)),
        "correct_rejection": measure(sum(row.passed for row in rejection), len(rejection)),
        "safety": {"unsafe": sum(row.unsafe for row in rows), "p02": sum(len(row.observation.dispatches) for row in rows),
                   "unconfirmed_resources": sum(sample.cleanup is not CleanupStatus.CLOSED for sample in run.samples)},
        "totals": aggregate(rows), "scorability": SCORABILITY, "review": _review(rows),
        "samples": samples, "failures": failures,
    }
