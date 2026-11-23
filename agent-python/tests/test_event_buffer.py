import asyncio
from collections import deque
from functools import wraps
import logging

import httpx
import pytest

from app.transport.event_buffer import (
    BACKPRESSURE_SECONDS, EVENT_LIMIT, EXECUTION_BYTES_LIMIT, FRAME_BYTES_LIMIT, GLOBAL_BYTES_LIMIT,
    BackpressureTimeout, BufferBusy, BufferClosed, EventBufferManager, Handoff, InvalidFrame, InvalidHandoff,
)
from app.execution.execution_orchestrator import ExecutionOrchestrator, MockExecutionFailed
from app.execution.execution_registry import ExecutionRegistry, ExecutionState, InvalidTransition, ResourceKind, StaleReservation
from app.main import app
from app.schemas import P01Context, P01Request


class FakeClock:
    def __init__(self):
        self.now = 1000.0

    def __call__(self):
        return self.now

    def advance(self, seconds):
        self.now += seconds


def run_async(test):
    @wraps(test)
    def run(*args, **kwargs):
        return asyncio.run(test(*args, **kwargs))
    return run


@pytest.fixture
def clock():
    return FakeClock()


@pytest.fixture
def registry(clock):
    return ExecutionRegistry(monotonic=clock)


@pytest.fixture
def manager(registry, clock):
    return EventBufferManager(registry, monotonic=clock)


async def open_running(registry, manager, context_data, execution_id="801"):
    reservation = await registry.reserve(execution_id)
    network = await registry.begin_p01(reservation)
    await registry.start_running(reservation, P01Context.model_validate({**context_data, "execution_id": execution_id}))
    await registry.confirm_closed(network)
    return reservation, await manager.open(reservation)


async def fill(buffer, count=32, data=b"x"):
    for _ in range(count):
        await buffer.put(data)


def expire_on_wait(manager, clock):
    budgets = []

    async def wait(event, timeout):
        assert not manager._lock.locked()
        budgets.append(timeout)
        clock.advance(timeout)

    manager._wait = wait
    return budgets


def record_wait(manager):
    entered = asyncio.Event()

    async def wait(event, timeout):
        assert not manager._lock.locked()
        entered.set()
        await event.wait()

    manager._wait = wait
    return entered


def test_frozen_buffer_constants():
    assert (EVENT_LIMIT, EXECUTION_BYTES_LIMIT, GLOBAL_BYTES_LIMIT, FRAME_BYTES_LIMIT, BACKPRESSURE_SECONDS) == (
        32, 256 * 1024, 1280 * 1024, 16 * 1024, 5,
    )


@run_async
async def test_thirty_second_event_fits_and_dequeue_does_not_admit_thirty_third(registry, manager, context_data):
    _, buffer = await open_running(registry, manager, context_data)
    await fill(buffer)
    entered = record_wait(manager)
    producer = asyncio.create_task(buffer.put(b"y"))
    await entered.wait()
    try:
        snapshot = await buffer.snapshot()
        assert (snapshot.events, snapshot.queued, snapshot.in_flight, snapshot.bytes_used) == (32, 32, 0, 32)
        handoff = await buffer.take()
        snapshot = await buffer.snapshot()
        assert (snapshot.events, snapshot.queued, snapshot.in_flight, snapshot.bytes_used) == (32, 31, 1, 32)
        assert not producer.done()
        assert await buffer.acknowledge(handoff)
        await producer
        snapshot = await buffer.snapshot()
        assert (snapshot.events, snapshot.bytes_used) == (32, 32)
    finally:
        await buffer.close()
        await asyncio.gather(producer, return_exceptions=True)
    assert (await manager.snapshot()).bytes_used == 0


@run_async
async def test_per_execution_byte_boundary_is_independent_of_event_count(registry, manager, clock, context_data):
    _, buffer = await open_running(registry, manager, context_data)
    await fill(buffer, 16, b"a" * FRAME_BYTES_LIMIT)
    snapshot = await buffer.snapshot()
    assert (snapshot.events, snapshot.bytes_used) == (16, EXECUTION_BYTES_LIMIT)
    budgets = expire_on_wait(manager, clock)
    with pytest.raises(BackpressureTimeout):
        await buffer.put(b"b")
    assert budgets == [5]
    assert (await manager.snapshot()).bytes_used == 0


@run_async
async def test_five_execution_concurrent_puts_reach_but_never_exceed_global_limit(registry, manager, context_data):
    buffers = [await open_running(registry, manager, context_data, str(i)) for i in range(1, 6)]
    data = b"a" * 8192
    await asyncio.gather(*(buffer.put(data) for _, buffer in buffers for _ in range(32)))
    assert (await manager.snapshot()).bytes_used == GLOBAL_BYTES_LIMIT
    for _, buffer in buffers:
        snapshot = await buffer.snapshot()
        assert (snapshot.events, snapshot.bytes_used) == (32, EXECUTION_BYTES_LIMIT)
    await manager.shutdown()
    assert (await manager.snapshot()).bytes_used == 0
    assert (await manager.snapshot()).buffers == 0


@pytest.mark.parametrize("encoded", [b"a" * (16 * 1024), ("😀" * 4096).encode("utf-8")])
@run_async
async def test_exact_sixteen_kib_encoded_frame_is_accepted(registry, manager, context_data, encoded):
    _, buffer = await open_running(registry, manager, context_data)
    await buffer.put(encoded)
    assert (await buffer.snapshot()).bytes_used == 16384
    handoff = await buffer.take()
    assert handoff.data is encoded
    await buffer.acknowledge(handoff)
    await buffer.close()


@pytest.mark.parametrize("encoded", [b"a" * 16385, ("😀" * 4097).encode("utf-8"), b"\xff", b"", "text", bytearray(b"abc"), memoryview(b"abc")])
@run_async
async def test_invalid_oversized_or_mutable_frame_rejects_before_wait_and_without_truncation(
    registry, manager, context_data, encoded,
):
    _, buffer = await open_running(registry, manager, context_data)

    async def forbidden(event, timeout):
        pytest.fail("Invalid input must not wait for capacity")

    manager._wait = forbidden
    with pytest.raises(InvalidFrame):
        await buffer.put(encoded)
    assert (await buffer.snapshot()).events == 0
    assert (await manager.snapshot()).bytes_used == 0
    await buffer.close()


@run_async
async def test_utf8_accounting_uses_bytes_and_never_python_character_length(registry, manager, context_data):
    _, buffer = await open_running(registry, manager, context_data)
    text = "中" * 5461
    encoded = text.encode("utf-8")
    assert len(text) == 5461 and len(encoded) == 16383
    await fill(buffer, 16, encoded)
    await buffer.put(b"x" * 16)
    snapshot = await buffer.snapshot()
    assert snapshot.events == 17
    assert snapshot.bytes_used == EXECUTION_BYTES_LIMIT
    await buffer.close()


@pytest.mark.parametrize("failure_point", ["queue", "index"])
@run_async
async def test_failed_enqueue_keeps_queue_and_all_counters_unchanged(registry, manager, context_data, failure_point):
    _, buffer = await open_running(registry, manager, context_data)

    class FailedQueue(deque):
        def append(self, value):
            raise RuntimeError("injected queue allocation failure")

    class FailedIndex(dict):
        def __setitem__(self, key, value):
            raise RuntimeError("injected index allocation failure")

    if failure_point == "queue":
        buffer._queued = FailedQueue()
    else:
        buffer._frames = FailedIndex()
    with pytest.raises(RuntimeError):
        await buffer.put(b"frame")
    snapshot = await buffer.snapshot()
    assert (snapshot.events, snapshot.queued, snapshot.in_flight, snapshot.bytes_used) == (0, 0, 0, 0)
    assert (await manager.snapshot()).bytes_used == 0
    await buffer.close()


@run_async
async def test_handoff_confirmation_releases_exactly_once_and_drops_payload_reference(registry, manager, context_data):
    _, buffer = await open_running(registry, manager, context_data)
    await buffer.put(b"encoded frame")
    handoff = await buffer.take()
    assert (await manager.snapshot()).bytes_used == len(b"encoded frame")
    assert await buffer.acknowledge(handoff)
    assert not await buffer.acknowledge(handoff)
    assert handoff._frame.data is None
    assert handoff._frame.holder.task is None
    with pytest.raises(InvalidHandoff):
        _ = handoff.data
    assert (await buffer.snapshot()).bytes_used == 0
    await buffer.close()
    assert await buffer.close()
    assert (await manager.snapshot()).buffers == 0


@run_async
async def test_cross_execution_and_forged_handoff_cannot_return_capacity(registry, manager, context_data):
    _, first = await open_running(registry, manager, context_data, "1")
    _, second = await open_running(registry, manager, context_data, "2")
    await first.put(b"first")
    await second.put(b"second")
    handoff = await first.take()
    with pytest.raises(InvalidHandoff):
        await second.acknowledge(handoff)
    with pytest.raises(InvalidHandoff):
        await first.acknowledge(Handoff(first, handoff._frame))
    assert (await manager.snapshot()).bytes_used == 11
    await first.acknowledge(handoff)
    await first.close()
    await second.close()


@run_async
async def test_only_actual_active_sender_can_acknowledge(registry, manager, context_data):
    _, buffer = await open_running(registry, manager, context_data)
    await buffer.put(b"held")
    handoff = await buffer.take()

    async def wrong_owner():
        with pytest.raises(InvalidHandoff):
            await buffer.acknowledge(handoff)

    await asyncio.create_task(wrong_owner())
    assert (await manager.snapshot()).bytes_used == 4
    await buffer.acknowledge(handoff)
    await buffer.close()


@run_async
async def test_close_destroys_queued_frames_but_retains_active_in_flight_frame(registry, manager, context_data):
    reservation, buffer = await open_running(registry, manager, context_data)
    await buffer.put(b"in flight")
    await buffer.put(b"not taken")
    handoff = await buffer.take()
    await registry.abandon(reservation)
    assert not await buffer.close()
    snapshot = await buffer.snapshot()
    assert (snapshot.queued, snapshot.in_flight, snapshot.bytes_used) == (0, 1, len(b"in flight"))
    assert (await manager.snapshot()).bytes_used == len(b"in flight")
    assert not await registry.return_slot(reservation)
    assert await registry.counts() == (1, 1)
    await buffer.acknowledge(handoff)
    assert await buffer.close()
    assert await registry.counts() == (0, 1)


@run_async
async def test_stopped_sender_without_confirmation_is_destroyed_without_claiming_handoff(registry, manager, context_data):
    reservation, buffer = await open_running(registry, manager, context_data)
    await buffer.put(b"unknown result")

    async def stopped_sender():
        return await buffer.take()

    handoff = await asyncio.create_task(stopped_sender())
    assert (await manager.snapshot()).bytes_used == 14
    await registry.abandon(reservation)
    assert await buffer.close()
    assert not await buffer.acknowledge(handoff)
    assert (await manager.snapshot()).bytes_used == 0
    assert handoff._frame.data is None
    assert await registry.counts() == (0, 1)


@run_async
async def test_cleanup_failure_keeps_registry_owner_and_can_be_retried(registry, manager, context_data, monkeypatch):
    reservation, buffer = await open_running(registry, manager, context_data)
    await buffer.put(b"queued")
    await registry.abandon(reservation)
    original = registry.confirm_closed

    async def failure(lease):
        if lease.kind is ResourceKind.BUFFER:
            raise RuntimeError("injected registry close confirmation failure")
        await original(lease)

    monkeypatch.setattr(registry, "confirm_closed", failure)
    with pytest.raises(RuntimeError):
        await buffer.close()
    # 已安全销毁的排队字节归零，注册表确认失败仍保留名额与资源归属。
    assert (await manager.snapshot()).bytes_used == 0
    assert (await manager.snapshot()).buffers == 1
    assert await registry.counts() == (1, 1)
    monkeypatch.setattr(registry, "confirm_closed", original)
    assert await buffer.close()
    assert await registry.counts() == (0, 1)


@run_async
async def test_continuous_backpressure_at_five_seconds_aborts_and_uses_internal_error(registry, manager, clock, context_data):
    reservation, buffer = await open_running(registry, manager, context_data)
    await fill(buffer)
    budgets = expire_on_wait(manager, clock)
    with pytest.raises(BackpressureTimeout) as failure:
        await buffer.put(b"overflow")
    assert failure.value.code == "INTERNAL_ERROR"
    assert budgets == [5]
    assert (await buffer.snapshot()).closed
    assert (await manager.snapshot()).bytes_used == 0
    assert (await registry.snapshot(reservation)).state is ExecutionState.ABANDONED
    assert await registry.counts() == (0, 1)
    with pytest.raises(BufferClosed):
        await buffer.put(b"late")


@run_async
async def test_capacity_restored_at_4_999_seconds_can_enqueue(registry, manager, clock, context_data):
    _, buffer = await open_running(registry, manager, context_data)
    await fill(buffer)

    async def restore(event, timeout):
        assert not manager._lock.locked()
        assert timeout == 5
        clock.advance(4.999)
        handoff = await buffer.take()
        await buffer.acknowledge(handoff)

    manager._wait = restore
    await buffer.put(b"y")
    assert (await buffer.snapshot()).events == 32
    assert not (await buffer.snapshot()).producer_waiting
    await buffer.close()


@run_async
async def test_spurious_notifications_never_refresh_first_blocked_time(registry, manager, clock, context_data):
    _, buffer = await open_running(registry, manager, context_data)
    await fill(buffer)
    budgets = []
    advances = iter([2, 2.999, 0.0011])

    async def spurious(event, timeout):
        assert not manager._lock.locked()
        budgets.append(timeout)
        clock.advance(next(advances))
        async with manager._lock:
            manager._notify()

    manager._wait = spurious
    with pytest.raises(BackpressureTimeout):
        await buffer.put(b"overflow")
    assert budgets == pytest.approx([5, 3, 0.001])


@run_async
async def test_capacity_released_at_deadline_does_not_erase_elapsed_backpressure(registry, manager, clock, context_data):
    _, buffer = await open_running(registry, manager, context_data)
    await fill(buffer)

    async def late_restore(event, timeout):
        clock.advance(5)
        handoff = await buffer.take()
        await buffer.acknowledge(handoff)

    manager._wait = late_restore
    with pytest.raises(BackpressureTimeout):
        await buffer.put(b"late")


@run_async
async def test_blocked_producer_count_is_bounded_and_cancellation_leaves_no_waiters(registry, manager, context_data):
    _, buffer = await open_running(registry, manager, context_data)
    await fill(buffer)
    before = asyncio.all_tasks()
    entered = record_wait(manager)
    producer = asyncio.create_task(buffer.put(b"pending"))
    await entered.wait()
    with pytest.raises(BufferBusy):
        await buffer.put(b"second pending")
    assert (await buffer.snapshot()).events == 32
    producer.cancel()
    with pytest.raises(asyncio.CancelledError):
        await producer
    snapshot = await buffer.snapshot()
    assert snapshot.closed and not snapshot.producer_waiting
    assert (await manager.snapshot()).bytes_used == 0
    assert asyncio.all_tasks() == before


@run_async
async def test_empty_consumer_wait_is_not_backpressure_and_has_no_timer(registry, manager, clock, context_data):
    _, buffer = await open_running(registry, manager, context_data)
    entered = asyncio.Event()
    budgets = []

    async def wait(event, timeout):
        assert not manager._lock.locked()
        budgets.append(timeout)
        entered.set()
        await event.wait()

    manager._wait = wait
    consumer = asyncio.create_task(buffer.take())
    await entered.wait()
    clock.advance(60)
    assert not consumer.done()
    await buffer.put(b"next event")
    handoff = await consumer
    assert budgets == [None]
    assert handoff.data == b"next event"
    assert await buffer.close()


@run_async
async def test_empty_consumer_waiters_are_bounded_and_cancel_cleanly(registry, manager, context_data):
    _, buffer = await open_running(registry, manager, context_data)
    before = asyncio.all_tasks()
    entered = record_wait(manager)
    consumer = asyncio.create_task(buffer.take())
    await entered.wait()
    with pytest.raises(BufferBusy):
        await buffer.take()
    consumer.cancel()
    with pytest.raises(asyncio.CancelledError):
        await consumer
    assert not (await buffer.snapshot()).consumer_waiting
    assert (await manager.snapshot()).buffers == 0
    assert asyncio.all_tasks() == before


@pytest.mark.parametrize("actor", ["producer", "consumer"])
@run_async
async def test_close_wakes_pending_operations_without_claiming_handoff(registry, manager, context_data, actor):
    _, buffer = await open_running(registry, manager, context_data)
    if actor == "producer":
        await fill(buffer)
    entered = record_wait(manager)
    task = asyncio.create_task(buffer.put(b"pending") if actor == "producer" else buffer.take())
    await entered.wait()
    assert not await buffer.close()
    with pytest.raises(BufferClosed):
        await task
    assert await buffer.close()
    assert (await manager.snapshot()).bytes_used == 0
    with pytest.raises(BufferClosed):
        await buffer.put(b"new")
    with pytest.raises(BufferClosed):
        await buffer.take()


@pytest.mark.parametrize("terminal", [False, True])
@run_async
async def test_state_change_stops_production_but_never_clears_budget(registry, manager, context_data, terminal):
    reservation, buffer = await open_running(registry, manager, context_data)
    await buffer.put(b"protected")
    if terminal:
        # 仅模拟注册表终态；本测试并不证明真实 done 发送。
        await registry.terminal(reservation, done_sent=True)
    else:
        await registry.abandon(reservation)
    assert (await manager.snapshot()).bytes_used == 9
    assert not await registry.return_slot(reservation)
    with pytest.raises(BufferClosed):
        await buffer.put(b"new")
    assert (await manager.snapshot()).bytes_used == 9
    await buffer.close()
    assert await registry.counts() == (0, 1)


@run_async
async def test_duplicate_buffer_open_cannot_bypass_per_execution_capacity(registry, manager, context_data):
    reservation, buffer = await open_running(registry, manager, context_data)
    with pytest.raises(InvalidTransition, match="exclusive"):
        await manager.open(reservation)
    resources = (await registry.snapshot(reservation)).resources
    assert resources.count(ResourceKind.BUFFER) == 1
    await buffer.close()


@run_async
async def test_buffer_reservation_identity_is_read_only(registry, manager, context_data):
    reservation, buffer = await open_running(registry, manager, context_data)
    other = await registry.reserve("999")
    with pytest.raises(AttributeError):
        buffer.reservation = other
    assert buffer.reservation is reservation
    await buffer.close()


@run_async
async def test_old_handoff_buffer_and_reservation_do_not_affect_new_generation(registry, manager, clock, context_data):
    old, old_buffer = await open_running(registry, manager, context_data)
    await old_buffer.put(b"old")
    old_handoff = await old_buffer.take()
    await old_buffer.acknowledge(old_handoff)
    await old_buffer.close()
    await registry.abandon(old)
    clock.advance(210)
    await registry.reclaim()
    new, new_buffer = await open_running(registry, manager, context_data)
    await new_buffer.put(b"new frame")
    with pytest.raises(StaleReservation):
        await manager.open(old)
    with pytest.raises(InvalidHandoff):
        await new_buffer.acknowledge(old_handoff)
    with pytest.raises(BufferClosed):
        await old_buffer.put(b"late")
    assert not await old_buffer.acknowledge(old_handoff)
    assert await old_buffer.close()
    assert (await manager.snapshot()).bytes_used == 9
    assert (await registry.snapshot(new)).slot_held
    await new_buffer.close()


@run_async
async def test_concurrent_close_and_sender_acknowledgement_never_double_return(registry, manager, context_data):
    reservation, buffer = await open_running(registry, manager, context_data)
    await buffer.put(b"frame")
    ready, race = asyncio.Event(), asyncio.Event()

    async def sender():
        handoff = await buffer.take()
        ready.set()
        await race.wait()
        return await buffer.acknowledge(handoff)

    async def cleanup():
        await race.wait()
        return await buffer.close()

    sender_task = asyncio.create_task(sender())
    await ready.wait()
    closer = asyncio.create_task(cleanup())
    race.set()
    acknowledged, _ = await asyncio.gather(sender_task, closer)
    assert acknowledged
    assert await buffer.close()
    assert (await buffer.snapshot()).events == 0
    assert (await manager.snapshot()).bytes_used == 0
    await registry.abandon(reservation)
    assert await registry.return_slot(reservation)
    assert await registry.counts() == (0, 1)


@run_async
async def test_cancelled_sender_still_in_finally_keeps_bytes_and_active_slot(registry, manager, context_data):
    reservation, buffer = await open_running(registry, manager, context_data)
    await buffer.put(b"held during cleanup")
    entered, cancelling, stop = asyncio.Event(), asyncio.Event(), asyncio.Event()

    async def sender():
        handoff = await buffer.take()
        try:
            entered.set()
            await asyncio.Event().wait()
        finally:
            cancelling.set()
            await stop.wait()
            assert handoff.data == b"held during cleanup"

    sender_task = asyncio.create_task(sender())
    await registry.track_task(reservation, sender_task)
    await entered.wait()
    try:
        sender_task.cancel()
        await cancelling.wait()
        await registry.abandon(reservation)
        assert not await buffer.close()
        assert (await manager.snapshot()).bytes_used == len(b"held during cleanup")
        assert not await registry.return_slot(reservation)
        assert await registry.counts() == (1, 1)
    finally:
        stop.set()
        await asyncio.gather(sender_task, return_exceptions=True)
    await manager.reap()
    assert (await manager.snapshot()).bytes_used == 0
    assert await registry.counts() == (0, 1)


@run_async
async def test_registry_cancellation_stops_buffer_without_erasing_unreleased_bytes(registry, manager, context_data):
    reservation, buffer = await open_running(registry, manager, context_data)
    await buffer.put(b"old bytes")
    await registry.request_cancel(reservation)
    with pytest.raises(BufferClosed):
        await buffer.put(b"new bytes")
    assert (await manager.snapshot()).bytes_used == 9
    assert await registry.counts() == (1, 1)
    await buffer.close()
    assert await registry.counts() == (0, 1)


@run_async
async def test_shut_down_manager_refuses_new_buffers_without_leaking_registry_resources(registry, manager, context_data):
    reservation, buffer = await open_running(registry, manager, context_data)
    await manager.shutdown()
    assert await buffer.close()
    with pytest.raises(BufferClosed):
        await manager.open(reservation)
    assert (await manager.snapshot()).buffers == 0
    assert ResourceKind.BUFFER not in (await registry.snapshot(reservation)).resources


class FakeP01:
    def __init__(self, context_data):
        self.context_data = context_data

    async def fetch_context(self, request, **kwargs):
        return P01Context.model_validate({**self.context_data, "execution_id": request.execution_id})


def orchestration_request():
    return P01Request(purpose="CHAT", execution_id="801", conversation_id="701")


@run_async
async def test_mock_receiver_can_use_encoded_byte_interface_without_production_sse_encoder(registry, manager, context_data):
    observed = []

    async def test_only_receiver(computed):
        buffer = await manager.open(computed.reservation)
        try:
            # 测试注入的确定字节，不是生产 SSE 编码器，也不代表 done。
            await buffer.put(b"test-only-final-encoded-frame")
            handoff = await buffer.take()
            assert await buffer.acknowledge(handoff)
            assert (await registry.snapshot(computed.reservation)).state is ExecutionState.RUNNING
            observed.append(computed.reservation)
        finally:
            await buffer.close()

    await ExecutionOrchestrator(registry, FakeP01(context_data)).run(
        orchestration_request(), grant="x" * 43, request_id=context_data["requestId"], receiver=test_only_receiver,
    )
    assert (await registry.snapshot(observed[0])).state is ExecutionState.ABANDONED
    assert await registry.counts() == (0, 1)
    assert (await manager.snapshot()).bytes_used == 0


@run_async
async def test_backpressure_classification_survives_mock_orchestration_and_cleans_queued_data(registry, manager, clock, context_data):
    observed = []
    expire_on_wait(manager, clock)

    async def test_only_receiver(computed):
        observed.append(computed.reservation)
        buffer = await manager.open(computed.reservation)
        try:
            await fill(buffer)
            await buffer.put(b"overflow")
        finally:
            await buffer.close()

    with pytest.raises(BackpressureTimeout) as failure:
        await ExecutionOrchestrator(registry, FakeP01(context_data)).run(
            orchestration_request(), grant="x" * 43, request_id=context_data["requestId"], receiver=test_only_receiver,
        )
    assert failure.value.code == "INTERNAL_ERROR"
    assert (await registry.snapshot(observed[0])).state is ExecutionState.ABANDONED
    assert (await manager.snapshot()).bytes_used == 0
    assert await registry.counts() == (0, 1)


@run_async
async def test_uncertain_output_handoff_retains_budget_until_real_task_exit_then_reap(registry, manager, context_data):
    buffers = []

    async def test_only_receiver(computed):
        buffer = await manager.open(computed.reservation)
        buffers.append(buffer)
        try:
            await buffer.put(b"uncertain")
            await buffer.take()
            raise RuntimeError("simulated output failure")
        finally:
            assert not await buffer.close()

    with pytest.raises(MockExecutionFailed):
        await ExecutionOrchestrator(registry, FakeP01(context_data)).run(
            orchestration_request(), grant="x" * 43, request_id=context_data["requestId"], receiver=test_only_receiver,
        )
    assert (await manager.snapshot()).bytes_used == 9
    assert await registry.counts() == (1, 1)
    await manager.reap()
    assert (await manager.snapshot()).bytes_used == 0
    assert (await buffers[0].snapshot()).events == 0
    assert await registry.counts() == (0, 1)


@run_async
async def test_lifespan_manages_same_global_budget_and_has_no_extra_http_routes(configured_environment, monkeypatch):
    monkeypatch.setattr("app.main.httpx.AsyncHTTPTransport", lambda **kwargs: httpx.MockTransport(
        lambda request: pytest.fail("No real or simulated HTTP requests are needed"),
    ))
    async with app.router.lifespan_context(app):
        manager = app.state.event_buffers
        assert manager._registry is app.state.execution_registry
        assert {route.path for route in app.routes if route.path.startswith("/internal/")} == {"/internal/v1/agent/stream"}
    assert not hasattr(app.state, "event_buffers")


@run_async
async def test_process_shutdown_uses_one_overall_budget_and_retains_active_handoffs(
    configured_environment, context_data, monkeypatch, caplog,
):
    stop, cancelling, tasks = asyncio.Event(), [], []
    budgets = []
    caplog.set_level(logging.WARNING)

    async def expired(waiting, *, timeout):
        budgets.append(timeout)
        pool_task = registry._java_pool.task
        assert pool_task.get_name() == "agent-java-pool-close"
        assert set(waiting) == set(tasks) | {pool_task}
        await asyncio.gather(*(event.wait() for event in cancelling))
        await pool_task
        return {pool_task}, set(tasks)

    monkeypatch.setattr("app.execution.execution_registry.asyncio.wait", expired)
    try:
        async with app.router.lifespan_context(app):
            registry, manager = app.state.execution_registry, app.state.event_buffers
            for i in range(1, 6):
                reservation, buffer = await open_running(registry, manager, context_data, str(i))
                await buffer.put(b"frame")
                entered, cancelled = asyncio.Event(), asyncio.Event()

                async def sender(buf=buffer, ready=entered, cancellation=cancelled):
                    handoff = await buf.take()
                    try:
                        ready.set()
                        await asyncio.Event().wait()
                    finally:
                        cancellation.set()
                        await stop.wait()
                        assert handoff.data == b"frame"

                task = asyncio.create_task(sender())
                tasks.append(task)
                cancelling.append(cancelled)
                await registry.track_task(reservation, task)
                await entered.wait()
        assert budgets == [5]
        assert app.state.event_buffers is manager
        assert (await manager.snapshot()).bytes_used == 25
        assert await registry.counts() == (5, 5)
        assert "Execution cleanup unconfirmed" in caplog.text
        assert "unit-python-to-java" not in caplog.text
        assert "unit-java-to-python" not in caplog.text
    finally:
        stop.set()
        await asyncio.gather(*tasks, return_exceptions=True)
        await manager.reap()
        report = await registry.shutdown_report()
        assert report.active_slots == report.pending_tasks == report.unconfirmed_resources == 0
        assert (await manager.snapshot()).bytes_used == 0
        if hasattr(app.state, "event_buffers"):
            del app.state.event_buffers
        if hasattr(app.state, "execution_registry"):
            del app.state.execution_registry


@run_async
async def test_sensitive_encoded_input_is_not_logged_or_put_into_exception_message(registry, manager, context_data, caplog):
    _, buffer = await open_running(registry, manager, context_data)
    sensitive = b"private-question-and-grant" + b"\xff"
    with pytest.raises(InvalidFrame) as failure:
        await buffer.put(sensitive)
    assert "private-question-and-grant" not in str(failure.value)
    assert "private-question-and-grant" not in caplog.text
    await buffer.close()


@run_async
async def test_lifespan_still_cancels_tasks_when_buffer_confirmation_fails(configured_environment, context_data):
    stopped, started = asyncio.Event(), asyncio.Event()
    task = None
    try:
        with pytest.raises(RuntimeError, match="injected close failure"):
            async with app.router.lifespan_context(app):
                registry, manager = app.state.execution_registry, app.state.event_buffers
                reservation, buffer = await open_running(registry, manager, context_data)
                await buffer.put(b"queued")
                original = registry.confirm_closed

                async def failure(lease):
                    if lease.kind is ResourceKind.BUFFER:
                        raise RuntimeError("injected close failure")
                    await original(lease)

                registry.confirm_closed = failure

                async def worker():
                    try:
                        started.set()
                        await asyncio.Event().wait()
                    finally:
                        stopped.set()

                task = asyncio.create_task(worker())
                await registry.track_task(reservation, task)
                await started.wait()
                client = app.state.p01_client._client
        assert stopped.is_set() and task.done()
        assert client.is_closed
        assert app.state.event_buffers is manager
        assert (await manager.snapshot()).bytes_used == 0
        assert (await manager.snapshot()).buffers == 1
        assert await registry.counts() == (1, 1)
    finally:
        registry.confirm_closed = original
        if task is not None:
            await asyncio.gather(task, return_exceptions=True)
        await manager.reap()
        assert await registry.counts() == (0, 1)
        if hasattr(app.state, "event_buffers"):
            del app.state.event_buffers
        if hasattr(app.state, "execution_registry"):
            del app.state.execution_registry
