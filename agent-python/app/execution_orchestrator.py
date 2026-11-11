"""内部执行编排；输出接收器负责后续交接，本模块不构造 SSE 或确认 done。"""

import asyncio
from collections.abc import Awaitable, Callable
from dataclasses import dataclass
from functools import partial

from app.event_buffer import BackpressureTimeout
from app.execution_registry import (
    CLEANUP_BUDGET_SECONDS, ExecutionRegistry, ExecutionState, InvalidTransition, Reservation, StaleReservation,
)
from app.mock_worker import DeterministicMockWorker, MockResult
from app.p01_client import P01Client, P01ProtocolError, P01Rejected, P01Uncertain
from app.schemas import P01Request


class ExecutionDeadlineExceeded(RuntimeError):
    code = "AGENT_TIMEOUT"


class MockExecutionFailed(RuntimeError):
    code = "INTERNAL_ERROR"


@dataclass(frozen=True)
class ComputedExecution:
    reservation: Reservation
    conversation_id: str
    request_id: str
    result: MockResult


class ExecutionOrchestrator:
    def __init__(
        self, registry: ExecutionRegistry, p01_client: P01Client,
        *, worker: DeterministicMockWorker | None = None,
    ) -> None:
        self._registry = registry
        self._p01_client = p01_client
        self._worker = worker if worker is not None else DeterministicMockWorker()

    async def run(
        self, request: P01Request, *, grant: str, request_id: str,
        receiver: Callable[[ComputedExecution], Awaitable[None]],
    ) -> None:
        reservation = await self._registry.reserve(request.execution_id)
        operation = partial(self._execute, reservation, request, grant, request_id, receiver)
        try:
            task = await self._registry.start_task(reservation, operation)
        except BaseException:
            try:
                await self._registry.cancel_before_p01(reservation)
                await self._registry.release(reservation)
            except (StaleReservation, InvalidTransition):
                # 关闭流程可能已经安全释放未启动的预留。
                pass
            raise
        finally:
            grant = operation = None
        try:
            await asyncio.shield(task)
        except asyncio.CancelledError:
            task.cancel()
            # 不使用 wait_for：预算耗尽后不能无限等待拒绝取消的任务。
            await asyncio.wait({task}, timeout=CLEANUP_BUDGET_SECONDS)
            raise
        finally:
            try:
                await self._registry.reconcile(reservation)
            except StaleReservation:
                # 已安全释放并建立新记录时，旧调用不能操作新记录。
                pass

    async def _execute(self, reservation, request, grant, request_id, receiver) -> None:
        context = result = computed = None
        failure = None
        budget = None
        try:
            network = await self._registry.begin_p01(reservation)
            try:
                context = await self._p01_client.fetch_context(request, grant=grant, request_id=request_id)
                if (
                    context.execution_id != request.execution_id
                    or context.conversation_id != request.conversation_id
                    or context.requestId != request_id
                ):
                    raise P01ProtocolError("P01 execution binding mismatch")
            except P01Rejected:
                await self._registry.p01_rejected(reservation)
                raise
            except BaseException:
                await self._registry.p01_uncertain(reservation)
                raise
            finally:
                grant = None
                # 已等待 fetch_context 的所有异常/取消清理退出；并非仅发出了 cancel。
                await self._registry.confirm_closed(network)
            await self._registry.start_running(reservation, context)
            remaining = await self._check_deadline(reservation)
            async with asyncio.timeout(remaining) as budget:
                try:
                    result = await self._worker.run(context)
                finally:
                    context = None
                await self._check_deadline(reservation)
                if not isinstance(result, MockResult):
                    raise MockExecutionFailed("Invalid internal Mock result")
                computed = ComputedExecution(reservation, request.conversation_id, request_id, result)
                await receiver(computed)
                # receiver 返回只代表本次交接结束；不作为完整 done 发送证明。
        except P01Rejected as error:
            failure = P01Rejected(error.status_code, error.code, error.request_id)
        except P01ProtocolError:
            failure = P01ProtocolError("P01 response could not be verified")
        except P01Uncertain:
            failure = P01Uncertain("P01 authorization result is uncertain")
        except BackpressureTimeout:
            failure = BackpressureTimeout()
        except ExecutionDeadlineExceeded:
            failure = ExecutionDeadlineExceeded("Execution deadline elapsed")
        except TimeoutError:
            if budget is not None and budget.expired():
                failure = ExecutionDeadlineExceeded("Execution deadline elapsed")
            else:
                failure = MockExecutionFailed("Internal Mock execution or output handoff failed")
        except Exception:
            failure = MockExecutionFailed("Internal Mock execution or output handoff failed")
        finally:
            grant = context = result = computed = None
            snapshot = await self._registry.snapshot(reservation)
            if snapshot.state == ExecutionState.RUNNING:
                await self._registry.abandon(reservation)
        # 离开原异常处理块后抛出脱敏异常，避免保留带正文/凭据的底层异常链。
        if failure is not None:
            raise failure

    async def _check_deadline(self, reservation: Reservation) -> float:
        if asyncio.current_task().cancelling():
            raise asyncio.CancelledError
        remaining = await self._registry.remaining_seconds(reservation)
        if remaining <= 0:
            raise ExecutionDeadlineExceeded("Execution deadline elapsed")
        return remaining
