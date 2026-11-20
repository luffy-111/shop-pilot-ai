"""已编码 UTF-8 帧的应用层预算；不编码 SSE，不执行网络发送。"""

import asyncio
import time
from collections import deque
from collections.abc import Awaitable, Callable
from dataclasses import dataclass, field

from app.execution.execution_registry import ExecutionRegistry, Reservation, ResourceKind, StaleReservation


EVENT_LIMIT = 32
EXECUTION_BYTES_LIMIT = 256 * 1024
GLOBAL_BYTES_LIMIT = 1280 * 1024
FRAME_BYTES_LIMIT = 16 * 1024
BACKPRESSURE_SECONDS = 5


class InvalidFrame(ValueError):
    pass


class BufferClosed(RuntimeError):
    pass


class BufferBusy(RuntimeError):
    """调用方重复建立等待者，拒绝形成内部无界等待队列。"""


class InvalidHandoff(RuntimeError):
    pass


class BackpressureTimeout(RuntimeError):
    code = "INTERNAL_ERROR"

    def __init__(self) -> None:
        super().__init__("Encoded event capacity remained blocked for five seconds")


async def _wait_changed(event: asyncio.Event, timeout: float | None) -> None:
    async with asyncio.timeout(timeout):
        await event.wait()


@dataclass
class _Holder:
    task: asyncio.Task | None = field(repr=False)
    terminated: bool = False

    def finished(self, task: asyncio.Task) -> None:
        # 只记录真实任务结束；不在回调中更改容量或宣称发送成功。
        self.task = None
        self.terminated = True


@dataclass(eq=False)
class _Frame:
    data: bytes | None = field(repr=False)
    holder: _Holder | None = field(default=None, repr=False)
    confirmed: bool = False


@dataclass(frozen=True, eq=False)
class Handoff:
    _buffer: "EventBuffer" = field(repr=False)
    _frame: _Frame = field(repr=False)

    @property
    def data(self) -> bytes:
        if self._frame.data is None:
            raise InvalidHandoff("Frame has already been released")
        return self._frame.data

    @property
    def handed_off(self) -> bool:
        return self._frame.confirmed


@dataclass(frozen=True)
class BufferSnapshot:
    queued: int
    in_flight: int
    events: int
    bytes_used: int
    closed: bool
    producer_waiting: bool
    consumer_waiting: bool


@dataclass(frozen=True)
class BudgetSnapshot:
    buffers: int
    bytes_used: int


class EventBuffer:
    def __init__(self, manager, reservation, lease, stop_signal) -> None:
        self._manager = manager
        self._reservation = reservation
        self._lease = lease
        self._stop_signal = stop_signal
        self._queued = deque()
        self._frames: dict[_Frame, Handoff | None] = {}
        self._bytes = 0
        self._closed = False
        self._released = False
        self._producer = None
        self._consumer = None
        self._blocked_at = None
        self._progress_changed = asyncio.Event()

    @property
    def reservation(self) -> Reservation:
        return self._reservation

    async def put(self, encoded_frame: bytes) -> None:
        await self._manager._put(self, encoded_frame)

    async def try_put(self, encoded_frame: bytes) -> bool:
        """心跳使用的原子无等待准入；失败不建立等待者或背压计时。"""
        return await self._manager._put(self, encoded_frame, wait=False)

    def mark_blocked(self, since: float | None = None) -> None:
        since = self._manager._clock() if since is None else since
        if self._blocked_at is None or since < self._blocked_at:
            self._blocked_at = since
            self._wake_progress()

    def _wake_progress(self) -> None:
        old = self._progress_changed
        self._progress_changed = asyncio.Event()
        old.set()

    async def watch_backpressure(self) -> None:
        while not self._closed:
            event = self._progress_changed
            remaining = None if self._blocked_at is None else BACKPRESSURE_SECONDS - (
                self._manager._clock() - self._blocked_at
            )
            if remaining is not None and remaining <= 0:
                await self.abort()
                raise BackpressureTimeout()
            try:
                await self._manager._wait(event, remaining)
            except TimeoutError:
                pass

    async def take(self) -> Handoff:
        return await self._manager._take(self)

    async def acknowledge(self, handoff: Handoff, *, disconnected: asyncio.Event | None = None) -> bool:
        """仅由实际持有方在完成传输层交接后调用，不证明远端接收或 Java 提交。"""
        return await self._manager._acknowledge(self, handoff, disconnected=disconnected)

    async def close(self) -> bool:
        """停止入队并销毁安全可释放帧；返回 False 表示仍有未确认资源。"""
        return await self._manager._close(self)

    async def abort(self) -> bool:
        try:
            return await self.close()
        finally:
            try:
                await self._manager._registry.request_cancel(self.reservation)
            except StaleReservation:
                pass

    async def snapshot(self) -> BufferSnapshot:
        async with self._manager._lock:
            return BufferSnapshot(
                len(self._queued), len(self._frames) - len(self._queued), len(self._frames), self._bytes,
                self._closed, self._producer is not None, self._consumer is not None,
            )


class EventBufferManager:
    def __init__(
        self, registry: ExecutionRegistry, *, monotonic: Callable[[], float] = time.monotonic,
        wait_changed: Callable[[asyncio.Event, float | None], Awaitable[None]] = _wait_changed,
    ) -> None:
        self._registry = registry
        self._clock = monotonic
        self._wait = wait_changed
        self._lock = asyncio.Lock()
        self._changed = asyncio.Event()
        self._buffers: dict[Reservation, EventBuffer] = {}
        self._bytes = 0
        self._closing = False

    async def open(self, reservation: Reservation) -> EventBuffer:
        # 注册表与容量锁从不嵌套；独占 BUFFER 归属也防止同一预留重复创建队列。
        signal = asyncio.Event()
        lease = await self._registry.own_resource(
            reservation, ResourceKind.BUFFER, exclusive=True, stop_signal=signal,
        )
        buffer = EventBuffer(self, reservation, lease, signal)
        try:
            async with self._lock:
                self._buffers[reservation] = buffer
                closing = self._closing
        except BaseException:
            await self._registry.confirm_closed(lease)
            raise
        if closing:
            await buffer.close()
            raise BufferClosed("Event buffer admission is closed")
        return buffer

    async def snapshot(self) -> BudgetSnapshot:
        async with self._lock:
            return BudgetSnapshot(len(self._buffers), self._bytes)

    async def shutdown(self) -> None:
        async with self._lock:
            self._closing = True
            buffers = list(self._buffers.values())
            for buffer in buffers:
                self._stop(buffer)
            self._notify()
        for buffer in buffers:
            await self._finish(buffer)

    async def reap(self) -> None:
        async with self._lock:
            buffers = list(self._buffers.values())
            for buffer in buffers:
                if buffer._closed:
                    self._destroy_stopped(buffer)
            self._notify()
        for buffer in buffers:
            await self._finish(buffer)

    async def _put(self, buffer: EventBuffer, data: bytes, *, wait=True) -> bool:
        if type(data) is not bytes or not data or len(data) > FRAME_BYTES_LIMIT:
            raise InvalidFrame("A nonempty immutable frame of at most 16 KiB is required")
        try:
            data.decode("utf-8")
        except UnicodeDecodeError:
            raise InvalidFrame("Encoded frame must be valid UTF-8") from None
        waiter = object()
        try:
            while True:
                async with self._lock:
                    self._live(buffer)
                    if wait and buffer._blocked_at is not None and self._clock() - buffer._blocked_at >= BACKPRESSURE_SECONDS:
                        raise BackpressureTimeout()
                    if (
                        len(buffer._frames) < EVENT_LIMIT
                        and buffer._bytes + len(data) <= EXECUTION_BYTES_LIMIT
                        and self._bytes + len(data) <= GLOBAL_BYTES_LIMIT
                    ):
                        self._append(buffer, data)
                        self._notify()
                        return True
                    if not wait:
                        return False
                    if buffer._producer is not None and buffer._producer is not waiter:
                        raise BufferBusy("Only one blocked producer is permitted per execution buffer")
                    buffer._producer = waiter
                    buffer.mark_blocked()
                    event = self._changed
                    remaining = BACKPRESSURE_SECONDS - (self._clock() - buffer._blocked_at)
                try:
                    await self._wait(event, remaining)
                except TimeoutError:
                    # 原始 monotonic 起点不变；重复通知或虚假唤醒不能刷新预算。
                    pass
        except (asyncio.CancelledError, BackpressureTimeout):
            if wait:
                await buffer.abort()
            raise
        finally:
            async with self._lock:
                if buffer._producer is waiter:
                    buffer._producer = None
                    self._notify()
            await self._finish(buffer)

    async def _take(self, buffer: EventBuffer) -> Handoff:
        waiter = object()
        try:
            while True:
                async with self._lock:
                    self._live(buffer)
                    if buffer._queued:
                        frame = buffer._queued[0]
                        holder = _Holder(asyncio.current_task())
                        handoff = Handoff(buffer, frame)
                        holder.task.add_done_callback(holder.finished)
                        frame.holder = holder
                        buffer._frames[frame] = handoff
                        buffer._queued.popleft()
                        return handoff
                    if buffer._consumer is not None and buffer._consumer is not waiter:
                        raise BufferBusy("Only one empty-queue consumer may wait per execution buffer")
                    buffer._consumer = waiter
                    event = self._changed
                # 空闲等待没有背压计时，也不创建独立后台任务。
                await self._wait(event, None)
        except asyncio.CancelledError:
            await buffer.abort()
            raise
        finally:
            async with self._lock:
                if buffer._consumer is waiter:
                    buffer._consumer = None
                    self._notify()
            await self._finish(buffer)

    async def _acknowledge(self, buffer: EventBuffer, handoff: Handoff, *, disconnected=None) -> bool:
        async with self._lock:
            if not isinstance(handoff, Handoff) or handoff._buffer is not buffer:
                raise InvalidHandoff("Handoff belongs to another execution buffer")
            frame = handoff._frame
            if frame.data is None:
                return False
            if buffer._frames.get(frame) is not handoff:
                raise InvalidHandoff("Unknown handoff identity")
            if frame.holder.task is not asyncio.current_task():
                raise InvalidHandoff("Only the active frame holder may acknowledge handoff")
            expired = buffer._blocked_at is not None and self._clock() - buffer._blocked_at >= BACKPRESSURE_SECONDS
            if disconnected is not None and (disconnected.is_set() or buffer._closed or buffer._stop_signal.is_set() or expired):
                return False
            frame.confirmed = True
            self._release(buffer, frame)
            if not expired:
                buffer._blocked_at = None
            buffer._wake_progress()
            self._notify()
            closed = buffer._closed
        if closed:
            await self._finish(buffer)
        return True

    async def _close(self, buffer: EventBuffer) -> bool:
        async with self._lock:
            self._stop(buffer)
            self._notify()
        return await self._finish(buffer)

    def _live(self, buffer: EventBuffer) -> None:
        if self._closing or buffer._closed or buffer._stop_signal.is_set() or self._buffers.get(buffer.reservation) is not buffer:
            raise BufferClosed("Execution event buffer is closed")

    def _append(self, buffer: EventBuffer, data: bytes) -> None:
        frame = _Frame(data)
        local_bytes, global_bytes = buffer._bytes + len(data), self._bytes + len(data)
        buffer._queued.append(frame)
        try:
            buffer._frames[frame] = None
        except BaseException:
            buffer._queued.pop()
            raise
        buffer._bytes, self._bytes = local_bytes, global_bytes

    def _release(self, buffer: EventBuffer, frame: _Frame) -> None:
        size = len(frame.data)
        del buffer._frames[frame]
        buffer._bytes -= size
        self._bytes -= size
        frame.data = None
        if frame.holder is not None:
            if frame.holder.task is not None:
                frame.holder.task.remove_done_callback(frame.holder.finished)
            frame.holder.task = None

    def _stop(self, buffer: EventBuffer) -> None:
        buffer._closed = True
        buffer._wake_progress()
        while buffer._queued:
            self._release(buffer, buffer._queued.popleft())
        self._destroy_stopped(buffer)

    def _destroy_stopped(self, buffer: EventBuffer) -> None:
        for frame in list(buffer._frames):
            holder = frame.holder
            if holder is not None and (holder.terminated or (holder.task is not None and holder.task.done())):
                self._release(buffer, frame)

    async def _finish(self, buffer: EventBuffer) -> bool:
        async with self._lock:
            if buffer._released:
                return True
            if not buffer._closed or buffer._frames or buffer._producer is not None or buffer._consumer is not None:
                return False
        # 容量锁外确认注册表资源；确认失败时保留 buffer 和 lease，供安全重试。
        try:
            await self._registry.confirm_closed(buffer._lease)
        except StaleReservation:
            # 原记录能被安全替换，意味着它的资源已经由另一条清理路径确认。
            pass
        async with self._lock:
            buffer._released = True
            if self._buffers.get(buffer.reservation) is buffer:
                del self._buffers[buffer.reservation]
        try:
            await self._registry.return_slot(buffer.reservation)
        except StaleReservation:
            pass
        return True

    def _notify(self) -> None:
        previous = self._changed
        self._changed = asyncio.Event()
        previous.set()
