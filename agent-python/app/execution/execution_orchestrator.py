"""内部执行编排；输出接收器负责后续交接，本模块不构造 SSE 或确认 done。"""

import asyncio
from contextlib import AbstractAsyncContextManager, nullcontext
from collections.abc import Awaitable, Callable
from dataclasses import dataclass
from functools import partial
import logging
from typing import Generic, TypeVar

from app.transport.event_buffer import BackpressureTimeout
from app.execution.execution_registry import (
    CLEANUP_BUDGET_SECONDS, ExecutionRegistry, ExecutionState, InvalidTransition, Reservation, StaleReservation,
)
from app.workers.mock_worker import DeterministicMockWorker, MockResult
from app.workers.agent_worker import AgentResult, AgentWorker, AgentWorkerError
from app.clients.p01_client import P01Client, P01ProtocolError, P01Rejected, P01Uncertain
from app.schemas import J01Request, P01Request
from app.semantics.trusted_context import ContextJ01Request, ContextP01Context


logger = logging.getLogger(__name__)


class ExecutionDeadlineExceeded(RuntimeError):
    code = "AGENT_TIMEOUT"


class ExecutionFailed(RuntimeError):
    code = "INTERNAL_ERROR"


class MockExecutionFailed(ExecutionFailed):
    pass


class AgentStreamFailed(ExecutionFailed):
    def __init__(self, error: AgentWorkerError, *, p01_context_ms: int | None = None):
        super().__init__("Internal AgentWorker failed")
        self.model_usage = error.model_usage
        self.tool_references = error.tool_references
        self.knowledge = error.knowledge
        self.automatic_knowledge = error.automatic_knowledge
        self.user_message = error.user_message
        self.timings = error.timings
        self.p01_context_ms = p01_context_ms
        tool_error = error.tool_calls[-1].error_code if error.tool_calls else None
        if error.code == "EXECUTION_TIMEOUT":
            self.code = "AGENT_TIMEOUT"
        elif error.user_error_code in {"CAPABILITY_UNSUPPORTED", "MISSING_BUSINESS_PARAM"}:
            self.code = error.user_error_code
        elif error.code in {"SALES_INTERVAL_INVALID", "UNSUPPORTED_INTENT", "SEMANTIC_REJECTED"}:
            self.code = "PARAM_INVALID"
        elif error.code == "TOOL_SCOPE_DENIED":
            self.code = "EXECUTION_SCOPE_DENIED"
        elif error.knowledge and error.code in {
            "EMBEDDING_FAILED", "MILVUS_UNAVAILABLE", "DATA_SERVICE_UNAVAILABLE", "UPSTREAM_PROTOCOL_ERROR",
            "EXECUTION_SCOPE_DENIED", "EXECUTION_GRANT_INVALID", "RERANK_UNAVAILABLE",
        }:
            self.code = "TOOL_CALL_FAILED" if error.code == "RERANK_UNAVAILABLE" else error.code
        elif tool_error == "AUTH_STATE_UNAVAILABLE":
            self.code = tool_error
        elif error.code == "TOOL_TIMEOUT":
            self.code = "TOOL_TIMEOUT"
        elif error.code == "MODEL_TIMEOUT":
            self.code = "MODEL_TIMEOUT"
        elif error.code.startswith("MODEL_"):
            self.code = "MODEL_CALL_FAILED"
        else:
            self.code = "TOOL_CALL_FAILED"


Result = TypeVar("Result", MockResult, AgentResult)


@dataclass(frozen=True)
class ComputedExecution(Generic[Result]):
    reservation: Reservation
    conversation_id: str
    request_id: str
    result: Result
    p01_context_ms: int | None = None


MockReceiver = Callable[[ComputedExecution[MockResult]], Awaitable[None]]


@dataclass(frozen=True)
class InternalAgentReceiver:
    """仅由内部测试注入，不从请求读取选择参数。"""

    receive: Callable[[ComputedExecution[AgentResult]], Awaitable[None]]


@dataclass(frozen=True)
class PreparedExecution:
    """仅证明前置准备完成；不提交 HTTP、不证明发送或持久化。"""

    reservation: Reservation
    conversation_id: str
    request_id: str
    task: asyncio.Task
    _start: asyncio.Event
    _orchestrator: "ExecutionOrchestrator"

    async def start(self) -> None:
        if self._start.is_set():
            raise InvalidTransition("Execution has already been started")
        try:
            await self.check_ready()
        except BaseException:
            await self.cancel()
            raise
        if self._start.is_set():
            raise InvalidTransition("Execution has already been started")
        self._start.set()

    async def check_ready(self) -> None:
        if self.task.done():
            await self.wait()
            raise InvalidTransition("Prepared execution has stopped")
        await self._orchestrator._check_deadline(self.reservation)

    async def wait(self) -> None:
        await self._orchestrator._wait(self.reservation, self.task)

    async def cancel(self) -> None:
        await self._orchestrator._cancel(self.reservation, self.task)


class ExecutionOrchestrator:
    def __init__(
        self, registry: ExecutionRegistry, p01_client: P01Client,
        *, worker: DeterministicMockWorker | None = None, agent_worker: AgentWorker | None = None,
    ) -> None:
        self._registry = registry
        self._p01_client = p01_client
        self._worker = worker if worker is not None else DeterministicMockWorker()
        self._agent_worker = agent_worker

    async def run(
        self, request: P01Request, *, grant: str, request_id: str,
        receiver: MockReceiver,
    ) -> None:
        if isinstance(receiver, InternalAgentReceiver):
            raise InvalidTransition("Internal AgentWorker requires J01 preparation")
        reservation, task = await self._launch(request, grant, request_id, receiver)
        grant = None
        await self._wait(reservation, task)

    async def prepare(
        self, request: J01Request, *, grant: str, request_id: str,
        receiver: MockReceiver | InternalAgentReceiver,
        resources: Callable[[Reservation], AbstractAsyncContextManager] | None = None,
        before_p01=None, on_error=None, wait_on_cancel=True,
    ) -> PreparedExecution:
        agent_path = isinstance(receiver, InternalAgentReceiver)
        if agent_path and self._agent_worker is None:
            raise InvalidTransition("An internal AgentWorker must be injected")
        failure_type = ExecutionFailed if agent_path else MockExecutionFailed
        ready = asyncio.get_running_loop().create_future()
        start = asyncio.Event()
        conversation_id = request.conversation_id
        reservation, task = await self._launch(
            P01Request(purpose="CHAT", execution_id=request.execution_id, conversation_id=request.conversation_id),
            grant, request_id, receiver, assertions=request, ready=ready, start=start, resources=resources,
            before_p01=before_p01, on_error=on_error,
        )
        grant = request = None

        def finished(completed):
            if not ready.done():
                if completed.cancelled():
                    ready.cancel()
                else:
                    ready.set_exception(completed.exception() or failure_type("Execution stopped before preparation"))
                    # 调用方取消等待时也取回异常，不遗留未观察的 Future 异常。
                    ready.exception()

        task.add_done_callback(finished)
        try:
            await asyncio.shield(ready)
            await self._check_deadline(reservation)
            if task.done():
                await self._wait(reservation, task)
                raise failure_type("Execution stopped after preparation")
            return PreparedExecution(reservation, conversation_id, request_id, task, start, self)
        except BaseException:
            await self._cancel(reservation, task, wait=wait_on_cancel)
            raise

    async def _launch(self, request, grant, request_id, receiver, **preparation):
        reservation = await self._registry.reserve(request.execution_id)
        operation = partial(self._execute, reservation, request, grant, request_id, receiver, **preparation)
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
        return reservation, task

    async def _cancel(self, reservation, task, *, wait=True):
        if not task.done():
            task.cancel()
            # 不使用 wait_for：预算耗尽后不能无限等待拒绝取消的任务。
            if wait:
                await asyncio.wait({task}, timeout=CLEANUP_BUDGET_SECONDS)
        await self._reconcile(reservation)

    async def _reconcile(self, reservation):
        try:
            await self._registry.reconcile(reservation)
        except StaleReservation:
            pass
        except Exception:
            logger.warning("Execution reconciliation unconfirmed: execution_id=%s", reservation.execution_id)

    async def _wait(self, reservation, task):
        try:
            await asyncio.shield(task)
        except asyncio.CancelledError:
            await self._cancel(reservation, task)
            raise
        finally:
            await self._reconcile(reservation)

    async def _execute(
        self, reservation: Reservation, request: P01Request, grant: str | None, request_id: str,
        receiver: MockReceiver | InternalAgentReceiver,
        *, assertions: J01Request | None = None, ready=None, start=None, resources=None, before_p01=None, on_error=None,
    ) -> None:
        agent_path = isinstance(receiver, InternalAgentReceiver)
        failure_type = ExecutionFailed if agent_path else MockExecutionFailed
        context = result = computed = None
        failure = None
        p01_failure = None
        p01_context_ms: int | None = None
        budget = None
        started = False
        try:
            if before_p01 is not None:
                await before_p01(reservation)
            network = await self._registry.begin_p01(reservation)
            p01_started = asyncio.get_running_loop().time()
            try:
                if grant is None:
                    raise P01ProtocolError("Missing original execution grant")
                if isinstance(assertions, ContextJ01Request):
                    context = await self._p01_client.fetch_context(
                        request, grant=grant, request_id=request_id, context_profile=True,
                    )
                    if not isinstance(context, ContextP01Context) or context.context_binding != assertions.context_binding:
                        raise P01ProtocolError("J01 context binding mismatch")
                    try:
                        context.verified_turn()
                    except ValueError:
                        raise P01ProtocolError("Invalid P01 projection") from None
                else:
                    context = await self._p01_client.fetch_context(request, grant=grant, request_id=request_id)
                if (
                    context.execution_id != request.execution_id
                    or context.conversation_id != request.conversation_id
                    or context.requestId != request_id
                ):
                    raise P01ProtocolError("P01 execution binding mismatch")
                if assertions is not None and any(
                    getattr(assertions, field) != getattr(context, field)
                    for field in ("user_id", "merchant_id", "question", "deadline_at")
                ):
                    raise P01ProtocolError("J01 assertions do not match verified P01 context")
            except BaseException as error:
                p01_failure = error
                try:
                    if isinstance(error, P01Rejected):
                        await self._registry.p01_rejected(reservation)
                    else:
                        await self._registry.p01_uncertain(reservation)
                except Exception:
                    logger.warning("P01 outcome recording unconfirmed: execution_id=%s", reservation.execution_id)
            finally:
                p01_context_ms = max(0, int(round((asyncio.get_running_loop().time() - p01_started) * 1000)))
                assertions = None
                if not agent_path or p01_failure is not None:
                    grant = None
                # 已等待 fetch_context 的所有异常/取消清理退出；并非仅发出了 cancel。
                try:
                    await self._registry.confirm_closed(network)
                except Exception:
                    logger.warning("P01 resource cleanup unconfirmed: execution_id=%s", reservation.execution_id)
                    if p01_failure is None:
                        p01_failure = failure_type("P01 cleanup could not be confirmed")
            if p01_failure is not None:
                raise p01_failure
            await self._registry.start_running(reservation, context)
            remaining = await self._check_deadline(reservation)
            async with asyncio.timeout(remaining) as budget:
                async with resources(reservation) if resources is not None else nullcontext():
                    if ready is not None:
                        await self._check_deadline(reservation)
                        ready.set_result(None)
                        await start.wait()
                        await self._check_deadline(reservation)
                    started = True
                    try:
                        if isinstance(receiver, InternalAgentReceiver):
                            if self._agent_worker is None or grant is None:
                                raise ExecutionFailed("Missing authorized internal AgentWorker")
                            result = await self._agent_worker.run(reservation, context, grant=grant)
                        else:
                            result = await self._worker.run(context)
                    finally:
                        grant = context = None
                    await self._check_deadline(reservation)
                    if isinstance(receiver, InternalAgentReceiver):
                        if not isinstance(result, AgentResult):
                            raise ExecutionFailed("Invalid internal Agent result")
                        computed = ComputedExecution(
                            reservation, request.conversation_id, request_id, result, p01_context_ms=p01_context_ms,
                        )
                        await receiver.receive(computed)
                    else:
                        if not isinstance(result, MockResult):
                            raise MockExecutionFailed("Invalid internal Mock result")
                        computed = ComputedExecution(
                            reservation, request.conversation_id, request_id, result, p01_context_ms=p01_context_ms,
                        )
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
        except AgentWorkerError as error:
            failure = (
                AgentStreamFailed(error, p01_context_ms=p01_context_ms)
                if agent_path else failure_type("Internal execution or output handoff failed")
            )
        except TimeoutError:
            if budget is not None and budget.expired():
                failure = ExecutionDeadlineExceeded("Execution deadline elapsed")
            else:
                failure = failure_type("Internal execution or output handoff failed")
        except Exception:
            failure = failure_type("Internal execution or output handoff failed")
        finally:
            try:
                if failure is not None and started and on_error is not None:
                    try:
                        # 仅收尾，不继续正常计算；不延长 Java 业务 deadline。
                        async with asyncio.timeout(CLEANUP_BUDGET_SECONDS):
                            if await on_error(failure):
                                failure = None
                    except Exception:
                        logger.warning("Execution error handoff unconfirmed: execution_id=%s", reservation.execution_id)
            finally:
                grant = assertions = context = result = computed = p01_failure = resources = receiver = None
                try:
                    snapshot = await self._registry.snapshot(reservation)
                    if snapshot.state == ExecutionState.RUNNING:
                        await self._registry.abandon(reservation)
                except StaleReservation:
                    pass
                except Exception:
                    logger.warning("Execution cleanup unconfirmed: execution_id=%s", reservation.execution_id)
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
