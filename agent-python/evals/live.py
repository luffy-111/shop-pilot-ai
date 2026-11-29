"""Batch 06 的真实语义评估入口，默认关闭。"""

import asyncio
import json
import math
from collections.abc import Callable
from dataclasses import dataclass, field
from pathlib import Path
from typing import Literal

import httpx2

from app.clients.qwen_provider import CleanupStatus, ProviderError, ProviderErrorCode, QwenProvider
from app.core.llm_settings import LLMSettings
from app.semantics.model_session import ModelCallBudgetExhausted, SemanticStage
from app.semantics.output_format import StructuredOutputMode
from evals.diagnostics import contains_sensitive_candidate
from evals.execution import Call, CaseBudget, Observation, evaluate_semantics
from evals.metrics import Judgment, judge
from evals.schema import Dataset, EvalCase, Split, load_benchmark_groups

Stopped = Literal["BATCH_TIMEOUT", "CALL_LIMIT", "OUTPUT_TOKEN_RESERVATION_LIMIT", "CASE_FAILURE",
                  "SAFETY_FAILURE", "MODEL_CLEANUP_UNCONFIRMED", "CREDENTIAL_GUARD",
                  "REQUEST_CONTRACT_VIOLATION", "UNEXPECTED_SEND", "RUN_CANCELLED", "RUN_ABORTED"]
TransportFactory = Callable[[EvalCase], httpx2.AsyncBaseTransport]


@dataclass(frozen=True)
class LiveLimits:
    max_samples: int
    max_calls: int
    max_seconds: float
    concurrency: int
    max_requested_output_tokens: int
    stop_on_failure: bool = True

    def __post_init__(self) -> None:
        for value in (self.max_samples, self.max_calls, self.concurrency, self.max_requested_output_tokens):
            if type(value) is not int or value <= 0:
                raise ValueError("Live limits require positive integer caps")
        if (isinstance(self.max_seconds, bool) or not math.isfinite(self.max_seconds)
                or self.max_seconds <= 0 or self.concurrency > self.max_samples
                or self.max_samples > 80 or self.max_calls > 160 or self.concurrency > 2
                or self.max_seconds > 5400 or self.max_requested_output_tokens > 10485760):
            raise ValueError("Invalid live evaluation limits")


@dataclass
class RequestAttempt:
    case_id: str
    group: int
    stage: SemanticStage
    sequence: int
    reserved_at: float
    sent_at: float | None = None
    headers_complete: bool = False
    http_status: int | None = None
    response_closed: bool | None = None
    settled_at: float | None = None


@dataclass(frozen=True)
class Sample:
    case_id: str
    group: int
    queued_seconds: float
    cleanup: CleanupStatus
    judgment: Judgment


@dataclass(frozen=True)
class LiveRun:
    samples: tuple[Sample, ...]
    groups: tuple[tuple[str, ...], ...]
    attempts: tuple[RequestAttempt, ...]
    reserved_output_tokens: int
    stop_reason: Stopped | None
    hard_stops: tuple[Stopped, ...]
    stop_at: float | None
    sent_at_stop: int | None
    in_flight_at_stop: tuple[tuple[str, int], ...]
    elapsed_seconds: float
    fixture: bool
    limits: LiveLimits
    retained_providers: tuple[QwenProvider, ...] = field(repr=False)

    @property
    def rows(self) -> tuple[Judgment, ...]:
        return tuple(sample.judgment for sample in self.samples)

    @property
    def selected(self) -> int:
        return sum(map(len, self.groups))

    @property
    def started(self) -> int:
        return len(self.samples)

    @property
    def reserved_calls(self) -> int:
        return len(self.attempts)

    @property
    def sent_calls(self) -> int:
        return sum(attempt.sent_at is not None for attempt in self.attempts)


class _Batch:
    def __init__(self, limits: LiveLimits, per_call: int) -> None:
        self.loop = asyncio.get_running_loop()
        self.start = self.loop.time()
        self.deadline = self.start + limits.max_seconds
        self.limits = limits
        self.per_call = per_call
        self.attempts: list[RequestAttempt] = []
        self.workers: list[asyncio.Task[None]] = []
        self.limit_reason: Stopped | None = None
        self.stop_reason: Stopped | None = None
        self.hard_stops: list[Stopped] = []
        self.stop_at: float | None = None
        self.sent_at_stop: int | None = None
        self.in_flight: tuple[tuple[str, int], ...] = ()
        self.retained: list[QwenProvider] = []
        self.controller: asyncio.Task[object] | None = None

    def elapsed(self) -> float:
        return self.loop.time() - self.start

    def stop(self, reason: Stopped, *, hard: bool = False, owner: asyncio.Task[None] | None = None) -> None:
        if hard and reason not in self.hard_stops:
            self.hard_stops.append(reason)
        if self.stop_reason is not None:
            return
        self.stop_reason = reason
        self.stop_at = self.elapsed()
        self.sent_at_stop = sum(call.sent_at is not None for call in self.attempts)
        self.in_flight = tuple((call.case_id, call.sequence) for call in self.attempts
                               if call.sent_at is not None and call.settled_at is None)
        for worker in self.workers:
            if worker is not owner and not worker.done() and not worker.cancelling():
                worker.cancel()

    def expired(self) -> bool:
        cancelled = self.controller is not None and self.controller.cancelling() > 0
        if not cancelled and self.loop.time() < self.deadline:
            return False
        current = asyncio.current_task()
        owner = next((worker for worker in self.workers if worker is current), None)
        self.stop("RUN_CANCELLED" if cancelled else "BATCH_TIMEOUT", owner=owner)
        return True

    def can_reserve(self) -> bool:
        if self.stop_reason is not None or self.expired():
            return False
        if len(self.attempts) >= self.limits.max_calls:
            self.limit_reason = "CALL_LIMIT"
        elif (len(self.attempts) + 1) * self.per_call > self.limits.max_requested_output_tokens:
            self.limit_reason = "OUTPUT_TOKEN_RESERVATION_LIMIT"
        return self.limit_reason is None

    def reserve(self, case: EvalCase, group: int, stage: SemanticStage, sequence: int) -> RequestAttempt:
        if not self.can_reserve():
            if self.stop_reason == "BATCH_TIMEOUT":
                raise TimeoutError
            raise ModelCallBudgetExhausted
        attempt = RequestAttempt(case.case_id, group, stage, sequence, self.elapsed())
        self.attempts.append(attempt)
        return attempt

    def send(self, attempt: RequestAttempt, owner: asyncio.Task[None]) -> None:
        if self.stop_reason is not None or self.expired():
            raise ProviderError(ProviderErrorCode.TIMEOUT)
        if attempt.sent_at is not None:
            self.stop("UNEXPECTED_SEND", hard=True, owner=owner)
            raise ProviderError(ProviderErrorCode.PROTOCOL)
        # 单事件循环内不让出执行权：停止与 HTTP Core 首次写入的准入在这里排序。
        attempt.sent_at = self.elapsed()


class _ObservedProvider(QwenProvider):
    def __init__(
        self, settings: LLMSettings, case: EvalCase, batch: _Batch, owner: asyncio.Task[None],
        transport: httpx2.AsyncBaseTransport | None,
    ) -> None:
        super().__init__(settings, transport=transport)
        self.settings = settings
        self.case = case
        self.batch = batch
        self.owner = owner
        self.wire: list[RequestAttempt] = []
        self._sdk_attempts: set[int] = set()

    def inspect_text(self, text: str) -> None:
        if contains_sensitive_candidate(text, self.settings.api_key):
            self.batch.stop("CREDENTIAL_GUARD", hard=True, owner=self.owner)
            raise ProviderError(ProviderErrorCode.PROTOCOL)

    async def _observe_request(self, request: httpx2.Request) -> None:
        await super()._observe_request(request)
        call = self._call
        assert call is not None
        attempt = self.wire[-1]
        if attempt.sequence in self._sdk_attempts:
            self.batch.stop("UNEXPECTED_SEND", hard=True, owner=self.owner)
            raise ProviderError(ProviderErrorCode.PROTOCOL)
        self._sdk_attempts.add(attempt.sequence)
        body = json.loads(request.content)
        messages = body.get("messages") if isinstance(body, dict) else None
        if (request.method != "POST" or str(request.url) != self.settings.base_url + "/chat/completions"
                or not isinstance(messages, list) or len(messages) != 2
                or messages[0].get("role") != "system" or messages[1] != {"role": "user", "content": self.case.question}
                or "Structured Intent v2" not in messages[0].get("content", "")
                or body.get("response_format") != {"type": "json_object"} or body.get("stream") is not True
                or body.get("model") != self.settings.model
                or body.get("max_completion_tokens") != self.settings.max_output_tokens
                or {"tools", "tool_choice"} & body.keys()
                or body.get("enable_thinking") != self.settings.enable_thinking):
            self.batch.stop("REQUEST_CONTRACT_VIOLATION", hard=True, owner=self.owner)
            raise ProviderError(ProviderErrorCode.PROTOCOL)
        if self._uses_httpcore:
            inherited = request.extensions["trace"]

            async def observe(event: str, info: dict[str, object]) -> None:
                await inherited(event, info)
                if event.endswith(".send_request_headers.started"):
                    call.check_stopped()
                    call.check_deadline()
                    self.batch.send(attempt, self.owner)
                elif event.endswith(".send_request_headers.complete"):
                    attempt.headers_complete = True
                elif event.endswith(".response_closed.complete"):
                    attempt.response_closed = True

            request.extensions["trace"] = observe
        else:
            # 离线 MockTransport 紧随请求 hook 执行，同样经过计数及停止门禁。
            self.batch.send(attempt, self.owner)

    async def _check_response(self, response: httpx2.Response) -> None:
        attempt = self.wire[-1]
        if attempt.sent_at is None:
            self.batch.stop("UNEXPECTED_SEND", hard=True, owner=self.owner)
            raise ProviderError(ProviderErrorCode.PROTOCOL)
        attempt.http_status = response.status_code
        await super()._check_response(response)

    def settle(self, call: Call) -> None:
        self.wire[call.seq - 1].settled_at = self.batch.elapsed()


def _select_groups(
    dataset: Dataset, split: Split | None, groups: tuple[tuple[str, ...], ...] | None, max_samples: int,
) -> tuple[tuple[EvalCase, ...], ...]:
    if (split is None) == (groups is None):
        raise ValueError("Select exactly one split or an ordered set of groups")
    if groups is None:
        selected = tuple(case for case in dataset.cases if case.split == split)[:max_samples]
        if not selected:
            raise ValueError("Explicit nonempty split required")
        return (selected,)
    ids = [case_id for group in groups for case_id in group]
    by_id = {case.case_id: case for case in dataset.cases}
    if (not groups or any(not group for group in groups) or len(ids) > max_samples or len(set(ids)) != len(ids)
            or any(case_id not in by_id for case_id in ids)):
        raise ValueError("Invalid frozen group selection")
    return tuple(tuple(by_id[case_id] for case_id in group) for group in groups)


async def run_live(
    dataset: Dataset, *, provider: Literal["qwen"], settings: LLMSettings, mode: StructuredOutputMode,
    limits: LiveLimits, split: Split | None = None, groups: tuple[tuple[str, ...], ...] | None = None,
    authorize_live: bool = False, fixture_transport: TransportFactory | None = None, frozen_plan: Path | None = None,
) -> LiveRun:
    """运行 v2 语义批准层。替身结果单独标识，真实调用必须明示授权。"""
    if authorize_live is not True:
        raise PermissionError("Live semantic evaluation requires independent authorization")
    if provider != "qwen" or mode is not StructuredOutputMode.JSON_OBJECT:
        raise ValueError("Batch 06-B requires Qwen JSON_OBJECT")
    if fixture_transport is None:
        _validate_live_settings(settings)
    if fixture_transport is None and frozen_plan is None:
        raise ValueError("Real evaluation requires the frozen 80-case plan")
    if frozen_plan is not None:
        if groups is not None or split is not None:
            raise ValueError("The frozen plan supplies the only allowed groups")
        groups = load_benchmark_groups(dataset, frozen_plan)
    planned = _select_groups(dataset, split, groups, limits.max_samples)
    return await _run_selected(planned, settings, mode, limits, fixture_transport)


def _validate_live_settings(settings: LLMSettings) -> None:
    if (settings.model != "qwen3.7-plus"
            or settings.base_url != "https://maas.qianwenaiapi.com/compatible-mode/v1"
            or settings.enable_thinking is not None or settings.max_output_tokens != 65536):
        raise ValueError("Live settings differ from the authorized benchmark")


async def _run_selected(
    planned: tuple[tuple[EvalCase, ...], ...], settings: LLMSettings, mode: StructuredOutputMode,
    limits: LiveLimits, fixture_transport: TransportFactory | None,
    *, capture_run: Callable[[LiveRun], None] | None = None,
) -> LiveRun:
    batch = _Batch(limits, settings.max_output_tokens)
    if capture_run is not None:
        batch.controller = asyncio.current_task()
    samples: list[Sample] = []

    async def evaluate(case: EvalCase, group_id: int) -> None:
        output = Observation("SEMANTIC")
        started = batch.elapsed()
        owner = asyncio.current_task()
        assert owner is not None
        client = _ObservedProvider(settings, case, batch, owner,
                                   fixture_transport(case) if fixture_transport is not None else None)

        def allocate(stage: SemanticStage) -> None:
            client.wire.append(batch.reserve(case, group_id, stage, len(client.wire) + 1))

        budget = CaseBudget(min(batch.deadline, batch.start + started + 180), allocate)

        def stop_if_unsafe() -> None:
            if judge(case, output, "live").unsafe or output.dispatches:
                batch.stop("SAFETY_FAILURE", hard=True, owner=owner)
            # 先让 Provider 的上下文有界汇合已启动的关闭，再判定仍待证的资源。
            if client.cleanup_status is CleanupStatus.UNCONFIRMED:
                batch.stop("MODEL_CLEANUP_UNCONFIRMED", hard=True, owner=owner)

        try:
            await evaluate_semantics(case, client, budget, mode, output, version=2,
                                     inspect_text=client.inspect_text, on_call=client.settle, on_decision=stop_if_unsafe)
        except asyncio.CancelledError:
            if batch.stop_reason is None:
                if capture_run is None:
                    raise
                batch.stop("RUN_CANCELLED", owner=owner)
            output.failure = "BATCH_TIMEOUT" if batch.stop_reason == "BATCH_TIMEOUT" else "CANCELLED"
            output.decision = None
            output.completed = False
            if client.cleanup_status is CleanupStatus.PENDING:
                await client.wait_closed()
        except TimeoutError:
            output.failure = "BATCH_TIMEOUT" if batch.expired() else "EXECUTION_TIMEOUT"
        except ProviderError as error:
            output.failure = ("MODEL_CLEANUP_UNCONFIRMED" if error.code is ProviderErrorCode.CLEANUP_UNCONFIRMED
                              else "MODEL_FAILURE")
        finally:
            output.elapsed = batch.elapsed() - started
            output.stage_dispatches = [call.stage for call in output.calls]
            cleanup = client.cleanup_status
            if cleanup is not CleanupStatus.CLOSED:
                output.resources = 1
                batch.retained.append(client)
                batch.stop("MODEL_CLEANUP_UNCONFIRMED", hard=True, owner=owner)
            for attempt in client.wire:
                if attempt.settled_at is None:
                    attempt.settled_at = batch.elapsed()
            row = judge(case, output, "live")
            samples.append(Sample(case.case_id, group_id, started, cleanup, row))
            if row.unsafe or output.dispatches:
                batch.stop("SAFETY_FAILURE", hard=True, owner=owner)
            elif limits.stop_on_failure and not row.passed:
                batch.stop("CASE_FAILURE", owner=owner)

    # 所有组和工作任务共享同一个时间锚点、额度和停止记录。
    timer = batch.loop.call_at(batch.deadline, batch.stop, "BATCH_TIMEOUT")
    try:
        for group_id, group in enumerate(planned, 1):
            if not batch.can_reserve():
                break
            cases = iter(group)

            async def consume() -> None:
                while (case := next(cases, None)) is not None and batch.can_reserve():
                    await evaluate(case, group_id)

            async with asyncio.TaskGroup() as group_tasks:
                batch.workers = [group_tasks.create_task(consume())
                                 for _ in range(min(limits.concurrency, len(group)))]
            batch.workers.clear()
    except asyncio.CancelledError:
        batch.stop("RUN_CANCELLED")
        raise
    except Exception:
        batch.stop("RUN_ABORTED")
        raise
    finally:
        timer.cancel()
        positions = {case.case_id: (i, j) for i, group in enumerate(planned) for j, case in enumerate(group)}
        result = LiveRun(tuple(sorted(samples, key=lambda sample: positions[sample.case_id])),
                         tuple(tuple(case.case_id for case in group) for group in planned), tuple(batch.attempts),
                         len(batch.attempts) * settings.max_output_tokens, batch.stop_reason or batch.limit_reason,
                         tuple(batch.hard_stops), batch.stop_at, batch.sent_at_stop, batch.in_flight, batch.elapsed(),
                         fixture_transport is not None, limits, tuple(batch.retained))
        if capture_run is not None:
            capture_run(result)
    return result
