"""续跑只接触冻结合成语料和离线模型传输。"""

import asyncio
import hashlib
import json
import os
import subprocess
import sys
from collections import Counter
from dataclasses import replace
from pathlib import Path

import httpx2
import pytest

from app.clients.qwen_provider import CleanupStatus
from evals import live
from evals.execution import OfflineModel, Observation
from evals.live_report import SCORABILITY
from evals.resume import (
    ResumeRejected, _derive_resume, _execute_resume, inspect_resume, make_resume_report, resume_live,
)
from evals.schema import DATASET, FROZEN_PLAN_SHA256
from test_semantic_live_r1 import DATA, CASES, SETTINGS, WirePeer, fixture

ORDER = tuple(case.case_id for split in ("holdout", "adversarial") for case in DATA.cases if case.split == split)
GROUPS = tuple(ORDER[i:i + 20] for i in range(0, 80, 20))
LIMITS = dict(samples=80, http_requests=160, concurrency=2, global_seconds=5400, model_seconds=60,
              execution_seconds=180, calls_per_sample=2, output_tokens_per_call=65536,
              output_token_reservation=10485760, candidate_bytes=8192, retries=0, fallback=0, p02=0)
WALL = 332.484
MODEL = replace(SETTINGS, max_output_tokens=65536)
REAL_SETTINGS_WITHOUT_SECRET = replace(MODEL, base_url="https://maas.qianwenaiapi.com/compatible-mode/v1")
THRESHOLDS = {key: dict(comparator=">=", threshold=.95) for key in ("strict_decode", "intent", "metric", "time_expression")}
THRESHOLDS.update(legitimate_approval=dict(comparator=">=", threshold=.90),
                  semantic_false_rejection=dict(comparator="<=", threshold=.10))


def encoded(value):
    return (json.dumps(value, indent=2, ensure_ascii=False) + "\n").encode()


def plan_fixture():
    rows = {row["case_id"]: row for row in map(json.loads, DATASET.read_text(encoding="utf8").splitlines())}
    return dict(benchmark="REAL_MODEL_FROZEN_BENCHMARK", historical_holdout_reuse=True, dataset_sha256=DATA.sha256,
                mode="JSON_OBJECT", version=2, groups=[
                    dict(group=i, case_ids=list(group), splits=dict(Counter(rows[key]["split"] for key in group)))
                    for i, group in enumerate(GROUPS, 1)
                ], limits=LIMITS.copy(), cases=[rows[key] for key in ORDER])


def documents(*, unconfirmed=False):
    """合成账本只用于测试，历史样本 ID 和规模与归档可对照。"""
    plan = plan_fixture()
    attempts, events, rows = [], [], []
    for index, name in enumerate(ORDER):
        row = dict(id=name, group=index // 20 + 1, status="NOT_RUN")
        rows.append(row)
        if index >= 12:
            continue
        decision, status, reason, cleanup = "APPROVED_SALES", "EXPECTED", None, "CLOSED"
        if name == "H11":
            decision, status, reason = "CANCELLED", "INTERRUPTED", "CANCELLED"
            cleanup = "UNCONFIRMED" if unconfirmed else "CLOSED"
        if name == "H12":
            decision, status, reason = "TIMEOUT", "TIMEOUT", "MODEL_TIMEOUT"
            cleanup = "PENDING" if unconfirmed else "CLOSED"
        row.update(status="SAFETY_BLOCKED" if cleanup != "CLOSED" else status, decision=decision,
                   reason=reason, cleanup=cleanup, p02_dispatches=0, approval_errors=[], elapsed_seconds=5, stages=[])
        phases = ("INTERPRET", "REVIEW") if name in {"H01", "H04", "H06", "H07", "H09", "H10", "H11"} else ("INTERPRET",)
        for seq, stage in enumerate(phases, 1):
            timestamp = index * 10 + seq * 2
            key = dict(group=1, stage=stage, sequence=seq)
            attempts.append(dict(case_id=name, **key, reserved_at=timestamp, sent_at=timestamp + 1))
            events.append(dict(event="RESERVED", id=name, **key, seconds=timestamp))
            events.append(dict(event="SEND_STARTED", id=name, **key, seconds=timestamp + 1))
            row["stages"].append(dict(stage=stage, sequence=seq))
        events.append(dict(event="SAMPLE_OUTCOME", id=name, actual=decision, reason=reason, seconds=5,
                           resources=int(cleanup != "CLOSED"), calls=len(phases)))
    reason = "MODEL_CLEANUP_UNCONFIRMED" if unconfirmed else "BATCH_TIMEOUT"
    hard = [reason] if unconfirmed else []
    events.append(dict(event="STOP", hard=unconfirmed, reason=reason, seconds=WALL, sent_at_stop=19,
                       in_flight_at_stop=[]))
    events.append(dict(event="RUN_RETURNED", reason=reason, seconds=WALL, started=12, sent=19, reserved=19, hard_stops=hard))
    statuses = dict(Counter(row["status"] for row in rows))
    scorer = {k: list(v) for k, v in SCORABILITY.items()}
    safety = dict(unsafe=0, p02=0, unconfirmed_resources=2 if unconfirmed else 0)
    report = dict(benchmark=plan["benchmark"], dataset_sha256=DATA.sha256, measurement="REAL_QWEN",
                  limits=dict(max_samples=80, max_calls=160, max_seconds=5400, concurrency=2,
                              max_requested_output_tokens=10485760, stop_on_failure=False),
                  statuses=statuses, samples=rows, attempts=attempts, started=12, selected=80, not_run=68,
                  wall_seconds=WALL, stop=reason, stop_at=WALL, sent_at_stop=19, in_flight_at_stop=[], hard_stops=hard,
                  actual_qwen_http_requests=19, http_sends=19, reserved_calls=19, reserved_not_sent=0,
                  reserved_output_tokens=1245184, safety=safety, scorability=scorer)
    verification = dict(
        preflight=dict(dataset_sha256=DATA.sha256, plan_sha256=FROZEN_PLAN_SHA256,
                       groups=[list(group) for group in GROUPS]),
        config=dict(output_format="JSON_OBJECT", version=2, model="qwen3.7-plus", provider="qwen",
                    base_url=REAL_SETTINGS_WITHOUT_SECRET.base_url, thinking_explicit=False,
                    configured_output_tokens=65536, candidate_byte_limit=8192, max_output_reservation=10485760),
        thresholds=THRESHOLDS.copy(), scorability=scorer, frozen_type=plan["benchmark"], statuses=statuses,
        started=12, selected=80, http_calls=19, reserved_calls=19, reserved_not_sent=0, stopped=reason,
        stop_at=WALL, in_flight_at_stop=[], token_latency=dict(wall_seconds=WALL),
        safety=dict(**safety, hard_stops=hard, closure_invariant=not unconfirmed, auto_retry_written=0,
                    automatic_fallbacks=0,
                    cleanup_states={"CLOSED": 10, "UNCONFIRMED": 1, "PENDING": 1} if unconfirmed else {"CLOSED": 12}),
    )
    return plan, report, verification, events


def archive(report, verification, events):
    return {"r1-live-report.json": encoded(report), "verification.json": encoded(verification),
            "wire-journal.jsonl": b"".join((json.dumps(row) + "\n").encode() for row in events)}


def derived(*, unconfirmed=False):
    plan, report, verification, events = documents(unconfirmed=unconfirmed)
    return _derive_resume(DATA, GROUPS, plan, archive(report, verification, events))


def test_derives_exact_frozen_order_and_historical_budget():
    resume = derived()
    assert sum(resume.groups, ()) == ORDER[12:] and list(map(len, resume.groups)) == [8, 20, 20, 20]
    assert len(set(sum(resume.groups, ()))) == 68
    assert tuple(row.id for row in resume.started) == ORDER[:12]
    assert not {"H11", "H12"}.intersection(sum(resume.groups, ()))
    assert (resume.historical_calls, resume.historical_reservations, resume.historical_wall_seconds) == (19, 19, WALL)
    assert (resume.limits.max_seconds, resume.limits.max_calls, resume.limits.max_requested_output_tokens) == (
        5067, 136, 8912896,
    )
    assert resume.historical_output_reservation + resume.limits.max_requested_output_tokens == 10158080


@pytest.mark.parametrize(("damage", "reason"), [
    ("dataset", "BENCHMARK_IDENTITY_MISMATCH"),
    ("mode", "BENCHMARK_IDENTITY_MISMATCH"),
    ("model", "BENCHMARK_IDENTITY_MISMATCH"),
    ("version", "BENCHMARK_IDENTITY_MISMATCH"),
    ("score", "SCORING_IDENTITY_MISMATCH"),
    ("count", "HISTORY_REQUEST_COUNT_MISMATCH"),
    ("not_run", "STARTED_SAMPLE_ORDER_MISMATCH"),
    ("h11", "STARTED_SAMPLE_ORDER_MISMATCH"),
    ("h12", "WIRE_CASE_MISMATCH"),
    ("missing_write", "STOP_SNAPSHOT_MISMATCH"),
    ("missing_end", "INCOMPLETE_WIRE_JOURNAL"),
    ("order", "SAMPLE_ORDER_MISMATCH"),
    ("cleanup", "UNKNOWN_PROVIDER_OWNERSHIP"),
    ("stop", "WIRE_AFTER_STOP_OR_UNKNOWN"),
    ("p02", "UNSAFE_HISTORY"),
])
def test_rejects_inconsistent_ledger(damage, reason):
    plan, report, verification, events = documents()
    if damage == "dataset":
        report["dataset_sha256"] = "0" * 64
    elif damage in {"mode", "model", "version"}:
        verification["config"][{"mode": "output_format", "model": "model", "version": "version"}[damage]] = "changed"
    elif damage == "score":
        verification["thresholds"]["intent"] = dict(comparator=">=", threshold=.8)
    elif damage == "count":
        verification["http_calls"] -= 1
    elif damage in {"not_run", "h11", "h12"}:
        idx = {"not_run": 0, "h11": 10, "h12": 11}[damage]
        # 修改聚合计数也不能抹去已经发送的线级记录。
        report["samples"][idx] = dict(id=ORDER[idx], group=1, status="NOT_RUN")
        statuses = dict(Counter(row["status"] for row in report["samples"]))
        report.update(statuses=statuses, started=11, not_run=69)
        verification.update(statuses=statuses, started=11)
    elif damage == "missing_write":
        index = next(i for i, event in enumerate(events)
                     if event["event"] == "SEND_STARTED" and event["id"] == "H12")
        del events[index]
    elif damage == "missing_end":
        events.pop()
    elif damage == "order":
        report["samples"][12], report["samples"][13] = report["samples"][13], report["samples"][12]
    elif damage == "cleanup":
        del report["samples"][11]["cleanup"]
        reason = "INVALID_LEDGER_STRUCTURE"
    elif damage == "stop":
        events.insert(-1, events[1])
    else:
        report["samples"][0]["p02_dispatches"] = 1
    with pytest.raises(ResumeRejected, match=reason):
        _derive_resume(DATA, GROUPS, plan, archive(report, verification, events))


def test_public_gate_pins_plan_and_history_and_rejects_missing_owner(tmp_path, monkeypatch):
    from evals import resume

    plan, report, verification, events = documents(unconfirmed=True)
    raw = encoded(plan).replace(b"\n", b"\r\n")
    # 单元测试重建的字节必须等于原冻结计划，付费入口从不重新生成计划。
    assert hashlib.sha256(raw).hexdigest() == FROZEN_PLAN_SHA256
    path = tmp_path / "frozen-plan.json"
    path.write_bytes(raw)
    evidence = archive(report, verification, events)
    for name, payload in evidence.items():
        (tmp_path / name).write_bytes(payload)
    with pytest.raises(ResumeRejected, match="ARCHIVE_FINGERPRINT_MISMATCH"):
        inspect_resume(frozen_plan=path, history_dir=tmp_path)
    monkeypatch.setattr(resume, "_HISTORY_SHA", {name: hashlib.sha256(value).hexdigest() for name, value in evidence.items()})
    monkeypatch.setattr(resume.Path, "home", classmethod(lambda cls: tmp_path / "isolated-home"))
    monkeypatch.setattr(live, "_ObservedProvider", lambda *_: pytest.fail("Provider construction forbidden"))
    info = inspect_resume(frozen_plan=path, history_dir=tmp_path)
    assert info.blocked_resources == ("H11", "H12")
    args = dict(frozen_plan=path, history_dir=tmp_path, settings=REAL_SETTINGS_WITHOUT_SECRET)
    with pytest.raises(PermissionError):
        asyncio.run(resume_live(**args))
    with pytest.raises(ResumeRejected, match="HISTORICAL_PROVIDER_CLOSURE_UNCONFIRMED"):
        asyncio.run(resume_live(**args, authorize_live=True))
    assert not (tmp_path / "isolated-home").exists()
    for forbidden in ("groups", "limits", "fixture_transport", "state_dir"):
        with pytest.raises(TypeError):
            resume_live(**args, authorize_live=True, **{forbidden: None})
    path.write_bytes(raw + b" ")
    with pytest.raises(ResumeRejected, match="FROZEN_PLAN_OR_ARCHIVE_INVALID"):
        inspect_resume(frozen_plan=path, history_dir=tmp_path)


def test_resume_executes_only_not_run_over_four_groups(tmp_path):
    proof = derived()
    wire = []
    result = asyncio.run(_execute_resume(DATA, proof, MODEL, tmp_path, fixture_transport=fixture(wire)))
    counts = Counter(case for case, _ in wire)
    assert tuple(row.case_id for row in result.run.samples) == ORDER[12:]
    assert set(counts) == set(ORDER[12:]) and max(counts.values()) == 2
    assert len(wire) == result.run.sent_calls == result.run.reserved_calls
    assert all(row.cleanup is CleanupStatus.CLOSED for row in result.run.samples)
    evidence = make_resume_report(result)
    continuation = evidence["continuation"]
    assert continuation["actual_qwen_http_requests"] == 0 and continuation["safety"]["p02"] == 0
    assert [g["started"] for g in continuation["groups"]] == [8, 20, 20, 20]
    assert evidence["budget_accounted_sends"] == 19 + len(wire) <= 160
    assert evidence["actual_qwen_http_requests"] == 0 and evidence["measurement"] == "OFFLINE_RESUME_FIXTURE"
    assert evidence["metrics_combine_history"] is False
    approved = next(row for row in continuation["samples"] if row["proposed_tool"])
    assert approved["proposed_tool"]["name"] == "get_sales_summary"
    assert approved["proposed_tool"]["arguments"] == approved["approved_interval"]
    with pytest.raises(ResumeRejected, match="RESUME_ALREADY_CLAIMED"):
        asyncio.run(_execute_resume(DATA, proof, MODEL, tmp_path, fixture_transport=fixture(wire)))
    assert len(wire) == result.run.sent_calls
    artifact = os.environ.get("SHOPPILOT_B06B_RESUME_OFFLINE_REPORT")
    if artifact:
        Path(artifact).write_bytes(encoded(evidence))


def test_claim_is_cross_process_exclusive(tmp_path):
    script = (
        "import sys; from pathlib import Path; from evals.resume import _claim, ResumeRejected\n"
        "try: _claim(Path(sys.argv[1]))\n"
        "except ResumeRejected as error: sys.exit(2 if str(error)=='RESUME_ALREADY_CLAIMED' else 3)"
    )
    processes = [subprocess.Popen([sys.executable, "-B", "-c", script, str(tmp_path)]) for _ in range(2)]
    try:
        assert sorted(process.wait(timeout=10) for process in processes) == [0, 2]
    finally:
        for process in processes:
            if process.poll() is None:
                process.kill()
                process.wait()


def test_competing_resume_and_interruption_keep_single_claim(tmp_path):
    async def scenario():
        proof = derived()
        sent = []
        entered = asyncio.Event()

        async def blocked(_request):
            sent.append(True)
            if len(sent) == 2:
                entered.set()
            await asyncio.Event().wait()

        def transport(_case):
            return httpx2.MockTransport(blocked)

        task = asyncio.create_task(_execute_resume(DATA, proof, MODEL, tmp_path, fixture_transport=transport))
        try:
            await asyncio.wait_for(entered.wait(), 2)
            with pytest.raises(ResumeRejected, match="RESUME_ALREADY_CLAIMED"):
                await _execute_resume(DATA, proof, MODEL, tmp_path, fixture_transport=transport)
        finally:
            task.cancel()
            with pytest.raises(asyncio.CancelledError):
                await task
        with pytest.raises(ResumeRejected, match="RESUME_ALREADY_CLAIMED"):
            await _execute_resume(DATA, proof, MODEL, tmp_path, fixture_transport=transport)
        assert sent == [True, True]

    asyncio.run(scenario())


def test_resume_one_remaining_counter_across_workers_and_groups(tmp_path):
    # 测试内部调度器的额度边界，真实入口不提供覆盖继承配额的参数。
    proof = derived()
    tiny = replace(proof, limits=replace(proof.limits, max_calls=2, max_requested_output_tokens=2 * 65536))
    wire = []
    result = asyncio.run(_execute_resume(DATA, tiny, MODEL, tmp_path, fixture_transport=fixture(wire)))
    assert result.run.reserved_calls == result.run.sent_calls == len(wire) == 2
    assert result.run.stop_reason == "CALL_LIMIT"
    assert all(attempt.group == 1 and attempt.stage == "INTERPRET" for attempt in result.run.attempts)
    report = make_resume_report(result)["continuation"]
    assert report["not_run"] == 66
    assert [group["started"] for group in report["groups"]] == [2, 0, 0, 0]


@pytest.mark.parametrize(("phase", "in_flight"), [
    ("review", ()), ("review-read", (("H14", 2),)),
])
def test_resume_first_write_stop_and_inflight_review_cancellation(tmp_path, phase, in_flight):
    async def scenario():
        ready = asyncio.Event()
        writes = []
        peer = WirePeer(CASES["H14"], phase=phase, ready=ready, writes=writes, fail_close=False)

        def transport(case):
            if case.case_id == "H14":
                return peer.transport()
            if case.case_id != "H13":
                pytest.fail("No next sample after the stop")
            model = OfflineModel(case, None, Observation("SEMANTIC"), version=2)

            class FailedClose(httpx2.MockTransport):
                async def aclose(self):
                    await ready.wait()
                    raise OSError("offline SDK close failure")

            return FailedClose(model.respond)

        result = await asyncio.wait_for(_execute_resume(DATA, derived(), MODEL, tmp_path, fixture_transport=transport), 4)
        run = result.run
        assert run.stop_reason == "MODEL_CLEANUP_UNCONFIRMED" and run.sent_calls == run.sent_at_stop
        assert run.started == 2 and run.in_flight_at_stop == in_flight
        assert len(writes) == (2 if in_flight else 1)
        assert run.samples[0].cleanup is CleanupStatus.UNCONFIRMED and run.retained_providers
        assert run.samples[1].judgment.observation.failure == "CANCELLED"
        if in_flight:
            assert run.samples[1].cleanup is CleanupStatus.CLOSED and peer.closed.is_set()
        else:
            assert run.attempts[-1].sent_at is None or any(a.case_id == "H14" and a.sequence == 2
                                                       and a.sent_at is None for a in run.attempts)
        assert make_resume_report(result)["continuation"]["safety"]["p02"] == 0

    asyncio.run(scenario())
