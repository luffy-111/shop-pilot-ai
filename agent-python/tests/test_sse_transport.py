import asyncio
from contextlib import asynccontextmanager
import json

import httpx
import pytest

from app.transport.event_buffer import BackpressureTimeout, EventBuffer, EventBufferManager
from app.execution.execution_orchestrator import ExecutionOrchestrator
from app.execution.execution_registry import ExecutionState, ResourceKind
from app.core.internal_auth import InternalServiceAuth
from app.api.j01 import J01Preflight
from app.core.settings import Settings
from app.transport.sse_transport import SSETransport
from app.schemas import P01Context
from test_execution_orchestrator import FakeClock, ObservedRegistry, ObservedWorker, run_async
from test_j01 import body
from test_j01_http import HEADERS, INCOMING_KEY, OUTGOING_KEY, REJECTIONS, assert_error, rejection


@asynccontextmanager
async def environment(success_response, *, worker=None, handler=None, delay=None):
    clock = FakeClock()
    registry = ObservedRegistry(clock)
    buffers = EventBufferManager(registry, monotonic=clock)
    worker = worker or ObservedWorker()
    calls = []

    async def java(request):
        calls.append(request)
        if handler is not None:
            return await handler(request)
        return httpx.Response(200, json=success_response, headers={"x-request-id": success_response["requestId"]})

    async def idle(seconds):
        assert seconds == 15
        await asyncio.Event().wait()

    async with httpx.AsyncClient(base_url="http://java.test", transport=httpx.MockTransport(java)) as client:
        from app.clients.p01_client import P01Client
        auth = InternalServiceAuth(Settings(OUTGOING_KEY, INCOMING_KEY, "http://java.test"))
        preflight = J01Preflight(auth, ExecutionOrchestrator(registry, P01Client(client, auth), worker=worker))
        transport = SSETransport(registry, buffers, preflight, monotonic=clock, delay=delay or idle)
        yield transport, registry, buffers, clock, worker, calls
        await registry.shutdown()
        await transport.reap()
        if transport._reaper is not None:
            await transport._reaper
        assert (await buffers.snapshot()).bytes_used == 0
        assert (await registry.shutdown_report()).pending_tasks == 0


class Exchange:
    def __init__(self, transport, payload):
        self.transport = transport
        self.incoming = asyncio.Queue()
        self.incoming.put_nowait({"type": "http.request", "body": json.dumps(payload).encode(), "more_body": False})
        self.messages = []
        self.observed_disconnect = asyncio.Event()
        self.scope = {"type": "http", "method": "POST", "path": "/internal/v1/agent/stream", "headers": [
            (key.encode(), value.encode()) for key, value in HEADERS.items()
        ]}

    async def receive(self):
        message = await self.incoming.get()
        if message["type"] == "http.disconnect":
            self.observed_disconnect.set()
        return message

    async def send(self, message):
        self.messages.append(message)

    def disconnect(self):
        self.incoming.put_nowait({"type": "http.disconnect"})

    async def run(self, send=None):
        task = asyncio.create_task(self.transport(self.scope, self.receive, send or self.send))
        await task
        await self.transport.reap()

    def events(self):
        frames = [message["body"] for message in self.messages if message["type"] == "http.response.body" and message.get("body")]
        return [json.loads(frame.decode().split("data: ", 1)[1]) for frame in frames if frame.startswith(b"event:")]


@run_async
async def test_real_asgi_handoff_order_and_terminal_only_after_done(context_data, success_response):
    async with environment(success_response) as (transport, registry, buffers, _, worker, calls):
        exchange = Exchange(transport, body(context_data))
        senders = []

        async def send(message):
            senders.append(asyncio.current_task())
            if message["type"] == "http.response.start":
                assert worker.calls == 0 and len(calls) == 1
                assert (await buffers.snapshot()).buffers == 1
            elif message.get("body"):
                assert (await registry.snapshot(registry.reservations[0])).state is ExecutionState.RUNNING
                snapshot = await next(iter(transport._sessions)).buffer.snapshot()
                assert snapshot.in_flight == 1 and snapshot.bytes_used >= len(message["body"])
            await exchange.send(message)

        await exchange.run(send)
        assert len(set(senders)) == 1
        assert exchange.messages[0]["status"] == 200
        assert dict(exchange.messages[0]["headers"])[b"content-type"].startswith(b"text/event-stream")
        events = exchange.events()
        assert [event["seq"] for event in events] == [1, 2, 3, 4]
        assert events[-1]["status"] == "SUCCEEDED" and events[-1]["execution_result"]["prompt_tokens"] is None
        assert "Mock" in events[2]["text"]
        assert all(event["requestId"] == HEADERS["x-request-id"] for event in events)
        assert (await registry.snapshot(registry.reservations[0])).state is ExecutionState.TERMINAL
        assert await registry.counts() == (0, 1)
        assert (await buffers.snapshot()).buffers == 0 and not transport._sessions


@pytest.mark.parametrize("status,code", REJECTIONS)
@run_async
async def test_production_transport_keeps_all_preflight_rejections(context_data, success_response, status, code):
    async def java(request):
        return rejection(status, code)

    async with environment(success_response, handler=java) as (transport, registry, buffers, _, worker, calls):
        exchange = Exchange(transport, body(context_data))
        await exchange.run()
        response = httpx.Response(exchange.messages[0]["status"], headers=exchange.messages[0]["headers"], content=exchange.messages[1]["body"])
        assert_error(response, status, code, request_id="11111111-1111-1111-1111-111111111111")
        assert len(calls) == 1 and worker.calls == 0
        assert await registry.counts() == (0, 0) and (await buffers.snapshot()).buffers == 0


@pytest.mark.parametrize("phase", ["ordinary-send", "done-send", "ack", "observed-before-ack", "after-ack"])
@run_async
async def test_done_disconnect_and_ack_races(context_data, success_response, monkeypatch, phase):
    async with environment(success_response) as (transport, registry, buffers, _, _, _):
        exchange = Exchange(transport, body(context_data))
        acknowledge = EventBuffer.acknowledge
        terminal = registry.terminal

        async def ack(buffer, handoff, **kwargs):
            if phase == "ack" and handoff.data.startswith(b"event: done"):
                raise RuntimeError("private failure")
            return await acknowledge(buffer, handoff, **kwargs)

        async def finish(reservation, **kwargs):
            if phase == "after-ack":
                exchange.disconnect()
                await exchange.observed_disconnect.wait()
            await terminal(reservation, **kwargs)

        async def send(message):
            data = message.get("body", b"")
            if (phase == "ordinary-send" and data.startswith(b"event: status")) or (
                phase == "done-send" and data.startswith(b"event: done")
            ):
                raise OSError("private socket failure")
            if phase == "observed-before-ack" and data.startswith(b"event: done"):
                exchange.disconnect()
                try:
                    await exchange.observed_disconnect.wait()
                except asyncio.CancelledError:
                    # 模拟 Uvicorn 在断连后静默返回；不能据此确认交接。
                    pass
            await exchange.send(message)

        monkeypatch.setattr(EventBuffer, "acknowledge", ack)
        monkeypatch.setattr(registry, "terminal", finish)
        await exchange.run(send)
        snapshot = await registry.snapshot(registry.reservations[0])
        assert snapshot.state is (ExecutionState.TERMINAL if phase == "after-ack" else ExecutionState.ABANDONED)
        assert await registry.counts() == (0, 1)
        assert (await buffers.snapshot()).bytes_used == 0 and not transport._sessions


@run_async
async def test_worker_failure_can_send_matching_error_and_done(context_data, success_response):
    class BrokenWorker:
        async def run(self, context):
            raise RuntimeError("private " + context.question)

    async with environment(success_response, worker=BrokenWorker()) as (transport, registry, _, _, _, _):
        exchange = Exchange(transport, body(context_data))
        await exchange.run()
        events = exchange.events()
        assert [event["seq"] for event in events] == [1, 2]
        assert events[0]["code"] == "INTERNAL_ERROR" and events[0]["retryable"] is False
        assert events[1]["status"] == "FAILED" and events[1]["execution_result"]["error_code"] == "INTERNAL_ERROR"
        assert "private" not in json.dumps(events)
        assert (await registry.snapshot(registry.reservations[0])).state is ExecutionState.TERMINAL


@pytest.mark.parametrize("phase", ["p01", "worker", "take"])
@run_async
async def test_disconnect_cancels_each_waiting_phase(context_data, success_response, phase):
    entered = asyncio.Event()

    async def java(request):
        if phase == "p01":
            entered.set()
            await asyncio.Event().wait()
        return httpx.Response(200, json=success_response, headers={"x-request-id": HEADERS["x-request-id"]})

    class WaitingWorker(ObservedWorker):
        async def run(self, context):
            entered.set()
            await asyncio.Event().wait()

    async with environment(success_response, worker=WaitingWorker(), handler=java) as (transport, registry, buffers, _, _, calls):
        exchange = Exchange(transport, body(context_data))
        task = asyncio.create_task(exchange.run())
        await entered.wait()
        if phase == "take":
            session, = transport._sessions
            # 正常空队列等待未建立背压起点。
            assert session.buffer._blocked_at is None
        exchange.disconnect()
        await task
        snapshot = await registry.snapshot(registry.reservations[0])
        assert snapshot.state is (ExecutionState.RESERVED if phase == "p01" else ExecutionState.ABANDONED)
        if phase == "p01":
            assert not any(message.get("status") == 200 for message in exchange.messages)
        else:
            assert exchange.messages[0]["status"] == 200
        assert await registry.counts() == (0, 1) and len(calls) == 1
        assert (await buffers.snapshot()).buffers == 0


@run_async
async def test_heartbeat_uses_same_buffer_and_does_not_cancel_idle_take(context_data, success_response):
    ticks, ticked = asyncio.Queue(), asyncio.Event()

    async def delay(seconds):
        assert seconds == 15
        ticked.set()
        await ticks.get()

    class WaitingWorker:
        async def run(self, context):
            await asyncio.Event().wait()

    async with environment(success_response, worker=WaitingWorker(), delay=delay) as (transport, registry, buffers, _, _, _):
        exchange = Exchange(transport, body(context_data))
        heartbeat_sent = asyncio.Event()

        async def send(message):
            if message.get("body") == b": heartbeat\n\n":
                session, = transport._sessions
                snap = await session.buffer.snapshot()
                assert snap.events == snap.in_flight == 1 and snap.bytes_used == len(b": heartbeat\n\n")
                assert (await buffers.snapshot()).bytes_used == snap.bytes_used
                assert session.encoder.next_seq == 1
                heartbeat_sent.set()
            await exchange.send(message)

        task = asyncio.create_task(exchange.run(send))
        await ticked.wait()
        ticks.put_nowait(None)
        await heartbeat_sent.wait()
        exchange.disconnect()
        await task
        assert await registry.counts() == (0, 1) and (await buffers.snapshot()).bytes_used == 0


@pytest.mark.parametrize("duration", [4.999, 5.0])
@run_async
async def test_shared_enqueue_and_send_budget_cannot_reset_at_stage_change(context_data, success_response, duration):
    async with environment(success_response) as (transport, registry, buffers, clock, _, _):
        exchange = Exchange(transport, body(context_data))

        async def send(message):
            if message.get("body", b"").startswith(b"event: status"):
                session, = transport._sessions
                session.buffer.mark_blocked(clock())
                clock.advance(duration)
            await exchange.send(message)

        await exchange.run(send)
        state = (await registry.snapshot(registry.reservations[0])).state
        assert state is (ExecutionState.TERMINAL if duration < 5 else ExecutionState.ABANDONED)
        assert (await buffers.snapshot()).bytes_used == 0


@pytest.mark.parametrize("kind", [ResourceKind.CONNECTION, ResourceKind.BUFFER])
@run_async
async def test_cleanup_failure_keeps_slot_and_sanitizes_logs(context_data, success_response, monkeypatch, caplog, kind):
    async with environment(success_response) as (transport, registry, buffers, _, _, _):
        confirm = registry.confirm_closed

        async def unconfirmed(lease):
            if lease.kind is kind:
                raise RuntimeError("private " + HEADERS["x-execution-grant"])
            await confirm(lease)

        monkeypatch.setattr(registry, "confirm_closed", unconfirmed)
        exchange = Exchange(transport, body(context_data))
        await exchange.run()
        assert await registry.counts() == (1, 1)
        assert kind in (await registry.snapshot(registry.reservations[0])).resources
        assert transport._sessions and "cleanup unconfirmed" in caplog.text
        assert "private" not in caplog.text and HEADERS["x-execution-grant"] not in caplog.text
        monkeypatch.setattr(registry, "confirm_closed", confirm)
        await transport.reap()
        assert await registry.counts() == (0, 1) and not transport._sessions
        assert (await buffers.snapshot()).bytes_used == 0


@pytest.mark.parametrize("slow_cleanup", [False, True])
@run_async
async def test_actual_send_stall_watchdog_and_pending_io_ownership(context_data, success_response, slow_cleanup):
    entered, timing, finish, cancelled = (asyncio.Event() for _ in range(4))
    ticks = asyncio.Queue()
    async with environment(success_response) as (transport, registry, buffers, clock, _, _):
        async def controlled_wait(event, timeout):
            if timeout is None:
                await event.wait()
            else:
                assert timeout == 5
                timing.set()
                await ticks.get()
                clock.advance(5)
                raise TimeoutError

        buffers._wait = controlled_wait
        exchange = Exchange(transport, body(context_data))

        async def send(message):
            if message.get("body"):
                entered.set()
                try:
                    await finish.wait()
                except asyncio.CancelledError:
                    cancelled.set()
                    if slow_cleanup:
                        await finish.wait()
                    else:
                        raise
            await exchange.send(message)

        task = asyncio.create_task(exchange.run(send))
        await entered.wait()
        await timing.wait()
        ticks.put_nowait(None)
        await cancelled.wait()
        if slow_cleanup:
            assert not task.done()
            assert await registry.counts() == (1, 1)
            assert (await buffers.snapshot()).bytes_used > 0
            session, = transport._sessions
            assert (await session.buffer.snapshot()).in_flight == 1
        finish.set()
        if slow_cleanup:
            await task
        else:
            with pytest.raises(asyncio.CancelledError):
                await task
            await transport.reap()
        assert (await registry.snapshot(registry.reservations[0])).state is ExecutionState.ABANDONED
        assert await registry.counts() == (0, 1) and (await buffers.snapshot()).bytes_used == 0


@run_async
async def test_heartbeat_full_buffer_skips_without_queue_or_backpressure_side_effects(context_data, success_response):
    ticks, waiting = asyncio.Queue(), asyncio.Queue()

    async def delay(seconds):
        waiting.put_nowait(seconds)
        await ticks.get()

    class WaitingWorker:
        async def run(self, context):
            await asyncio.Event().wait()

    async with environment(success_response, worker=WaitingWorker(), delay=delay) as (transport, registry, _, _, _, _):
        exchange = Exchange(transport, body(context_data))
        send_wait = asyncio.Event()

        async def send(message):
            if message.get("body"):
                send_wait.set()
                await asyncio.Event().wait()
            await exchange.send(message)

        task = asyncio.create_task(exchange.run(send))
        assert await waiting.get() == 15
        session, = transport._sessions
        for _ in range(32):
            await session.buffer.put(b": bounded test frame\n\n")
        await send_wait.wait()
        before = await session.buffer.snapshot()
        ticks.put_nowait(None)
        assert await waiting.get() == 15
        after = await session.buffer.snapshot()
        assert before.events == after.events == 32 and before.bytes_used == after.bytes_used
        assert not after.producer_waiting and session.encoder.next_seq == 1
        exchange.disconnect()
        await task
        assert await registry.counts() == (0, 1)


@pytest.mark.parametrize("duration", [4.999, 5.0])
@run_async
async def test_queue_stall_then_send_stall_shares_original_start(context_data, success_response, duration):
    async with environment(success_response) as (transport, registry, buffers, clock, _, _):
        reservation = await registry.reserve("801")
        lease = await registry.begin_p01(reservation)
        await registry.start_running(reservation, P01Context.model_validate(context_data))
        await registry.confirm_closed(lease)
        buffer = await buffers.open(reservation)
        for _ in range(32):
            await buffer.put(b"x")
        blocked, sending, resume = (asyncio.Event() for _ in range(3))

        async def wait(event, timeout):
            blocked.set()
            await event.wait()

        buffers._wait = wait
        producer = asyncio.create_task(buffer.put(b"y"))
        await registry.track_task(reservation, producer)
        await blocked.wait()
        first = buffer._blocked_at
        clock.advance(3)

        async def sender():
            handoff = await buffer.take()
            buffer.mark_blocked(clock())
            sending.set()
            await resume.wait()
            return await buffer.acknowledge(handoff, disconnected=asyncio.Event())

        sender_task = asyncio.create_task(sender())
        await registry.track_task(reservation, sender_task)
        await sending.wait()
        assert buffer._blocked_at == first == 1000
        clock.now = first + duration
        resume.set()
        confirmed = await sender_task
        if duration < 5:
            await producer
            assert confirmed and buffer._blocked_at is None
        else:
            assert not confirmed
            with pytest.raises(BackpressureTimeout):
                await buffer.watch_backpressure()
            await asyncio.gather(producer, return_exceptions=True)
        await buffer.close()
        await buffers.reap()
        assert (await buffers.snapshot()).bytes_used == 0


@run_async
async def test_disconnect_observed_while_ack_waits_for_capacity_lock_is_not_confirmed(context_data, success_response):
    async with environment(success_response) as (_, registry, buffers, _, _, _):
        reservation = await registry.reserve("801")
        lease = await registry.begin_p01(reservation)
        await registry.start_running(reservation, P01Context.model_validate(context_data))
        await registry.confirm_closed(lease)
        buffer = await buffers.open(reservation)
        await buffer.put(b"event: done\n\n")
        taken, proceed, disconnected = (asyncio.Event() for _ in range(3))
        handoffs = []

        async def sender():
            handoff = await buffer.take()
            handoffs.append(handoff)
            taken.set()
            await proceed.wait()
            return await buffer.acknowledge(handoff, disconnected=disconnected)

        task = asyncio.create_task(sender())
        await registry.track_task(reservation, task)
        await taken.wait()
        async with buffers._lock:
            proceed.set()
            disconnected.set()
        assert not await task and not handoffs[0].handed_off
        assert (await buffer.snapshot()).in_flight == 1
        await buffer.close()
        await buffers.reap()
        assert (await buffers.snapshot()).bytes_used == 0


@run_async
async def test_shutdown_all_stream_tasks_share_one_wait_budget(context_data, success_response, monkeypatch):
    entered = asyncio.Queue()

    class WaitingWorker:
        async def run(self, context):
            entered.put_nowait(context.execution_id)
            await asyncio.Event().wait()

    async def java(request):
        execution_id = json.loads(request.content)["execution_id"]
        return httpx.Response(200, json=success_response | {"data": context_data | {"execution_id": execution_id}},
                              headers={"x-request-id": HEADERS["x-request-id"]})

    async with environment(success_response, worker=WaitingWorker(), handler=java) as (transport, registry, buffers, _, _, calls):
        exchanges = [Exchange(transport, body(context_data) | {"execution_id": str(i)}) for i in range(801, 804)]
        tasks = [asyncio.create_task(exchange.run()) for exchange in exchanges]
        for _ in tasks:
            await entered.get()
        original, waits = asyncio.wait, []

        async def counted(task_set, *, timeout):
            waits.append((len(task_set), timeout))
            return await original(task_set, timeout=timeout)

        monkeypatch.setattr(asyncio, "wait", counted)
        transport.stopping = True
        await buffers.shutdown()
        report = await registry.shutdown()
        await asyncio.gather(*tasks, return_exceptions=True)
        await transport.reap()
        assert waits == [(15, 5)]
        assert report.pending_tasks == report.active_slots == report.unconfirmed_resources == 0
        assert await registry.counts() == (0, 3) and len(calls) == 3
        assert not transport._sessions and (await buffers.snapshot()).bytes_used == 0


@run_async
async def test_send_marker_keeps_earliest_actual_blocking_start(context_data, success_response):
    async with environment(success_response) as (_, registry, buffers, clock, _, _):
        reservation = await registry.reserve("801")
        buffer = await buffers.open(reservation)
        clock.advance(2)
        buffer.mark_blocked()
        buffer.mark_blocked(1000)
        buffer.mark_blocked(1004)
        assert buffer._blocked_at == 1000
        await buffer.close()


@pytest.mark.parametrize("status,code,kind", [
    (403, "EXECUTION_GRANT_INVALID", ResourceKind.CONNECTION),
    (403, "EXECUTION_GRANT_INVALID", ResourceKind.P01_REQUEST),
    (503, "UNAPPROVED_ERROR", ResourceKind.P01_REQUEST),
])
@run_async
async def test_preflight_original_result_survives_transport_cleanup_failure(context_data, success_response, monkeypatch, status, code, kind):
    async def java(request):
        return rejection(status, code)

    async with environment(success_response, handler=java) as (transport, registry, _, _, worker, calls):
        confirm, leases = registry.confirm_closed, {}

        async def failed(lease):
            if lease.kind is kind:
                leases[lease._identity] = lease
                raise RuntimeError("private cleanup failure")
            await confirm(lease)

        monkeypatch.setattr(registry, "confirm_closed", failed)
        exchange = Exchange(transport, body(context_data))
        await exchange.run()
        response = httpx.Response(exchange.messages[0]["status"], headers=exchange.messages[0]["headers"], content=exchange.messages[1]["body"])
        assert_error(response, 403 if status == 403 else 502, "EXECUTION_GRANT_INVALID" if status == 403 else "UPSTREAM_PROTOCOL_ERROR",
                     request_id="11111111-1111-1111-1111-111111111111" if status == 403 else None)
        assert await registry.counts() == (1, 1) and worker.calls == 0 and len(calls) == 1
        monkeypatch.setattr(registry, "confirm_closed", confirm)
        for lease in leases.values():
            await registry.confirm_closed(lease)
        await transport.reap()
        assert await registry.counts() == (0, 0 if status == 403 else 1)
