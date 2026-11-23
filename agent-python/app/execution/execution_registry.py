"""单事件循环内的执行准入与资源所有权；不执行 P01、Worker 或流传输。"""

import asyncio
import logging
import time
from collections.abc import Awaitable, Callable
from dataclasses import dataclass, field
from datetime import datetime
from enum import Enum

from pydantic import TypeAdapter

from app.schemas import P01Context, PositiveId


ACTIVE_EXECUTION_LIMIT = 5
REGISTRY_LIMIT = 512
UNCERTAIN_RETENTION_SECONDS = 210
DEADLINE_RETENTION_SECONDS = 30
CLEANUP_BUDGET_SECONDS = 5
_EXECUTION_ID = TypeAdapter(PositiveId)
logger = logging.getLogger(__name__)


class ExecutionState(str, Enum):
    RESERVED = "RESERVED"
    RUNNING = "RUNNING"
    TERMINAL = "TERMINAL"
    ABANDONED = "ABANDONED"
    RELEASED = "RELEASED"


class ResourceKind(str, Enum):
    TASK = "TASK"
    P01_REQUEST = "P01_REQUEST"
    CONNECTION = "CONNECTION"
    MODEL_CONNECTION = "MODEL_CONNECTION"
    TOOL_CONNECTION = "TOOL_CONNECTION"
    QUEUE = "QUEUE"
    BUFFER = "BUFFER"


class SharedPoolState(str, Enum):
    ABSENT = "ABSENT"
    OPEN = "OPEN"
    WAITING = "WAITING"
    CLOSING = "CLOSING"
    CLOSED = "CLOSED"
    UNCONFIRMED = "UNCONFIRMED"


class AdmissionRejected(RuntimeError):
    def __init__(self, code: str, status_code: int, reason: str) -> None:
        super().__init__(reason)
        self.code = code
        self.status_code = status_code
        self.reason = reason


class InvalidTransition(RuntimeError):
    pass


class StaleReservation(RuntimeError):
    pass


@dataclass(frozen=True)
class Reservation:
    execution_id: str
    _identity: object = field(default_factory=object, repr=False)


@dataclass(frozen=True)
class ResourceLease:
    reservation: Reservation
    kind: ResourceKind
    _identity: object = field(default_factory=object, repr=False)


@dataclass(frozen=True)
class ExecutionSnapshot:
    state: ExecutionState
    slot_held: bool
    reserved_at: float
    release_not_before: float
    deadline: float | None
    grant_expires: float | None
    resources: tuple[ResourceKind, ...]


@dataclass(frozen=True)
class ShutdownReport:
    pending_tasks: int
    active_slots: int
    protected_records: int
    unconfirmed_resources: int
    pending_worker_tasks: int
    pending_model_closures: int
    pending_tool_closures: int
    shared_pool_state: SharedPoolState
    pending_shared_pool_close: bool


class _Authorization(Enum):
    NEW = 1
    SENT = 2
    UNCERTAIN = 3
    REJECTED = 4
    ACCEPTED = 5
    CANCELLED_BEFORE_SEND = 6


@dataclass
class _Resource:
    kind: ResourceKind
    task: asyncio.Task | None = field(default=None, repr=False)
    terminated: bool = False
    stop_signal: asyncio.Event | None = field(default=None, repr=False)
    owner: object | None = field(default=None, repr=False)
    close_proof: Callable[[], Awaitable[bool]] | None = field(default=None, repr=False)
    close_observer: asyncio.Task[None] | None = field(default=None, repr=False)

    def task_done(self, task: asyncio.Task) -> None:
        # 回调只确认本资源，不改变注册表、名额或字节计数，也不保留异常对象。
        if not task.cancelled():
            task.exception()
        self.task = None
        self.terminated = True


@dataclass
class _JavaHttpPool:
    owner: object | None = field(repr=False)
    close: Callable[[], Awaitable[None]] | None = field(repr=False)
    state: SharedPoolState = SharedPoolState.OPEN
    task: asyncio.Task[None] | None = field(default=None, repr=False)


@dataclass
class _Entry:
    reservation: Reservation
    reserved_at: float
    release_not_before: float
    state: ExecutionState = ExecutionState.RESERVED
    authorization: _Authorization = _Authorization.NEW
    slot_held: bool = True
    deadline: float | None = None
    grant_expires: float | None = None
    p01_started_at: float | None = None
    execution_deadline: float | None = None
    managed_task: bool = False
    resources: dict[object, _Resource] = field(default_factory=dict, repr=False)


class ExecutionRegistry:
    def __init__(self, *, monotonic: Callable[[], float] = time.monotonic) -> None:
        self._clock = monotonic
        self._lock = asyncio.Lock()
        self._entries: dict[str, _Entry] = {}
        self._active_slots = 0
        self._accepting = True
        self._java_pool: _JavaHttpPool | None = None
        self._shutdown_deadline: float | None = None
        self._on_drained: Callable[[], None] | None = None

    def own_java_http_pool(self, client: object, close: Callable[[], Awaitable[None]]) -> None:
        if self._java_pool is not None or not self._accepting:
            raise InvalidTransition("The shared Java HTTP pool must be registered once before shutdown")
        self._java_pool = _JavaHttpPool(client, close)

    def on_shutdown_drained(self, callback: Callable[[], None]) -> None:
        self._on_drained = callback
        self._cleanup_progress()

    async def reserve(self, execution_id: str) -> Reservation:
        _EXECUTION_ID.validate_python(execution_id, strict=True)
        async with self._lock:
            now = self._clock()
            existing = self._entries.get(execution_id)
            if existing is not None and not self._releasable(existing, now):
                raise AdmissionRejected("EXECUTION_ALREADY_RUNNING", 409, "duplicate_execution")
            if not self._accepting:
                raise InvalidTransition("Execution admission is closed")
            self._reclaim(now)
            if self._active_slots >= ACTIVE_EXECUTION_LIMIT:
                raise AdmissionRejected("RATE_LIMITED", 429, "active_capacity")
            if len(self._entries) >= REGISTRY_LIMIT:
                raise AdmissionRejected("RATE_LIMITED", 429, "registry_capacity")
            reservation = Reservation(execution_id)
            self._entries[execution_id] = _Entry(reservation, now, now + UNCERTAIN_RETENTION_SECONDS)
            self._active_slots += 1
            return reservation

    async def begin_p01(self, reservation: Reservation) -> ResourceLease:
        async with self._lock:
            entry = self._entry(reservation)
            if entry.authorization != _Authorization.NEW or not self._accepting:
                raise InvalidTransition("P01 may only be issued once before shutdown")
            lease = self._add_resource(entry, ResourceKind.P01_REQUEST)
            entry.p01_started_at = self._clock()
            entry.authorization = _Authorization.SENT
            return lease

    async def p01_uncertain(self, reservation: Reservation) -> None:
        async with self._lock:
            entry = self._entry(reservation)
            if entry.authorization not in {_Authorization.SENT, _Authorization.UNCERTAIN}:
                raise InvalidTransition("No uncertain P01 request exists")
            entry.authorization = _Authorization.UNCERTAIN
            # 保持首次预留时间，不因取消、重复通知或网络结果不确定而续期或重试。

    async def p01_rejected(self, reservation: Reservation) -> None:
        async with self._lock:
            entry = self._entry(reservation)
            if entry.authorization != _Authorization.SENT:
                raise InvalidTransition("A definitive P01 rejection is required")
            entry.authorization = _Authorization.REJECTED
            entry.release_not_before = entry.reserved_at

    async def cancel_before_p01(self, reservation: Reservation) -> None:
        async with self._lock:
            entry = self._entry(reservation)
            if entry.authorization != _Authorization.NEW:
                raise InvalidTransition("P01 has already been issued")
            entry.authorization = _Authorization.CANCELLED_BEFORE_SEND
            entry.release_not_before = entry.reserved_at

    async def start_running(self, reservation: Reservation, context: P01Context) -> None:
        async with self._lock:
            entry = self._entry(reservation)
            if entry.authorization != _Authorization.SENT or not self._accepting:
                raise InvalidTransition("A successful first P01 result is required")
            if context.execution_id != reservation.execution_id:
                raise InvalidTransition("P01 execution binding mismatch")
            server = datetime.fromisoformat(context.server_time)
            now = self._clock()
            # 从接收时刻加 Java 时间差，保守包含响应传输时间，不读取 Python 墙上时钟。
            entry.deadline = now + (datetime.fromisoformat(context.deadline_at) - server).total_seconds()
            entry.grant_expires = now + (datetime.fromisoformat(context.grant_expires_at) - server).total_seconds()
            entry.release_not_before = max(entry.deadline + DEADLINE_RETENTION_SECONDS, entry.grant_expires)
            # 执行预算从 P01 发出前锚定，保守扣除往返耗时；接收锚点仅用于防重保留。
            entry.execution_deadline = entry.p01_started_at + min(
                (datetime.fromisoformat(context.deadline_at) - server).total_seconds(),
                (datetime.fromisoformat(context.grant_expires_at) - server).total_seconds(),
            )
            entry.authorization = _Authorization.ACCEPTED
            entry.state = ExecutionState.RUNNING

    async def remaining_seconds(self, reservation: Reservation) -> float:
        async with self._lock:
            entry = self._entry(reservation)
            if entry.state != ExecutionState.RUNNING:
                raise InvalidTransition("Execution is not RUNNING")
            return entry.execution_deadline - self._clock()

    async def start_task(self, reservation: Reservation, operation: Callable[[], Awaitable[None]]) -> asyncio.Task:
        async with self._lock:
            entry = self._entry(reservation)
            if entry.managed_task:
                raise InvalidTransition("An execution coordinator already exists")
            lease = self._add_resource(entry, ResourceKind.TASK)

            async def invoke():
                nonlocal operation
                coroutine = operation()
                operation = None
                await coroutine

            coroutine = invoke()
            try:
                task = asyncio.create_task(coroutine)
            except BaseException:
                coroutine.close()
                del entry.resources[lease._identity]
                raise
            entry.managed_task = True
            resource = entry.resources[lease._identity]
            resource.task = task
            task.add_done_callback(resource.task_done)
            task.add_done_callback(self._worker_done)
            return task

    async def reconcile(self, reservation: Reservation) -> None:
        async with self._lock:
            entry = self._entry(reservation)
            self._settle_managed(entry)
            if self._releasable(entry, self._clock()):
                self._release(entry)

    async def terminal(self, reservation: Reservation, *, done_sent: bool) -> None:
        async with self._lock:
            entry = self._entry(reservation)
            if entry.state != ExecutionState.RUNNING or done_sent is not True:
                raise InvalidTransition("TERMINAL requires RUNNING and confirmed complete done delivery")
            entry.state = ExecutionState.TERMINAL
            self._signal_stop(entry)

    async def abandon(self, reservation: Reservation) -> None:
        async with self._lock:
            entry = self._entry(reservation)
            if entry.state != ExecutionState.RUNNING:
                raise InvalidTransition("Only an authorized RUNNING execution may be abandoned")
            entry.state = ExecutionState.ABANDONED
            self._signal_stop(entry)

    async def own_resource(
        self, reservation: Reservation, kind: ResourceKind, *, exclusive: bool = False,
        stop_signal: asyncio.Event | None = None, owner: object | None = None,
    ) -> ResourceLease:
        if not isinstance(kind, ResourceKind) or kind in {ResourceKind.TASK, ResourceKind.P01_REQUEST}:
            raise ValueError("Use track_task or begin_p01 for task and P01 ownership")
        async with self._lock:
            entry = self._entry(reservation)
            if exclusive and any(resource.kind == kind for resource in entry.resources.values()):
                raise InvalidTransition("An exclusive execution resource already exists")
            lease = self._add_resource(entry, kind)
            resource = entry.resources[lease._identity]
            resource.stop_signal = stop_signal
            resource.owner = owner
            return lease

    async def request_cancel(self, reservation: Reservation) -> None:
        async with self._lock:
            entry = self._entry(reservation)
            if entry.state == ExecutionState.RUNNING:
                entry.state = ExecutionState.ABANDONED
            elif entry.authorization == _Authorization.NEW:
                entry.authorization = _Authorization.CANCELLED_BEFORE_SEND
                entry.release_not_before = entry.reserved_at
            elif entry.authorization == _Authorization.SENT:
                entry.authorization = _Authorization.UNCERTAIN
            self._signal_stop(entry)
            self._prune_tasks(entry)
            current = asyncio.current_task()
            tasks = {resource.task for resource in entry.resources.values()
                     if resource.task is not None and resource.task is not current}
            self._return_slot(entry)
        for task in tasks:
            task.cancel()

    async def track_task(self, reservation: Reservation, task: asyncio.Task) -> ResourceLease:
        if task.get_loop() is not asyncio.get_running_loop():
            raise ValueError("Execution tasks must use the registry event loop")
        async with self._lock:
            entry = self._entry(reservation)
            if any(resource.task is task for resource in entry.resources.values()):
                raise InvalidTransition("Task ownership is already registered")
            lease = self._add_resource(entry, ResourceKind.TASK)
            resource = entry.resources[lease._identity]
            resource.task = task
            task.add_done_callback(resource.task_done)
            task.add_done_callback(self._worker_done)
            return lease

    async def confirm_closed(self, lease: ResourceLease) -> None:
        async with self._lock:
            entry = self._entry(lease.reservation)
            resource = entry.resources.get(lease._identity)
            if resource is None:
                return
            if resource.kind != lease.kind:
                raise InvalidTransition("Resource ownership mismatch")
            if resource.close_proof is not None:
                raise InvalidTransition("Resource close confirmation belongs to its observer")
            if resource.task is not None:
                if not resource.task.done():
                    raise InvalidTransition("Cancellation is not task termination")
                resource.task_done(resource.task)
            del entry.resources[lease._identity]
        self._cleanup_progress()

    def _worker_done(self, _task: asyncio.Task) -> None:
        if self._shutdown_deadline is not None:
            self._reclaim(self._clock())
            self._cleanup_progress()

    def _cleanup_progress(self) -> None:
        if self._shutdown_deadline is None:
            return
        pool = self._java_pool
        resources = [resource for entry in self._entries.values() for resource in entry.resources.values()]
        if pool is not None and pool.state is SharedPoolState.WAITING and not any(
            resource.kind in {ResourceKind.P01_REQUEST, ResourceKind.TOOL_CONNECTION} for resource in resources
        ):
            # 停止准入后，最后一个使用方确认关闭才会启动独立的池关闭任务。
            pool.state = SharedPoolState.CLOSING
            pool.task = asyncio.create_task(self._close_java_pool(pool), name="agent-java-pool-close")
        if self._on_drained is not None and not resources and (
            pool is None or pool.state is SharedPoolState.CLOSED
        ):
            for entry in self._entries.values():
                self._return_slot(entry)
            callback, self._on_drained = self._on_drained, None
            callback()

    async def _close_java_pool(self, pool: _JavaHttpPool) -> None:
        try:
            await pool.close()
        except (Exception, asyncio.CancelledError):
            pool.state = SharedPoolState.UNCONFIRMED
            logger.warning("Shared Java HTTP pool cleanup unconfirmed")
        else:
            pool.state = SharedPoolState.CLOSED
            pool.owner = pool.close = None
            self._cleanup_progress()

    async def observe_model_close(self, lease: ResourceLease, proof: Callable[[], Awaitable[bool]]) -> None:
        """接管已登记模型连接的关闭观测，取消业务任务不会取消该观测。"""
        if lease.kind is not ResourceKind.MODEL_CONNECTION:
            raise InvalidTransition("Only a model connection can transfer close observation")
        await self._observe_close(lease, proof)

    async def observe_tool_close(self, lease: ResourceLease, proof: Callable[[], Awaitable[bool]]) -> None:
        if lease.kind is not ResourceKind.TOOL_CONNECTION:
            raise InvalidTransition("Only a tool connection can transfer close observation")
        await self._observe_close(lease, proof)

    async def _observe_close(self, lease: ResourceLease, proof: Callable[[], Awaitable[bool]]) -> None:
        async with self._lock:
            entry = self._entries.get(lease.reservation.execution_id)
            if entry is None or entry.reservation is not lease.reservation:
                return
            resource = entry.resources.get(lease._identity)
            if resource is None or resource.close_proof is not None:
                return
            if resource.kind is not lease.kind:
                raise InvalidTransition("Resource ownership mismatch")
            # 即使最终未确认，也保留回执来源及连接所有权。
            kind = "model" if lease.kind is ResourceKind.MODEL_CONNECTION else "tool"
            resource.close_proof = proof
            resource.close_observer = asyncio.create_task(
                self._observe_model_close(entry, lease, resource, proof), name=f"agent-{kind}-close-observer",
            )

    async def _observe_model_close(
        self, entry: _Entry, lease: ResourceLease, resource: _Resource, proof: Callable[[], Awaitable[bool]],
    ) -> None:
        try:
            if await proof() is True:
                async with self._lock:
                    del entry.resources[lease._identity]
                    self._settle_managed(entry)
                    if self._releasable(entry, self._clock()):
                        self._release(entry)
                    else:
                        self._return_slot(entry)
        except Exception:
            kind = "Model" if lease.kind is ResourceKind.MODEL_CONNECTION else "Tool"
            logger.warning("%s resource cleanup unconfirmed: execution_id=%s", kind, lease.reservation.execution_id)
        finally:
            resource.close_observer = None
            self._cleanup_progress()

    async def return_slot(self, reservation: Reservation) -> bool:
        async with self._lock:
            return self._return_slot(self._entry(reservation))

    async def release(self, reservation: Reservation) -> ExecutionSnapshot | None:
        async with self._lock:
            entry = self._entry(reservation)
            if not self._releasable(entry, self._clock()):
                return None
            return self._release(entry)

    async def reclaim(self) -> int:
        async with self._lock:
            return self._reclaim(self._clock())

    async def snapshot(self, reservation: Reservation) -> ExecutionSnapshot:
        async with self._lock:
            entry = self._entry(reservation)
            self._settle_managed(entry)
            return self._snapshot(entry)

    async def counts(self) -> tuple[int, int]:
        async with self._lock:
            for entry in list(self._entries.values()):
                self._settle_managed(entry)
                if entry.managed_task and self._releasable(entry, self._clock()):
                    self._release(entry)
            return self._active_slots, len(self._entries)

    async def shutdown(self) -> ShutdownReport:
        async with self._lock:
            cancel_workers = self._accepting
            self._accepting = False
            if self._shutdown_deadline is None:
                self._shutdown_deadline = self._clock() + CLEANUP_BUDGET_SECONDS
                if self._java_pool is not None:
                    self._java_pool.state = SharedPoolState.WAITING
            deadline = self._shutdown_deadline
            workers = set()
            for entry in self._entries.values():
                if entry.state == ExecutionState.RUNNING:
                    entry.state = ExecutionState.ABANDONED
                elif entry.authorization == _Authorization.SENT:
                    entry.authorization = _Authorization.UNCERTAIN
                elif entry.authorization == _Authorization.NEW:
                    entry.authorization = _Authorization.CANCELLED_BEFORE_SEND
                    entry.release_not_before = entry.reserved_at
                self._signal_stop(entry)
                self._prune_tasks(entry)
                workers.update(resource.task for resource in entry.resources.values() if resource.task is not None)
            self._cleanup_progress()
        if cancel_workers:
            for task in workers:
                if not task.cancelling():
                    task.cancel()
        while True:
            async with self._lock:
                tasks = {task for task in workers if not task.done()}
                tasks.update(
                    resource.close_observer for entry in self._entries.values() for resource in entry.resources.values()
                    if resource.close_observer is not None
                )
                pool = self._java_pool
                if pool is not None and pool.state is SharedPoolState.CLOSING:
                    tasks.add(pool.task)
            remaining = deadline - self._clock()
            if not tasks or remaining <= 0:
                break
            # 超时只结束等待，保留在途任务和资源。业务任务退出后重新采集其清理中登记的观察任务。
            _, unfinished = await asyncio.wait(tasks, timeout=remaining)
            if unfinished:
                break
        return await self.shutdown_report()

    async def shutdown_report(self) -> ShutdownReport:
        async with self._lock:
            for entry in self._entries.values():
                self._return_slot(entry)
            self._reclaim(self._clock())
            resources = [resource for entry in self._entries.values() for resource in entry.resources.values()]
            pool = self._java_pool
            pool_state = SharedPoolState.ABSENT if pool is None else pool.state
            pool_pending = pool_state is SharedPoolState.CLOSING
            workers = sum(resource.task is not None for resource in resources)
            models = sum(resource.kind is ResourceKind.MODEL_CONNECTION and resource.close_observer is not None
                         for resource in resources)
            tools = sum(resource.kind is ResourceKind.TOOL_CONNECTION and resource.close_observer is not None
                        for resource in resources)
            return ShutdownReport(
                pending_tasks=workers + models + tools + pool_pending,
                active_slots=self._active_slots,
                protected_records=len(self._entries),
                unconfirmed_resources=len(resources) + (pool_state not in {SharedPoolState.ABSENT, SharedPoolState.CLOSED}),
                pending_worker_tasks=workers,
                pending_model_closures=models,
                pending_tool_closures=tools,
                shared_pool_state=pool_state,
                pending_shared_pool_close=pool_pending,
            )

    def _entry(self, reservation: Reservation) -> _Entry:
        entry = self._entries.get(reservation.execution_id)
        if entry is None or entry.reservation is not reservation:
            raise StaleReservation("Reservation no longer owns this execution")
        return entry

    def _add_resource(self, entry: _Entry, kind: ResourceKind) -> ResourceLease:
        if (
            not self._accepting or not entry.slot_held
            or entry.state not in {ExecutionState.RESERVED, ExecutionState.RUNNING}
            or entry.authorization in {_Authorization.UNCERTAIN, _Authorization.REJECTED, _Authorization.CANCELLED_BEFORE_SEND}
        ):
            raise InvalidTransition("Execution cannot acquire further resources")
        lease = ResourceLease(entry.reservation, kind)
        entry.resources[lease._identity] = _Resource(kind)
        return lease

    @staticmethod
    def _signal_stop(entry: _Entry) -> None:
        # Event.set 只调度本地等待者，不调用用户代码、不释放资源或改写容量。
        for resource in entry.resources.values():
            if resource.stop_signal is not None:
                resource.stop_signal.set()

    @staticmethod
    def _prune_tasks(entry: _Entry) -> None:
        for identity, resource in list(entry.resources.items()):
            if resource.task is not None and resource.task.done():
                resource.task_done(resource.task)
            if resource.terminated:
                del entry.resources[identity]

    @staticmethod
    def _settled(entry: _Entry) -> bool:
        return (
            entry.state in {ExecutionState.TERMINAL, ExecutionState.ABANDONED}
            or entry.authorization in {_Authorization.UNCERTAIN, _Authorization.REJECTED, _Authorization.CANCELLED_BEFORE_SEND}
        )

    def _return_slot(self, entry: _Entry) -> bool:
        self._prune_tasks(entry)
        if not self._settled(entry) or entry.resources:
            return False
        if entry.slot_held:
            entry.slot_held = False
            self._active_slots -= 1
        return True

    def _releasable(self, entry: _Entry, now: float) -> bool:
        self._prune_tasks(entry)
        return self._settled(entry) and now >= entry.release_not_before and not entry.resources

    def _release(self, entry: _Entry) -> ExecutionSnapshot:
        self._return_slot(entry)
        entry.state = ExecutionState.RELEASED
        del self._entries[entry.reservation.execution_id]
        return self._snapshot(entry)

    def _reclaim(self, now: float) -> int:
        for entry in self._entries.values():
            self._settle_managed(entry)
        eligible = [entry for entry in self._entries.values() if self._releasable(entry, now)]
        for entry in eligible:
            self._release(entry)
        return len(eligible)

    def _settle_managed(self, entry: _Entry) -> None:
        if not entry.managed_task:
            return
        self._prune_tasks(entry)
        if any(resource.kind == ResourceKind.TASK for resource in entry.resources.values()):
            return
        # 只有受管任务真正结束才收敛；保留未确认的 P01、连接及缓冲所有权。
        if entry.state == ExecutionState.RUNNING:
            entry.state = ExecutionState.ABANDONED
        elif entry.authorization == _Authorization.NEW:
            entry.authorization = _Authorization.CANCELLED_BEFORE_SEND
            entry.release_not_before = entry.reserved_at
        elif entry.authorization == _Authorization.SENT:
            entry.authorization = _Authorization.UNCERTAIN
        self._signal_stop(entry)
        self._return_slot(entry)

    def _snapshot(self, entry: _Entry) -> ExecutionSnapshot:
        self._prune_tasks(entry)
        return ExecutionSnapshot(
            entry.state, entry.slot_held, entry.reserved_at, entry.release_not_before,
            entry.deadline, entry.grant_expires, tuple(resource.kind for resource in entry.resources.values()),
        )
