import asyncio
from dataclasses import fields
from functools import wraps
import time

import httpx
import pytest

from app.execution.execution_registry import (
    ACTIVE_EXECUTION_LIMIT, CLEANUP_BUDGET_SECONDS, REGISTRY_LIMIT,
    AdmissionRejected, ExecutionRegistry, ExecutionState, InvalidTransition,
    Reservation, ResourceKind, StaleReservation,
)
from app.core.internal_auth import InternalServiceAuth
from app.clients.p01_client import P01Client, P01Uncertain
from app.schemas import P01Context, P01Request
from app.core.settings import Settings


class FakeMonotonic:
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
    return FakeMonotonic()


@pytest.fixture
def registry(clock):
    return ExecutionRegistry(monotonic=clock)


async def uncertain(registry, execution_id="801"):
    reservation = await registry.reserve(execution_id)
    network = await registry.begin_p01(reservation)
    await registry.p01_uncertain(reservation)
    await registry.confirm_closed(network)
    return reservation


async def running(registry, context_data, execution_id="801"):
    reservation = await registry.reserve(execution_id)
    network = await registry.begin_p01(reservation)
    context = P01Context.model_validate({**context_data, "execution_id": execution_id})
    await registry.start_running(reservation, context)
    await registry.confirm_closed(network)
    return reservation


@run_async
async def test_first_reservation_owns_slot_and_protects_id(registry):
    reservation = await registry.reserve("801")
    snapshot = await registry.snapshot(reservation)
    assert snapshot.state is ExecutionState.RESERVED
    assert snapshot.slot_held
    assert snapshot.resources == ()
    assert await registry.counts() == (1, 1)


@run_async
async def test_duplicate_has_frozen_error_and_no_partial_record(registry):
    original = await registry.reserve("801")
    with pytest.raises(AdmissionRejected) as failure:
        await registry.reserve("801")
    assert (failure.value.status_code, failure.value.code) == (409, "EXECUTION_ALREADY_RUNNING")
    assert failure.value.reason == "duplicate_execution"
    assert await registry.snapshot(original)
    assert await registry.counts() == (1, 1)


@run_async
async def test_distinct_ids_reserve_independently(registry):
    first, second = await asyncio.gather(registry.reserve("801"), registry.reserve("802"))
    assert first is not second
    assert first.execution_id == "801"
    assert second.execution_id == "802"
    assert await registry.counts() == (2, 2)


@run_async
async def test_two_hundred_concurrent_duplicate_attempts_have_one_winner(registry):
    before = asyncio.all_tasks()
    gate = asyncio.Event()

    async def attempt():
        await gate.wait()
        return await registry.reserve("801")

    tasks = [asyncio.create_task(attempt()) for _ in range(200)]
    gate.set()
    results = await asyncio.gather(*tasks, return_exceptions=True)
    assert sum(isinstance(result, Reservation) for result in results) == 1
    failures = [result for result in results if isinstance(result, AdmissionRejected)]
    assert len(failures) == 199
    assert all(failure.code == "EXECUTION_ALREADY_RUNNING" for failure in failures)
    assert await registry.counts() == (1, 1)
    assert asyncio.all_tasks() == before


@run_async
async def test_concurrent_distinct_ids_never_exceed_five_slots(registry):
    results = await asyncio.gather(*(registry.reserve(str(i)) for i in range(1, 101)), return_exceptions=True)
    assert sum(isinstance(result, Reservation) for result in results) == 5
    failures = [result for result in results if isinstance(result, AdmissionRejected)]
    assert len(failures) == 95
    assert all((failure.status_code, failure.code, failure.reason) == (429, "RATE_LIMITED", "active_capacity")
               for failure in failures)
    assert await registry.counts() == (5, 5)


@run_async
async def test_fifth_succeeds_sixth_rejects_without_task_or_network(registry, monkeypatch):
    def forbidden(*args, **kwargs):
        pytest.fail("Admission must not create a task or call P01")

    monkeypatch.setattr(asyncio, "create_task", forbidden)
    monkeypatch.setattr(P01Client, "fetch_context", forbidden)
    reservations = [await registry.reserve(str(i)) for i in range(1, 6)]
    assert (await registry.snapshot(reservations[4])).slot_held
    with pytest.raises(AdmissionRejected, match="active_capacity"):
        await registry.reserve("6")
    assert await registry.counts() == (5, 5)


@run_async
async def test_512_records_are_not_512_active_slots_and_513th_rejects(registry):
    reservations = []
    for i in range(1, 513):
        reservation = await uncertain(registry, str(i))
        assert await registry.return_slot(reservation)
        reservations.append(reservation)
    assert await registry.counts() == (0, 512)
    with pytest.raises(AdmissionRejected) as failure:
        await registry.reserve("513")
    assert (failure.value.status_code, failure.value.code, failure.value.reason) == (429, "RATE_LIMITED", "registry_capacity")
    assert await registry.counts() == (0, 512)
    for reservation in reservations:
        assert (await registry.snapshot(reservation)).state is ExecutionState.RESERVED


@pytest.mark.parametrize("capacity", ["active", "registry"])
@run_async
async def test_duplicate_check_precedes_both_capacity_checks(registry, capacity):
    if capacity == "active":
        for i in range(1, 6):
            await registry.reserve(str(i))
    else:
        for i in range(1, 513):
            reservation = await uncertain(registry, str(i))
            await registry.return_slot(reservation)
    with pytest.raises(AdmissionRejected) as failure:
        await registry.reserve("1")
    assert (failure.value.status_code, failure.value.code) == (409, "EXECUTION_ALREADY_RUNNING")


@run_async
async def test_admission_reclaims_only_fully_eligible_records(registry, clock):
    old = await uncertain(registry, "1")
    held = await uncertain(registry, "2")
    await registry.return_slot(old)
    for i in range(3, 6):
        await registry.reserve(str(i))
    clock.advance(210)
    # held 的资源也已确认终止，因此允许在完整释放时归还尚未主动归还的名额。
    new = await registry.reserve("6")
    assert new.execution_id == "6"
    with pytest.raises(StaleReservation):
        await registry.snapshot(old)
    with pytest.raises(StaleReservation):
        await registry.snapshot(held)
    assert await registry.counts() == (4, 4)


@pytest.mark.parametrize("finish", ["terminal", "abandoned"])
@run_async
async def test_legal_authorized_lifecycle_does_not_automatically_return_slot(registry, context_data, finish):
    reservation = await running(registry, context_data)
    assert (await registry.snapshot(reservation)).state is ExecutionState.RUNNING
    if finish == "terminal":
        await registry.terminal(reservation, done_sent=True)
        expected = ExecutionState.TERMINAL
    else:
        await registry.abandon(reservation)
        expected = ExecutionState.ABANDONED
    snapshot = await registry.snapshot(reservation)
    assert snapshot.state is expected
    assert snapshot.slot_held
    assert await registry.return_slot(reservation)
    assert await registry.counts() == (0, 1)
    assert (await registry.snapshot(reservation)).state is expected


@pytest.mark.parametrize("done_sent", [False, None, 1])
@run_async
async def test_generated_or_queued_done_is_not_terminal(registry, context_data, done_sent):
    reservation = await running(registry, context_data)
    with pytest.raises(InvalidTransition):
        await registry.terminal(reservation, done_sent=done_sent)
    assert (await registry.snapshot(reservation)).state is ExecutionState.RUNNING


@pytest.mark.parametrize("state", ["RESERVED", "RUNNING", "TERMINAL", "ABANDONED"])
@run_async
async def test_no_p01_reissue_or_state_regression(registry, context_data, state):
    if state == "RESERVED":
        reservation = await uncertain(registry)
    else:
        reservation = await running(registry, context_data)
        if state == "TERMINAL":
            await registry.terminal(reservation, done_sent=True)
        elif state == "ABANDONED":
            await registry.abandon(reservation)
    with pytest.raises(InvalidTransition):
        await registry.begin_p01(reservation)
    with pytest.raises(InvalidTransition):
        await registry.start_running(reservation, P01Context.model_validate(context_data))
    if state != "RUNNING":
        with pytest.raises(InvalidTransition):
            await registry.terminal(reservation, done_sent=True)
        with pytest.raises(InvalidTransition):
            await registry.abandon(reservation)
    assert (await registry.snapshot(reservation)).state.value == state


@run_async
async def test_unissued_or_mismatched_p01_cannot_authorize(registry, context_data):
    reservation = await registry.reserve("999")
    with pytest.raises(InvalidTransition):
        await registry.start_running(reservation, P01Context.model_validate(context_data))
    await registry.begin_p01(reservation)
    with pytest.raises(InvalidTransition, match="binding"):
        await registry.start_running(reservation, P01Context.model_validate(context_data))
    assert (await registry.snapshot(reservation)).state is ExecutionState.RESERVED


@run_async
async def test_stale_record_and_resource_handles_cannot_release_new_generation(registry):
    old = await registry.reserve("801")
    old_connection = await registry.own_resource(old, ResourceKind.CONNECTION)
    await registry.cancel_before_p01(old)
    await registry.confirm_closed(old_connection)
    released = await registry.release(old)
    assert released.state is ExecutionState.RELEASED
    assert not released.slot_held
    new = await registry.reserve("801")
    for operation in (registry.return_slot(old), registry.release(old), registry.confirm_closed(old_connection),
                      registry.return_slot(Reservation("801"))):
        with pytest.raises(StaleReservation):
            await operation
    assert (await registry.snapshot(new)).slot_held
    assert await registry.counts() == (1, 1)


@run_async
async def test_concurrent_duplicate_slot_returns_are_idempotent(registry):
    reservation = await uncertain(registry)
    assert all(await asyncio.gather(*(registry.return_slot(reservation) for _ in range(100))))
    assert await registry.counts() == (0, 1)


@run_async
async def test_definitive_rejection_waits_for_network_resource_confirmation(registry):
    reservation = await registry.reserve("801")
    network = await registry.begin_p01(reservation)
    await registry.p01_rejected(reservation)
    assert not await registry.return_slot(reservation)
    assert await registry.release(reservation) is None
    await registry.confirm_closed(network)
    await registry.confirm_closed(network)
    released = await registry.release(reservation)
    assert released.state is ExecutionState.RELEASED
    assert await registry.counts() == (0, 0)


@run_async
async def test_cancel_before_sending_is_safe_but_cancellation_after_send_is_uncertain(registry):
    before = await registry.reserve("801")
    await registry.cancel_before_p01(before)
    with pytest.raises(InvalidTransition):
        await registry.begin_p01(before)
    assert (await registry.release(before)).state is ExecutionState.RELEASED
    sent = await registry.reserve("802")
    network = await registry.begin_p01(sent)
    with pytest.raises(InvalidTransition):
        await registry.cancel_before_p01(sent)
    await registry.p01_uncertain(sent)
    assert not await registry.return_slot(sent)
    await registry.confirm_closed(network)
    assert await registry.return_slot(sent)
    assert await registry.release(sent) is None


@run_async
async def test_uncertain_result_is_not_retried_and_does_not_refresh_first_reservation(registry, clock, context_data):
    calls = []

    def timeout(request):
        calls.append(request.url.path)
        raise httpx.ReadTimeout("untrusted response", request=request)

    reservation = await registry.reserve("801")
    network = await registry.begin_p01(reservation)
    async with httpx.AsyncClient(base_url="http://java.test", transport=httpx.MockTransport(timeout)) as client:
        authentication = InternalServiceAuth(Settings("fake-python-key", "fake-java-key", "http://java.test"))
        with pytest.raises(P01Uncertain):
            await P01Client(client, authentication).fetch_context(
                P01Request(purpose="CHAT", execution_id="801", conversation_id="701"),
                grant="x" * 43, request_id=context_data["requestId"],
            )
    clock.advance(100)
    await registry.p01_uncertain(reservation)
    await registry.confirm_closed(network)
    await registry.p01_uncertain(reservation)
    assert await registry.return_slot(reservation)
    assert (await registry.snapshot(reservation)).release_not_before == 1210
    with pytest.raises(InvalidTransition):
        await registry.begin_p01(reservation)
    assert calls == ["/internal/v1/agent/context"]
    assert await registry.counts() == (0, 1)


@run_async
async def test_uncertain_retention_is_strictly_210_monotonic_seconds(registry, clock):
    reservation = await uncertain(registry)
    await registry.return_slot(reservation)
    clock.advance(209.999)
    assert await registry.release(reservation) is None
    assert await registry.reclaim() == 0
    with pytest.raises(AdmissionRejected):
        await registry.reserve("801")
    clock.advance(0.0011)
    released = await registry.release(reservation)
    assert released.state is ExecutionState.RELEASED
    assert await registry.counts() == (0, 0)


@pytest.mark.parametrize("finish", ["terminal", "abandoned"])
@pytest.mark.parametrize("grant_time,retention", [
    ("2026-11-11T02:03:10.123Z", 210),
    ("2026-11-11T02:04:00.123Z", 240),
])
@run_async
async def test_terminal_retention_uses_later_java_deadline_plus_30_or_grant(
    registry, clock, context_data, finish, grant_time, retention,
):
    reservation = await running(registry, {**context_data, "grant_expires_at": grant_time})
    if finish == "terminal":
        await registry.terminal(reservation, done_sent=True)
    else:
        await registry.abandon(reservation)
    assert (await registry.snapshot(reservation)).release_not_before == 1000 + retention
    await registry.return_slot(reservation)
    clock.advance(retention - 0.5)
    assert await registry.release(reservation) is None
    clock.advance(0.5)
    assert (await registry.release(reservation)).state is ExecutionState.RELEASED


@run_async
async def test_mapping_uses_java_time_differences_at_receipt_without_local_wall_clock(registry, clock, context_data, monkeypatch):
    reservation = await registry.reserve("801")
    network = await registry.begin_p01(reservation)
    clock.advance(4.25)
    monkeypatch.setattr(time, "time", lambda: pytest.fail("Wall clock must not participate"))
    await registry.start_running(reservation, P01Context.model_validate(context_data))
    await registry.confirm_closed(network)
    snapshot = await registry.snapshot(reservation)
    assert snapshot.reserved_at == 1000
    assert snapshot.deadline == 1184.25
    assert snapshot.grant_expires == 1214.25
    assert snapshot.release_not_before == 1214.25


@run_async
async def test_wall_clock_forward_and_backward_jumps_do_not_change_retention(registry, clock, monkeypatch):
    reservation = await uncertain(registry)
    await registry.return_slot(reservation)
    for wall_time in (0, 10**12, -10**12):
        monkeypatch.setattr(time, "time", lambda: wall_time)
        assert await registry.release(reservation) is None
    clock.advance(210)
    assert (await registry.release(reservation)).state is ExecutionState.RELEASED


@run_async
async def test_running_is_not_deleted_or_slot_returned_by_time_alone(registry, clock, context_data):
    reservation = await running(registry, context_data)
    clock.advance(10000)
    assert await registry.reclaim() == 0
    assert await registry.release(reservation) is None
    assert not await registry.return_slot(reservation)
    assert (await registry.snapshot(reservation)).state is ExecutionState.RUNNING


@pytest.mark.parametrize("kind", [ResourceKind.CONNECTION, ResourceKind.QUEUE, ResourceKind.BUFFER])
@run_async
async def test_every_real_resource_must_confirm_termination_before_slot_or_record_release(registry, clock, context_data, kind):
    reservation = await running(registry, context_data)
    resource = await registry.own_resource(reservation, kind)
    await registry.abandon(reservation)
    clock.advance(1000)
    assert not await registry.return_slot(reservation)
    assert await registry.release(reservation) is None
    assert await registry.reclaim() == 0
    assert (await registry.snapshot(reservation)).resources == (kind,)
    await registry.confirm_closed(resource)
    assert await registry.return_slot(reservation)
    assert (await registry.release(reservation)).state is ExecutionState.RELEASED


@run_async
async def test_failed_cleanup_keeps_owner_and_does_not_evict_expired_record(registry, clock, context_data):
    reservation = await running(registry, context_data)
    connection = await registry.own_resource(reservation, ResourceKind.CONNECTION)
    await registry.abandon(reservation)
    with pytest.raises(RuntimeError):
        raise RuntimeError("simulated resource close failure")
    clock.advance(1000)
    assert not await registry.return_slot(reservation)
    assert await registry.reclaim() == 0
    assert (await registry.snapshot(reservation)).slot_held
    with pytest.raises(AdmissionRejected):
        await registry.reserve("801")
    await registry.confirm_closed(connection)
    assert await registry.return_slot(reservation)


@run_async
async def test_task_cancellation_is_not_proof_that_task_finished(registry, context_data):
    reservation = await running(registry, context_data)
    started, cancelling, finish = asyncio.Event(), asyncio.Event(), asyncio.Event()

    async def worker():
        try:
            started.set()
            await asyncio.Event().wait()
        finally:
            cancelling.set()
            await finish.wait()

    task = asyncio.create_task(worker())
    lease = await registry.track_task(reservation, task)
    try:
        await started.wait()
        await registry.abandon(reservation)
        task.cancel()
        await cancelling.wait()
        with pytest.raises(InvalidTransition):
            await registry.confirm_closed(lease)
        assert not await registry.return_slot(reservation)
        assert await registry.counts() == (1, 1)
    finally:
        finish.set()
        await asyncio.gather(task, return_exceptions=True)
    assert await registry.return_slot(reservation)
    assert (await registry.snapshot(reservation)).resources == ()


@run_async
async def test_task_done_drops_reference_and_retrieves_exception_without_storing_it(registry, context_data):
    reservation = await running(registry, context_data)
    complete = asyncio.Event()

    async def worker():
        raise RuntimeError("private diagnostic not retained")

    task = asyncio.create_task(worker())
    await registry.track_task(reservation, task)
    task.add_done_callback(lambda _: complete.set())
    await complete.wait()
    resource = next(iter(registry._entries["801"].resources.values()))
    assert resource.terminated
    assert resource.task is None
    assert "exception" not in {item.name for item in fields(resource)}
    await registry.abandon(reservation)
    assert await registry.return_slot(reservation)
    assert (await registry.snapshot(reservation)).resources == ()


@run_async
async def test_registry_metadata_does_not_retain_p01_context_or_business_content(registry, context_data):
    reservation = await running(registry, context_data)
    entry = registry._entries[reservation.execution_id]
    assert all(not isinstance(value, (P01Context, asyncio.Task)) for value in vars(entry).values())
    for forbidden in (context_data["question"], "service_key", "question", "P01Context"):
        assert forbidden not in repr(entry)


@run_async
async def test_no_resource_can_be_attached_after_slot_return_or_terminal_state(registry, context_data):
    reservation = await running(registry, context_data)
    await registry.abandon(reservation)
    with pytest.raises(InvalidTransition):
        await registry.own_resource(reservation, ResourceKind.CONNECTION)
    assert await registry.return_slot(reservation)
    with pytest.raises(InvalidTransition):
        await registry.own_resource(reservation, ResourceKind.QUEUE)


@run_async
async def test_shutdown_cancels_all_tasks_and_resources_close_outside_registry_lock(registry, context_data):
    reservations, tasks, started = [], [], []
    for i in range(1, 6):
        reservation = await running(registry, context_data, str(i))
        connection = await registry.own_resource(reservation, ResourceKind.CONNECTION)
        ready = asyncio.Event()

        async def worker(resource=connection, event=ready):
            try:
                event.set()
                await asyncio.Event().wait()
            finally:
                await registry.confirm_closed(resource)

        task = asyncio.create_task(worker())
        await registry.track_task(reservation, task)
        reservations.append(reservation)
        tasks.append(task)
        started.append(ready)
    await asyncio.gather(*(event.wait() for event in started))
    report = await registry.shutdown()
    assert (report.pending_tasks, report.active_slots, report.protected_records, report.unconfirmed_resources) == (0, 0, 5, 0)
    assert all(task.done() for task in tasks)
    for reservation in reservations:
        assert (await registry.snapshot(reservation)).state is ExecutionState.ABANDONED
    with pytest.raises(InvalidTransition, match="closed"):
        await registry.reserve("9")


@run_async
async def test_shutdown_uses_one_five_second_budget_and_preserves_unconfirmed_tasks(registry, context_data, monkeypatch):
    tasks, cancelling, reservations = [], [], []
    finish = asyncio.Event()
    for i in range(1, 6):
        reservation = await running(registry, context_data, str(i))
        started, cancelled = asyncio.Event(), asyncio.Event()

        async def worker(ready=started, cancellation=cancelled):
            try:
                ready.set()
                await asyncio.Event().wait()
            finally:
                cancellation.set()
                await finish.wait()

        task = asyncio.create_task(worker())
        await registry.track_task(reservation, task)
        await started.wait()
        tasks.append(task)
        cancelling.append(cancelled)
        reservations.append(reservation)
    budgets = []

    async def budget_expired(waiting, *, timeout):
        budgets.append(timeout)
        assert set(waiting) == set(tasks)
        await asyncio.gather(*(event.wait() for event in cancelling))
        return set(), set(waiting)

    monkeypatch.setattr("app.execution.execution_registry.asyncio.wait", budget_expired)
    try:
        report = await registry.shutdown()
        assert budgets == [5]
        assert (report.pending_tasks, report.active_slots, report.protected_records) == (5, 5, 5)
        assert await registry.counts() == (5, 5)
        for reservation in reservations:
            assert (await registry.snapshot(reservation)).slot_held
    finally:
        finish.set()
        await asyncio.gather(*tasks, return_exceptions=True)
    report = await registry.shutdown()
    assert report.active_slots == report.pending_tasks == report.unconfirmed_resources == 0
    assert report.protected_records == 5


@run_async
async def test_shutdown_unknown_p01_keeps_reserved_and_does_not_fake_connection_close(registry, clock):
    reservation = await registry.reserve("801")
    network = await registry.begin_p01(reservation)
    report = await registry.shutdown()
    assert (report.active_slots, report.protected_records, report.unconfirmed_resources) == (1, 1, 1)
    assert (await registry.snapshot(reservation)).state is ExecutionState.RESERVED
    await registry.confirm_closed(network)
    assert await registry.return_slot(reservation)
    assert await registry.release(reservation) is None
    clock.advance(210)
    assert (await registry.release(reservation)).state is ExecutionState.RELEASED


@run_async
async def test_shutdown_unissued_preparation_is_released_only_after_resource_close(registry):
    reservation = await registry.reserve("801")
    connection = await registry.own_resource(reservation, ResourceKind.CONNECTION)
    report = await registry.shutdown()
    assert report.active_slots == 1
    await registry.confirm_closed(connection)
    assert (await registry.release(reservation)).state is ExecutionState.RELEASED


def test_frozen_capacity_constants():
    assert ACTIVE_EXECUTION_LIMIT == 5
    assert REGISTRY_LIMIT == 512
    assert CLEANUP_BUDGET_SECONDS == 5
