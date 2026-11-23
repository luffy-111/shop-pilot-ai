import asyncio
import socket

import httpcore
import httpx
import pytest
from fastapi import FastAPI
from httpcore._backends.anyio import AnyIOBackend

from app.clients.p02_client import P02Client, P02ConnectionState
from app.execution.execution_registry import (
    ACTIVE_EXECUTION_LIMIT, ExecutionRegistry, ResourceKind, SharedPoolState,
)
from app.main import lifespan
from app.workers.agent_worker import AgentWorker, AgentWorkerError
from test_agent_worker import AUTH, CONTEXT, GRANT, ORIGIN, ScriptedProvider, proposals
from test_p02_client import Http11Network


class ObservedP02(P02Client):
    async def fetch_sales_summary(self, *args, **kwargs):
        self.receipt = kwargs["close_receipt"]
        return await super().fetch_sales_summary(*args, **kwargs)


async def launch(registry, client, execution_id):
    context = CONTEXT.model_copy(update={"execution_id": execution_id})
    reservation = await registry.reserve(execution_id)
    p01 = await registry.begin_p01(reservation)
    await registry.confirm_closed(p01)
    await registry.start_running(reservation, context)
    p02 = ObservedP02(client, AUTH)
    worker = AgentWorker(lambda: ScriptedProvider([proposals("sales-1")]), p02, registry)
    task = await registry.start_task(reservation, lambda: worker.run(reservation, context, grant=GRANT))
    return reservation, task, p02


@pytest.mark.parametrize(("error", "code", "count"), [
    (ConnectionRefusedError(), "TOOL_UNAVAILABLE", ACTIVE_EXECUTION_LIMIT),
    (socket.gaierror(socket.EAI_NONAME, "synthetic DNS failure"), "TOOL_UNAVAILABLE", 1),
    (httpcore.ConnectTimeout(), "TOOL_TIMEOUT", 1),
])
def test_confirmed_dial_failure_restores_capacity(error, code, count):
    class FailedDial(httpcore.AsyncMockBackend):
        attempts = 0
        established = []

        async def connect_tcp(self, *args, **kwargs):
            self.attempts += 1
            if isinstance(error, httpcore.ConnectTimeout):
                raise httpcore.ConnectTimeout()
            raise httpcore.ConnectError() from error

    async def exercise():
        registry = ExecutionRegistry()
        transport = httpx.AsyncHTTPTransport(retries=0, trust_env=False)
        backend = FailedDial([])
        transport._pool._network_backend = backend
        async with httpx.AsyncClient(base_url=ORIGIN, transport=transport) as client:
            for index in range(count):
                reservation, task, p02 = await launch(registry, client, str(701 + index))
                with pytest.raises(AgentWorkerError) as failure:
                    await task
                assert failure.value.code == code
                await registry.reconcile(reservation)
                assert p02.receipt.connection is P02ConnectionState.NOT_ESTABLISHED
                assert (await registry.snapshot(reservation)).resources == ()
                assert (await registry.counts())[0] == 0
                assert not transport._pool.connections
            assert backend.attempts == count and backend.established == []
            assert (await registry.reserve("999")).execution_id == "999"

    asyncio.run(asyncio.wait_for(exercise(), 3))


@pytest.mark.parametrize("failure", ["read_timeout", "tls_failure"])
def test_established_connection_failure_keeps_unconfirmed_lease(failure):
    class FailedTLS(httpcore.AsyncMockStream):
        async def start_tls(self, *args, **kwargs):
            raise httpcore.ConnectError("synthetic handshake failure on established TCP")

    class TLSBackend(httpcore.AsyncMockBackend):
        connected = False

        async def connect_tcp(self, *args, **kwargs):
            self.connected = True
            return FailedTLS([])

    async def exercise():
        registry = ExecutionRegistry()
        transport = httpx.AsyncHTTPTransport(retries=0, trust_env=False)
        if failure == "tls_failure":
            wire = TLSBackend([])
        else:
            wire = Http11Network(read="socket_timeout", close="error")
        transport._pool._network_backend = wire
        origin = "https://java.test" if failure == "tls_failure" else ORIGIN
        async with httpx.AsyncClient(base_url=origin, transport=transport) as client:
            reservation, task, p02 = await launch(registry, client, "701")
            with pytest.raises(AgentWorkerError):
                await task
            await registry.reconcile(reservation)
            assert p02.receipt.connection is P02ConnectionState.ESTABLISHED and not p02.receipt.releasable
            if failure == "tls_failure":
                assert wire.connected
            else:
                assert wire.connects == 1 and wire.close_exited.is_set() and not wire.closed
            snapshot = await registry.snapshot(reservation)
            assert snapshot.resources == (ResourceKind.TOOL_CONNECTION,) and snapshot.slot_held

    asyncio.run(asyncio.wait_for(exercise(), 3))


def test_accepted_http11_connection_is_retained_if_local_close_after_peer_disconnect_fails():
    async def exercise():
        accepted, disconnected, local_close_attempted = (asyncio.Event() for _ in range(3))
        stream = None

        async def receive(reader, writer):
            accepted.set()
            try:
                await reader.readuntil(b"\r\n\r\n")
                writer.write(b"HTTP/1.1 200 OK\r\nContent-Type: application/json\r\nContent-Length: 10\r\n\r\n{")
                await writer.drain()
            finally:
                writer.close()
                await writer.wait_closed()
                disconnected.set()

        class UnconfirmedClose(httpcore.AsyncNetworkStream):
            async def read(self, max_bytes, timeout=None):
                return await stream.read(max_bytes, timeout)

            async def write(self, buffer, timeout=None):
                await stream.write(buffer, timeout)

            async def aclose(self):
                local_close_attempted.set()
                raise OSError("synthetic failure of verified local close")

        class LocalBackend(AnyIOBackend):
            async def connect_tcp(self, **kwargs):
                nonlocal stream
                assert kwargs["host"] == "127.0.0.1"
                stream = await super().connect_tcp(**kwargs)
                return UnconfirmedClose()

        server = await asyncio.start_server(receive, "127.0.0.1", 0)
        async with server:
            transport = httpx.AsyncHTTPTransport(retries=0, trust_env=False)
            transport._pool._network_backend = LocalBackend()
            origin = f"http://127.0.0.1:{server.sockets[0].getsockname()[1]}"
            registry = ExecutionRegistry()
            try:
                async with httpx.AsyncClient(base_url=origin, transport=transport) as client:
                    reservation, task, p02 = await launch(registry, client, "701")
                    with pytest.raises(AgentWorkerError):
                        await task
                    await disconnected.wait()
                    assert accepted.is_set() and local_close_attempted.is_set()
                    assert p02.receipt.connection is P02ConnectionState.ESTABLISHED and not p02.receipt.releasable
                    snapshot = await registry.snapshot(reservation)
                    assert snapshot.resources == (ResourceKind.TOOL_CONNECTION,) and snapshot.slot_held
            finally:
                if stream is not None:
                    await stream.aclose()

    asyncio.run(asyncio.wait_for(exercise(), 3))


def test_cancel_during_dial_without_evidence_remains_unknown():
    async def exercise():
        dialing = asyncio.Event()

        class PendingDial(httpcore.AsyncMockBackend):
            async def connect_tcp(self, *args, **kwargs):
                dialing.set()
                await asyncio.Event().wait()

        registry = ExecutionRegistry()
        transport = httpx.AsyncHTTPTransport(retries=0, trust_env=False)
        transport._pool._network_backend = PendingDial([])
        async with httpx.AsyncClient(base_url=ORIGIN, transport=transport) as client:
            reservation, task, p02 = await launch(registry, client, "701")
            await dialing.wait()
            await registry.request_cancel(reservation)
            await registry.request_cancel(reservation)
            with pytest.raises(asyncio.CancelledError):
                await task
            report = await registry.shutdown()
            assert p02.receipt.connection is P02ConnectionState.UNKNOWN and not p02.receipt.releasable
            assert (await registry.snapshot(reservation)).resources == (ResourceKind.TOOL_CONNECTION,)
            assert (report.active_slots, report.pending_tool_closures, report.unconfirmed_resources) == (1, 0, 1)

    asyncio.run(asyncio.wait_for(exercise(), 3))


@pytest.mark.parametrize("slow", [False, True], ids=["idle-close", "past-budget"])
def test_lifespan_owns_idle_http11_pool_until_physical_close(configured_environment, monkeypatch, slow):
    monkeypatch.setenv("J01_WORKER_MODE", "real")
    monkeypatch.setenv("LLM_PROVIDER", "qwen")
    monkeypatch.setenv("LLM_API_KEY", "synthetic-phase09-no-network")
    if slow:
        monkeypatch.setattr("app.execution.execution_registry.CLEANUP_BUDGET_SECONDS", 0.03)

    async def exercise():
        peer_eof, pool_closing, release_close, app_ready, stop_app = (asyncio.Event() for _ in range(5))
        pool_calls = 0

        async def receive(reader, writer):
            try:
                await reader.readuntil(b"\r\n\r\n")
                writer.write(b"HTTP/1.1 200 OK\r\nContent-Length: 2\r\n\r\n{}")
                await writer.drain()
                assert await reader.read() == b""
                peer_eof.set()
            finally:
                writer.close()
                await writer.wait_closed()

        class GatedTransport(httpx.AsyncHTTPTransport):
            async def __aexit__(self, *args):
                nonlocal pool_calls
                pool_calls += 1
                pool_closing.set()
                await release_close.wait()
                await super().__aexit__(*args)
                await peer_eof.wait()

        server = await asyncio.start_server(receive, "127.0.0.1", 0)
        async with server:
            monkeypatch.setenv("JAVA_INTERNAL_BASE_URL", f"http://127.0.0.1:{server.sockets[0].getsockname()[1]}")
            transport = GatedTransport(retries=0, trust_env=False)
            monkeypatch.setattr("app.main.httpx.AsyncHTTPTransport", lambda **_: transport)
            app = FastAPI(lifespan=lifespan)

            async def serve():
                async with app.router.lifespan_context(app):
                    app_ready.set()
                    await stop_app.wait()

            owner = asyncio.create_task(serve())
            try:
                await app_ready.wait()
                registry, client = app.state.execution_registry, app.state.java_http_client
                assert (await client.get("/keepalive")).content == b"{}"
                assert len(transport._pool.connections) == 1
                if not slow:
                    release_close.set()
                stop_app.set()
                await pool_closing.wait()
                if slow:
                    # lifespan 的有界返回独立于物理关闭，不用 wait_for 取消关闭任务。
                    done, _ = await asyncio.wait({owner}, timeout=0.15)
                    assert done == {owner} and not peer_eof.is_set()
                    assert app.state.execution_registry is registry and app.state.java_http_client is client
                    report = await registry.shutdown_report()
                    close = registry._java_pool.task
                    assert registry._java_pool.owner is client and not close.done() and not close.cancelling()
                    assert (report.active_slots, report.pending_tasks, report.unconfirmed_resources) == (0, 1, 1)
                    assert report.shared_pool_state is SharedPoolState.CLOSING and report.pending_shared_pool_close
                    # 让物理关闭保持至少 150 ms，之后再交还真实关闭确认。
                    await asyncio.sleep(0.15)
                    assert not close.done() and not peer_eof.is_set()
                    release_close.set()
                    await asyncio.shield(close)
                await owner
                report = await registry.shutdown_report()
                assert pool_calls == 1 and peer_eof.is_set()
                assert report.shared_pool_state is SharedPoolState.CLOSED and not report.pending_shared_pool_close
                assert (report.pending_tasks, report.unconfirmed_resources) == (0, 0)
                assert not hasattr(app.state, "java_http_client") and not hasattr(app.state, "execution_registry")
            finally:
                release_close.set()
                stop_app.set()
                await owner

    asyncio.run(asyncio.wait_for(exercise(), 4))


@pytest.mark.parametrize("close_fails", [False, True], ids=["still-pending", "physical-close-failure"])
def test_concurrent_shutdown_spends_one_deadline_and_closes_only_once(monkeypatch, close_fails):
    monkeypatch.setattr("app.execution.execution_registry.CLEANUP_BUDGET_SECONDS", 0.03)

    async def exercise():
        registry = ExecutionRegistry()
        owner = object()
        entered, release, physical_closed = (asyncio.Event() for _ in range(3))
        calls = 0

        async def close():
            nonlocal calls
            calls += 1
            entered.set()
            await release.wait()
            if close_fails:
                raise OSError("synthetic close failure")
            physical_closed.set()

        registry.own_java_http_pool(owner, close)
        first = asyncio.create_task(registry.shutdown())
        await entered.wait()
        deadline = registry._shutdown_deadline
        second = asyncio.create_task(registry.shutdown())
        try:
            reports = await asyncio.gather(first, second)
            assert registry._shutdown_deadline == deadline and calls == 1
            assert all(report.pending_shared_pool_close and report.unconfirmed_resources == 1 for report in reports)
            close_task = registry._java_pool.task
            assert not close_task.done() and not close_task.cancelling() and not physical_closed.is_set()
            assert registry._java_pool.owner is owner
            assert (await registry.shutdown()).pending_shared_pool_close
        finally:
            release.set()
            await registry._java_pool.task
        report = await registry.shutdown()
        assert calls == 1 and not report.pending_shared_pool_close
        if close_fails:
            assert report.shared_pool_state is SharedPoolState.UNCONFIRMED and report.unconfirmed_resources == 1
            assert registry._java_pool.owner is owner and not physical_closed.is_set()
        else:
            assert report.shared_pool_state is SharedPoolState.CLOSED and report.unconfirmed_resources == 0
            assert registry._java_pool.owner is None and physical_closed.is_set()

    asyncio.run(asyncio.wait_for(exercise(), 3))


def test_duplicate_tool_close_does_not_bypass_p01_or_start_pool_twice():
    async def exercise():
        registry = ExecutionRegistry()
        reservation = await registry.reserve("701")
        p01 = await registry.begin_p01(reservation)
        tool = await registry.own_resource(reservation, ResourceKind.TOOL_CONNECTION)
        closed, tool_confirmed = asyncio.Event(), asyncio.Event()
        pool_attempts = 0

        async def prove_tool_closed():
            await tool_confirmed.wait()
            return True

        async def close_pool():
            nonlocal pool_attempts
            pool_attempts += 1
            closed.set()

        registry.own_java_http_pool(object(), close_pool)
        await registry.observe_tool_close(tool, prove_tool_closed)
        await registry.observe_tool_close(tool, prove_tool_closed)
        tool_confirmed.set()
        report = await registry.shutdown()
        assert report.shared_pool_state is SharedPoolState.WAITING and not closed.is_set()
        assert (await registry.snapshot(reservation)).resources == (ResourceKind.P01_REQUEST,)
        await registry.observe_tool_close(tool, prove_tool_closed)
        await registry.confirm_closed(p01)
        await registry.confirm_closed(p01)
        await closed.wait()
        report = await registry.shutdown()
        assert pool_attempts == 1 and report.shared_pool_state is SharedPoolState.CLOSED
        assert (report.active_slots, report.pending_tasks, report.unconfirmed_resources) == (0, 0, 0)

    asyncio.run(asyncio.wait_for(exercise(), 3))
