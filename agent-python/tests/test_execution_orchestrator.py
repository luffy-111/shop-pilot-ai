import asyncio
from functools import wraps
import weakref

import httpx
import pytest

from app.execution_orchestrator import (
    ExecutionDeadlineExceeded, ExecutionOrchestrator, MockExecutionFailed,
)
from app.execution_registry import (
    AdmissionRejected, ExecutionRegistry, ExecutionState, ResourceKind, StaleReservation,
)
from app.internal_auth import InternalServiceAuth
from app.main import app
from app.mock_worker import DeterministicMockWorker, MockResult
from app.p01_client import P01Client, P01ProtocolError, P01Rejected, P01Uncertain
from app.schemas import P01Context, P01Request
from app.settings import Settings


REQUEST_ID = "abcdefab-abcd-abcd-abcd-abcdefabcdef"
FAKE_GRANT = "x" * 43


def run_async(test):
    @wraps(test)
    def run(*args, **kwargs):
        return asyncio.run(test(*args, **kwargs))
    return run


class FakeClock:
    def __init__(self):
        self.now = 1000.0

    def __call__(self):
        return self.now

    def advance(self, seconds):
        self.now += seconds


class ObservedRegistry(ExecutionRegistry):
    def __init__(self, clock):
        super().__init__(monotonic=clock)
        self.reservations = []

    async def reserve(self, execution_id):
        reservation = await super().reserve(execution_id)
        self.reservations.append(reservation)
        return reservation


class FakeP01:
    def __init__(self, context_data, *, failure=None):
        self.context_data = context_data
        self.failure = failure
        self.calls = 0

    async def fetch_context(self, request, *, grant, request_id):
        self.calls += 1
        assert grant == FAKE_GRANT
        assert request_id == REQUEST_ID
        if self.failure is not None:
            raise self.failure
        return P01Context.model_validate({**self.context_data, "execution_id": request.execution_id})


class ObservedWorker(DeterministicMockWorker):
    def __init__(self):
        self.calls = 0

    async def run(self, context):
        self.calls += 1
        return await super().run(context)


class HoldingReceiver:
    def __init__(self):
        self.entered = asyncio.Event()
        self.finish = asyncio.Event()
        self.computed = None

    async def __call__(self, computed):
        self.computed = computed
        self.entered.set()
        await self.finish.wait()


def request(execution_id="801"):
    return P01Request(purpose="CHAT", execution_id=execution_id, conversation_id="701")


async def reject_output(computed):
    pytest.fail("A failed or cancelled execution must not produce a normal Mock output")


@pytest.fixture
def clock():
    return FakeClock()


@pytest.fixture
def registry(clock):
    return ObservedRegistry(clock)


@run_async
async def test_computation_waits_for_handoff_without_claiming_terminal(registry, context_data):
    p01, worker, receiver = FakeP01(context_data), ObservedWorker(), HoldingReceiver()
    orchestration = ExecutionOrchestrator(registry, p01, worker=worker)
    task = asyncio.create_task(orchestration.run(request(), grant=FAKE_GRANT, request_id=REQUEST_ID, receiver=receiver))
    await receiver.entered.wait()
    reservation = receiver.computed.reservation
    try:
        assert (await registry.snapshot(reservation)).state is ExecutionState.RUNNING
        assert await registry.counts() == (1, 1)
        assert not task.done()
        assert receiver.computed.result == MockResult()
        assert receiver.computed.request_id == REQUEST_ID
        assert receiver.computed.conversation_id == "701"
        assert p01.calls == worker.calls == 1
    finally:
        receiver.finish.set()
        await task
    # 接收器仅返回不能证明 done 发送；本轮输出会话结束后按未完整结束保留 ABANDONED。
    assert (await registry.snapshot(reservation)).state is ExecutionState.ABANDONED
    assert await registry.counts() == (0, 1)


@pytest.mark.parametrize("status,code", [
    (400, "PARAM_INVALID"), (401, "SERVICE_AUTH_FAILED"), (403, "EXECUTION_GRANT_INVALID"),
    (403, "EXECUTION_SCOPE_DENIED"), (503, "AUTH_STATE_UNAVAILABLE"),
])
@run_async
async def test_definitive_p01_rejection_preserves_classification_and_safely_releases(registry, context_data, status, code):
    p01 = FakeP01(context_data, failure=P01Rejected(status, code, REQUEST_ID))
    worker = ObservedWorker()
    with pytest.raises(P01Rejected) as failure:
        await ExecutionOrchestrator(registry, p01, worker=worker).run(
            request(), grant=FAKE_GRANT, request_id=REQUEST_ID, receiver=reject_output,
        )
    assert (failure.value.status_code, failure.value.code, failure.value.request_id) == (status, code, REQUEST_ID)
    assert failure.value.__context__ is None
    assert p01.calls == 1
    assert worker.calls == 0
    assert await registry.counts() == (0, 0)


@pytest.mark.parametrize("failure_type", [P01Uncertain, P01ProtocolError])
@run_async
async def test_uncertain_and_protocol_errors_keep_first_reserved_protection(
    registry, clock, context_data, failure_type,
):
    p01 = FakeP01(context_data, failure=failure_type("private " + FAKE_GRANT))
    worker = ObservedWorker()
    with pytest.raises(failure_type) as failure:
        await ExecutionOrchestrator(registry, p01, worker=worker).run(
            request(), grant=FAKE_GRANT, request_id=REQUEST_ID, receiver=reject_output,
        )
    assert not isinstance(failure.value, P01Rejected)
    assert FAKE_GRANT not in str(failure.value)
    assert failure.value.__context__ is None
    reservation = registry.reservations[0]
    snapshot = await registry.snapshot(reservation)
    assert snapshot.state is ExecutionState.RESERVED
    assert snapshot.reserved_at == 1000
    assert snapshot.release_not_before == 1210
    assert snapshot.resources == ()
    assert await registry.counts() == (0, 1)
    clock.advance(209.999)
    with pytest.raises(AdmissionRejected):
        await ExecutionOrchestrator(registry, p01).run(request(), grant=FAKE_GRANT, request_id=REQUEST_ID, receiver=reject_output)
    assert p01.calls == 1
    assert worker.calls == 0
    clock.advance(0.0011)
    assert await registry.reclaim() == 1


@pytest.mark.parametrize("field,value", [("conversation_id", "999"), ("requestId", "11111111-1111-1111-1111-111111111111")])
@run_async
async def test_misbound_context_is_uncertain_and_never_reaches_worker(registry, context_data, field, value):
    p01 = FakeP01({**context_data, field: value})
    worker = ObservedWorker()
    with pytest.raises(P01ProtocolError):
        await ExecutionOrchestrator(registry, p01, worker=worker).run(
            request(), grant=FAKE_GRANT, request_id=REQUEST_ID, receiver=reject_output,
        )
    assert worker.calls == 0
    assert (await registry.snapshot(registry.reservations[0])).state is ExecutionState.RESERVED
    assert await registry.counts() == (0, 1)


@run_async
async def test_one_hundred_duplicate_dispatches_create_one_coordinator_and_one_p01(registry, context_data):
    receiver, p01, worker = HoldingReceiver(), FakeP01(context_data), ObservedWorker()
    orchestrator = ExecutionOrchestrator(registry, p01, worker=worker)
    tasks = [asyncio.create_task(orchestrator.run(request(), grant=FAKE_GRANT, request_id=REQUEST_ID, receiver=receiver))
             for _ in range(100)]
    await receiver.entered.wait()
    receiver.finish.set()
    results = await asyncio.gather(*tasks, return_exceptions=True)
    failures = [result for result in results if isinstance(result, AdmissionRejected)]
    assert len(failures) == 99
    assert all(failure.code == "EXECUTION_ALREADY_RUNNING" for failure in failures)
    assert sum(result is None for result in results) == 1
    assert p01.calls == worker.calls == 1
    assert await registry.counts() == (0, 1)


@run_async
async def test_concurrent_dispatches_reserve_only_five_and_reject_before_p01(registry, context_data):
    five_entered, release = asyncio.Event(), asyncio.Event()

    class GatedP01(FakeP01):
        async def fetch_context(self, req, **kwargs):
            context = await super().fetch_context(req, **kwargs)
            if self.calls == 5:
                five_entered.set()
            await release.wait()
            return context

    p01, worker = GatedP01(context_data), ObservedWorker()
    outputs = []

    async def receiver(computed):
        outputs.append(computed)

    orchestrator = ExecutionOrchestrator(registry, p01, worker=worker)
    tasks = [asyncio.create_task(orchestrator.run(request(str(i)), grant=FAKE_GRANT, request_id=REQUEST_ID, receiver=receiver))
             for i in range(1, 31)]
    await five_entered.wait()
    assert await registry.counts() == (5, 5)
    assert p01.calls == 5
    assert worker.calls == 0
    release.set()
    results = await asyncio.gather(*tasks, return_exceptions=True)
    failures = [result for result in results if isinstance(result, AdmissionRejected)]
    assert len(failures) == 25
    assert all((failure.status_code, failure.code) == (429, "RATE_LIMITED") for failure in failures)
    assert p01.calls == worker.calls == len(outputs) == 5
    assert await registry.counts() == (0, 5)


@run_async
async def test_full_registry_refuses_without_creating_tasks_or_calling_p01(registry, context_data, monkeypatch):
    for i in range(1, 513):
        reservation = await registry.reserve(str(i))
        network = await registry.begin_p01(reservation)
        await registry.p01_uncertain(reservation)
        await registry.confirm_closed(network)
        await registry.return_slot(reservation)
    p01 = FakeP01(context_data)

    def forbidden(*args, **kwargs):
        pytest.fail("A capacity rejection must not create a coordinator")

    monkeypatch.setattr(asyncio, "create_task", forbidden)
    with pytest.raises(AdmissionRejected) as failure:
        await ExecutionOrchestrator(registry, p01).run(request("999"), grant=FAKE_GRANT, request_id=REQUEST_ID, receiver=reject_output)
    assert failure.value.reason == "registry_capacity"
    assert p01.calls == 0
    assert await registry.counts() == (0, 512)


@run_async
async def test_cancellation_during_p01_retains_resources_until_rpc_actually_unwinds(registry, context_data, monkeypatch):
    entered, closing, closed = asyncio.Event(), asyncio.Event(), asyncio.Event()

    class SlowCleanupP01(FakeP01):
        async def fetch_context(self, req, **kwargs):
            self.calls += 1
            self.task = asyncio.current_task()
            try:
                entered.set()
                await asyncio.Event().wait()
            finally:
                closing.set()
                await closed.wait()

    p01 = SlowCleanupP01(context_data)
    task = asyncio.create_task(ExecutionOrchestrator(registry, p01).run(
        request(), grant=FAKE_GRANT, request_id=REQUEST_ID, receiver=reject_output,
    ))
    await entered.wait()
    budgets = []

    async def expired(waiting, *, timeout):
        budgets.append(timeout)
        await closing.wait()
        return set(), set(waiting)

    monkeypatch.setattr("app.execution_orchestrator.asyncio.wait", expired)
    try:
        task.cancel()
        with pytest.raises(asyncio.CancelledError):
            await task
        reservation = registry.reservations[0]
        snapshot = await registry.snapshot(reservation)
        assert snapshot.state is ExecutionState.RESERVED
        assert ResourceKind.P01_REQUEST in snapshot.resources
        assert ResourceKind.TASK in snapshot.resources
        assert await registry.counts() == (1, 1)
        assert budgets == [5]
    finally:
        closed.set()
        await asyncio.gather(p01.task, return_exceptions=True)
    # 调用方已退出后，登记任务真实结束仍能在下一次注册表操作中安全收敛。
    assert await registry.counts() == (0, 1)
    assert (await registry.snapshot(registry.reservations[0])).state is ExecutionState.RESERVED
    assert p01.calls == 1


@run_async
async def test_cancel_after_authorization_before_mock_never_starts_worker(clock, context_data):
    authorized = asyncio.Event()

    class PausedRegistry(ObservedRegistry):
        async def start_running(self, reservation, context):
            await super().start_running(reservation, context)
            authorized.set()
            await asyncio.Event().wait()

    registry = PausedRegistry(clock)
    p01, worker = FakeP01(context_data), ObservedWorker()
    task = asyncio.create_task(ExecutionOrchestrator(registry, p01, worker=worker).run(
        request(), grant=FAKE_GRANT, request_id=REQUEST_ID, receiver=reject_output,
    ))
    await authorized.wait()
    task.cancel()
    with pytest.raises(asyncio.CancelledError):
        await task
    assert worker.calls == 0
    assert (await registry.snapshot(registry.reservations[0])).state is ExecutionState.ABANDONED
    assert await registry.counts() == (0, 1)


@pytest.mark.parametrize("swallow_cancel", [False, True])
@run_async
async def test_worker_cancel_waits_for_real_termination_and_never_emits_after_cancel(
    registry, context_data, monkeypatch, swallow_cancel,
):
    entered, closing, stopped = asyncio.Event(), asyncio.Event(), asyncio.Event()

    class Worker(DeterministicMockWorker):
        async def run(self, context):
            self.task = asyncio.current_task()
            try:
                entered.set()
                await asyncio.Event().wait()
            except asyncio.CancelledError:
                closing.set()
                await stopped.wait()
                if not swallow_cancel:
                    raise
                return MockResult()

    worker = Worker()
    task = asyncio.create_task(ExecutionOrchestrator(registry, FakeP01(context_data), worker=worker).run(
        request(), grant=FAKE_GRANT, request_id=REQUEST_ID, receiver=reject_output,
    ))
    await entered.wait()

    async def expired(waiting, *, timeout):
        assert timeout == 5
        await closing.wait()
        return set(), set(waiting)

    monkeypatch.setattr("app.execution_orchestrator.asyncio.wait", expired)
    try:
        task.cancel()
        with pytest.raises(asyncio.CancelledError):
            await task
        assert await registry.counts() == (1, 1)
        assert not await registry.return_slot(registry.reservations[0])
    finally:
        stopped.set()
        await asyncio.gather(worker.task, return_exceptions=True)
    assert await registry.counts() == (0, 1)
    assert (await registry.snapshot(registry.reservations[0])).state is ExecutionState.ABANDONED
    await registry.reconcile(registry.reservations[0])
    await registry.reconcile(registry.reservations[0])
    assert await registry.counts() == (0, 1)


@pytest.mark.parametrize("network_seconds", [180, 181])
@run_async
async def test_network_delay_cannot_extend_execution_deadline(registry, clock, context_data, network_seconds):
    class DelayedP01(FakeP01):
        async def fetch_context(self, req, **kwargs):
            context = await super().fetch_context(req, **kwargs)
            clock.advance(network_seconds)
            return context

    worker = ObservedWorker()
    with pytest.raises(ExecutionDeadlineExceeded) as failure:
        await ExecutionOrchestrator(registry, DelayedP01(context_data), worker=worker).run(
            request(), grant=FAKE_GRANT, request_id=REQUEST_ID, receiver=reject_output,
        )
    assert failure.value.code == "AGENT_TIMEOUT"
    assert worker.calls == 0
    assert (await registry.snapshot(registry.reservations[0])).state is ExecutionState.ABANDONED
    assert await registry.counts() == (0, 1)


@run_async
async def test_retention_remains_conservative_but_execution_budget_deducts_network_time(registry, clock, context_data):
    class DelayedP01(FakeP01):
        async def fetch_context(self, req, **kwargs):
            context = await super().fetch_context(req, **kwargs)
            clock.advance(4)
            return context

    async def receiver(computed):
        snapshot = await registry.snapshot(computed.reservation)
        assert snapshot.deadline == 1184
        assert snapshot.release_not_before == 1214
        assert await registry.remaining_seconds(computed.reservation) == 176

    await ExecutionOrchestrator(registry, DelayedP01(context_data)).run(
        request(), grant=FAKE_GRANT, request_id=REQUEST_ID, receiver=receiver,
    )


@run_async
async def test_expiry_during_mock_discards_result_before_output(registry, clock, context_data):
    class LateWorker(DeterministicMockWorker):
        async def run(self, context):
            clock.advance(180)
            return await super().run(context)

    with pytest.raises(ExecutionDeadlineExceeded):
        await ExecutionOrchestrator(registry, FakeP01(context_data), worker=LateWorker()).run(
            request(), grant=FAKE_GRANT, request_id=REQUEST_ID, receiver=reject_output,
        )
    assert await registry.counts() == (0, 1)


@run_async
async def test_grant_expiry_also_bounds_internal_execution(registry, clock, context_data):
    class DelayedP01(FakeP01):
        async def fetch_context(self, req, **kwargs):
            context = await super().fetch_context(req, **kwargs)
            clock.advance(31)
            return context

    data = {**context_data, "grant_expires_at": "2026-11-11T02:00:30.123Z"}
    with pytest.raises(ExecutionDeadlineExceeded):
        await ExecutionOrchestrator(registry, DelayedP01(data)).run(
            request(), grant=FAKE_GRANT, request_id=REQUEST_ID, receiver=reject_output,
        )


@run_async
async def test_deadline_timer_cancels_blocked_output_without_real_sleep(registry, context_data, monkeypatch):
    receiver = HoldingReceiver()

    class SimulatedDeadlineBudget:
        async def __aenter__(self):
            task = asyncio.current_task()
            asyncio.get_running_loop().call_soon(task.cancel)
            return self

        async def __aexit__(self, error_type, error, traceback):
            if error_type is asyncio.CancelledError:
                raise TimeoutError from None

        def expired(self):
            return True

    budgets = []

    def budget(seconds):
        budgets.append(seconds)
        return SimulatedDeadlineBudget()

    monkeypatch.setattr("app.execution_orchestrator.asyncio.timeout", budget)
    with pytest.raises(ExecutionDeadlineExceeded):
        await ExecutionOrchestrator(registry, FakeP01(context_data)).run(
            request(), grant=FAKE_GRANT, request_id=REQUEST_ID, receiver=receiver,
        )
    assert budgets == [180]
    assert receiver.entered.is_set()
    assert (await registry.snapshot(receiver.computed.reservation)).state is ExecutionState.ABANDONED
    assert await registry.counts() == (0, 1)


@pytest.mark.parametrize("failure", [RuntimeError("private " + FAKE_GRANT), TimeoutError("private timeout")])
@run_async
async def test_output_handoff_failure_is_not_terminal_or_falsely_a_deadline(registry, context_data, failure, caplog):
    async def receiver(computed):
        raise failure

    with pytest.raises(MockExecutionFailed) as caught:
        await ExecutionOrchestrator(registry, FakeP01(context_data)).run(
            request(), grant=FAKE_GRANT, request_id=REQUEST_ID, receiver=receiver,
        )
    assert caught.value.code == "INTERNAL_ERROR"
    assert caught.value.__context__ is None
    assert FAKE_GRANT not in str(caught.value)
    assert FAKE_GRANT not in caplog.text
    assert (await registry.snapshot(registry.reservations[0])).state is ExecutionState.ABANDONED
    assert await registry.counts() == (0, 1)


@run_async
async def test_simulated_done_confirmation_is_only_a_test_receiver(registry, context_data):
    class SimulatedDoneReceiver:
        async def __call__(self, computed):
            assert (await registry.snapshot(computed.reservation)).state is ExecutionState.RUNNING
            await registry.terminal(computed.reservation, done_sent=True)

    await ExecutionOrchestrator(registry, FakeP01(context_data)).run(
        request(), grant=FAKE_GRANT, request_id=REQUEST_ID, receiver=SimulatedDoneReceiver(),
    )
    assert (await registry.snapshot(registry.reservations[0])).state is ExecutionState.TERMINAL
    assert await registry.counts() == (0, 1)


@run_async
async def test_worker_failure_sanitizes_error_and_abandons(registry, context_data, caplog):
    class FailingWorker(DeterministicMockWorker):
        async def run(self, context):
            raise RuntimeError(context.question + FAKE_GRANT)

    with pytest.raises(MockExecutionFailed) as failure:
        await ExecutionOrchestrator(registry, FakeP01(context_data), worker=FailingWorker()).run(
            request(), grant=FAKE_GRANT, request_id=REQUEST_ID, receiver=reject_output,
        )
    assert failure.value.__context__ is None
    assert context_data["question"] not in str(failure.value)
    assert context_data["question"] not in caplog.text
    assert FAKE_GRANT not in str(failure.value)
    assert await registry.counts() == (0, 1)


@run_async
async def test_full_context_is_released_before_waiting_for_transport(registry, context_data):
    references, receiver = [], HoldingReceiver()

    class Worker(DeterministicMockWorker):
        async def run(self, context):
            references.append(weakref.ref(context))
            return await super().run(context)

    task = asyncio.create_task(ExecutionOrchestrator(registry, FakeP01(context_data), worker=Worker()).run(
        request(), grant=FAKE_GRANT, request_id=REQUEST_ID, receiver=receiver,
    ))
    await receiver.entered.wait()
    try:
        assert references[0]() is None
        entry = registry._entries["801"]
        assert not any(isinstance(value, P01Context) for value in vars(entry).values())
    finally:
        receiver.finish.set()
        await task
    assert task.get_coro().cr_frame is None
    assert (await registry.snapshot(receiver.computed.reservation)).resources == ()


@run_async
async def test_stale_finalizer_cannot_release_new_generation(registry, context_data):
    failed = ExecutionOrchestrator(registry, FakeP01(context_data, failure=P01Rejected(403, "EXECUTION_GRANT_INVALID", REQUEST_ID)))
    with pytest.raises(P01Rejected):
        await failed.run(request(), grant=FAKE_GRANT, request_id=REQUEST_ID, receiver=reject_output)
    old = registry.reservations[0]
    receiver = HoldingReceiver()
    task = asyncio.create_task(ExecutionOrchestrator(registry, FakeP01(context_data)).run(
        request(), grant=FAKE_GRANT, request_id=REQUEST_ID, receiver=receiver,
    ))
    await receiver.entered.wait()
    try:
        with pytest.raises(StaleReservation):
            await registry.reconcile(old)
        assert await registry.counts() == (1, 1)
        assert (await registry.snapshot(receiver.computed.reservation)).slot_held
    finally:
        receiver.finish.set()
        await task


@run_async
async def test_managed_task_cancelled_before_first_instruction_releases_unissued_reservation(registry):
    reservation = await registry.reserve("801")

    async def forbidden():
        pytest.fail("The coordinator was cancelled before starting")

    task = await registry.start_task(reservation, forbidden)
    task.cancel()
    await asyncio.gather(task, return_exceptions=True)
    await registry.reconcile(reservation)
    assert await registry.counts() == (0, 0)


@run_async
async def test_production_p01_client_is_used_with_real_schema_and_mock_transport(registry, success_response):
    calls, outputs = [], []

    async def handler(http_request):
        assert not registry._lock.locked()
        calls.append(http_request)
        assert http_request.headers["X-Execution-Grant"] == FAKE_GRANT
        assert http_request.headers["X-Request-ID"] == REQUEST_ID
        assert http_request.headers["X-Service-Key"] == "fake-python-key"
        return httpx.Response(200, json=success_response, headers={"X-Request-ID": REQUEST_ID})

    async def receiver(computed):
        outputs.append(computed.result)

    async with httpx.AsyncClient(base_url="http://java.test", transport=httpx.MockTransport(handler)) as client:
        auth = InternalServiceAuth(Settings("fake-python-key", "fake-java-key", "http://java.test"))
        await ExecutionOrchestrator(registry, P01Client(client, auth)).run(
            request(), grant=FAKE_GRANT, request_id=REQUEST_ID, receiver=receiver,
        )
    assert len(calls) == len(outputs) == 1
    assert outputs[0] == MockResult()
    assert await registry.counts() == (0, 1)


@pytest.mark.parametrize("kind", ["reject", "network", "protocol"])
@run_async
async def test_production_p01_failure_classes_survive_orchestration(registry, kind):
    calls = []

    def handler(http_request):
        calls.append(http_request.url.path)
        if kind == "network":
            raise httpx.ReadTimeout("private " + FAKE_GRANT, request=http_request)
        if kind == "protocol":
            return httpx.Response(200, text="private " + FAKE_GRANT)
        return httpx.Response(503, json={
            "code": "AUTH_STATE_UNAVAILABLE", "message": "unavailable", "data": None,
            "timestamp": "2026-11-11T02:00:00.123Z", "requestId": REQUEST_ID,
        }, headers={"X-Request-ID": REQUEST_ID})

    expected = {"reject": P01Rejected, "network": P01Uncertain, "protocol": P01ProtocolError}[kind]
    async with httpx.AsyncClient(base_url="http://java.test", transport=httpx.MockTransport(handler)) as client:
        auth = InternalServiceAuth(Settings("fake-python-key", "fake-java-key", "http://java.test"))
        with pytest.raises(expected):
            await ExecutionOrchestrator(registry, P01Client(client, auth)).run(
                request(), grant=FAKE_GRANT, request_id=REQUEST_ID, receiver=reject_output,
            )
    assert len(calls) == 1
    assert await registry.counts() == (0, 0 if kind == "reject" else 1)


@run_async
async def test_lifespan_wires_orchestrator_without_adding_routes(configured_environment, monkeypatch):
    monkeypatch.setattr("app.main.httpx.AsyncHTTPTransport", lambda **kwargs: httpx.MockTransport(
        lambda req: pytest.fail("Starting the app must not call P01"),
    ))
    async with app.router.lifespan_context(app):
        orchestrator = app.state.execution_orchestrator
        assert orchestrator._registry is app.state.execution_registry
        assert orchestrator._p01_client is app.state.p01_client
        assert not any(route.path.startswith("/internal/") for route in app.routes)
    assert not hasattr(app.state, "execution_orchestrator")


@run_async
async def test_registry_shutdown_cancels_pending_handoff_and_releases_only_terminated_task(registry, context_data):
    receiver = HoldingReceiver()
    task = asyncio.create_task(ExecutionOrchestrator(registry, FakeP01(context_data)).run(
        request(), grant=FAKE_GRANT, request_id=REQUEST_ID, receiver=receiver,
    ))
    await receiver.entered.wait()
    report = await registry.shutdown()
    await asyncio.gather(task, return_exceptions=True)
    assert report.active_slots == report.pending_tasks == report.unconfirmed_resources == 0
    assert report.protected_records == 1
    assert (await registry.snapshot(receiver.computed.reservation)).state is ExecutionState.ABANDONED
