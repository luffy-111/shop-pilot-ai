"""正式 J01 的 ASGI 本地交接；不证明 Java 接收或持久化。"""

import asyncio
from contextlib import asynccontextmanager
from datetime import datetime, timezone
import logging
import time
from uuid import uuid4

from pydantic import ValidationError
from starlette.requests import Request
from starlette.responses import JSONResponse

from app.transport.event_buffer import BackpressureTimeout, BufferClosed
from app.execution.execution_orchestrator import AgentStreamFailed, ExecutionDeadlineExceeded, InternalAgentReceiver
from app.execution.execution_registry import CLEANUP_BUDGET_SECONDS, ResourceKind, StaleReservation
from app.api.j01 import _error
from app.core.settings import SEMANTIC_SSE_PROFILE, UNIFIED_SSE_PROFILE, WorkerMode
from app.workers.agent_worker import ModelCallReport
from app.transport.sse_encoder import (
    DeltaEvent, DoneEvent, ErrorEvent, KnowledgeReport, MockDoneResult, ModelUsage, RealDoneEvent, RealDoneResult,
    SalesArguments, SSEEncoder, SSEProtocolError, StatusEvent, ToolReferenceEvent, encode_heartbeat, model_totals,
    SemanticDoneEvent, SemanticDoneResult, SemanticModelUsage, UnifiedDoneEvent, split_delta_text,
    ContextDoneEvent,
)


logger = logging.getLogger(__name__)
HEARTBEAT_SECONDS = 15
_NO_TOOL_GREETING = "你好，我是 ShopPilot AI 经营助手。"


def _timestamp():
    return datetime.now(timezone.utc).isoformat(timespec="milliseconds").replace("+00:00", "Z")


def _real_result(calls, references, *, code=None, message=None, semantic=False, knowledge=None, fast_path=None):
    def token(value: int | None) -> str | None:
        return None if value is None else str(value)

    def fields(call: ModelCallReport) -> dict[str, object]:
        return {
            "model_call_id": call.model_call_id, "call_seq": call.call_seq, "provider": call.provider,
            "model": call.observation.model, "finish_reason": call.observation.finish_reason,
            "prompt_tokens": token(call.observation.usage.prompt_tokens),
            "completion_tokens": token(call.observation.usage.completion_tokens),
            "outcome": call.outcome, "proposed_tool_count": call.observation.proposed_tool_count,
        }

    usage = (tuple(SemanticModelUsage.model_validate({**fields(call), "stage": call.stage}) for call in calls)
             if semantic else tuple(ModelUsage.model_validate(fields(call)) for call in calls))
    actual = next((call for call in reversed(usage) if call.model is not None), None)
    prompt, completion = model_totals(usage)
    result_type = SemanticDoneResult if semantic else RealDoneResult
    def _tool_event(ref) -> ToolReferenceEvent:
        if getattr(ref, "tool_name", "get_sales_summary") == "get_sales_summary":
            return ToolReferenceEvent(
                tool_call_id=ref.request.tool_call_id, tool_seq=ref.tool_seq, tool_name="get_sales_summary",
                arguments=SalesArguments.model_validate(ref.request.model_dump(exclude={"tool_call_id"})),
                model_call_id=ref.model_call_id,
            )
        return ToolReferenceEvent(
            tool_call_id=ref.tool_call_id, tool_seq=ref.tool_seq, tool_name=ref.tool_name,
            arguments=ref.business_arguments, model_call_id=ref.model_call_id,
        )

    payload = {
        "model_provider": actual.provider if actual else None, "model_name": actual.model if actual else None,
        "prompt_tokens": prompt, "completion_tokens": completion, "model_usage": usage,
        "tool_calls": tuple(_tool_event(ref) for ref in references),
        "resolved_context": None, "error_code": code, "error_message": message, "knowledge": knowledge,
    }
    if fast_path is not None:
        payload["fast_path"] = fast_path
    return result_type.model_validate(payload)


def _fmt_ms(value: int | None) -> str:
    return "unexecuted" if value is None else str(value)


class SSETransport:
    _knowledge_key: str | None

    def __init__(self, registry, buffers, preflight, *, monotonic=time.monotonic, delay=asyncio.sleep,
                 real_validation=False, semantic=False, unified=False, knowledge_key=None, context_enabled=False):
        if semantic and not real_validation:
            raise ValueError("Semantic SSE requires the real Worker")
        self.registry, self.buffers, self.preflight = registry, buffers, preflight
        self.clock, self.delay = monotonic, delay
        self.real_validation = real_validation
        self.semantic = semantic
        if unified and not semantic:
            raise ValueError("Unified SSE requires semantic mode")
        self.unified = unified
        self.context_enabled = context_enabled and real_validation
        self.request_profile = UNIFIED_SSE_PROFILE if unified else SEMANTIC_SSE_PROFILE if semantic else None
        self._knowledge_key = knowledge_key
        self.real_done_type = UnifiedDoneEvent if unified else SemanticDoneEvent if semantic else RealDoneEvent
        # 仅保留实际资源所有者；准入和 execution_id 防重始终由原注册表负责。
        self._sessions = set()
        self._reaper = None
        self._reap_requested = False
        self.stopping = False

    def _schedule_reap(self, _=None):
        self._reap_requested = True
        if self._reaper is None or self._reaper.done():
            self._reaper = asyncio.create_task(self._reap_pending())
            self._reaper.add_done_callback(lambda task: None if task.cancelled() else task.exception())

    async def _reap_pending(self):
        while self._reap_requested:
            self._reap_requested = False
            await self.reap()

    async def reap(self):
        for session in list(self._sessions):
            try:
                await session.finalize()
            except Exception:
                logger.warning("SSE resource cleanup unconfirmed")
        try:
            await self.buffers.reap()
        except Exception:
            logger.warning("SSE buffer cleanup unconfirmed")

    async def __call__(self, scope, receive, send):
        if self.stopping:
            await _error(500, "INTERNAL_ERROR", str(uuid4()))(scope, receive, send)
            return
        await self.reap()
        session = _StreamSession(self, receive)
        committed = False
        try:
            request = Request(scope, receive)
            session.context_profile = self.context_enabled and request.headers.get("X-ShopPilot-Internal-SSE") == "p11-context-v1"
            profile = "p11-context-v1" if session.context_profile else self.request_profile
            prepared = await self.preflight.prepare(
                request, receiver=InternalAgentReceiver(session.output_real) if self.real_validation else session.output,
                resources=session.resources,
                before_p01=session.before_p01, on_error=session.output_error, wait_on_cancel=False,
                worker_mode=WorkerMode.REAL if self.real_validation else WorkerMode.MOCK,
                sse_request_profile=profile,
            )
            request = None
            if isinstance(prepared, JSONResponse):
                await prepared(scope, receive, send)
                return
            session.prepared = prepared
            session.encoder = SSEEncoder(
                execution_id=prepared.reservation.execution_id, conversation_id=prepared.conversation_id,
                request_id=prepared.request_id,
                real_validation=self.real_validation, semantic=self.semantic, unified=self.unified,
                context_profile=session.context_profile,
            )
            await prepared.check_ready()
            if session.disconnected.is_set():
                return
            # 自定义 ASGI 边界：没有惰性生成器，所有前置验证与资源准备均已完成。
            committed = True
            async with asyncio.timeout(await self.registry.remaining_seconds(prepared.reservation)):
                headers = [
                    (b"content-type", b"text/event-stream; charset=utf-8"), (b"cache-control", b"no-cache"),
                    (b"x-request-id", prepared.request_id.encode("ascii")),
                ]
                if self.real_validation:
                    headers.append((b"x-shoppilot-internal-sse", (profile or "b3-3").encode("ascii")))
                await send({"type": "http.response.start", "status": 200, "headers": headers})
            await prepared.start()
            session.started.set()
            await session.transmit(send)
            await prepared.wait()
            async with asyncio.timeout(CLEANUP_BUDGET_SECONDS):
                await send({"type": "http.response.body", "body": b"", "more_body": False})
        except asyncio.CancelledError:
            # 断连不保证还能返回 JSON 或终帧；外部取消也不能作为授权拒绝证明。
            if not session.disconnected.is_set():
                raise
        except Exception as error:
            if not committed:
                status, code = (504, "AGENT_TIMEOUT") if isinstance(error, ExecutionDeadlineExceeded) else (500, "INTERNAL_ERROR")
                await _error(status, code, str(uuid4()))(scope, receive, send)
            else:
                logger.warning("SSE local handoff unconfirmed")
        finally:
            session.sender_stopped = True
            await session.close()


class _StreamSession:
    def __init__(self, transport, receive):
        self.transport, self.receive = transport, receive
        self.owner = asyncio.current_task()
        self.reservation = self.connection = self.buffer = self.encoder = self.prepared = self.coordinator = None
        self.disconnected, self.started, self.finished = (asyncio.Event() for _ in range(3))
        self.output_lock = asyncio.Lock()
        self.tasks = set()
        self.done_frame = None
        self.done_handed_off = False
        self.sender_stopped = self.closing = False
        self.context_profile = False
        clock = getattr(transport, "clock", time.monotonic)
        self.stream_started_at = clock()
        self.sse_first_event_ms: int | None = None

    async def _spawn(self, operation):
        ready = asyncio.Event()

        async def managed():
            await ready.wait()
            try:
                await operation()
            except Exception:
                if not self.closing and not self.done_handed_off:
                    logger.warning("SSE auxiliary task stopped unexpectedly")
                    await self.transport.registry.request_cancel(self.reservation)

        task = asyncio.create_task(managed())
        try:
            await self.transport.registry.track_task(self.reservation, task)
        except BaseException:
            task.cancel()
            await asyncio.gather(task, return_exceptions=True)
            raise
        self.tasks.add(task)
        task.add_done_callback(lambda _: self.transport._schedule_reap() if self.closing else None)
        ready.set()

    async def before_p01(self, reservation):
        self.reservation = reservation
        self.coordinator = asyncio.current_task()
        self.transport._sessions.add(self)
        await self.transport.registry.track_task(reservation, self.owner)
        self.owner.add_done_callback(self.transport._schedule_reap)
        self.connection = await self.transport.registry.own_resource(reservation, ResourceKind.CONNECTION)
        # Body 已由前置服务完整读取；只有这一任务消费后续 ASGI receive。
        await self._spawn(self.observe_disconnect)

    async def observe_disconnect(self):
        try:
            while True:
                message = await self.receive()
                if message["type"] == "http.disconnect":
                    self.disconnected.set()
                    if not self.done_handed_off:
                        await self.transport.registry.request_cancel(self.reservation)
                    return
        except asyncio.CancelledError:
            raise
        except Exception:
            self.disconnected.set()
            if not self.done_handed_off:
                await self.transport.registry.request_cancel(self.reservation)

    @asynccontextmanager
    async def resources(self, reservation):
        self.buffer = await self.transport.buffers.open(reservation)
        await self._spawn(self.heartbeat)
        await self._spawn(self.watch_backpressure)
        # 缓冲必须存活到真实发送任务退出，不能在 Worker 异常时提前关闭。
        yield

    async def heartbeat(self):
        await self.started.wait()
        while not self.finished.is_set():
            await self.transport.delay(HEARTBEAT_SECONDS)
            if self.finished.is_set() or self.closing or self.encoder.done_encoded:
                return
            if self.output_lock.locked():
                continue
            async with self.output_lock:
                if not self.encoder.done_encoded:
                    await self.buffer.try_put(encode_heartbeat())

    async def watch_backpressure(self):
        await self.started.wait()
        try:
            await self.buffer.watch_backpressure()
        except (BackpressureTimeout, BufferClosed):
            return

    async def emit(self, event_type, **fields):
        async with self.output_lock:
            prepared = self.prepared
            seq = self.encoder.next_seq
            try:
                event = event_type(
                    execution_id=prepared.reservation.execution_id, conversation_id=prepared.conversation_id,
                    requestId=prepared.request_id, seq=seq, timestamp=_timestamp(), **fields,
                )
                frame = self.encoder.encode(event)
            except (ValidationError, SSEProtocolError) as error:
                self._log_encoding_failure(
                    "EVENT_FIELDS" if isinstance(error, ValidationError) else "ENCODER_CONTRACT",
                    error, event_type,
                )
                raise
            if isinstance(event, DoneEvent):
                self.done_frame = frame
            if self.sse_first_event_ms is None:
                self.sse_first_event_ms = max(0, int(round((self.transport.clock() - self.stream_started_at) * 1000)))
            await self.buffer.put(frame)

    def _log_encoding_failure(self, rule, error, event_type):
        logger.warning(
            "J01 SSE rejected request_id=%s execution_id=%s stage=encode rule=%s exception=%s "
            "event=%s seq=%s done_encoded=%s",
            self.prepared.request_id, self.prepared.reservation.execution_id, rule, type(error).__name__,
            event_type.__name__, self.encoder.next_seq, self.encoder.done_encoded,
        )

    def _report(self, calls, references, **error):
        try:
            return _real_result(calls, references, semantic=self.transport.semantic, **error)
        except ValueError as failure:
            self._log_encoding_failure("DONE_RESULT", failure, self.transport.real_done_type)
            raise

    async def output(self, computed):
        await self.emit(StatusEvent, stage="planning", message="正在准备确定性 Mock 响应")
        await self.emit(StatusEvent, stage="generating", message="正在生成测试响应🧪")
        for text in split_delta_text(computed.result.answer):
            await self.emit(DeltaEvent, text=text)
        await self.emit(DoneEvent, status="SUCCEEDED", execution_result=MockDoneResult(
            **computed.result.execution_result.model_dump(),
        ))
        await self.finished.wait()

    async def output_real(self, computed):
        result = computed.result
        if self.context_profile:
            report = _real_result(result.model_usage, result.tool_references, semantic=True)
            await self.emit(StatusEvent, stage="generating", message="Agent response prepared")
            await self.emit(ContextDoneEvent, status="CLARIFY_REQUIRED" if result.context_decision else "SUCCEEDED",
                            context_decision=result.sales_evidence or result.context_decision, execution_result=report)
            await self.finished.wait()
            return
        knowledge = None
        if result.knowledge is not None:
            key = self.transport._knowledge_key
            if key is None:
                raise SSEProtocolError("Missing trusted knowledge result credential")
            binding = result.knowledge.binding
            unsigned = KnowledgeReport.model_validate({"tool_call_id": result.knowledge.tool_call_id,
                "query": result.knowledge.query, "proof_version": 2 if binding is not None else None, "quotes": tuple({
                "document_id": hit.source.document_id, "chunk_id": hit.source.chunk_id,
                "index_attempt": hit.source.index_attempt, "index_config_id": hit.source.index_config_id,
                "page": hit.source.page, "heading": hit.source.heading, "excerpt": excerpt,
            } for hit, excerpt in result.knowledge.quotes)})
            proof = unsigned.sign(key, computed.request_id, computed.reservation.execution_id, computed.conversation_id,
                                  merchant_id=binding.merchant_id if binding else None,
                                  user_id=binding.user_id if binding else None)
            knowledge = unsigned.model_copy(update={"proof": proof})
        report = self._report(
            result.model_usage, result.tool_references, knowledge=knowledge, fast_path=result.fast_path,
        )
        await self.emit(StatusEvent, stage="generating", message="Agent response prepared")
        if result.fast_path is not None:
            await self.emit(DeltaEvent, text=result.answer)
        elif not report.tool_calls and report.knowledge is None:
            # B3-3 无工具成功只允许固定问候语；Java 仍独立核验并在提交后重新生成。
            await self.emit(DeltaEvent, text=_NO_TOOL_GREETING)
        await self.emit(self.transport.real_done_type, status="SUCCEEDED", execution_result=report)
        self._log_phase_timings(
            outcome="SUCCEEDED", error_code="none", fast_path=result.fast_path or "none",
            model_calls=len(result.model_usage), tool_calls=len(result.tool_references),
            p01_context_ms=getattr(computed, "p01_context_ms", None), timings=getattr(result, "timings", None),
        )
        await self.finished.wait()

    async def output_error(self, error):
        if self.disconnected.is_set() or self.closing or self.buffer is None or (await self.buffer.snapshot()).closed:
            return False
        code = error.code if isinstance(error, (ExecutionDeadlineExceeded, AgentStreamFailed)) else "INTERNAL_ERROR"
        if isinstance(error, AgentStreamFailed) and error.user_message:
            message = error.user_message
        else:
            message = "Execution deadline elapsed" if code == "AGENT_TIMEOUT" else "Internal agent execution failed"
        if self.transport.real_validation:
            calls = error.model_usage if isinstance(error, AgentStreamFailed) else ()
            refs = error.tool_references if isinstance(error, AgentStreamFailed) else ()
            knowledge = ({"tool_call_id": None, "query": None, "quotes": (),
                          "proof_version": 2 if error.automatic_knowledge else None}
                         if isinstance(error, AgentStreamFailed) and error.knowledge else None)
            report = self._report(calls, refs, code=code, message=message, knowledge=knowledge)
            await self.emit(ErrorEvent, code=code, message=message, retryable=False)
            if self.context_profile:
                report = _real_result(calls, refs, code=code, message=message, semantic=True)
                await self.emit(ContextDoneEvent, status="FAILED", execution_result=report, context_decision=None)
            else:
                await self.emit(self.transport.real_done_type, status="FAILED", execution_result=report)
            self._log_phase_timings(
                outcome="FAILED", error_code=code, fast_path="none",
                model_calls=len(calls), tool_calls=len(refs),
                p01_context_ms=error.p01_context_ms if isinstance(error, AgentStreamFailed) else None,
                timings=error.timings if isinstance(error, AgentStreamFailed) else None,
            )
            await self.finished.wait()
            return self.done_handed_off
        await self.emit(ErrorEvent, code=code, message=message, retryable=False)
        await self.emit(DoneEvent, status="FAILED", execution_result=MockDoneResult(
            model_provider=None, model_name=None, prompt_tokens=None, completion_tokens=None,
            model_usage=(), tool_calls=(), resolved_context=None, error_code=code, error_message=message,
        ))
        await self.finished.wait()
        return self.done_handed_off

    def _log_phase_timings(
        self, *, outcome: str, error_code: str, fast_path: str, model_calls: int, tool_calls: int,
        p01_context_ms: int | None, timings,
    ) -> None:
        if self.prepared is None:
            return
        clock = getattr(self.transport, "clock", time.monotonic)
        total_ms = max(0, int(round((clock() - self.stream_started_at) * 1000)))
        logger.info(
            "agent_phase_timing execution_id=%s request_id=%s outcome=%s error_code=%s fast_path=%s "
            "model_calls=%d tool_calls=%d p01_context_ms=%s semantic_resolution_ms=%s "
            "provider_total_ms=%s provider_first_token_ms=%s tool_execution_ms=%s "
            "knowledge_retrieval_ms=%s sse_first_event_ms=%s total_duration_ms=%d",
            self.prepared.reservation.execution_id, self.prepared.request_id, outcome, error_code, fast_path,
            model_calls, tool_calls, _fmt_ms(p01_context_ms),
            _fmt_ms(timings.semantic_resolution_ms if timings else None),
            _fmt_ms(timings.provider_total_ms if timings else None),
            _fmt_ms(timings.provider_first_token_ms if timings else None),
            _fmt_ms(timings.tool_execution_ms if timings else None),
            _fmt_ms(timings.knowledge_retrieval_ms if timings else None),
            _fmt_ms(self.sse_first_event_ms),
            total_ms,
        )

    async def transmit(self, send):
        while not self.done_handed_off:
            # take/send/ack 全部在当前实际 ASGI 发送任务内，绝不把 take 委托给子任务。
            handoff = await self.buffer.take()
            done = handoff.data is self.done_frame
            since = self.transport.clock()
            # send 真的让出执行权才开始计时；立即返回不产生虚假的背压。
            marker = asyncio.get_running_loop().call_soon(self.buffer.mark_blocked, since)
            try:
                await send({"type": "http.response.body", "body": handoff.data, "more_body": True})
            finally:
                marker.cancel()
            if self.disconnected.is_set() or asyncio.current_task().cancelling():
                raise BufferClosed("Connection handoff is uncertain")
            if not await self.buffer.acknowledge(handoff, disconnected=self.disconnected):
                raise BufferClosed("Frame handoff could not be confirmed")
            if done:
                # ack 的原子检查/释放至此没有等待点；后到断连不能撤销已确认的交接。
                self.done_handed_off = True
                self.done_frame = None
                await self.transport.registry.terminal(self.reservation, done_sent=True)
                self.finished.set()

    async def close(self):
        if self.reservation is None:
            return
        if self.sender_stopped:
            self.done_frame = None
        if not self.closing:
            self.closing = True
            if not self.done_handed_off:
                try:
                    await self.transport.registry.request_cancel(self.reservation)
                except Exception:
                    logger.warning("SSE cancellation unconfirmed")
            for task in self.tasks:
                if not task.done() and not task.cancelling():
                    task.cancel()
        pending = {task for task in self.tasks if not task.done()}
        if self.coordinator is not None and not self.coordinator.done():
            pending.add(self.coordinator)
        if pending and not self.transport.stopping:
            await asyncio.wait(pending, timeout=CLEANUP_BUDGET_SECONDS)
        try:
            await self.finalize()
        except Exception:
            logger.warning("SSE resource cleanup unconfirmed")

    async def finalize(self):
        if not self.closing or not self.sender_stopped:
            return
        if self.buffer is not None:
            await self.buffer.close()
        if any(not task.done() for task in self.tasks):
            return
        if self.connection is not None:
            await self.transport.registry.confirm_closed(self.connection)
            self.connection = None
        if self.owner is not None and not self.owner.done():
            return
        await self.transport.buffers.reap()
        try:
            await self.transport.registry.reconcile(self.reservation)
        except StaleReservation:
            pass
        self.done_frame = self.receive = self.owner = self.prepared = self.coordinator = None
        self.transport._sessions.discard(self)
