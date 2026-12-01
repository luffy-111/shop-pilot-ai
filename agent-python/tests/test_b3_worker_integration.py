import asyncio
import json
from contextlib import asynccontextmanager
from dataclasses import replace
from types import SimpleNamespace

import httpx
import httpx2
import pytest
from fastapi import FastAPI
from starlette.requests import Request

from app.api.j01 import J01Preflight
from app.clients.p01_client import P01Client
from app.clients.p02_client import P02Client, P02ConnectionState, P02Error, P02FailureKind
from app.clients.qwen_provider import CleanupStatus, ProviderError, ProviderErrorCode, QwenProvider, Usage
from app.core.llm_settings import LLMSettings
from app.core.settings import Settings, WorkerMode
from app.execution.execution_orchestrator import (
    ExecutionFailed, ExecutionOrchestrator, InternalAgentReceiver, PreparedExecution,
)
from app.execution.execution_registry import ExecutionRegistry, InvalidTransition, ResourceKind, SharedPoolState
from app.main import app, lifespan
from app.schemas import P01Request
from app.transport.event_buffer import EventBufferManager
from app.transport.sse_transport import SSETransport
from app.workers.agent_worker import AgentResult, AgentWorker, AgentWorkerError
from app.workers.mock_worker import MockResult
from test_agent_worker import (
    AUTH, CONTEXT, FINAL, GRANT, ORIGIN, SERVICE_KEY, TRACE, ScriptedProvider, java_reply, proposals, reserve, sales_data,
)
from test_execution_orchestrator import FakeClock
from test_p02_client import Http11Network


BODY = {
    **CONTEXT.model_dump(include={"user_id", "merchant_id", "question", "conversation_id", "execution_id", "deadline_at"}),
    "history": [], "resolved_context": None,
}
HEADERS = {
    "content-type": "application/json", "accept": "text/event-stream",
    "x-service-key": "synthetic-reverse-key", "x-execution-grant": GRANT, "x-request-id": TRACE,
    "x-shoppilot-worker-mode": "real",
}
P01 = "/internal/v1/agent/context"
P02 = "/internal/v1/tools/sales-summary"


def incoming(*, body=BODY, headers=HEADERS, receive_disconnect=None):
    first = True

    async def receive():
        nonlocal first
        if first:
            first = False
            return {"type": "http.request", "body": json.dumps(body).encode(), "more_body": False}
        if receive_disconnect is not None:
            await receive_disconnect.wait()
            return {"type": "http.disconnect"}
        pytest.fail("Unexpected second request-body read")

    scope = {"type": "http", "http_version": "1.1", "method": "POST", "path": "/internal/v1/agent/stream",
             "headers": [(key.encode(), value.encode()) for key, value in headers.items()]}
    return Request(scope, receive)


@asynccontextmanager
async def stack(*, context=CONTEXT.model_dump(), rejected=False, expire=False, provider=None, semantics=None, knowledge=None):
    clock = FakeClock()
    registry = ObservedRegistry(monotonic=clock)
    provider = provider or ScriptedProvider([proposals("sales-1"), FINAL])
    sent, results = [], []

    def java(request):
        sent.append(request.url.path)
        assert request.headers["x-service-key"] == SERVICE_KEY
        assert request.headers["x-execution-grant"] == GRANT
        assert request.headers["x-request-id"] == TRACE
        if request.url.path == P01:
            assert json.loads(request.content) == {
                "purpose": "CHAT", "execution_id": BODY["execution_id"], "conversation_id": BODY["conversation_id"],
            }
            if expire:
                clock.advance(181)
            return java_reply(status=403, code="EXECUTION_GRANT_INVALID") if rejected else java_reply(data=context)
        assert request.url.path == P02
        return java_reply(data=sales_data("12.50", "1"))

    async def receive(computed):
        results.append(computed)

    async with httpx.AsyncClient(base_url=ORIGIN, transport=httpx.MockTransport(java)) as client:
        orchestrator = ExecutionOrchestrator(
            registry, P01Client(client, AUTH),
            agent_worker=AgentWorker(lambda: provider, P02Client(client, AUTH), registry,
                                     semantics=semantics, knowledge=knowledge),
        )
        yield SimpleNamespace(
            orchestrator=orchestrator, preflight=J01Preflight(AUTH, orchestrator), registry=registry,
            receiver=InternalAgentReceiver(receive), results=results, sent=sent, provider=provider,
        )


@pytest.mark.parametrize("kind", ["no_tool", "two_tools", "failure_after_tool"])
def test_controlled_real_transport_reports_usage_and_references_without_sending_sales_body(kind, caplog):
    async def run():
        def fail():
            raise ProviderError(ProviderErrorCode.INCOMPLETE, finish_reason="length", usage=Usage(0, None))

        final = replace(FINAL, text="Untrusted offline model text", usage=Usage(0, 2))
        staged = {
            "no_tool": [final],
            "two_tools": [replace(proposals("sales-1", "sales-2"), usage=Usage(8, 4)), final],
            "failure_after_tool": [proposals("sales-1"), fail],
        }[kind]
        context = {**CONTEXT.model_dump(), "question": "你好"} if kind == "no_tool" else CONTEXT.model_dump()
        async with stack(context=context, provider=ScriptedProvider(staged)) as lane:
            buffers = EventBufferManager(lane.registry)
            transport = SSETransport(lane.registry, buffers, lane.preflight, real_validation=True)
            request = incoming(body={**BODY, "question": context["question"]}, receive_disconnect=asyncio.Event())
            messages = []

            async def send(message):
                messages.append(message)

            await asyncio.wait_for(transport(request.scope, request.receive, send), 5)
            await lane.registry.shutdown()
            await transport.reap()
            if transport._reaper is not None:
                await transport._reaper
            assert (await lane.registry.shutdown_report()).active_slots == 0
            assert (await buffers.snapshot()).bytes_used == 0
            assert messages[0]["status"] == 200
            assert dict(messages[0]["headers"])[b"x-shoppilot-internal-sse"] == b"b3-3"
            frames = [message["body"] for message in messages[1:] if message["body"].startswith(b"event:")]
            events = [json.loads(frame.split(b"data: ", 1)[1]) for frame in frames]
            terminal = events[-1]["execution_result"]
            assert [event["seq"] for event in events] == list(range(1, len(events) + 1))
            assert lane.sent == [P01] + [P02] * {"no_tool": 0, "two_tools": 2, "failure_after_tool": 1}[kind]
            assert all(GRANT.encode() not in frame and SERVICE_KEY.encode() not in frame for frame in frames)
            if kind == "no_tool":
                assert events[1]["text"] == "你好，我是 ShopPilot AI 经营助手。"
                assert all(final.text.encode() not in frame for frame in frames)
                assert (terminal["prompt_tokens"], terminal["completion_tokens"]) == ("0", "2")
                assert terminal["tool_calls"] == []
            else:
                assert all("text" not in event for event in events)
                assert all(b"12.50" not in frame for frame in frames)
                assert [ref["tool_seq"] for ref in terminal["tool_calls"]] == list(range(1, lane.sent.count(P02) + 1))
                assert all(ref["model_call_id"] == terminal["model_usage"][0]["model_call_id"]
                           for ref in terminal["tool_calls"])
                assert all(not {"result", "status"}.intersection(ref) for ref in terminal["tool_calls"])
            if kind == "failure_after_tool":
                assert events[-1]["status"] == "FAILED"
                assert terminal["model_usage"][-1]["outcome"] == "FAILED"
                assert terminal["model_usage"][-1]["finish_reason"] == "length"
                assert terminal["model_usage"][-1]["model"] is None
                assert terminal["prompt_tokens"] is None and terminal["completion_tokens"] is None
                assert f"request_id={TRACE} execution_id={BODY['execution_id']}" in caplog.text
                assert "stage=provider rule=INCOMPLETE exception=ProviderError call_seq=2 finish_reason=length" in caplog.text
                assert GRANT not in caplog.text and SERVICE_KEY not in caplog.text
            elif kind == "two_tools":
                assert (terminal["prompt_tokens"], terminal["completion_tokens"]) == ("8", "6")

    asyncio.run(run())


@pytest.mark.parametrize("question", [
    "最近 7 天的工作日销售额",
    "请统计 2026-11-02/2026-11-09 的销售额，周末除外",
    "上个月最后一个工作日的销售额",
    "上周周六、周日的销售额",
    "上周周一至周五的销售额",
    "最近15天不包括周末的销售额",
    "请统计最近半个月的销售额，排除周末",
    "本月仅工作日的销售额",
    "上个月第一个工作日的销售额",
    "本月每个工作日的销售额",
    "本月每周三的销售额",
    "昨天或前天的销售额",
    "2026-11-02/2026-11-09 的销售额，只看11月3日、8日",
    "请不要统计昨天的销售额",
    "昨天的销售额不用统计",
    "请统计昨天的销售额，但只算节假日",
    "昨天新订单有多少",
    "昨天新建订单数量是多少",
    "昨天创建订单数量是多少",
    "昨天订单数是多少",
    "昨天有多少订单",
    "帮我看昨天的已支付订单",
    "昨天销售额和新建订单数",
    "昨天销售额和订单数",
    "昨天新建已支付订单数量",
])
def test_sales_semantics_fail_closed_at_j01(question):
    async def run():
        context = {**CONTEXT.model_dump(), "question": question}
        provider = ScriptedProvider([FINAL])
        async with stack(context=context, provider=provider) as lane:
            buffers = EventBufferManager(lane.registry)
            transport = SSETransport(lane.registry, buffers, lane.preflight, real_validation=True)
            request = incoming(body={**BODY, "question": question}, receive_disconnect=asyncio.Event())
            messages = []

            async def send(message):
                messages.append(message)

            await asyncio.wait_for(transport(request.scope, request.receive, send), 5)
            await lane.registry.shutdown()
            await transport.reap()
            if transport._reaper is not None:
                await transport._reaper

            assert lane.sent == [P01]  # 显式要求 P02 请求次数为 0，不能用无回执代替。
            assert provider.budgets == []
            assert messages[0]["status"] == 200
            frames = [message["body"].splitlines() for message in messages[1:] if message["body"].startswith(b"event:")]
            assert [frame[0] for frame in frames] == [b"event: error", b"event: done"]
            error, done = [json.loads(frame[1].removeprefix(b"data: ")) for frame in frames]
            assert error["code"] == "PARAM_INVALID" and done["status"] == "FAILED"
            result = done["execution_result"]
            assert result["error_code"] == "PARAM_INVALID" and result["tool_calls"] == result["model_usage"] == []
            assert (await lane.registry.shutdown_report()).active_slots == 0
            assert (await buffers.snapshot()).bytes_used == 0

    asyncio.run(asyncio.wait_for(run(), 7))


class ObservedRegistry(ExecutionRegistry):
    def __init__(self, **kwargs):
        super().__init__(**kwargs)
        self.observed = asyncio.Event()

    async def _observe_model_close(self, *args):
        try:
            await super()._observe_model_close(*args)
        finally:
            self.observed.set()


class LateProvider(ScriptedProvider):
    def __init__(self, *, terminal=CleanupStatus.CLOSED):
        super().__init__([FINAL], exit_status=CleanupStatus.PENDING)
        self.complete_entered = asyncio.Event()
        self.observer_entered = asyncio.Event()
        self.close_ready = asyncio.Event()
        self.terminal = terminal

    async def complete(self, *args, **kwargs):
        self.complete_entered.set()
        await asyncio.Event().wait()

    async def wait_closed(self):
        self.observer_entered.set()
        await self.close_ready.wait()
        self.cleanup_status = self.terminal
        return self.cleanup_status


def test_j01_authorized_worker_uses_original_grant_and_typed_internal_result(caplog):
    async def exercise():
        async with stack() as lane:
            leases = []

            async def before_p01(reservation):
                leases.append(await lane.registry.own_resource(reservation, ResourceKind.CONNECTION))

            prepared = await lane.preflight.prepare(
                incoming(), receiver=lane.receiver, before_p01=before_p01, worker_mode=WorkerMode.REAL,
            )
            assert isinstance(prepared, PreparedExecution)
            assert lane.sent == [P01] and not lane.provider.budgets
            await prepared.start()
            await prepared.wait()
            computed, = lane.results
            assert isinstance(computed.result, AgentResult) and computed.reservation is prepared.reservation
            assert (computed.request_id, computed.conversation_id) == (TRACE, CONTEXT.conversation_id)
            assert computed.result.sales_verified and computed.result.model_calls == 2
            assert computed.result.tool_calls[0].result.sales_amount == "12.50" and lane.sent == [P01, P02]
            assert GRANT not in repr(computed)
            assert (await lane.registry.snapshot(prepared.reservation)).resources == (ResourceKind.CONNECTION,)
            await lane.registry.confirm_closed(leases[0])
            assert await lane.registry.return_slot(prepared.reservation)

    asyncio.run(asyncio.wait_for(exercise(), 5))
    assert GRANT not in caplog.text and SERVICE_KEY not in caplog.text


@pytest.mark.parametrize(("changes", "rejected", "expire", "status", "code"), [
    ({"execution_id": "9"}, False, False, 502, "UPSTREAM_PROTOCOL_ERROR"),
    ({"conversation_id": "9"}, False, False, 502, "UPSTREAM_PROTOCOL_ERROR"),
    ({"requestId": "652b608a-a241-4183-b1aa-41d9e5178501"}, False, False, 502, "UPSTREAM_PROTOCOL_ERROR"),
    ({"merchant_id": "9"}, False, False, 502, "UPSTREAM_PROTOCOL_ERROR"),
    ({"user_id": "9"}, False, False, 502, "UPSTREAM_PROTOCOL_ERROR"),
    ({"question": "不一致"}, False, False, 502, "UPSTREAM_PROTOCOL_ERROR"),
    ({"deadline_at": "2026-11-01T16:02:00.000Z"}, False, False, 502, "UPSTREAM_PROTOCOL_ERROR"),
    ({}, False, True, 504, "AGENT_TIMEOUT"),
    ({}, True, False, 403, "EXECUTION_GRANT_INVALID"),
])
def test_j01_rejects_bad_binding_before_any_model_or_tool(changes, rejected, expire, status, code):
    async def exercise():
        async with stack(context=CONTEXT.model_dump() | changes, rejected=rejected, expire=expire) as lane:
            result = await lane.preflight.prepare(incoming(), receiver=lane.receiver, worker_mode=WorkerMode.REAL)
            assert result.status_code == status and json.loads(result.body)["code"] == code
            assert lane.sent == [P01] and not lane.provider.budgets and not lane.results
            assert GRANT.encode() not in result.body and SERVICE_KEY.encode() not in result.body

    asyncio.run(asyncio.wait_for(exercise(), 5))


def test_mock_receiver_stays_mock_and_client_cannot_select_worker():
    async def exercise():
        async with stack() as lane:
            mock = []

            async def receive(computed):
                mock.append(computed)

            mock_headers = HEADERS | {"x-shoppilot-worker-mode": "mock"}
            rejected = await lane.preflight.prepare(
                incoming(body={**BODY, "worker": "real"}, headers=mock_headers), receiver=receive,
            )
            assert rejected.status_code == 400 and not lane.sent
            request = incoming(headers=mock_headers | {"x-worker-mode": "real"})
            request.scope["query_string"] = b"worker=real"
            prepared = await lane.preflight.prepare(request, receiver=receive)
            await prepared.start()
            await prepared.wait()
            assert isinstance(mock[0].result, MockResult)
            assert lane.sent == [P01] and not lane.provider.budgets and not lane.results
            with pytest.raises(InvalidTransition, match="J01 preparation"):
                await lane.orchestrator.run(
                    P01Request(purpose="CHAT", execution_id=CONTEXT.execution_id, conversation_id=CONTEXT.conversation_id),
                    grant=GRANT, request_id=TRACE, receiver=lane.receiver,
                )
            assert lane.sent == [P01]

    asyncio.run(asyncio.wait_for(exercise(), 5))


@pytest.mark.parametrize(("mode", "error"), [("real", "LLM_API_KEY"), ("unexpected", "J01_WORKER_MODE")])
def test_application_rejects_invalid_worker_configuration_before_setup(mode, error, monkeypatch):
    monkeypatch.setenv("J01_WORKER_MODE", mode)
    monkeypatch.setenv("LLM_PROVIDER", "qwen")
    monkeypatch.delenv("LLM_API_KEY", raising=False)
    monkeypatch.setattr(Settings, "from_env", lambda: pytest.fail("Startup must reject mode before dependencies"))

    async def exercise():
        with pytest.raises(ValueError, match=error):
            async with app.router.lifespan_context(app):
                pytest.fail("Unsafe app startup")

    asyncio.run(exercise())


@pytest.mark.parametrize(("configured", "incoming_mode", "incoming_key", "status"), [
    ("mock", "real", HEADERS["x-service-key"], 502),
    ("real", "mock", HEADERS["x-service-key"], 502),
    ("real", "real, mock", HEADERS["x-service-key"], 502),
    ("real", None, HEADERS["x-service-key"], 400),
    ("mock", "real", "incorrect", 401),
])
def test_worker_mode_handshake_rejects_before_body_or_reservation(
    configured, incoming_mode, incoming_key, status, configured_environment, monkeypatch,
):
    monkeypatch.setenv("J01_WORKER_MODE", configured)
    monkeypatch.setenv("LLM_PROVIDER", "qwen")
    monkeypatch.setenv("LLM_API_KEY", "synthetic-mode-test")
    monkeypatch.setenv("JAVA_TO_PYTHON_SERVICE_KEY", HEADERS["x-service-key"])
    monkeypatch.setattr("app.main.QwenProvider", lambda *_: pytest.fail("Unexpected model initialization"))

    async def exercise():
        fresh_app = FastAPI(lifespan=lifespan)
        request_headers = HEADERS | {"x-service-key": incoming_key}
        if incoming_mode is None:
            del request_headers["x-shoppilot-worker-mode"]
        else:
            request_headers["x-shoppilot-worker-mode"] = incoming_mode
        scope = incoming(headers=request_headers).scope
        sent = []

        async def receive():
            pytest.fail("Mode rejection must precede the request body")

        async def send(message):
            sent.append(message)

        async with fresh_app.router.lifespan_context(fresh_app):
            await fresh_app.state.sse_transport(scope, receive, send)
            assert sent[0]["status"] == status
            assert await fresh_app.state.execution_registry.counts() == (0, 0)

    asyncio.run(asyncio.wait_for(exercise(), 5))


@pytest.mark.parametrize("trigger", ["cancel-read", "cancel-close", "shutdown", "budget-exhausted", "failed-close"])
def test_cancelled_real_p02_hands_physical_close_to_registry(trigger, monkeypatch):
    async def exercise():
        registry, reservation = await reserve(CONTEXT, asyncio.get_running_loop().time)
        transport = httpx.AsyncHTTPTransport(retries=0)
        physical_failure = trigger == "failed-close"
        already_closing = trigger in {"cancel-close", "failed-close"}
        network = Http11Network(read="network_error" if already_closing else "block", close="blocked")
        release = asyncio.Event()

        class CloseGate:
            async def wait(self):
                await release.wait()
                if physical_failure:
                    raise OSError("synthetic physical close failure")

        network.release_close = CloseGate()
        transport._pool._network_backend = network
        provider = ScriptedProvider([proposals("sales-1")])
        shutdown_task = None
        async with httpx.AsyncClient(base_url=ORIGIN, transport=transport) as client:
            worker = AgentWorker(lambda: provider, P02Client(client, AUTH), registry)
            task = await registry.start_task(reservation, lambda: worker.run(reservation, CONTEXT, grant=GRANT))
            try:
                await (network.closing if already_closing else network.reading).wait()
                if trigger in {"shutdown", "budget-exhausted"}:
                    if trigger == "budget-exhausted":
                        monkeypatch.setattr("app.execution.execution_registry.CLEANUP_BUDGET_SECONDS", 0)
                    shutdown_task = asyncio.create_task(registry.shutdown())
                else:
                    await registry.request_cancel(reservation)
                with pytest.raises(asyncio.CancelledError):
                    await task
                await network.closing.wait()
                await registry.request_cancel(reservation)
                snapshot = await registry.snapshot(reservation)
                assert snapshot.slot_held and snapshot.resources == (ResourceKind.TOOL_CONNECTION,)
                entry = registry._entries[reservation.execution_id]
                resource, = entry.resources.values()
                observer = resource.close_observer
                assert observer is not None and not observer.done() and not network.closed
                if trigger == "budget-exhausted":
                    report = await shutdown_task
                    assert report.active_slots == 1 and report.pending_tasks >= 1 and report.unconfirmed_resources >= 1
                    current = await registry.shutdown_report()
                    assert (current.active_slots, current.pending_tasks, current.unconfirmed_resources) == (1, 1, 1)
                    assert resource.close_observer is observer
                if trigger == "shutdown":
                    assert not shutdown_task.done()
                release.set()
                await observer
                if shutdown_task is not None:
                    await shutdown_task
                report = await registry.shutdown_report()
                retained = int(physical_failure)
                assert (report.active_slots, report.pending_tasks, report.unconfirmed_resources) == (retained, 0, retained)
                assert network.closed is not physical_failure
                assert (network.connects, network.posts, network.physical_closes) == (1, 1, 1)
                assert len(provider.budgets) == 1
            finally:
                release.set()
                if not task.done():
                    task.cancel()
                    await asyncio.gather(task, return_exceptions=True)

    asyncio.run(asyncio.wait_for(exercise(), 6))


def test_real_lifespan_defers_pool_close_beyond_shutdown_budget(configured_environment, monkeypatch):
    monkeypatch.setenv("J01_WORKER_MODE", "real")
    monkeypatch.setenv("LLM_PROVIDER", "qwen")
    monkeypatch.setenv("LLM_API_KEY", "synthetic-mode-test")
    monkeypatch.setenv("JAVA_INTERNAL_BASE_URL", ORIGIN)
    monkeypatch.setattr("app.execution.execution_registry.CLEANUP_BUDGET_SECONDS", 0)
    monkeypatch.setattr("app.main.QwenProvider", lambda _: ScriptedProvider([proposals("sales-1")]))

    async def exercise():
        network = Http11Network(read="block", close="blocked")
        pool_closing, release_pool, pool_closed = (asyncio.Event() for _ in range(3))

        class TrackedTransport(httpx.AsyncHTTPTransport):
            async def __aexit__(self, *args):
                assert network.closed
                pool_closing.set()
                await release_pool.wait()
                await super().__aexit__(*args)
                pool_closed.set()

        transport = TrackedTransport(retries=0)
        transport._pool._network_backend = network
        monkeypatch.setattr("app.main.httpx.AsyncHTTPTransport", lambda **_: transport)
        fresh_app = FastAPI(lifespan=lifespan)
        try:
            async with fresh_app.router.lifespan_context(fresh_app):
                registry = fresh_app.state.execution_registry
                reservation = await registry.reserve(CONTEXT.execution_id)
                issued = await registry.begin_p01(reservation)
                await registry.confirm_closed(issued)
                await registry.start_running(reservation, CONTEXT)
                worker = fresh_app.state.execution_orchestrator._agent_worker
                task = await registry.start_task(reservation, lambda: worker.run(reservation, CONTEXT, grant=GRANT))
                await network.reading.wait()
            with pytest.raises(asyncio.CancelledError):
                await task
            await network.closing.wait()
            assert not pool_closed.is_set() and not network.closed
            assert fresh_app.state.execution_registry is registry
            snapshot = await registry.snapshot(reservation)
            assert snapshot.resources == (ResourceKind.TOOL_CONNECTION,) and snapshot.slot_held
            waiting = await registry.shutdown_report()
            assert waiting.shared_pool_state is SharedPoolState.WAITING and waiting.pending_tool_closures == 1
            assert waiting.unconfirmed_resources == 2
            network.release_close.set()
            await pool_closing.wait()
            closing = await registry.shutdown_report()
            assert closing.shared_pool_state is SharedPoolState.CLOSING and closing.pending_shared_pool_close
            assert (closing.active_slots, closing.pending_tasks, closing.unconfirmed_resources) == (0, 1, 1)
            pool_task = registry._java_pool.task
            assert not pool_task.done() and not pool_task.cancelling()
            assert fresh_app.state.java_http_client is registry._java_pool.owner and not pool_closed.is_set()
        finally:
            network.release_close.set()
            release_pool.set()
        await pool_task
        assert network.physical_closes == 1
        report = await registry.shutdown_report()
        assert (report.active_slots, report.pending_tasks, report.unconfirmed_resources) == (0, 0, 0)
        assert report.shared_pool_state is SharedPoolState.CLOSED
        assert not hasattr(fresh_app.state, "execution_registry") and not hasattr(fresh_app.state, "java_http_client")

    asyncio.run(asyncio.wait_for(exercise(), 6))


def test_cancel_after_confirmed_p02_close_does_not_hold_a_tool_lease():
    async def exercise():
        registry, reservation = await reserve(CONTEXT, asyncio.get_running_loop().time)
        network = Http11Network(read="success", close="ok")
        transport = httpx.AsyncHTTPTransport(retries=0)
        transport._pool._network_backend = network
        next_model = asyncio.Event()

        class Provider(ScriptedProvider):
            async def complete(self, *args, **kwargs):
                if self.budgets:
                    next_model.set()
                    await asyncio.Event().wait()
                return await super().complete(*args, **kwargs)

        async with httpx.AsyncClient(base_url=ORIGIN, transport=transport) as client:
            worker = AgentWorker(lambda: Provider([proposals("sales-1")]), P02Client(client, AUTH), registry)
            task = await registry.start_task(reservation, lambda: worker.run(reservation, CONTEXT, grant=GRANT))
            try:
                await next_model.wait()
                assert network.closed and network.physical_closes == 1
                assert ResourceKind.TOOL_CONNECTION not in (await registry.snapshot(reservation)).resources
                await registry.request_cancel(reservation)
                with pytest.raises(asyncio.CancelledError):
                    await task
                report = await registry.shutdown_report()
                assert (report.active_slots, report.pending_tasks, report.unconfirmed_resources) == (0, 0, 0)
                assert network.posts == 1
            finally:
                if not task.done():
                    task.cancel()
                    await asyncio.gather(task, return_exceptions=True)

    asyncio.run(asyncio.wait_for(exercise(), 5))


@pytest.mark.parametrize("terminal", [CleanupStatus.CLOSED, CleanupStatus.UNCONFIRMED])
def test_real_sse_disconnect_preserves_model_after_registry_shutdown_budget(terminal, monkeypatch):
    monkeypatch.setattr("app.execution.execution_registry.CLEANUP_BUDGET_SECONDS", 0)

    async def exercise():
        provider = LateProvider(terminal=terminal)
        async with stack(provider=provider) as lane:
            prepared = None

            class InternalPreflight:
                async def prepare(self, request, *, receiver, **kwargs):
                    nonlocal prepared
                    prepared = await lane.preflight.prepare(request, receiver=lane.receiver, **kwargs)
                    return prepared

            disconnect = asyncio.Event()
            request = incoming(receive_disconnect=disconnect)
            buffers = EventBufferManager(lane.registry)
            transport = SSETransport(lane.registry, buffers, InternalPreflight(), real_validation=True)
            sent = []

            async def send(frame):
                sent.append(frame)

            session = asyncio.create_task(transport(request.scope, request.receive, send))
            try:
                await provider.complete_entered.wait()
                initial = await lane.registry.snapshot(prepared.reservation)
                assert {ResourceKind.MODEL_CONNECTION, ResourceKind.CONNECTION} <= set(initial.resources)
                disconnect.set()
                await session
                assert prepared.task.cancelled()
                await provider.observer_entered.wait()
                transport.stopping = True
                await transport.reap()
                assert (await lane.registry.snapshot(prepared.reservation)).resources == (ResourceKind.MODEL_CONNECTION,)
                report = await lane.registry.shutdown()
                assert (report.active_slots, report.pending_tasks, report.unconfirmed_resources) == (1, 1, 1)
                provider.close_ready.set()
                await lane.registry.observed.wait()
                report = await lane.registry.shutdown_report()
                retained = int(terminal is CleanupStatus.UNCONFIRMED)
                assert (report.active_slots, report.pending_tasks, report.unconfirmed_resources) == (retained, 0, retained)
                assert lane.sent == [P01] and not lane.results
                assert all(b"event: done" not in frame.get("body", b"") for frame in sent)
            finally:
                provider.close_ready.set()
                if not session.done():
                    session.cancel()
                    await asyncio.gather(session, return_exceptions=True)

    asyncio.run(asyncio.wait_for(exercise(), 5))


def test_completed_model_answer_is_withheld_until_close_evidence(caplog):
    class PendingResult(LateProvider):
        async def complete(self, *_args, **_kwargs):
            return FINAL

    async def exercise():
        provider = PendingResult()
        async with stack(context={**CONTEXT.model_dump(), "question": "你好"}, provider=provider) as lane:
            prepared = await lane.preflight.prepare(incoming(body={**BODY, "question": "你好"}),
                                                    receiver=lane.receiver, worker_mode=WorkerMode.REAL)
            await prepared.start()
            try:
                with pytest.raises(ExecutionFailed) as error:
                    await prepared.wait()
                assert GRANT not in str(error.value) and error.value.__context__ is None
                await provider.observer_entered.wait()
                assert (await lane.registry.snapshot(prepared.reservation)).resources == (ResourceKind.MODEL_CONNECTION,)
                assert lane.sent == [P01] and not lane.results
            finally:
                provider.close_ready.set()
            await lane.registry.observed.wait()
            assert (await lane.registry.snapshot(prepared.reservation)).resources == () and not lane.results

    asyncio.run(asyncio.wait_for(exercise(), 5))
    assert GRANT not in caplog.text


@pytest.mark.parametrize("close_receipt", [True, False, None])
def test_p02_receipt_is_independent_of_model_and_sse_closure(close_receipt):
    async def exercise():
        provider = ScriptedProvider([proposals("sales-1")])
        registry, reservation = await reserve(CONTEXT, asyncio.get_running_loop().time)
        downstream = await registry.own_resource(reservation, ResourceKind.CONNECTION)

        class RefusedP02:
            async def fetch_sales_summary(self, *_args, **_kwargs):
                _kwargs["close_receipt"].connection = P02ConnectionState.ESTABLISHED
                failure = P02Error(P02FailureKind.UNAVAILABLE)
                failure.response_closed = close_receipt
                raise failure

        worker = AgentWorker(lambda: provider, RefusedP02(), registry)
        with pytest.raises(AgentWorkerError, match="TOOL_UNAVAILABLE"):
            await worker.run(reservation, CONTEXT, grant=GRANT)
        assert provider.cleanup_status is CleanupStatus.CLOSED
        await registry.confirm_closed(downstream)
        await registry.abandon(reservation)
        expected = () if close_receipt is True else (ResourceKind.TOOL_CONNECTION,)
        assert (await registry.snapshot(reservation)).resources == expected
        assert await registry.return_slot(reservation) is (close_receipt is True)

    asyncio.run(asyncio.wait_for(exercise(), 5))


def test_observer_and_leases_are_idempotent_and_do_not_release_other_kinds():
    async def exercise():
        registry = ObservedRegistry()
        reservation = await registry.reserve(CONTEXT.execution_id)
        issued = await registry.begin_p01(reservation)
        await registry.confirm_closed(issued)
        await registry.start_running(reservation, CONTEXT)
        downstream = await registry.own_resource(reservation, ResourceKind.CONNECTION, exclusive=True)
        model = await registry.own_resource(reservation, ResourceKind.MODEL_CONNECTION, exclusive=True)
        tool = await registry.own_resource(reservation, ResourceKind.TOOL_CONNECTION, exclusive=True)
        for lease in (downstream, model, tool):
            with pytest.raises(InvalidTransition, match="exclusive"):
                await registry.own_resource(reservation, lease.kind, exclusive=True)
        ready = asyncio.Event()
        observations = 0

        async def proof():
            nonlocal observations
            observations += 1
            await ready.wait()
            return True

        await asyncio.gather(registry.observe_model_close(model, proof), registry.observe_model_close(model, proof))
        await registry.request_cancel(reservation)
        await registry.confirm_closed(downstream)
        ready.set()
        await registry.observed.wait()
        assert observations == 1 and not await registry.return_slot(reservation)
        assert (await registry.snapshot(reservation)).resources == (ResourceKind.TOOL_CONNECTION,)
        await registry.observe_model_close(model, proof)
        await registry.confirm_closed(tool)
        await registry.confirm_closed(tool)
        assert await registry.return_slot(reservation)
        assert await registry.counts() == (0, 1)

    asyncio.run(asyncio.wait_for(exercise(), 5))


def test_failed_close_observer_preserves_lease_and_sanitizes_error(caplog):
    async def exercise():
        registry = ObservedRegistry()
        reservation = await registry.reserve(CONTEXT.execution_id)
        model = await registry.own_resource(reservation, ResourceKind.MODEL_CONNECTION, exclusive=True)

        async def proof():
            raise OSError(GRANT)

        await registry.observe_model_close(model, proof)
        await registry.observed.wait()
        report = await registry.shutdown()
        assert report.pending_tasks == 0 and report.active_slots == report.unconfirmed_resources == 1
        assert not await registry.return_slot(reservation)

    asyncio.run(asyncio.wait_for(exercise(), 5))
    assert "Model resource cleanup unconfirmed" in caplog.text and GRANT not in caplog.text


def test_application_shutdown_retains_started_model_cleanup(configured_environment, monkeypatch):
    monkeypatch.setattr("app.execution.execution_registry.CLEANUP_BUDGET_SECONDS", 0)

    async def exercise():
        provider = LateProvider()
        registry = ObservedRegistry()
        monkeypatch.setattr("app.main.ExecutionRegistry", lambda: registry)
        try:
            async with app.router.lifespan_context(app):
                reservation = await registry.reserve(CONTEXT.execution_id)
                issued = await registry.begin_p01(reservation)
                await registry.confirm_closed(issued)
                await registry.start_running(reservation, CONTEXT)
                worker = AgentWorker(lambda: provider, None, registry)
                task = await registry.start_task(reservation, lambda: worker.run(reservation, CONTEXT, grant=GRANT))
                await provider.complete_entered.wait()
            with pytest.raises(asyncio.CancelledError):
                await task
            await provider.observer_entered.wait()
            assert app.state.execution_registry is registry
            assert (await registry.shutdown_report()).active_slots == 1
            provider.close_ready.set()
            await registry.observed.wait()
            assert (await registry.shutdown_report()).active_slots == 0
        finally:
            provider.close_ready.set()
            if hasattr(app.state, "execution_registry"):
                del app.state.execution_registry
            if hasattr(app.state, "sse_transport"):
                del app.state.sse_transport

    asyncio.run(asyncio.wait_for(exercise(), 5))


async def start_shutdown_worker(registry, provider, *, execution_id=CONTEXT.execution_id):
    context = CONTEXT.model_copy(update={"execution_id": execution_id})
    reservation = await registry.reserve(execution_id)
    issued = await registry.begin_p01(reservation)
    await registry.confirm_closed(issued)
    await registry.start_running(reservation, context)
    worker = AgentWorker(lambda: provider, None, registry)
    task = await registry.start_task(reservation, lambda: worker.run(reservation, context, grant=GRANT))
    return reservation, task


@pytest.mark.parametrize("expire", [False, True], ids=["close-before-deadline", "close-after-deadline"])
def test_shutdown_lifespan_waits_for_model_observer_registered_after_cancel(configured_environment, monkeypatch, expire):
    async def exercise():
        model_started, close_started, release_close = (asyncio.Event() for _ in range(3))
        app_started, stop_app, observer_waited = (asyncio.Event() for _ in range(3))
        registry = ObservedRegistry()
        fresh_app = FastAPI(lifespan=lifespan)
        monkeypatch.setattr("app.main.ExecutionRegistry", lambda: registry)

        async def model(_request):
            model_started.set()
            await asyncio.Event().wait()

        class Transport(httpx2.MockTransport):
            async def aclose(self):
                close_started.set()
                await release_close.wait()

        provider = QwenProvider(LLMSettings("synthetic-key"), transport=Transport(model))
        real_wait = asyncio.wait

        async def wait(tasks, *, timeout=None, return_when=asyncio.ALL_COMPLETED):
            if any(isinstance(task, asyncio.Task) and task.get_name() == "agent-model-close-observer" for task in tasks):
                observer_waited.set()
            return await real_wait(tasks, timeout=timeout, return_when=return_when)

        monkeypatch.setattr("app.execution.execution_registry.asyncio.wait", wait)

        async def serve():
            async with fresh_app.router.lifespan_context(fresh_app):
                app_started.set()
                await stop_app.wait()

        server = asyncio.create_task(serve())
        waited = asyncio.create_task(observer_waited.wait())
        try:
            await app_started.wait()
            reservation, worker = await start_shutdown_worker(registry, provider)
            tool = await registry.own_resource(reservation, ResourceKind.TOOL_CONNECTION) if expire else None
            await model_started.wait()
            assert provider.cleanup_status is CleanupStatus.OPEN
            stop_app.set()
            completed, _ = await real_wait({server, waited}, return_when=asyncio.FIRST_COMPLETED)
            assert completed == {waited}, "lifespan returned before waiting on the new model observer"
            assert worker.cancelled() and worker.cancelling() == 1 and close_started.is_set()
            assert provider.cleanup_status is CleanupStatus.PENDING
            if expire:
                await server
                assert fresh_app.state.execution_registry is registry
                assert provider.cleanup_status is CleanupStatus.PENDING
                report = await registry.shutdown_report()
                assert (report.active_slots, report.pending_tasks, report.unconfirmed_resources) == (1, 1, 3)
                assert report.pending_model_closures == 1 and report.shared_pool_state is SharedPoolState.WAITING
                entry = registry._entries[reservation.execution_id]
                observer, = (resource.close_observer for resource in entry.resources.values()
                             if resource.kind is ResourceKind.MODEL_CONNECTION)
                assert not observer.done() and not observer.cancelling()

            release_close.set()
            await registry.observed.wait()
            await server
            assert provider.cleanup_status is CleanupStatus.CLOSED
            if expire:
                assert (await registry.snapshot(reservation)).resources == (ResourceKind.TOOL_CONNECTION,)
                assert not await registry.return_slot(reservation)
                await registry.confirm_closed(tool)
                await registry.confirm_closed(tool)
            assert (await registry.shutdown_report()).active_slots == 0
        finally:
            release_close.set()
            stop_app.set()
            waited.cancel()
            await asyncio.gather(server, waited, return_exceptions=True)
            await provider.wait_closed()

    asyncio.run(asyncio.wait_for(exercise(), 8))


@pytest.mark.parametrize("preexisting", [False, True], ids=["two-late-observers", "with-preexisting-observer"])
def test_shutdown_waits_for_multiple_model_observers_with_one_deadline(monkeypatch, preexisting):
    async def exercise():
        clock = FakeClock()
        registry = ObservedRegistry(monotonic=clock)
        providers = [LateProvider(), LateProvider()]
        executions = [await start_shutdown_worker(registry, provider, execution_id=str(index))
                      for index, provider in enumerate(providers, 1)]
        release_existing = asyncio.Event()
        if preexisting:
            reservation = await registry.reserve("3")
            lease = await registry.own_resource(reservation, ResourceKind.MODEL_CONNECTION)

            async def proof():
                await release_existing.wait()
                return True

            await registry.observe_model_close(lease, proof)
        for provider in providers:
            await provider.complete_entered.wait()

        real_wait = asyncio.wait
        batches = asyncio.Queue()

        async def wait(tasks, *, timeout):
            batches.put_nowait((tasks, timeout))
            return await real_wait(tasks, timeout=timeout)

        monkeypatch.setattr("app.execution.execution_registry.asyncio.wait", wait)
        shutdown = asyncio.create_task(registry.shutdown())
        try:
            initial, budget = await batches.get()
            workers = {task for _, task in executions}
            assert workers <= initial and len(initial - workers) == int(preexisting)
            assert budget == 5
            clock.advance(2)
            release_existing.set()
            waiting, budget = await batches.get()
            assert len(waiting) == 2
            assert {task.get_name() for task in waiting} == {"agent-model-close-observer"}
            assert budget == 3 and all(task.cancelled() and task.cancelling() == 1 for task in workers)

            registry.observed.clear()
            providers[0].close_ready.set()
            await registry.observed.wait()
            assert (await registry.snapshot(executions[0][0])).resources == ()
            assert (await registry.snapshot(executions[1][0])).resources == (ResourceKind.MODEL_CONNECTION,)
            assert not shutdown.done()
            providers[1].close_ready.set()
            report = await shutdown
            assert (report.active_slots, report.pending_tasks, report.unconfirmed_resources) == (0, 0, 0)
        finally:
            release_existing.set()
            for provider in providers:
                provider.close_ready.set()
            await shutdown

    asyncio.run(asyncio.wait_for(exercise(), 6))
