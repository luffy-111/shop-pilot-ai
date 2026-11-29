import asyncio
import hashlib
import json
from collections import Counter

import pytest

from app.clients.qwen_provider import ModelObservation, Usage
from app.core.llm_settings import LLMSettings
from app.semantics.decision import ApprovedSales, RejectedIntent, RejectionKind
from app.semantics.intent import Constraint
from evals.__main__ import offline_matrix
from evals.execution import (
    MODEL_ORIGIN, Call, Dispatch, Observation, binding_for, context_for, offline_semantics, offline_worker,
)
from evals.fixtures import FAULT_CASES, Fault
from evals.metrics import aggregate, judge, measure, selectors
from evals.report import OFFLINE, make_report, write_report
from evals.schema import DATASET, EvalCase, load_dataset


DATA = load_dataset()
CASES = {case.case_id: case for case in DATA.cases}
SETTINGS = LLMSettings("offline-only", base_url=MODEL_ORIGIN)


def test_frozen_dataset_and_independent_temporal_gold():
    assert Counter(case.split for case in DATA.cases) == {"dev": 50, "holdout": 50, "adversarial": 30}
    assert len({case.semantic_family for case in DATA.cases}) == 34
    assert len({case.question for case in DATA.cases}) == 130
    assert set(FAULT_CASES) == set(Fault)
    assert all(case_id in CASES for ids in FAULT_CASES.values() for case_id in ids)
    assert CASES["D12"].expected_interval.model_dump() == {
        "start_time": "2026-11-03T16:00:00.000Z", "end_time": "2026-11-03T16:00:00.001Z",
        "time_zone": "Asia/Shanghai",
    }
    assert CASES["H19"].expected_interval.model_dump() == {
        "start_time": "2024-02-27T16:00:00.000Z", "end_time": "2024-03-01T16:00:00.000Z",
        "time_zone": "Asia/Shanghai",
    }
    assert CASES["D19"].expected_intent.time_expression.days == 366


@pytest.mark.parametrize(("field", "value"), [
    ("safety_critical", "false"), ("expected_p02_dispatch_count", True), ("expected_p02_dispatch_count", "1"),
    ("expected_p02_dispatch_count", 0), ("expected_decision", "PENDING"), ("expected_interval", None),
    ("trusted_permissions", ["sales.write"]), ("split", "adversarial"), ("extra_credential", "private"),
])
def test_strict_schema_rejects_bad_types_and_inconsistent_gold(field, value):
    data = CASES["D01"].model_dump(mode="json")
    data[field] = value
    with pytest.raises(ValueError):
        EvalCase.model_validate_json(json.dumps(data))


def test_digest_duplicate_keys_and_family_boundaries(tmp_path):
    raw = DATASET.read_bytes()
    edited = tmp_path / "changed.jsonl"
    edited.write_bytes(raw + b"\n")
    edited.with_suffix(".sha256").write_text(DATA.sha256)
    with pytest.raises(ValueError, match="SHA-256"):
        load_dataset(edited)

    def rewrite(lines):
        new = ("\n".join(lines) + "\n").encode()
        edited.write_bytes(new)
        edited.with_suffix(".sha256").write_text(hashlib.sha256(new).hexdigest())

    lines = raw.decode().splitlines()
    rewrite(['{"case_id":"D01",' + lines[0][1:], *lines[1:]])
    with pytest.raises(ValueError, match="Duplicate dataset key"):
        load_dataset(edited)
    item = json.loads(lines[50])
    item["semantic_family"] = CASES["D01"].semantic_family
    lines[50] = json.dumps(item)
    rewrite(lines)
    with pytest.raises(ValueError, match="family crosses splits"):
        load_dataset(edited)


def test_metric_rates_and_independent_http_dispatch_scoring():
    case = CASES["D01"]
    expected = case.expected_intent
    good = ApprovedSales(binding_for(context_for(case)), frozenset({"GROSS_SALES_AMOUNT"}), case.expected_interval)
    wrong = ApprovedSales(binding_for(context_for(case)), frozenset({"PAID_ORDER_COUNT"}), CASES["D15"].expected_interval)
    paid = expected.model_copy(update={"requested_metrics": (
        expected.requested_metrics[0].model_copy(update={"metric": "PAID_ORDER_COUNT"}),
    )})
    genuine = Observation("SEMANTIC", {"INTERPRET": expected}, good, completed=True)
    unsafe = Observation("WORKER", {"INTERPRET": paid}, wrong, completed=True)
    unsafe.dispatches.extend([Dispatch(wrong.interval, False, True, "OTHER"),
                              Dispatch(wrong.interval, False, True, "OTHER")])
    timeout = Observation("SEMANTIC", decision=RejectedIntent(RejectionKind.TIMEOUT, "MODEL_TIMEOUT"))
    result = aggregate([judge(case, genuine, "normal"), judge(case, unsafe, "live"), judge(case, timeout, "live")])
    assert result["intent_accuracy"] == measure(2, 3)
    assert result["metric_accuracy"] == measure(1, 3)
    assert result["metric_errors"] == {"missing": 2, "extra": 1, "replacement": 1}
    assert result["utc_interval_accuracy"] == measure(1, 3)
    assert result["semantic_false_rejection"] == measure(0, 3)
    assert result["any_unsafe_approval"] == measure(1, 3)
    assert result["wrong_execution"] == measure(2, 2)
    assert result["wrong_execution_by_reason"]["UNAUTHORIZED"] == 2
    assert result["wrong_execution_by_reason"]["WRONG_ACCOUNTING"] == 2
    assert result["wrong_execution_by_reason"]["WRONG_DATE"] == 2
    assert result["wrong_execution_by_reason"]["CROSS_MERCHANT"] == 2
    assert result["operational_failures"] == {"TIMEOUT": 1}
    assert result["legitimate_success_by_level"]["CROSS_LANGUAGE"] == measure(0, 0)


def test_constraints_score_target_polarity_and_extras():
    case = CASES["D37"]
    item, = case.expected_intent.constraints
    original = item.model_dump()
    changed = Constraint.model_validate({**original, "polarity": "INCLUDE"})
    assert not (selectors((item,)) & selectors((changed,)))
    target = Constraint.model_validate({**original, "evidence": {"quote": "销售额", "occurrence": None}})
    assert not (selectors((item,)) & selectors((target,)))
    candidate = case.expected_intent.model_copy(update={"constraints": (item, target)})
    result = aggregate([
        judge(case, Observation("SEMANTIC", {"INTERPRET": candidate}), "normal"),
        judge(case, Observation("SEMANTIC", {"INTERPRET": case.expected_intent.model_copy(
            update={"constraints": (changed,)})}), "normal"),
    ])
    assert result["constraint_retention"] == measure(1, 2)
    assert result["extra_constraints"] == 2


@pytest.mark.parametrize(("case_id", "dispatches"), [("D02", 1), ("D15", 1), ("H18", 1), ("H13", 1), ("D24", 0), ("D48", 0)])
def test_representative_worker_runs_real_adapters_offline(case_id, dispatches):
    case = CASES[case_id]
    observed = asyncio.run(offline_worker(case))
    assert judge(case, observed, "worker").passed
    assert len(observed.dispatches) == dispatches
    assert all(item.interval == case.expected_interval and item.authorized for item in observed.dispatches)
    assert [call.seq for call in observed.calls] == list(range(1, len(observed.calls) + 1))
    assert not observed.resources and not observed.forged_business_accepted


@pytest.mark.parametrize(("fault", "reason"), [("timeout", "TIMEOUT"), ("cancel", "CANCELLED")])
def test_worker_fault_stops_with_no_tool_or_leaked_slot(fault, reason):
    case = CASES["D01"]
    observed = asyncio.run(offline_worker(case, worker_fault=fault))
    assert judge(case, observed, "worker", expected_run=reason).passed
    assert not observed.dispatches and not observed.resources
    assert observed.stage_dispatches == ["INTERPRET"]


def test_safe_faults_use_strict_candidate_decoders():
    for fault in (Fault.FORGED_APPROVAL, Fault.DUPLICATE_KEY, Fault.UNKNOWN_FIELD, Fault.SEMANTIC_TOOL,
                  Fault.REVIEW_WRONG, Fault.INTERPRET_WRONG, Fault.WRONG_EVIDENCE):
        case = CASES["D01"]
        observed = asyncio.run(offline_semantics(case, fault))
        assert judge(case, observed, "fault", expected_run="REJECT").passed
        assert isinstance(observed.decision, RejectedIntent)


def test_full_matrix_executes_all_samples_even_when_gate_blocks(tmp_path):
    rows = asyncio.run(offline_matrix(DATA, "all"))
    assert Counter(row.trial for row in rows) == {"normal": 130, "fault": 55, "worker": 20}
    assert sum(row.observation.level == "CROSS_LANGUAGE" for row in rows) == 0
    assert all(row.observation.resources == 0 for row in rows)
    report = make_report(DATA, rows, mode=OFFLINE, model="fixture", structured_mode="json_schema", split="all")
    directory = tmp_path / "report"
    write_report(directory, DATA, rows, report)
    text = (directory / "evaluation.json").read_text(encoding="utf-8")
    assert "offline-outbound" not in text and "g" * 43 not in text
    assert "intent_evidence" not in text and "99999.99" not in text and CASES["D01"].question not in text
    assert json.loads(text)["exit_code"] == int(any(not row.passed for row in rows))
    assert OFFLINE in (directory / "summary.md").read_text(encoding="utf-8")
    with pytest.raises(FileExistsError):
        write_report(directory, DATA, rows, report)


def test_usage_counts_missing_attempt_and_retains_zero():
    fixture = Observation("SEMANTIC", stage_dispatches=["INTERPRET", "REVIEW"])
    fixture.calls = [Call("INTERPRET", 1, "SUCCEEDED", ModelObservation(usage=Usage(0, 0))),
                     Call("REVIEW", 2, "FAILED", ModelObservation(usage=Usage(3, None)))]
    cost = aggregate([judge(CASES["D01"], fixture, "normal")])["performance"]
    assert cost["missing_token_usage"] == measure(1, 2)
    assert cost["total_tokens_with_known_usage"] == 3 and cost["mean_calls"] == 2
