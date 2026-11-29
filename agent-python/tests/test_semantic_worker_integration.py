import asyncio
import json

import httpx
import httpx2
import pytest
from phase09_semantic_peer import candidate, time
from test_agent_worker import (
    ARGS,
    AUTH,
    CONTEXT as BASE_CONTEXT,
    MODEL_KEY,
    ORIGIN,
    java_reply,
    model_event,
    model_reply,
    offline,
    sales_data,
    tool_reply,
    unexpected,
)
from test_b3_worker_integration import BODY, HEADERS as REAL_HEADERS, P01, P02, incoming
from test_execution_orchestrator import ObservedRegistry, run_async
from test_j01 import body
from test_j01_http import HEADERS, assert_error
from test_sse_transport import Exchange, environment
from test_qwen_provider import CloseBody, CloseProbe, reply

from app.clients import qwen_provider
from app.clients.p01_client import P01Client
from app.clients.p02_client import P02Client
from app.clients.qwen_provider import CleanupStatus, QwenProvider
from app.api.j01 import J01Preflight
from app.core.llm_settings import LLMSettings
from app.core.settings import ConfigurationError, SemanticMode, WorkerMode
from app.execution.execution_orchestrator import ExecutionOrchestrator
from app.execution.execution_registry import ExecutionState, ResourceKind
from app.semantics import validator
from app.semantics.validator import SemanticValidator
from app.workers.agent_worker import AgentWorker, AgentWorkerError
from app.transport.event_buffer import EventBufferManager
from app.transport.sse_transport import SSETransport


QUESTION = "昨儿个卖了多少？"
CONTEXT = BASE_CONTEXT.model_copy(update={
    "question": QUESTION, "server_time": "2026-11-02T16:00:00.000Z",
    "deadline_at": "2026-11-02T16:03:00.000Z", "grant_expires_at": "2026-11-02T16:03:30.000Z",
})
DAY = {"start_time": "2026-11-01T16:00:00.000Z", "end_time": "2026-11-02T16:00:00.000Z",
       "time_zone": ARGS["time_zone"]}


def semantic_reply(request):
    payload = json.loads(request.content)
    assert "tools" not in payload and payload["response_format"]["type"] == "json_schema"
    proposal = candidate(QUESTION, time("YESTERDAY", "昨儿个"), quote="卖了多少")
    return model_reply(model_event({"content": json.dumps(proposal)}, "stop"))


@pytest.mark.parametrize("requires_more", [False, True])
def test_shared_budget_and_lease_cover_both_semantic_phases_and_every_agent_call(requires_more):
    async def run():
        model_stages, tools = [], []
        facts = sales_data("7.25", "1")
        facts["interval"] = {**DAY, "boundary": "[start,end)"}
        facts["daily"] = facts["daily"][:1]

        def model_handler(request):
            payload = json.loads(request.content)
            if "response_format" in payload:
                model_stages.append("semantic")
                return semantic_reply(request)
            model_stages.append("agent")
            assert "tools" in payload
            call = len(model_stages)
            if call == 6 and not requires_more:
                return model_reply(model_event({"content": "invented sales 9999.99"}, "stop"))
            return tool_reply(DAY, call_id=f"sales-{call}")

        def tool_handler(request):
            body = json.loads(request.content)
            tools.append(body.pop("tool_call_id"))
            assert body == DAY
            return java_reply(data=facts)

        async with offline(model_handler, tool_handler, context=CONTEXT, semantics=SemanticValidator()) as harness:
            if requires_more:
                with pytest.raises(AgentWorkerError, match="MODEL_CALL_LIMIT") as caught:
                    await harness.run()
                report = caught.value
            else:
                report = await harness.run()
                assert report.model_calls == 6 and "7.25 CNY" in report.answer and "9999.99" not in report.answer
            assert [record.stage for record in report.model_usage] == ["INTERPRET", "REVIEW"] + ["AGENT"] * 4
            assert [record.call_seq for record in report.model_usage] == list(range(1, 7))
            assert len({record.model_call_id for record in report.model_usage}) == 6
            assert [ref.model_call_id for ref in report.tool_references] == [
                report.model_usage[i].model_call_id for i in range(2, 5)
            ]
            assert len(harness.providers) == 1 and harness.providers[0].cleanup_status is CleanupStatus.CLOSED
            assert (await harness.registry.snapshot(harness.reservation)).resources == ()
        assert model_stages == ["semantic"] * 2 + ["agent"] * 4
        assert tools == ["sales-3", "sales-4", "sales-5"]

    asyncio.run(asyncio.wait_for(run(), 5))


@pytest.mark.parametrize(("phase", "expected_calls"), [
    ("before-interpret", 0), ("interpret-read", 1), ("before-review", 1),
    ("before-approval", 2), ("before-agent", 2), ("shutdown", 1),
])
def test_cancellation_stops_new_requests_and_releases_only_closed_provider(monkeypatch, phase, expected_calls):
    async def run():
        entered = asyncio.Event()
        calls = []

        async def pause():
            entered.set()
            await asyncio.Event().wait()

        class WaitingStream(httpx2.AsyncByteStream):
            async def __aiter__(self):
                await pause()
                yield b""

        async def model_handler(request):
            calls.append(request)
            if phase in ("interpret-read", "shutdown"):
                return httpx2.Response(200, headers={"Content-Type": "text/event-stream"}, stream=WaitingStream())
            return semantic_reply(request)

        checkpoint = validator._checkpoint

        async def intercepted_checkpoint(session):
            if (phase, len(calls)) in {("before-interpret", 0), ("before-review", 1), ("before-approval", 2)}:
                await pause()
            await checkpoint(session)

        answer = AgentWorker._answer

        async def intercepted_answer(worker, *args):
            if phase == "before-agent":
                await pause()
            return await answer(worker, *args)

        monkeypatch.setattr(validator, "_checkpoint", intercepted_checkpoint)
        monkeypatch.setattr(AgentWorker, "_answer", intercepted_answer)
        async with offline(model_handler, unexpected, context=CONTEXT, semantics=SemanticValidator()) as harness:
            task = await harness.registry.start_task(harness.reservation, harness.run)
            try:
                await asyncio.wait_for(entered.wait(), 2)
                assert set((await harness.registry.snapshot(harness.reservation)).resources) == {
                    ResourceKind.MODEL_CONNECTION, ResourceKind.TASK,
                }
                if phase == "shutdown":
                    await harness.registry.shutdown()
                else:
                    await harness.registry.request_cancel(harness.reservation)
                with pytest.raises(asyncio.CancelledError):
                    await asyncio.wait_for(task, 2)
                await harness.registry.reconcile(harness.reservation)
                snapshot = await harness.registry.snapshot(harness.reservation)
                assert not snapshot.slot_held and snapshot.resources == ()
                assert len(harness.providers) == 1 and harness.providers[0].cleanup_status is CleanupStatus.CLOSED
            finally:
                if not task.done():
                    task.cancel()
                    await asyncio.gather(task, return_exceptions=True)
        assert len(calls) == expected_calls

    asyncio.run(asyncio.wait_for(run(), 5))


def test_review_provider_timeout_preserves_prefix_and_never_calls_agent(monkeypatch):
    async def run():
        calls = []
        reading = asyncio.Event()
        released = asyncio.Event()

        class ReviewStream(httpx2.AsyncByteStream):
            async def __aiter__(self):
                reading.set()
                await asyncio.Event().wait()
                yield b""

            async def aclose(self):
                released.set()

        def model_handler(request):
            calls.append(request)
            if len(calls) == 1:
                return semantic_reply(request)
            return httpx2.Response(200, headers={"Content-Type": "text/event-stream"}, stream=ReviewStream())

        # 单调用上限收紧，保留执行期限，以区分 MODEL_TIMEOUT 和 AGENT_TIMEOUT。
        monkeypatch.setattr(qwen_provider, "MAX_CALL_SECONDS", 0.3)
        async with offline(model_handler, unexpected, context=CONTEXT, semantics=SemanticValidator()) as harness:
            with pytest.raises(AgentWorkerError, match="MODEL_TIMEOUT") as caught:
                await harness.run()
            report = caught.value
            assert [(record.stage, record.outcome) for record in report.model_usage] == [
                ("INTERPRET", "SUCCEEDED"), ("REVIEW", "FAILED"),
            ]
            assert report.model_usage[1].observation.finish_reason is None and not report.tool_references
            assert reading.is_set() and released.is_set()
            assert (await harness.registry.snapshot(harness.reservation)).resources == ()
        assert len(calls) == 2

    asyncio.run(asyncio.wait_for(run(), 5))


@pytest.mark.parametrize("boundary", ["before-p02", "after-p02", "changed-interval"])
def test_approved_sales_parameter_and_deadline_boundary(monkeypatch, boundary):
    async def run():
        model_calls, posts = [], []
        now = asyncio.get_running_loop().time
        offset = 0
        paused = asyncio.Event()
        facts = sales_data("7.25", "1")
        facts["interval"] = {**DAY, "boundary": "[start,end)"}
        facts["daily"] = facts["daily"][:1]

        def model(request):
            model_calls.append(request)
            if len(model_calls) <= 2:
                return semantic_reply(request)
            assert len(model_calls) == 3
            return tool_reply(ARGS if boundary == "changed-interval" else DAY)

        def java(request):
            posts.append(json.loads(request.content))
            return java_reply(data=facts)

        fetch = AgentWorker._fetch_sales

        async def intercept(worker, *args):
            nonlocal offset
            if boundary == "before-p02":
                paused.set()
                await asyncio.Event().wait()
            result = await fetch(worker, *args)
            if boundary == "after-p02":
                offset = 181
            return result

        monkeypatch.setattr(AgentWorker, "_fetch_sales", intercept)
        async with offline(model, java, context=CONTEXT, semantics=SemanticValidator(), clock=lambda: now() + offset) as lane:
            if boundary == "before-p02":
                task = await lane.registry.start_task(lane.reservation, lane.run)
                await asyncio.wait_for(paused.wait(), 2)
                await lane.registry.request_cancel(lane.reservation)
                with pytest.raises(asyncio.CancelledError):
                    await task
                await lane.registry.reconcile(lane.reservation)
            else:
                code = "EXECUTION_TIMEOUT" if boundary == "after-p02" else "TOOL_INTERVAL_MISMATCH"
                with pytest.raises(AgentWorkerError, match=code) as caught:
                    await lane.run()
                assert len(caught.value.model_usage) == 3
                refs = caught.value.tool_references
                assert len(refs) == int(boundary == "after-p02")
            assert (await lane.registry.snapshot(lane.reservation)).resources == ()
        assert len(model_calls) == 3
        assert posts == ([{**DAY, "tool_call_id": "sales-1"}] if boundary == "after-p02" else [])

    asyncio.run(asyncio.wait_for(run(), 5))


def test_semantic_real_transport_p02_disconnect_keeps_unconfirmed_lease():
    async def run():
        disconnect = asyncio.Event()
        p02_read = asyncio.Event()
        p02_cancelled = asyncio.Event()
        model_calls, java_calls, messages = [], [], []
        registry = ObservedRegistry(asyncio.get_running_loop().time)

        def model(request):
            model_calls.append(request)
            return semantic_reply(request) if len(model_calls) <= 2 else tool_reply(DAY)

        async def java(request):
            java_calls.append(request.url.path)
            if request.url.path == P01:
                return java_reply(data=CONTEXT.model_dump(mode="json"))
            assert request.url.path == P02
            p02_read.set()
            try:
                await asyncio.Event().wait()
            finally:
                p02_cancelled.set()

        async with httpx.AsyncClient(base_url=ORIGIN, transport=httpx.MockTransport(java)) as client:
            provider = QwenProvider(LLMSettings(MODEL_KEY), transport=httpx2.MockTransport(model))
            worker = AgentWorker(lambda: provider, P02Client(client, AUTH), registry, semantics=SemanticValidator())
            preflight = J01Preflight(AUTH, ExecutionOrchestrator(registry, P01Client(client, AUTH), agent_worker=worker))
            transport = SSETransport(registry, EventBufferManager(registry), preflight, real_validation=True, semantic=True)
            req = incoming(
                body={**BODY, "question": QUESTION, "deadline_at": "2026-11-02T16:03:00.000Z"},
                headers={**REAL_HEADERS, "x-shoppilot-internal-sse": "b3-4-semantic-v1"}, receive_disconnect=disconnect,
            )

            async def send(message):
                messages.append(message)

            task = asyncio.create_task(transport(req.scope, req.receive, send))
            await asyncio.wait_for(p02_read.wait(), 2)
            disconnect.set()
            await asyncio.wait_for(task, 3)
            await asyncio.wait_for(p02_cancelled.wait(), 2)
            await transport.reap()
            reservation, = registry.reservations
            snapshot = await registry.snapshot(reservation)
            assert snapshot.state is ExecutionState.ABANDONED and snapshot.slot_held
            assert snapshot.resources == (ResourceKind.TOOL_CONNECTION,)
            assert provider.cleanup_status is CleanupStatus.CLOSED
            report = await registry.shutdown()
            assert report.pending_tasks == 0 and report.unconfirmed_resources == 1
        assert len(model_calls) == 3 and java_calls == [P01, P02]
        assert messages[0]["status"] == 200
        assert not any(message.get("body", b"").startswith(b"event: done") for message in messages)

    asyncio.run(asyncio.wait_for(run(), 6))


def test_unconfirmed_semantic_provider_close_retains_lease():
    async def run():
        calls = []
        close = CloseProbe(fail=True)

        def model(request):
            calls.append(request)
            return reply(CloseBody([semantic_reply(request).content], close))

        async with offline(model, unexpected, context=CONTEXT, semantics=SemanticValidator()) as lane:
            with pytest.raises(AgentWorkerError, match="MODEL_SEMANTIC_FAILED") as caught:
                await lane.run()
            assert [(call.stage, call.outcome) for call in caught.value.model_usage] == [("INTERPRET", "FAILED")]
            snapshot = await lane.registry.snapshot(lane.reservation)
            assert snapshot.slot_held and snapshot.resources == (ResourceKind.MODEL_CONNECTION,)
            report = await lane.registry.shutdown()
            assert lane.providers[0].cleanup_status is CleanupStatus.UNCONFIRMED
            assert report.pending_tasks == 0 and report.unconfirmed_resources == 1
        assert len(calls) == 1

    asyncio.run(asyncio.wait_for(run(), 5))


@pytest.mark.parametrize(("llm", "profile", "bad_auth", "status", "code"), [
    (True, None, False, 502, "UPSTREAM_PROTOCOL_ERROR"),
    (True, "b3-3", False, 502, "UPSTREAM_PROTOCOL_ERROR"),
    (True, "future-version", False, 502, "UPSTREAM_PROTOCOL_ERROR"),
    (False, "b3-4-semantic-v1", False, 502, "UPSTREAM_PROTOCOL_ERROR"),
    (True, "b3-3", True, 401, "SERVICE_AUTH_FAILED"),
])
@run_async
async def test_negotiation_rejects_before_body_reservation_and_p01(context_data, success_response, llm, profile,
                                                                bad_auth, status, code):
    async with environment(success_response) as (legacy_transport, registry, buffers, _, worker, calls):
        transport = SSETransport(registry, buffers, legacy_transport.preflight, real_validation=True, semantic=llm)
        exchange = Exchange(transport, body(context_data))
        headers = {**HEADERS, "x-shoppilot-worker-mode": "real"}
        if profile is not None:
            headers["x-shoppilot-internal-sse"] = profile
        if bad_auth:
            headers["x-service-key"] = "invalid-key"
        exchange.scope["headers"] = [(key.encode(), value.encode()) for key, value in headers.items()]

        async def forbidden_receive():
            pytest.fail("A mismatched or unauthenticated profile must not read the body")

        await transport(exchange.scope, forbidden_receive, exchange.send)
        first, second = exchange.messages
        response = httpx.Response(first["status"], headers=first["headers"], content=second["body"])
        assert_error(response, status, code)
        assert not registry.reservations and not calls and worker.calls == 0


@pytest.mark.parametrize(("value", "worker", "expected"), [
    (None, WorkerMode.MOCK, SemanticMode.RULES),
    (None, WorkerMode.REAL, SemanticMode.RULES),
    ("llm", WorkerMode.REAL, SemanticMode.LLM),
    ("llm", WorkerMode.MOCK, None),
    ("LLM", WorkerMode.REAL, None),
])
def test_semantic_configuration_is_explicit(monkeypatch, value, worker, expected):
    if value is None:
        monkeypatch.delenv("J01_SEMANTIC_MODE", raising=False)
    else:
        monkeypatch.setenv("J01_SEMANTIC_MODE", value)
    if expected is None:
        with pytest.raises(ConfigurationError):
            SemanticMode.from_env(worker)
    else:
        assert SemanticMode.from_env(worker) is expected
