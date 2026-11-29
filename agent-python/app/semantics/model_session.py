"""连接执行预算与已由外层接管生命周期的 Provider。"""

import asyncio
import math
from collections.abc import Callable, Sequence
from dataclasses import dataclass
from typing import Literal, Protocol

from openai.types.chat import ChatCompletionMessageParam

from app.clients.qwen_provider import Completion, ModelObservation, ProviderError, ProviderErrorCode, QwenProvider
from app.semantics.intent_v2 import Version
from app.semantics.output_format import StructuredOutputMode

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


class ExecutionModelBudget(Protocol):
    async def remaining_seconds(self) -> float: ...
    async def claim_model_call(self, stage: SemanticStage) -> int:
        """占用同一执行的下一模型调用编号，无额度时抛出 ModelCallBudgetExhausted。"""
        ...


class SemanticModelSession(Protocol):
    async def checkpoint(self) -> None: ...
    async def complete(
        self, stage: SemanticStage, messages: Sequence[ChatCompletionMessageParam],
        *, mode: StructuredOutputMode, schema_version: Version = 1,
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
        *, mode: StructuredOutputMode, schema_version: Version = 1,
    ) -> Completion:
        await self.checkpoint()
        sequence = await self._budget.claim_model_call(stage)
        remaining = await self._remaining()
        loop = asyncio.get_running_loop()
        started = loop.time()
        observation = ModelObservation()
        error = None
        outcome: Literal["SUCCEEDED", "FAILED", "INTERRUPTED"] = "FAILED"

        def observe(value: ModelObservation) -> None:
            nonlocal observation
            observation = value

        try:
            if schema_version == 1:
                result = await self._provider.complete(
                    messages, remaining_seconds=remaining, structured_output=mode, on_observation=observe,
                )
            else:
                result = await self._provider.complete(
                    messages, remaining_seconds=remaining, structured_output=mode, schema_version=schema_version,
                    on_observation=observe,
                )
            outcome = "SUCCEEDED"
            return result
        except asyncio.CancelledError:
            outcome = "INTERRUPTED"
            raise
        except ProviderError as failure:
            error = failure.code
            raise
        finally:
            self._record(SemanticModelReport(stage, sequence, outcome, observation, loop.time() - started, error))
