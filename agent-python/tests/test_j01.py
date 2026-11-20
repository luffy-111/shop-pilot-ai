import asyncio
from contextlib import asynccontextmanager

import pytest
from pydantic import ValidationError

from app.execution.execution_orchestrator import ExecutionDeadlineExceeded, ExecutionOrchestrator, MockExecutionFailed
from app.execution.execution_registry import AdmissionRejected, ExecutionState, InvalidTransition, ResourceKind
from app.clients.p01_client import P01ProtocolError, P01Rejected, P01Uncertain
from app.schemas import J01Request
from test_execution_orchestrator import (
    FAKE_GRANT, REQUEST_ID, FakeP01, HoldingReceiver, ObservedRegistry,
    FakeClock, ObservedWorker, run_async,
)


def body(context_data):
    return {key: context_data[key] for key in (
        "execution_id", "conversation_id", "user_id", "merchant_id", "question", "deadline_at",
    )} | {"history": [], "resolved_context": None}


@run_async
async def test_prepared_does_not_start_worker_until_explicit_signal(context_data):
    registry = ObservedRegistry(FakeClock())
    worker, receiver = ObservedWorker(), HoldingReceiver()
    p01 = FakeP01(context_data)
    orchestrator = ExecutionOrchestrator(registry, p01, worker=worker)
    prepare = orchestrator.prepare
    prepared = await prepare(
        J01Request.model_validate(body(context_data)), grant=FAKE_GRANT,
        request_id=REQUEST_ID, receiver=receiver,
    )
    try:
        assert p01.calls == 1
        assert worker.calls == 0 and not receiver.entered.is_set()
        assert not prepared.task.done()
        assert (await registry.snapshot(prepared.reservation)).state is ExecutionState.RUNNING
        assert await registry.counts() == (1, 1)
        await prepared.start()
        await receiver.entered.wait()
        assert worker.calls == 1 and p01.calls == 1
        assert receiver.computed.request_id == REQUEST_ID
        assert (await registry.snapshot(prepared.reservation)).state is ExecutionState.RUNNING
        receiver.finish.set()
        await prepared.wait()
        assert (await registry.snapshot(prepared.reservation)).state is ExecutionState.ABANDONED
        assert await registry.counts() == (0, 1)
    finally:
        if not prepared.task.done():
            await prepared.cancel()


@pytest.mark.parametrize("field", [
    "execution_id", "conversation_id", "user_id", "merchant_id", "question", "history", "resolved_context", "deadline_at",
])
def test_all_eight_request_fields_are_required(context_data, field):
    payload = body(context_data)
    del payload[field]
    with pytest.raises(ValidationError):
        J01Request.model_validate(payload)


@pytest.mark.parametrize("update", [
    {"purpose": "CHAT"}, {"execution_id": 801}, {"merchant_id": "01"}, {"user_id": True},
    {"conversation_id": "9223372036854775808"}, {"question": 42}, {"history": None},
    {"history": [{"role": "TOOL", "content": "private"}]},
    {"history": [{"role": "USER", "content": 1}]},
    {"history": [{"role": "USER", "content": "private", "extra": True}]},
    {"deadline_at": "2026-02-30T02:03:00.123Z"},
    {"deadline_at": "2026-11-11T02:03:00Z"},
    {"resolved_context": {}},
    {"resolved_context": {"start_time": "2026-11-10T00:00:00.000Z"}},
])
def test_request_has_no_coercion_or_unknown_fields(context_data, update):
    with pytest.raises(ValidationError):
        J01Request.model_validate(body(context_data) | update)


def context_interval():
    return {"start_time": "2026-11-10T00:00:00.000Z", "end_time": "2026-11-11T00:00:00.000Z", "time_zone": "Asia/Shanghai"}


@pytest.mark.parametrize("update", [
    {"sales_basis": None}, {"product_basis": ""}, {"refund_basis": 1}, {"unknown": "private"},
    {"time_zone": "UTC"}, {"start_time": "2026-02-30T00:00:00.000Z"},
    {"end_time": "2026-11-10T00:00:00.000Z"},
    {"end_time": "2026-11-09T00:00:00.000Z"},
])
def test_context_structure_and_real_interval_are_strict(context_data, update):
    with pytest.raises(ValidationError):
        J01Request.model_validate(body(context_data) | {"resolved_context": context_interval() | update})


@run_async
async def test_legal_large_history_and_nonnull_context_are_accepted_without_echo(context_data):
    context_data = context_data | {"question": "很长😀" * 5000}
    payload = body(context_data) | {
        "history": [{"role": role, "content": "历史" * 5000} for role in ["USER", "ASSISTANT"] * 15],
        "resolved_context": context_interval(),
    }
    parsed = J01Request.model_validate(payload)
    registry, receiver = ObservedRegistry(FakeClock()), HoldingReceiver()
    prepared = await ExecutionOrchestrator(registry, FakeP01(context_data)).prepare(
        parsed, grant=FAKE_GRANT, request_id=REQUEST_ID, receiver=receiver,
    )
    try:
        await prepared.start()
        await receiver.entered.wait()
        assert parsed.question not in receiver.computed.result.answer
        assert receiver.computed.result.execution_result.resolved_context is None
        assert not hasattr(prepared, "question") and not hasattr(prepared, "history")
    finally:
        await prepared.cancel()
    assert await registry.counts() == (0, 1)


@pytest.mark.parametrize("field,value", [
    ("execution_id", "802"), ("conversation_id", "702"), ("user_id", "102"),
    ("merchant_id", "2"), ("requestId", "11111111-1111-1111-1111-111111111111"),
    ("question", "不同的问题"), ("deadline_at", "2026-11-11T02:02:59.123Z"),
])
@run_async
async def test_every_p01_binding_is_required_before_prepared(context_data, field, value):
    registry = ObservedRegistry(FakeClock())
    worker, receiver = ObservedWorker(), HoldingReceiver()

    class MisboundP01(FakeP01):
        async def fetch_context(self, request, **kwargs):
            context = await super().fetch_context(request, **kwargs)
            return context.model_copy(update={field: value})

    p01 = MisboundP01(context_data)
    with pytest.raises(P01ProtocolError) as failure:
        await ExecutionOrchestrator(registry, p01, worker=worker).prepare(
            J01Request.model_validate(body(context_data)), grant=FAKE_GRANT, request_id=REQUEST_ID, receiver=receiver,
        )
    assert failure.value.__context__ is None
    snapshot = await registry.snapshot(registry.reservations[0])
    assert snapshot.state is ExecutionState.RESERVED
    assert snapshot.release_not_before == snapshot.reserved_at + 210
    assert worker.calls == 0 and not receiver.entered.is_set() and p01.calls == 1
    assert await registry.counts() == (0, 1)


@run_async
async def test_resource_preparation_finishes_before_ready_and_is_owned_until_real_exit(context_data, monkeypatch):
    registry = ObservedRegistry(FakeClock())
    worker, receiver = ObservedWorker(), HoldingReceiver()
    entered, prepared_resources, closing, finished = (asyncio.Event() for _ in range(4))

    @asynccontextmanager
    async def resources(reservation):
        lease = await registry.own_resource(reservation, ResourceKind.CONNECTION)
        try:
            entered.set()
            await prepared_resources.wait()
            yield
        finally:
            closing.set()
            await finished.wait()
            await registry.confirm_closed(lease)

    pending = asyncio.create_task(ExecutionOrchestrator(registry, FakeP01(context_data), worker=worker).prepare(
        J01Request.model_validate(body(context_data)), grant=FAKE_GRANT, request_id=REQUEST_ID,
        receiver=receiver, resources=resources,
    ))
    await entered.wait()
    assert not pending.done() and worker.calls == 0
    assert await registry.counts() == (1, 1)
    prepared_resources.set()
    handle = await pending

    async def exhausted(tasks, *, timeout):
        assert tasks == {handle.task} and timeout == 5
        await closing.wait()
        return set(), tasks

    monkeypatch.setattr(asyncio, "wait", exhausted)
    await handle.cancel()
    assert not handle.task.done()
    snapshot = await registry.snapshot(handle.reservation)
    assert snapshot.slot_held and ResourceKind.CONNECTION in snapshot.resources
    assert await registry.counts() == (1, 1)
    finished.set()
    await asyncio.gather(handle.task, return_exceptions=True)
    await handle.cancel()
    assert await registry.counts() == (0, 1)
    await handle.cancel()
    assert await registry.counts() == (0, 1)
    assert worker.calls == 0 and not receiver.entered.is_set()


@run_async
async def test_shutdown_prepared_tasks_uses_one_shared_budget(context_data, monkeypatch):
    registry = ObservedRegistry(FakeClock())
    worker, receiver = ObservedWorker(), HoldingReceiver()
    p01 = FakeP01(context_data)
    orchestrator = ExecutionOrchestrator(registry, p01, worker=worker)
    handles = [await orchestrator.prepare(
        J01Request.model_validate(body(context_data) | {"execution_id": str(execution_id)}),
        grant=FAKE_GRANT, request_id=REQUEST_ID, receiver=receiver,
    ) for execution_id in range(801, 806)]
    original_wait, waits = asyncio.wait, []

    async def observed_wait(tasks, *, timeout):
        waits.append((set(tasks), timeout))
        return await original_wait(tasks, timeout=timeout)

    monkeypatch.setattr(asyncio, "wait", observed_wait)
    report = await registry.shutdown()
    assert waits == [({handle.task for handle in handles}, 5)]
    assert report.pending_tasks == report.active_slots == report.unconfirmed_resources == 0
    assert all(handle.task.done() for handle in handles)
    for handle in handles:
        assert (await registry.snapshot(handle.reservation)).state is ExecutionState.ABANDONED
    assert worker.calls == 0 and p01.calls == 5 and not receiver.entered.is_set()


@run_async
async def test_prepare_cancelled_before_managed_task_first_step_cannot_leak_reservation(context_data, monkeypatch):
    registry = ObservedRegistry(FakeClock())
    p01, worker = FakeP01(context_data), ObservedWorker()
    original = registry.start_task

    async def cancel_before_first_step(reservation, operation):
        task = await original(reservation, operation)
        task.cancel()
        return task

    monkeypatch.setattr(registry, "start_task", cancel_before_first_step)
    with pytest.raises(asyncio.CancelledError):
        await ExecutionOrchestrator(registry, p01, worker=worker).prepare(
            J01Request.model_validate(body(context_data)), grant=FAKE_GRANT,
            request_id=REQUEST_ID, receiver=HoldingReceiver(),
        )
    assert p01.calls == worker.calls == 0
    assert await registry.counts() == (0, 0)


@pytest.mark.parametrize("stage", ["enter", "deadline", "cancel"])
@run_async
async def test_resource_failure_deadline_and_cancellation_cannot_become_prepared(context_data, stage):
    clock = FakeClock()
    registry = ObservedRegistry(clock)
    worker, receiver = ObservedWorker(), HoldingReceiver()

    @asynccontextmanager
    async def resources(reservation):
        if stage == "enter":
            raise RuntimeError("private " + FAKE_GRANT)
        if stage == "deadline":
            clock.advance(180)
        if stage == "cancel":
            asyncio.current_task().cancel()
        yield

    expected = {"enter": MockExecutionFailed, "deadline": ExecutionDeadlineExceeded, "cancel": asyncio.CancelledError}[stage]
    with pytest.raises(expected):
        await ExecutionOrchestrator(registry, FakeP01(context_data), worker=worker).prepare(
            J01Request.model_validate(body(context_data)), grant=FAKE_GRANT, request_id=REQUEST_ID,
            receiver=receiver, resources=resources,
        )
    assert worker.calls == 0 and not receiver.entered.is_set()
    assert (await registry.snapshot(registry.reservations[0])).state is ExecutionState.ABANDONED
    assert await registry.counts() == (0, 1)


@run_async
async def test_start_rechecks_deadline_and_does_not_start_twice(context_data):
    clock = FakeClock()
    registry = ObservedRegistry(clock)
    worker, receiver = ObservedWorker(), HoldingReceiver()
    handle = await ExecutionOrchestrator(registry, FakeP01(context_data), worker=worker).prepare(
        J01Request.model_validate(body(context_data)), grant=FAKE_GRANT, request_id=REQUEST_ID, receiver=receiver,
    )
    clock.advance(180)
    with pytest.raises(ExecutionDeadlineExceeded):
        await handle.start()
    assert handle.task.done() and worker.calls == 0
    assert await registry.counts() == (0, 1)


@run_async
async def test_p01_is_outside_registry_lock_and_waiting_cancel_is_uncertain(context_data):
    registry = ObservedRegistry(FakeClock())
    entered, closing, finish = (asyncio.Event() for _ in range(3))
    worker, receiver = ObservedWorker(), HoldingReceiver()

    class WaitingP01(FakeP01):
        async def fetch_context(self, request, **kwargs):
            self.calls += 1
            assert await registry.counts() == (1, 1)
            entered.set()
            try:
                await asyncio.Event().wait()
            finally:
                closing.set()
                await finish.wait()

    p01 = WaitingP01(context_data)
    task = asyncio.create_task(ExecutionOrchestrator(registry, p01, worker=worker).prepare(
        J01Request.model_validate(body(context_data)), grant=FAKE_GRANT, request_id=REQUEST_ID, receiver=receiver,
    ))
    await entered.wait()
    assert not task.done()
    task.cancel()
    await closing.wait()
    assert await registry.counts() == (1, 1)
    snapshot = await registry.snapshot(registry.reservations[0])
    assert snapshot.state is ExecutionState.RESERVED
    assert set(snapshot.resources) == {ResourceKind.TASK, ResourceKind.P01_REQUEST}
    assert snapshot.release_not_before == snapshot.reserved_at + 210
    finish.set()
    with pytest.raises(asyncio.CancelledError):
        await task
    assert await registry.counts() == (0, 1)
    assert p01.calls == 1 and worker.calls == 0 and not receiver.entered.is_set()


@run_async
async def test_gate_keeps_one_task_and_never_bypasses_admission(context_data):
    registry = ObservedRegistry(FakeClock())
    p01 = FakeP01(context_data)
    worker, receiver = ObservedWorker(), HoldingReceiver()
    orchestrator = ExecutionOrchestrator(registry, p01, worker=worker)
    handles = []
    try:
        for execution_id in range(801, 806):
            handles.append(await orchestrator.prepare(
                J01Request.model_validate(body(context_data) | {"execution_id": str(execution_id)}),
                grant=FAKE_GRANT, request_id=REQUEST_ID, receiver=receiver,
            ))
        assert await registry.counts() == (5, 5)
        for execution_id, code in [("801", "EXECUTION_ALREADY_RUNNING"), ("806", "RATE_LIMITED")]:
            with pytest.raises(AdmissionRejected) as error:
                await orchestrator.prepare(
                    J01Request.model_validate(body(context_data) | {"execution_id": execution_id}),
                    grant=FAKE_GRANT, request_id=REQUEST_ID, receiver=receiver,
                )
            assert error.value.code == code
        assert p01.calls == 5 and worker.calls == 0
        assert len({handle.task for handle in handles}) == 5
        await handles[0].start()
        with pytest.raises(InvalidTransition):
            await handles[0].start()
    finally:
        await asyncio.gather(*(handle.cancel() for handle in handles))
    assert await registry.counts() == (0, 5)
