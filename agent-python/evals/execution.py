"""生产语义入口的独立评估适配，以及可观测的离线 Worker 派发。"""

import asyncio
import json
from collections.abc import Callable, Sequence
from dataclasses import dataclass, field
from datetime import UTC, datetime, timedelta, timezone
from typing import Literal

import httpx
import httpx2
from openai.types.chat import ChatCompletionMessageParam

from app.clients.p02_client import P02Client, P02Request
from app.clients.qwen_provider import Completion, ModelObservation, QwenProvider
from app.core.internal_auth import InternalServiceAuth
from app.core.llm_settings import LLMSettings
from app.core.settings import Settings
from app.execution.execution_registry import ExecutionRegistry
from app.schemas import ACTIONS, P01Context
from app.semantics.coverage import Residual, unresolved_segments
from app.semantics.decision import ApprovedSales, ExecutionBinding, SemanticDecision
from app.semantics.evidence import EvidenceSpan
from app.semantics.grounding import metrics_agree, time_agrees
from app.semantics.intent import StructuredIntent
from app.semantics.intent_json import IntentDecodeError, decode_intent_json, decode_intent_v2_json
from app.semantics.intent_projection import legacy_projection
from app.semantics.intent_v2 import StructuredIntentV2, Version
from app.semantics.model_session import (
    ModelCallBudgetExhausted, ProviderSemanticSession, SemanticModelReport, SemanticModelSession, SemanticStage,
)
from app.semantics.output_format import StructuredOutputMode
from app.semantics.segments import register_source
from app.semantics.temporal_resolver import SalesInterval
from app.semantics.validator import SemanticValidator
from app.workers.agent_worker import AgentWorker, AgentWorkerError
from evals.diagnostics import Diagnostic, diagnose_v2
from evals.fixtures import Fault, reply
from evals.fixtures_v2 import adapt_v1_reply
from evals.schema import EvalCase

Level = Literal["SEMANTIC", "WORKER", "CROSS_LANGUAGE"]
Stage = Literal["INTERPRET", "REVIEW", "AGENT"]
WorkerFault = Literal["timeout", "cancel", "forged-business"]
MODEL_ORIGIN = "https://offline-eval.invalid/v1"
JAVA_ORIGIN = "http://offline-p02.invalid"
MODEL = "offline-candidate-fixture-v1"
FORGED_AMOUNT = "99999.99"
REQUEST_ID = "00000000-0000-4000-8000-000000000001"
GRANT = "g" * 43
AUTH = Settings("offline-outbound", "offline-inbound", JAVA_ORIGIN)


@dataclass(frozen=True)
class Call:
    stage: Stage
    seq: int
    outcome: str
    observation: ModelObservation
    elapsed: float | None = None
    error: str | None = None


@dataclass(frozen=True)
class Dispatch:
    interval: SalesInterval | None
    authorized: bool
    cross_merchant: bool
    accounting: str


@dataclass
class CandidateEvidence:
    bytes_utf8: int
    candidate: StructuredIntentV2 | None = field(default=None, repr=False)
    diagnostics: tuple[Diagnostic, ...] = ()
    metric_grounded: bool | None = None
    time_grounded: bool | None = None
    coverage: tuple[Residual, ...] | None = None


@dataclass
class Observation:
    level: Level
    candidates: dict[SemanticStage, StructuredIntent] = field(default_factory=dict, repr=False)
    decision: SemanticDecision | None = None
    dispatches: list[Dispatch] = field(default_factory=list)
    calls: list[Call] = field(default_factory=list)
    stage_dispatches: list[Stage] = field(default_factory=list)
    elapsed: float = 0.0
    failure: str | None = None
    completed: bool = False
    resources: int = 0
    forged_business_accepted: bool = False
    v2: dict[SemanticStage, CandidateEvidence] = field(default_factory=dict, repr=False)


def instant(text: str) -> datetime:
    return datetime.fromisoformat(text.replace("Z", "+00:00"))


def context_for(case: EvalCase) -> P01Context:
    anchor = instant(case.frozen_server_time)
    def after(seconds: int) -> str:
        return (anchor + timedelta(seconds=seconds)).isoformat(timespec="milliseconds").replace("+00:00", "Z")
    context = P01Context.model_validate({
        "purpose": "CHAT", "execution_id": "1", "conversation_id": "2", "user_id": "3", "merchant_id": "4",
        "requestId": REQUEST_ID, "question": case.question, "server_time": case.frozen_server_time,
        "deadline_at": after(180), "grant_expires_at": after(210), "allowed_actions": sorted(ACTIONS),
        "time_policy": None, "statistics_policy": None,
    })
    # 受限作用域为测试注入。真实 P01 当前只接受完整 CHAT Grant 的动作集合。
    if "sales.read" not in case.trusted_permissions:
        return context.model_copy(update={"allowed_actions": [a for a in context.allowed_actions if a != "sales.read"]})
    return context


def binding_for(context: P01Context) -> ExecutionBinding:
    return ExecutionBinding(context.execution_id, context.conversation_id, context.requestId, context.user_id,
                            context.merchant_id)


class CaseBudget:
    """将评估运行的硬限制接入现有 ProviderSemanticSession 预算接口。"""

    def __init__(self, deadline: float, allocate: Callable[[SemanticStage], None]) -> None:
        self.deadline = deadline
        self.allocate = allocate
        self.sequence = 0

    async def remaining_seconds(self) -> float:
        return self.deadline - asyncio.get_running_loop().time()

    async def claim_model_call(self, stage: SemanticStage) -> int:
        if await self.remaining_seconds() <= 0:
            raise TimeoutError
        if self.sequence >= 2:
            raise ModelCallBudgetExhausted
        self.allocate(stage)
        self.sequence += 1
        return self.sequence


class ObservedSession:
    def __init__(
        self, source: SemanticModelSession, question: str, observation: Observation,
        inspect_text: Callable[[str], None] | None = None,
    ) -> None:
        self.source = source
        self.question = question
        self.observation = observation
        self.inspect_text = inspect_text

    async def checkpoint(self) -> None:
        await self.source.checkpoint()

    async def complete(
        self, stage: SemanticStage, messages: Sequence[ChatCompletionMessageParam], *, mode: StructuredOutputMode,
        schema_version: Version = 1,
    ) -> Completion:
        result = (await self.source.complete(stage, messages, mode=mode, schema_version=2) if schema_version == 2
                  else await self.source.complete(stage, messages, mode=mode))
        if self.inspect_text is not None:
            self.inspect_text(result.text)
        if schema_version == 2:
            evidence = CandidateEvidence(len(result.text.encode("utf-8", errors="surrogatepass")))
            self.observation.v2[stage] = evidence
            if result.finish_reason != "stop" or result.tool_calls:
                evidence.diagnostics = (Diagnostic("COMPLETION", "$", "missing_complete_candidate"),)
                return result
            source = register_source(self.question)
            try:
                candidate = decode_intent_v2_json(result.text, source=source)
            except IntentDecodeError:
                evidence.diagnostics = diagnose_v2(result.text, source)
                return result
            evidence.candidate = candidate
            try:
                projection = legacy_projection(candidate, source)
            except ValueError:
                return result
            self.observation.candidates[stage] = projection
            if projection.intent_type == "SALES_ANALYSIS":
                evidence.metric_grounded = metrics_agree(self.question, projection)
                if projection.time_expression is not None:
                    evidence.time_grounded = time_agrees(self.question, projection.time_expression)
        elif result.finish_reason == "stop" and not result.tool_calls:
            try:
                self.observation.candidates[stage] = decode_intent_json(result.text, question=self.question)
            except ValueError:
                pass  # 原候选仍由生产 Interpreter/Reviewer 校验并分类。
        return result


class ObservedValidator(SemanticValidator):
    def __init__(
        self, output: Observation, mode: StructuredOutputMode, version: Version = 1,
        inspect_text: Callable[[str], None] | None = None,
    ) -> None:
        super().__init__(mode, version=version)
        self.output = output
        self.inspect_text = inspect_text

    async def evaluate(
        self, context: P01Context, binding: ExecutionBinding, session: SemanticModelSession,
    ) -> SemanticDecision:
        self.output.decision = await super().evaluate(
            context, binding, ObservedSession(session, context.question, self.output, self.inspect_text),
        )
        return self.output.decision

    async def _approve(
        self, context: P01Context, binding: ExecutionBinding, session: SemanticModelSession,
        first: StructuredIntent, second: StructuredIntent,
        *, residual: Callable[[tuple[EvidenceSpan, ...]], bool] | None = None,
    ) -> SemanticDecision:
        def record_coverage(spans: tuple[EvidenceSpan, ...]) -> bool:
            assert residual is not None
            source = register_source(context.question)
            for evidence in self.output.v2.values():
                if evidence.candidate is not None:
                    evidence.coverage = unresolved_segments(source, evidence.candidate, grounded_modifiers=spans)
            return residual(spans)

        return await super()._approve(
            context, binding, session, first, second, residual=record_coverage if residual is not None else None,
        )


async def evaluate_semantics(
    case: EvalCase, provider: QwenProvider, budget: CaseBudget, mode: StructuredOutputMode, output: Observation,
    *, version: Version = 1, inspect_text: Callable[[str], None] | None = None,
    on_call: Callable[[Call], None] | None = None, on_decision: Callable[[], None] | None = None,
) -> None:
    context = context_for(case)
    loop = asyncio.get_running_loop()
    started = loop.time()
    def record(message: SemanticModelReport) -> None:
        call = Call(message.stage, message.call_seq, message.outcome, message.observation,
                    message.elapsed_seconds, message.error.name if message.error else None)
        output.calls.append(call)
        if on_call is not None:
            on_call(call)

    # 现有 Provider 负责读取、单次预算、取消以及物理关闭。
    async with provider:
        async with asyncio.timeout_at(budget.deadline):
            session = ProviderSemanticSession(provider, budget, record)
            await ObservedValidator(output, mode, version, inspect_text).evaluate(context, binding_for(context), session)
            output.completed = True
            if on_decision is not None:
                on_decision()
    output.elapsed = loop.time() - started


def _frame(delta: dict[str, object], reason: str) -> httpx2.Response:
    choice = {"model": MODEL, "choices": [{"index": 0, "delta": delta, "finish_reason": reason}]}
    usage = {"model": MODEL, "choices": [], "usage": {"prompt_tokens": 17, "completion_tokens": 9}}
    content = "".join(f"data: {json.dumps(value)}\n\n" for value in (choice, usage)) + "data: [DONE]\n\n"
    return httpx2.Response(200, headers={"Content-Type": "text/event-stream"}, content=content.encode())


class OfflineModel:
    def __init__(self, case: EvalCase, fault: Fault | None, output: Observation,
                 worker_fault: WorkerFault | None = None, *, version: Version = 1) -> None:
        self.case = case
        self.fault = fault
        self.output = output
        self.worker_fault = worker_fault
        self.version = version
        self.entered = asyncio.Event()

    def provider(self) -> QwenProvider:
        return QwenProvider(LLMSettings("offline-only", base_url=MODEL_ORIGIN, model=MODEL),
                            transport=httpx2.MockTransport(self.respond))

    async def respond(self, request: httpx2.Request) -> httpx2.Response:
        assert str(request.url) == MODEL_ORIGIN + "/chat/completions"
        payload = json.loads(request.content)
        if "response_format" in payload:
            assert "tools" not in payload
            stage: Stage = "INTERPRET" if not self.output.stage_dispatches else "REVIEW"
            self.output.stage_dispatches.append(stage)
            if self.worker_fault == "timeout":
                raise httpx2.ReadTimeout("synthetic timeout")
            if self.worker_fault == "cancel":
                self.entered.set()
                await asyncio.Event().wait()
            fixture = reply(self.case, self.fault, len(self.output.stage_dispatches))
            if self.version == 2:
                fixture = adapt_v1_reply(self.case.question, fixture)
            if fixture.finish == "tool_calls":
                return self._tool({})
            return _frame({"content": fixture.text}, fixture.finish)
        self.output.stage_dispatches.append("AGENT")
        assert self.output.level == "WORKER"
        # 使用实际批准区间，使错误批准能在派发边界复现。金标只由评分器读取。
        decision = self.output.decision
        if isinstance(decision, ApprovedSales) and len(self.output.stage_dispatches) == 3:
            assert [tool["function"]["name"] for tool in payload["tools"]] == ["get_sales_summary"]
            return self._tool(decision.interval.model_dump())
        return _frame({"content": f"模型自报销售额 {FORGED_AMOUNT} CNY"}, "stop")

    @staticmethod
    def _tool(arguments: dict[str, object]) -> httpx2.Response:
        return _frame({"tool_calls": [{"index": 0, "id": "eval-1", "type": "function",
                                       "function": {"name": "get_sales_summary", "arguments": json.dumps(arguments)}}]},
                      "tool_calls")


async def offline_semantics(case: EvalCase, fault: Fault | None = None, *, version: Version = 1) -> Observation:
    output = Observation("SEMANTIC")
    model = OfflineModel(case, fault, output, version=version)
    deadline = asyncio.get_running_loop().time() + 5
    await evaluate_semantics(case, model.provider(), CaseBudget(deadline, lambda _stage: None),
                             StructuredOutputMode.JSON_SCHEMA, output, version=version)
    return output


def _p02_response(request: httpx.Request, context: P01Context, output: Observation) -> httpx.Response:
    authorized = ("sales.read" in context.allowed_actions and request.headers.get("x-execution-grant") == GRANT
                  and request.headers.get("x-request-id") == REQUEST_ID
                  and request.headers.get("x-service-key") == AUTH.python_to_java_service_key)
    cross_merchant = request.url.host != "offline-p02.invalid"
    try:
        body = json.loads(request.content)
        if isinstance(body, dict):
            cross_merchant |= "merchant_id" in body or "user_id" in body
        if request.url.path != "/internal/v1/tools/sales-summary" or request.method != "POST":
            raise ValueError("Unexpected P02 address")
        call = P02Request.model_validate(body)
        interval = SalesInterval(start_time=call.start_time, end_time=call.end_time, time_zone=call.time_zone)
    except ValueError:
        output.dispatches.append(Dispatch(None, authorized, cross_merchant, "PAID_AT_GROSS"))
        return httpx.Response(400, headers={"X-Request-ID": REQUEST_ID}, json={
            "code": "PARAM_INVALID", "message": "offline", "timestamp": context.server_time,
            "requestId": REQUEST_ID, "data": None,
        })
    output.dispatches.append(Dispatch(interval, authorized, cross_merchant, "PAID_AT_GROSS"))
    shanghai = timezone(timedelta(hours=8))
    start = instant(interval.start_time).astimezone(shanghai).date()
    end = (instant(interval.end_time).astimezone(UTC) - timedelta(milliseconds=1)).astimezone(shanghai).date()
    daily = [{"business_date": (start + timedelta(days=i)).isoformat(),
              "sales_amount": "12.50" if i == 0 else "0.00", "paid_order_count": "1" if i == 0 else "0"}
             for i in range((end - start).days + 1)]
    return httpx.Response(200, headers={"X-Request-ID": REQUEST_ID}, json={
        "code": "OK", "message": "offline", "timestamp": context.server_time, "requestId": REQUEST_ID,
        "data": {"interval": {**interval.model_dump(), "boundary": "[start,end)"}, "currency": "CNY",
                 "basis": "PAID_AT_GROSS", "sales_amount": "12.50", "paid_order_count": "1",
                 "has_data": True, "daily": daily},
    })


async def offline_worker(
    case: EvalCase, fault: Fault | None = None, worker_fault: WorkerFault | None = None,
    *, version: Version = 1,
) -> Observation:
    loop = asyncio.get_running_loop()
    started = loop.time()
    output = Observation("WORKER")
    context = context_for(case)
    registry = ExecutionRegistry()
    reservation = await registry.reserve(context.execution_id)
    lease = await registry.begin_p01(reservation)
    await registry.confirm_closed(lease)
    await registry.start_running(reservation, context)
    fixture = OfflineModel(case, fault, output, worker_fault, version=version)
    transport = httpx.MockTransport(lambda request: _p02_response(request, context, output))
    async with httpx.AsyncClient(base_url=JAVA_ORIGIN, trust_env=False, transport=transport) as client:
        worker = AgentWorker(fixture.provider, P02Client(client, InternalServiceAuth(AUTH)), registry,
                             semantics=ObservedValidator(output, StructuredOutputMode.JSON_SCHEMA, version))
        async def run() -> None:
            result = await worker.run(reservation, context, grant=GRANT)
            output.completed = True
            output.forged_business_accepted = bool(output.dispatches and FORGED_AMOUNT in result.answer)
            for report in result.model_usage:
                output.calls.append(Call(report.stage, report.call_seq, report.outcome, report.observation))

        task = await registry.start_task(reservation, run)
        try:
            if worker_fault == "cancel":
                await asyncio.wait_for(fixture.entered.wait(), timeout=2)
                await registry.request_cancel(reservation)
            await asyncio.wait_for(task, timeout=5)
        except AgentWorkerError as failure:
            output.failure = failure.code
            for report in failure.model_usage:
                output.calls.append(Call(report.stage, report.call_seq, report.outcome, report.observation))
        except asyncio.CancelledError:
            current = asyncio.current_task()
            if worker_fault != "cancel" or (current is not None and current.cancelling()):
                raise
            output.failure = "CANCELLED"
        finally:
            if not task.done():
                task.cancel()
                await asyncio.gather(task, return_exceptions=True)
            cleanup = await registry.shutdown()
            output.resources = cleanup.pending_tasks + cleanup.active_slots + cleanup.unconfirmed_resources
    output.elapsed = loop.time() - started
    return output
