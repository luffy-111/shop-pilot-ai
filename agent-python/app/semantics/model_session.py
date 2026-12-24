"""连接执行预算与已由外层接管生命周期的 Provider。"""

import asyncio
import math
from collections.abc import Callable, Sequence
from dataclasses import dataclass
from typing import Literal, Protocol

from openai.types.chat import ChatCompletionMessageParam

from app.clients.qwen_provider import (
    Completion, DispatchAuditStatus, ModelObservation, ProviderError, ProviderErrorCode, QwenProvider,
)
from app.semantics.output_format import SchemaVersion, StructuredOutputMode

SemanticStage = Literal["INTERPRET", "REVIEW"]


class ModelCallBudgetExhausted(RuntimeError):
    """执行已无可分配的模型调用编号。"""


@dataclass(frozen=True, slots=True)
class SemanticModelReport:
    stage: SemanticStage
    call_seq: int
    outcome: Literal["SUCCEEDED", "FAILED", "INTERRUPTED"]
    observation: ModelObservation
    elapsed_seconds: float
    error: ProviderErrorCode | None
    # 仅在即将进入 provider.complete() 时置 True；用于区分认领后预检中止与已启动 Provider。
    provider_started: bool = False

    @property
    def transport_dispatched(self) -> bool:
        """本次逻辑语义调用是否实际进入 HTTP 传输层尝试。"""
        return self.observation.transport_dispatched

    @property
    def transport_dispatch_seq(self) -> int | None:
        """进入 HTTP 传输层尝试时的内部派发序号；预检拒绝时为 None。"""
        return self.observation.transport_dispatch_seq

    @property
    def usage_verified(self) -> bool:
        """是否已进入传输层、流正常结束且供应商用量已校验。"""
        return self.observation.usage_verified

    @property
    def billing_unknown(self) -> bool:
        """是否已进入传输层但未验证完整用量，按费用未知保守处理。"""
        return self.observation.billing_unknown

    @property
    def dispatch_status(self) -> DispatchAuditStatus:
        """本次逻辑调用的内部派发与计费审计状态。"""
        return self.observation.dispatch_status


class ExecutionModelBudget(Protocol):
    async def remaining_seconds(self) -> float: ...
    async def claim_model_call(self, stage: SemanticStage) -> int:
        """占用同一执行的下一模型调用编号，无额度时抛出 ModelCallBudgetExhausted。"""
        ...


class SemanticModelSession(Protocol):
    async def checkpoint(self) -> None: ...
    async def complete(
        self, stage: SemanticStage, messages: Sequence[ChatCompletionMessageParam],
        *, mode: StructuredOutputMode, schema_version: SchemaVersion = 1,
    ) -> Completion: ...


def check_cancellation() -> None:
    task = asyncio.current_task()
    if task is not None and task.cancelling():
        raise asyncio.CancelledError


class ProviderSemanticSession:
    def __init__(
        self, provider: QwenProvider, budget: ExecutionModelBudget,
        record: Callable[[SemanticModelReport], None],
    ) -> None:
        self._provider = provider
        self._budget = budget
        self._record = record

    async def _remaining(self) -> float:
        check_cancellation()
        remaining = await self._budget.remaining_seconds()
        check_cancellation()
        if not math.isfinite(remaining) or remaining <= 0:
            raise TimeoutError("Semantic execution budget elapsed")
        return remaining

    async def checkpoint(self) -> None:
        await self._remaining()

    async def complete(
        self, stage: SemanticStage, messages: Sequence[ChatCompletionMessageParam],
        *, mode: StructuredOutputMode, schema_version: SchemaVersion = 1,
    ) -> Completion:
        await self.checkpoint()
        sequence = await self._budget.claim_model_call(stage)
        loop = asyncio.get_running_loop()
        started = loop.time()
        provider_started = False
        observation = ModelObservation()
        error = None
        outcome: Literal["SUCCEEDED", "FAILED", "INTERRUPTED"] = "FAILED"

        def observe(value: ModelObservation) -> None:
            nonlocal observation
            observation = value

        try:
            # 认领预算后进入审计保护：若剩余时间检查超时或取消，保留保守预算并记录 NOT_DISPATCHED。
            remaining = await self._remaining()
            before_transport = getattr(self._budget, "before_transport_for", None)
            hook = before_transport(sequence) if callable(before_transport) else None
            provider_started = True
            started = loop.time()
            kwargs: dict[str, object] = {
                "remaining_seconds": remaining,
                "structured_output": mode,
                "on_observation": observe,
            }
            if hook is not None:
                kwargs["before_transport"] = hook
            if schema_version != 1:
                kwargs["schema_version"] = schema_version
            result = await self._provider.complete(messages, **kwargs)
            outcome = "SUCCEEDED"
            return result
        except asyncio.CancelledError:
            outcome = "INTERRUPTED"
            raise
        except ProviderError as failure:
            error = failure.code
            raise
        finally:
            elapsed = loop.time() - started if provider_started else 0.0
            report = SemanticModelReport(
                stage, sequence, outcome, observation, elapsed, error, provider_started=provider_started,
            )
            self._record(report)
            finish_dispatch = getattr(self._budget, "finish_dispatch", None)
            if callable(finish_dispatch):
                await finish_dispatch(sequence, observation, error_code=error.name if error is not None else None)
