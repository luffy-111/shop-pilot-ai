"""使用离线 SDK 传输验收独立续跑入口、账本和资源所有权。"""

import asyncio
import hashlib
import json
import os
import subprocess
import sys
from dataclasses import replace
from pathlib import Path

import httpx2
import pytest

from app.clients.qwen_provider import CleanupStatus
from evals import continuation, live, resume
from evals.continuation import LocalIsolation, _execute_continuation, _identity, continue_live, inspect_historical_resources
from evals.execution import Observation, OfflineModel
from evals.resume import ResumeRejected
from evals.schema import FROZEN_PLAN_SHA256
from test_semantic_live_r1 import CASES, DATA, WirePeer, fixture
from test_semantic_live_resume import GROUPS, MODEL, ORDER, REAL_SETTINGS_WITHOUT_SECRET, archive, documents, encoded

ISOLATION = LocalIsolation(22852, 0, 0, 0)
TEST_HEAD = "1" * 40


def evidence():
    plan, report, verification, events = documents(unconfirmed=True)
    verification["preflight"]["git"] = {"head": "0" * 40, "manifest_sha256": "f" * 64}
    verification["token_latency"]["known_provider_usage"] = 77393
    return plan, archive(report, verification, events)


def prepare():
    original, archived = evidence()
    plan = resume._derive_resume(DATA, GROUPS, original, archived)
    return plan, archived, _identity(DATA, archived, TEST_HEAD, ISOLATION)


@pytest.fixture
def files(tmp_path, monkeypatch):
    original, archived = evidence()
    frozen = tmp_path / "frozen-plan.json"
    frozen.write_bytes(encoded(original).replace(b"\n", b"\r\n"))
    history = tmp_path / "archive"
    history.mkdir()
    for name, content in archived.items():
        (history / name).write_bytes(content)
    (history / "live.started").write_bytes(b"Single authorized execution pid=22852\r\n")
    monkeypatch.setattr(resume, "_HISTORY_SHA", {n: hashlib.sha256(b).hexdigest() for n, b in archived.items()})
    monkeypatch.setattr(continuation, "_WINDOWS", True)
    return frozen, history


def test_distinct_run_and_immutable_history(tmp_path, files):
    frozen, history = files
    dataset, plan, archived = resume._read_verified_archive(frozen, history)
    before = {path: path.read_bytes() for path in [frozen, *history.iterdir()]}
    first = _identity(dataset, archived, TEST_HEAD, ISOLATION)
    second = _identity(dataset, archived, TEST_HEAD, ISOLATION)
    assert first.run_id != second.run_id and first.parent_run_id == second.parent_run_id
    state = tmp_path / "state"
    wire = []
    result = asyncio.run(_execute_continuation(dataset, plan, archived, first, state, MODEL,
                                               fixture_transport=fixture(wire)))
    assert result.run.selected == result.run.started == 68
    assert tuple(sample.case_id for sample in result.run.samples) == ORDER[12:]
    assert len(wire) == result.run.sent_calls == 86
    assert len({(attempt.case_id, attempt.stage) for attempt in result.run.attempts}) == len(wire)
    data = json.loads(result.report_path.read_bytes())
    assert data["measurement"] == "OFFLINE_CONTINUATION_FIXTURE" and not data["metrics_combine_versions"]
    assert data["identity"]["frozen_plan_sha256"] == FROZEN_PLAN_SHA256
    assert data["identity"]["dataset_sha256"] == DATA.sha256 and data["identity"]["code_head"] == TEST_HEAD
    assert data["identity"]["historical_ledger_sha256"] == hashlib.sha256(archived["wire-journal.jsonl"]).hexdigest()
    assert data["history"]["http_first_writes"] == 19 and data["history"]["wall_seconds"] == 332.484
    assert data["history"]["token_latency"]["known_provider_usage"] == 77393
    assert [(row["id"], row["cleanup"]) for row in data["history"]["samples"][-2:]] == [
        ("H11", "UNCONFIRMED"), ("H12", "PENDING"),
    ]
    assert data["coverage"] == {"historical_started": 12, "continuation_started": 68, "frozen_total": 80}
    current = data["continuation"]
    assert [g["started"] for g in current["groups"]] == [8, 20, 20, 20]
    assert current["totals"]["runs"] == 68 and current["actual_qwen_http_requests"] == 0
    assert current["totals"]["intent_accuracy"]["rate"] == 1
    assert "semantic_false_rejection" in current["totals"] and "performance" in current["totals"]
    assert current["safety"] == {"unsafe": 0, "p02": 0, "unconfirmed_resources": 0}
    assert data["cumulative_budget"]["http_first_writes"] == 105
    assert json.loads((state / f"{FROZEN_PLAN_SHA256}.claim").read_bytes()) == data["identity"]
    with pytest.raises(ResumeRejected, match="RESUME_ALREADY_CLAIMED"):
        asyncio.run(_execute_continuation(dataset, plan, archived, second, state, MODEL,
                                          fixture_transport=fixture(wire)))
    assert not (state / second.run_id).exists() and len(wire) == 86
    assert all(path.read_bytes() == value for path, value in before.items())
    if destination := os.environ.get("SHOPPILOT_B06B_CONTINUATION_OFFLINE_REPORT"):
        Path(destination).write_bytes(result.report_path.read_bytes())


@pytest.mark.parametrize(("damage", "error"), [
    ("plan", "FROZEN_PLAN_OR_ARCHIVE_INVALID"),
    ("wire-journal.jsonl", "ARCHIVE_FINGERPRINT_MISMATCH"),
    ("r1-live-report.json", "ARCHIVE_FINGERPRINT_MISMATCH"),
    ("verification.json", "ARCHIVE_FINGERPRINT_MISMATCH"),
    ("live.started", "HISTORICAL_PROCESS_IDENTITY_MISMATCH"),
])
def test_tampered_evidence_never_constructs_provider(files, tmp_path, monkeypatch, damage, error):
    frozen, history = files
    path = frozen if damage == "plan" else history / damage
    path.write_bytes(path.read_bytes() + b" ")
    state = tmp_path / "home"
    monkeypatch.setattr(continuation.Path, "home", classmethod(lambda cls: state))
    monkeypatch.setattr(live, "_ObservedProvider", lambda *_: pytest.fail("provider must not be created"))
    with pytest.raises(ResumeRejected, match=error):
        asyncio.run(continue_live(frozen_plan=frozen, history_dir=history, settings=REAL_SETTINGS_WITHOUT_SECRET,
                                  authorize_live=True))
    assert not state.exists()


@pytest.mark.parametrize(("counts", "error"), [
    ({"linked_processes": 0, "linked_tcp": 0, "opaque_python": 0}, None),
    ({"linked_processes": 1, "linked_tcp": 0, "opaque_python": 0}, "HISTORICAL_LOCAL_ACTIVITY_NOT_EXCLUDED"),
    ({"linked_processes": 0, "linked_tcp": 1, "opaque_python": 0}, "HISTORICAL_LOCAL_ACTIVITY_NOT_EXCLUDED"),
    ({"linked_processes": 0, "linked_tcp": 0, "opaque_python": 1}, "HISTORICAL_LOCAL_ACTIVITY_NOT_EXCLUDED"),
    ({"linked_processes": 0}, "LOCAL_ISOLATION_UNAVAILABLE"),
    (None, "LOCAL_ISOLATION_UNAVAILABLE"),
])
def test_local_isolation_fails_closed(files, monkeypatch, counts, error):
    _, history = files

    def query(args, **kwargs):
        assert "22852" in args[-1] and kwargs["timeout"] == 30
        if counts is None:
            raise subprocess.CalledProcessError(1, args)
        return subprocess.CompletedProcess(args, 0, stdout=encoded(counts))

    monkeypatch.setattr(continuation.subprocess, "run", query)
    if error:
        with pytest.raises(ResumeRejected, match=error):
            inspect_historical_resources(history)
    else:
        assert inspect_historical_resources(history) == ISOLATION


def test_public_entry_requires_authorization_clean_head_and_verified_history(files, tmp_path, monkeypatch):
    frozen, history = files
    args = dict(frozen_plan=frozen, history_dir=history, settings=REAL_SETTINGS_WITHOUT_SECRET)
    state = tmp_path / "home"
    monkeypatch.setattr(continuation.Path, "home", classmethod(lambda cls: state))
    monkeypatch.setattr(continuation, "inspect_historical_resources", lambda _: ISOLATION)
    monkeypatch.setattr(live, "_ObservedProvider", lambda *_: pytest.fail("provider must not be created"))
    with pytest.raises(PermissionError):
        asyncio.run(continue_live(**args))
    for key in ("run_id", "groups", "limits", "fixture_transport", "state_dir"):
        with pytest.raises(TypeError):
            continue_live(**args, authorize_live=True, **{key: None})

    def query(command, **kwargs):
        result = TEST_HEAD.encode() if command[-1] == "HEAD" else b" M app/example.py\n"
        return subprocess.CompletedProcess(command, 0, stdout=result)

    monkeypatch.setattr(continuation.subprocess, "run", query)
    with pytest.raises(ResumeRejected, match="CONTINUATION_REQUIRES_CLEAN_HEAD"):
        asyncio.run(continue_live(**args, authorize_live=True))
    with pytest.raises(ResumeRejected, match="HISTORICAL_PROVIDER_CLOSURE_UNCONFIRMED"):
        asyncio.run(resume.resume_live(**args, authorize_live=True))
    assert not state.exists()


def test_continuation_claim_is_shared_across_processes(tmp_path):
    script = """
import asyncio, sys
from pathlib import Path
from evals.continuation import _execute_continuation
from evals.resume import ResumeRejected
sys.path.insert(0, "tests")
from test_semantic_live_continuation import DATA, MODEL, fixture, prepare
plan, archived, identity = prepare()
wire = []
try:
    result = asyncio.run(_execute_continuation(DATA, plan, archived, identity, Path(sys.argv[1]), MODEL,
                                               fixture_transport=fixture(wire)))
except ResumeRejected as error:
    sys.exit(2 if str(error) == "RESUME_ALREADY_CLAIMED" and not wire else 3)
assert result.run.sent_calls == len(wire) == 86
"""
    procs = [subprocess.Popen([sys.executable, "-B", "-c", script, str(tmp_path)]) for _ in range(2)]
    try:
        assert sorted(proc.wait(timeout=12) for proc in procs) == [0, 2]
    finally:
        for proc in procs:
            if proc.poll() is None:
                proc.kill()
                proc.wait()
    assert len(list(tmp_path.glob("*/report.json"))) == 1


def test_four_groups_inherit_one_budget(tmp_path):
    plan, archived, identity = prepare()
    assert (plan.limits.max_seconds, plan.limits.max_calls, plan.limits.max_requested_output_tokens) == (5067, 136, 8912896)
    capped = replace(plan, limits=replace(plan.limits, max_calls=2, max_requested_output_tokens=131072))
    wire = []
    result = asyncio.run(_execute_continuation(DATA, capped, archived, identity, tmp_path, MODEL,
                                               fixture_transport=fixture(wire)))
    assert result.run.reserved_output_tokens == 131072 and result.run.sent_calls == len(wire) == 2
    assert result.run.stop_reason == "CALL_LIMIT"
    report = json.loads(result.report_path.read_bytes())["continuation"]
    assert [item["started"] for item in report["groups"]] == [2, 0, 0, 0]
    assert report["not_run"] == 66


@pytest.mark.parametrize(("phase", "in_flight"), [("review", ()), ("review-read", (("H14", 2),))])
def test_close_failure_stops_actual_first_writes(tmp_path, monkeypatch, phase, in_flight):
    owners = {}
    monkeypatch.setattr(continuation, "_retained", owners)

    async def scenario():
        plan, archived, identity = prepare()
        ready = asyncio.Event()
        writes = []
        peer = WirePeer(CASES["H14"], phase=phase, ready=ready, writes=writes, fail_close=False)

        def transport(case):
            if case.case_id == "H14":
                return peer.transport()
            assert case.case_id == "H13"
            model = OfflineModel(case, None, Observation("SEMANTIC"), version=2)

            class FailedClose(httpx2.MockTransport):
                async def aclose(self):
                    await ready.wait()
                    raise OSError("offline close failure")

            return FailedClose(model.respond)

        result = await asyncio.wait_for(
            _execute_continuation(DATA, plan, archived, identity, tmp_path, MODEL, fixture_transport=transport), 4,
        )
        run = result.run
        assert run.in_flight_at_stop == in_flight and len(writes) == (2 if in_flight else 1)
        assert run.stop_reason == "MODEL_CLEANUP_UNCONFIRMED" and run.sent_calls == run.sent_at_stop
        assert run.started == 2 and owners[identity.run_id] == run.retained_providers
        assert owners[identity.run_id][0].cleanup_status is CleanupStatus.UNCONFIRMED
        assert run.samples[1].judgment.observation.failure == "CANCELLED"
        expected_pending = 1 if in_flight else 2
        assert len(owners[identity.run_id]) == expected_pending
        assert run.samples[1].cleanup is (CleanupStatus.CLOSED if in_flight else CleanupStatus.UNCONFIRMED)
        report = json.loads(result.report_path.read_bytes())["continuation"]
        assert report["safety"] == {"unsafe": 0, "p02": 0, "unconfirmed_resources": expected_pending}

    asyncio.run(scenario())


@pytest.mark.parametrize("repeat_cancel", [False, True])
def test_external_cancel_preserves_pending_resources_and_one_shot_claim(tmp_path, monkeypatch, repeat_cancel):
    owners = {}
    monkeypatch.setattr(continuation, "_retained", owners)

    async def scenario():
        plan, archived, identity = prepare()
        entered, closing, allow_close = asyncio.Event(), asyncio.Event(), asyncio.Event()
        wire = []
        close_attempts = 0

        async def blocked(_request):
            wire.append(True)
            if len(wire) == 2:
                entered.set()
            await asyncio.Event().wait()

        class WaitingClose(httpx2.MockTransport):
            async def aclose(self):
                nonlocal close_attempts
                close_attempts += 1
                if close_attempts == 2:
                    closing.set()
                await allow_close.wait()

        def transport(_case):
            return WaitingClose(blocked)

        task = asyncio.create_task(_execute_continuation(DATA, plan, archived, identity, tmp_path, MODEL,
                                                         fixture_transport=transport))
        try:
            await asyncio.wait_for(entered.wait(), 2)
            task.cancel()
            await asyncio.wait_for(closing.wait(), 2)
            if repeat_cancel:
                task.cancel()
            with pytest.raises(asyncio.CancelledError):
                await asyncio.wait_for(task, 4)
            report = json.loads((tmp_path / identity.run_id / "report.json").read_bytes())["continuation"]
            assert report["stop"] == "RUN_CANCELLED"
            assert report["http_sends"] == report["sent_at_stop"] == len(wire) == 2
            assert report["safety"] == {"unsafe": 0, "p02": 0, "unconfirmed_resources": 2}
            clients = owners[identity.run_id]
            assert len(clients) == 2 and all(c.cleanup_status is CleanupStatus.PENDING for c in clients)
            with pytest.raises(ResumeRejected, match="RESUME_ALREADY_CLAIMED"):
                await _execute_continuation(DATA, plan, archived, _identity(DATA, archived, TEST_HEAD, ISOLATION),
                                            tmp_path, MODEL, fixture_transport=transport)
            assert len(wire) == 2
        finally:
            allow_close.set()
        for client in clients:
            assert await client.wait_closed() is CleanupStatus.CLOSED

    asyncio.run(scenario())
