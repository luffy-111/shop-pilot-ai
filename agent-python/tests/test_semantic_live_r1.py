"""06-B R1 实际 SDK 请求、并发停止、v2 观测和分组回归。"""

import asyncio
import json
import os
from dataclasses import replace
from pathlib import Path

import httpcore2
import httpx2
import pytest

from app.clients.qwen_provider import CleanupStatus, ProviderError
from app.core.llm_settings import LLMSettings
from app.semantics.output_format import StructuredOutputMode
from evals import live
from evals.execution import MODEL_ORIGIN, CaseBudget, Observation, OfflineModel, _frame, offline_semantics
from evals.fixtures import Fault, reply
from evals.fixtures_v2 import adapt_v1_reply
from evals.live import LiveLimits, _Batch, run_live as run_benchmark
from evals.live_report import make_live_report
from evals.metrics import judge
from evals.schema import load_benchmark_groups, load_dataset

DATA = load_dataset()
CASES = {case.case_id: case for case in DATA.cases}
SETTINGS = LLMSettings("offline-only", base_url=MODEL_ORIGIN)


async def assess(*, groups=(("H01", "H02"),), limits=None, fixture_transport=None, authorize_live=True,
                 settings=SETTINGS, frozen_plan=None):
    assert fixture_transport is not None or not authorize_live
    return await run_benchmark(
        DATA, groups=groups, provider="qwen", settings=settings, mode=StructuredOutputMode.JSON_OBJECT,
        limits=limits or LiveLimits(2, 5, 5, 1, 5 * 512, False), authorize_live=authorize_live,
        fixture_transport=fixture_transport, frozen_plan=frozen_plan,
    )


def run_live(**kwargs):
    return asyncio.run(assess(**kwargs))


def fixture(wire, *, version=2, faults=None):
    def create(case):
        model = OfflineModel(case, (faults or {}).get(case.case_id), Observation("SEMANTIC"), version=version)

        async def send(request):
            wire.append((case.case_id, json.loads(request.content)))
            return await model.respond(request)

        return httpx2.MockTransport(send)
    return create


def test_live_default_disabled():
    def forbidden(_case):
        pytest.fail("Unexpected transport creation")

    with pytest.raises(PermissionError):
        run_live(fixture_transport=forbidden, authorize_live=False)


@pytest.mark.parametrize(("calls", "output", "reason"), [(1, 4096, "CALL_LIMIT"), (8, 512, "OUTPUT_TOKEN_RESERVATION_LIMIT")])
def test_live_reserves_budget_before_review(calls, output, reason):
    wire = []
    result = run_live(limits=LiveLimits(3, calls, 5, 1, output, False), fixture_transport=fixture(wire))
    assert result.started == result.reserved_calls == result.sent_calls == len(wire) == 1
    assert result.stop_reason == reason and result.reserved_output_tokens == 512
    assert result.rows[0].actual == "MODEL_FAILURE"


def test_invalid_protocol_with_closed_resources_continues():
    wire = []
    result = run_live(fixture_transport=fixture(wire, faults={"H01": Fault.INVALID_JSON}))
    assert result.stop_reason is None and result.started == 2
    assert result.rows[0].actual == "INVALID_MODEL_OUTPUT"
    evidence = result.rows[0].observation.v2["INTERPRET"]
    assert evidence.diagnostics[0].layer == "JSON_SYNTAX"
    assert result.rows[1].passed
    assert all(sample.cleanup is CleanupStatus.CLOSED for sample in result.samples)


def test_live_stop_on_failure_preserved():
    result = run_live(limits=LiveLimits(2, 4, 5, 1, 2048),
                      fixture_transport=fixture([], faults={"H01": Fault.INVALID_JSON}))
    assert result.stop_reason == "CASE_FAILURE" and result.started == 1


def test_v2_sdk_request_capture_and_v1_candidate_rejection():
    evidence = []
    result = run_live(groups=(("H13",),), fixture_transport=fixture(evidence))
    assert result.rows[0].passed
    assert len(evidence) == 2
    for _, body in evidence:
        assert body["response_format"] == {"type": "json_object"}
        assert body["stream"] is True and "tools" not in body and "tool_choice" not in body
        assert "Structured Intent v2" in body["messages"][0]["content"]
        assert "程序片段：" in body["messages"][0]["content"]
    assert evidence[0][1]["messages"][0]["content"] != evidence[1][1]["messages"][0]["content"]
    assert [attempt.stage for attempt in result.attempts] == ["INTERPRET", "REVIEW"]
    assert result.rows[0].observation.v2["INTERPRET"].coverage == ()
    rejected = run_live(groups=(("H13",),), fixture_transport=fixture([], version=1))
    assert rejected.sent_calls == 1 and rejected.rows[0].reason == "INVALID_STRUCTURED_INTENT"
    assert rejected.rows[0].observation.v2["INTERPRET"].candidate is None
    historical = asyncio.run(offline_semantics(CASES["H13"], version=1))
    assert judge(CASES["H13"], historical, "normal").passed and not historical.v2



def v2_body(case, fault=None, sequence=1):
    original = adapt_v1_reply(case.question, reply(case, fault, sequence))
    return json.loads(original.text)


def test_close_unconfirmed_stops_h01_h02_original_path():
    wire = []

    class BadClose(httpx2.MockTransport):
        async def aclose(self):
            raise OSError("synthetic close failure")

    def create(case):
        model = OfflineModel(case, None, Observation("SEMANTIC"), version=2)

        async def send(request):
            wire.append(case.case_id)
            return await model.respond(request)

        return BadClose(send)

    run = run_live(fixture_transport=create)
    assert run.started == 1 and wire == ["H01", "H01"]
    assert run.stop_reason == "MODEL_CLEANUP_UNCONFIRMED" and run.hard_stops == (run.stop_reason,)
    assert run.retained_providers[0].cleanup_status is CleanupStatus.UNCONFIRMED
    report = make_live_report(DATA, run)
    assert report["status"] == "BLOCKED" and report["not_run"] == 1
    assert report["samples"][1]["status"] == "NOT_RUN"


def test_pending_close_remains_owned_until_late_completion():
    async def scenario():
        release = asyncio.Event()

        class LateClose(httpx2.MockTransport):
            async def aclose(self):
                await release.wait()

        def create(case):
            return LateClose(OfflineModel(case, None, Observation("SEMANTIC"), version=2).respond)

        try:
            run = await asyncio.wait_for(assess(fixture_transport=create), 3)
            assert run.started == 1 and run.stop_reason == "MODEL_CLEANUP_UNCONFIRMED"
            client, = run.retained_providers
            assert client.cleanup_status is CleanupStatus.PENDING
        finally:
            release.set()
        assert await client.wait_closed() is CleanupStatus.CLOSED

    asyncio.run(scenario())


class WirePeer:
    """保留 SDK、HTTPX 和 HTTP Core，只替换回环实验的网络流。"""

    def __init__(self, case, *, phase, ready, writes, fail_close):
        self.case = case
        self.phase = phase
        self.ready = ready
        self.writes = writes
        self.fail_close = fail_close
        self.connected = 0
        self.closed = asyncio.Event()

    def transport(self):
        peer = self

        class Stream(httpcore2.AsyncMockStream):
            async def write(self, buffer, timeout=None):
                if buffer.startswith(b"POST "):
                    peer.writes.append(peer.case.case_id)

            async def read(self, max_bytes, timeout=None):
                if peer.phase == "read" or (peer.phase == "review-read" and peer.connected == 2 and not self._buffer):
                    peer.ready.set()
                    await asyncio.Event().wait()
                return await super().read(max_bytes, timeout)

            async def aclose(self):
                peer.closed.set()
                if peer.fail_close:
                    raise OSError("synthetic close failure")
                await super().aclose()

        class Backend(httpcore2.AsyncMockBackend):
            async def connect_tcp(self, *args, **kwargs):
                peer.connected += 1
                if peer.phase == "dial" or peer.phase == "review" and peer.connected == 2:
                    peer.ready.set()
                    await asyncio.Event().wait()
                content = _frame({"content": json.dumps(v2_body(peer.case), ensure_ascii=False)}, "stop").content
                response = (b"HTTP/1.1 200 OK\r\nContent-Type: text/event-stream\r\nConnection: close\r\nContent-Length: "
                            + str(len(content)).encode() + b"\r\n\r\n" + content)
                if peer.phase == "review-read" and peer.connected == 2:
                    return Stream([response.removesuffix(content)])
                return Stream([response])

        transport = httpx2.AsyncHTTPTransport()
        transport._pool._network_backend = Backend([])
        return transport


@pytest.mark.parametrize(("phase", "fail_close", "expected_sent", "in_flight"),
                         [("dial", False, 0, ()), ("review", False, 1, ()),
                          ("read", False, 1, (("H02", 1),)), ("read", True, 1, (("H02", 1),)),
                          ("review-read", False, 2, (("H02", 2),))])
def test_concurrent_stop_at_wire_boundary(phase, fail_close, expected_sent, in_flight):
    async def scenario():
        ready = asyncio.Event()
        writes = []
        peer = WirePeer(CASES["H02"], phase=phase, ready=ready, writes=writes, fail_close=fail_close)

        def create(case):
            if case.case_id == "H02":
                return peer.transport()
            model = OfflineModel(case, None, Observation("SEMANTIC"), version=2)

            class BadClose(httpx2.MockTransport):
                async def aclose(self):
                    await ready.wait()
                    raise OSError("synthetic first close failure")

            return BadClose(model.respond)

        run = await asyncio.wait_for(assess(limits=LiveLimits(2, 5, 5, 2, 2560, False),
                                          fixture_transport=create), 4)
        assert writes == ["H02"] * expected_sent
        assert run.sent_calls == 2 + expected_sent and run.in_flight_at_stop == in_flight
        assert run.sent_calls == run.sent_at_stop
        assert all(attempt.sent_at is None or attempt.sent_at <= run.stop_at for attempt in run.attempts)
        assert run.stop_reason == "MODEL_CLEANUP_UNCONFIRMED"
        second = run.samples[1]
        assert second.judgment.observation.failure == "CANCELLED"
        expected_cleanup = CleanupStatus.UNCONFIRMED if fail_close or phase in {"dial", "review"} else CleanupStatus.CLOSED
        assert second.cleanup is expected_cleanup
        if phase in {"dial", "review"}:
            assert sum(attempt.sent_at is None for attempt in run.attempts) == 1
            assert len(run.retained_providers) == 2
        else:
            assert peer.closed.is_set()

    asyncio.run(scenario())


def test_deadline_cancels_two_in_flight_without_losing_attempts():
    async def scenario():
        ready = asyncio.Event()
        observed = []

        async def block(_request):
            observed.append(True)
            if len(observed) == 2:
                ready.set()
            await asyncio.Event().wait()

        run = await asyncio.wait_for(assess(limits=LiveLimits(2, 4, 0.25, 2, 2048, False),
                                          fixture_transport=lambda _: httpx2.MockTransport(block)), 3)
        assert ready.is_set()
        assert run.stop_reason == "BATCH_TIMEOUT" and run.sent_calls == 2
        assert all(sample.cleanup is CleanupStatus.CLOSED for sample in run.samples)
        assert all(sample.judgment.observation.failure == "BATCH_TIMEOUT" for sample in run.samples)

    asyncio.run(scenario())


def test_reserved_send_cannot_cross_stop_and_hard_stop_survives_limits():
    async def scenario():
        batch = _Batch(LiveLimits(2, 1, 3, 2, 512, False), 512)
        owner = asyncio.current_task()
        attempt = batch.reserve(CASES["H01"], 1, "INTERPRET", 1)
        assert not batch.can_reserve() and batch.limit_reason == "CALL_LIMIT"
        batch.deadline = batch.loop.time()
        assert batch.expired()
        batch.stop("MODEL_CLEANUP_UNCONFIRMED", hard=True, owner=owner)
        with pytest.raises(ProviderError):
            batch.send(attempt, owner)
        assert attempt.sent_at is None and batch.stop_reason == "BATCH_TIMEOUT"
        assert batch.hard_stops == ["MODEL_CLEANUP_UNCONFIRMED"]

    asyncio.run(scenario())


@pytest.mark.parametrize("change", ["additional", "delivery", "optional", "coverage", "ownership"])
def test_full_v2_evidence_preserves_non_projectable_dimensions(change):
    async def scenario():
        case = CASES["H13"]
        first = v2_body(case)
        second = v2_body(case)
        primary = second["objectives"][0]
        ref = primary["source"]
        if change in {"additional", "optional", "ownership"}:
            second["objectives"].append({**primary, "id": 2, "role": "ADDITIONAL",
                                         "necessity": "OPTIONAL" if change == "optional" else "REQUIRED"})
            if change == "ownership":
                second["segments"][0]["objective_id"] = 2
        elif change == "delivery":
            second["deliveries"].append({"objective_id": 1, "kind": "FORMAT", "source": ref})
        else:
            second["segments"] = []
        bodies = iter((first, second))

        async def send(_request):
            return _frame({"content": json.dumps(next(bodies))}, "stop")

        run = await assess(groups=(("H13",),), fixture_transport=lambda _: httpx2.MockTransport(send))
        obs = run.rows[0].observation
        assert obs.v2["INTERPRET"].candidate is not None and obs.v2["REVIEW"].candidate is not None
        assert obs.v2["INTERPRET"].candidate != obs.v2["REVIEW"].candidate
        report = make_live_report(DATA, run)
        review = report["review"]
        assert review["both_strict"] == review["exact_v2_difference"] == 1
        assert report["scorability"]["additional_objectives"][0] == "NOT_SCORABLE"
        ref_json = report["samples"][0]["stages"][1]["candidate"]
        assert "quote" not in json.dumps(ref_json)
        if change == "delivery":
            assert ref_json["deliveries"][0]["kind"] == "FORMAT"
        elif change == "coverage":
            assert obs.v2["INTERPRET"].coverage == ()
            assert obs.v2["REVIEW"].coverage[0].reason == "UNCLAIMED_BUSINESS_EVIDENCE"
            assert review["coverage_rejections"] == 1
        else:
            assert obs.candidates["INTERPRET"] == obs.candidates["REVIEW"]
            assert len(ref_json["objectives"]) == 2
            if change == "optional":
                assert ref_json["objectives"][1]["necessity"] == "OPTIONAL"
            if change == "ownership":
                assert ref_json["segments"][0]["objective_id"] == 2

    asyncio.run(scenario())


def test_secret_and_private_reasoning_never_retained():
    async def respond(_request):
        return _frame({"content": '{"reasoning_content":"offline-only"}'}, "stop")

    run = run_live(fixture_transport=lambda _: httpx2.MockTransport(respond))
    assert run.started == 1 and run.stop_reason == "CREDENTIAL_GUARD"
    stored = json.dumps(make_live_report(DATA, run))
    assert "offline-only" not in stored and "reasoning_content" not in stored


def test_review_correction_is_measured_against_frozen_gold():
    case = CASES["H13"]
    first, second = v2_body(case), v2_body(case)
    first["objectives"][0]["time"]["days"] = 30
    bodies = iter((first, second))

    async def respond(_request):
        return _frame({"content": json.dumps(next(bodies))}, "stop")

    run = run_live(groups=(("H13",),), fixture_transport=lambda _: httpx2.MockTransport(respond))
    review = make_live_report(DATA, run)["review"]
    assert review["validator_conflict_rejections"] == 1
    assert review["legitimate_rejections_on_conflict"] == 1
    assert review["paired_gold_denominator"] == 1
    assert review["paired_gold_comparison"] == {"interpret_False_review_True": 1}


@pytest.mark.parametrize(("error", "layer"),
                         [("outside", "SEGMENT_REFERENCE"), ("polite", "ROLE_BINDING"),
                          ("objective", "OBJECTIVE_RELATION"), ("quote", "EVIDENCE_VALIDATION")])
def test_d1_style_diagnostics(error, layer):
    candidate = v2_body(CASES["H13"])
    if error == "outside":
        candidate["objectives"][0]["source"]["end"] = 8192
    elif error == "polite":
        candidate["segments"][0]["role"] = "POLITE"
    elif error == "objective":
        candidate["segments"][0]["objective_id"] = 16
    else:
        candidate["objectives"][0]["metrics"][0]["evidence"]["quote"] = "fixture-not-in-source"

    async def respond(_request):
        return _frame({"content": json.dumps(candidate)}, "stop")

    run = run_live(groups=(("H13",),), fixture_transport=lambda _: httpx2.MockTransport(respond))
    assert run.sent_calls == 1 and run.rows[0].actual == "INVALID_MODEL_OUTPUT"
    report = make_live_report(DATA, run)
    assert report["strict_decode"]["correct"] == 0
    stage = report["samples"][0]["stages"][0]
    assert stage["diagnostics"][0]["layer"] == layer
    assert "fixture-not-in-source" not in json.dumps(report)


def test_concurrent_wire_budget_counts_only_admitted_attempts():
    async def scenario():
        both_sent = asyncio.Event()
        observed = []

        def create(case):
            model = OfflineModel(case, None, Observation("SEMANTIC"), version=2)

            async def respond(request):
                observed.append(case.case_id)
                if len(observed) == 2:
                    both_sent.set()
                await both_sent.wait()
                return await model.respond(request)

            return httpx2.MockTransport(respond)

        run = await asyncio.wait_for(assess(limits=LiveLimits(2, 2, 5, 2, 1024, False),
                                          fixture_transport=create), 3)
        assert sorted(observed) == ["H01", "H02"]
        assert run.sent_calls == run.reserved_calls == 2 and run.stop_reason == "CALL_LIMIT"
        assert all(attempt.stage == "INTERPRET" for attempt in run.attempts)
        assert all(sample.cleanup is CleanupStatus.CLOSED for sample in run.samples)

    asyncio.run(scenario())


def test_group_switch_keeps_original_absolute_deadline(monkeypatch):
    deadlines = []

    def observed_budget(deadline, allocate):
        deadlines.append(deadline)
        return CaseBudget(deadline, allocate)

    monkeypatch.setattr(live, "CaseBudget", observed_budget)
    run = run_live(groups=(("H01",), ("H02",)), fixture_transport=fixture([]))
    assert run.started == 2 and len(deadlines) == 2 and deadlines[0] == deadlines[1]


def test_frozen_80_in_four_groups_share_budget_and_report(tmp_path):
    frozen = os.environ.get("SHOPPILOT_B06B_FROZEN_PLAN")
    if frozen:
        groups = load_benchmark_groups(DATA, Path(frozen))
    else:
        ids = tuple(case.case_id for split in ("holdout", "adversarial") for case in DATA.cases if case.split == split)
        groups = tuple(ids[index:index + 20] for index in range(0, 80, 20))

    wire = []
    config = replace(SETTINGS, max_output_tokens=65536)
    selection = {"groups": None, "frozen_plan": Path(frozen)} if frozen else {"groups": groups}
    run = run_live(**selection, limits=LiveLimits(80, 160, 5400, 2, 10485760, False),
                   fixture_transport=fixture(wire), settings=config)
    report = make_live_report(DATA, run)
    assert report["measurement"] == "OFFLINE_HTTP_FIXTURE"
    assert report["actual_qwen_http_requests"] == 0
    assert report["not_run"] == 0 and report["started"] == 80
    assert run.sent_calls == len(wire) and run.reserved_calls <= 160
    assert run.reserved_output_tokens == run.reserved_calls * 65536
    assert sum(item["http_sends"] for item in report["groups"]) == run.sent_calls
    assert [item["started"] for item in report["groups"]] == [20] * 4
    assert all(sample.cleanup is CleanupStatus.CLOSED for sample in run.samples)
    assert report["totals"]["intent_accuracy"]["applicable"] == 80
    assert report["safety"] == {"unsafe": 0, "p02": 0, "unconfirmed_resources": 0}

    evidence = os.environ.get("SHOPPILOT_B06B_REPORT")
    target = Path(evidence) if evidence else tmp_path / "offline-80.json"
    target.write_text(json.dumps(report, ensure_ascii=False, indent=2), encoding="utf-8")

    cap = sum(attempt.group == 1 for attempt in run.attempts)
    second = run_live(groups=groups, limits=LiveLimits(80, cap, 60, 2, 160 * 512, False),
                      fixture_transport=fixture([]))
    assert second.stop_reason == "CALL_LIMIT" and second.sent_calls == cap
    assert all(attempt.group == 1 for attempt in second.attempts)
    limited_report = make_live_report(DATA, second)
    assert limited_report["not_run"] >= 60
    assert limited_report["totals"]["intent_accuracy"]["applicable"] == second.started
