"""内部 SSE 编码；不发送网络数据，不确认 done 交接或 Java 提交。"""

import hmac
import json
from collections.abc import Iterator
from typing import Annotated, Any, Literal

from pydantic import AfterValidator, ConfigDict, Field, model_validator

from app.clients.p02_client import P02Request
from app.semantics.trusted_context import ConfirmedContext, CurrentTurnBinding, Digest, SalesEvidence
from app.transport.event_buffer import FRAME_BYTES_LIMIT
from app.schemas import PositiveId, RequestId, StrictModel, UtcTime
from app.workers.tool_registry import DEFAULT_TOOL_REGISTRY


DELTA_BYTES_LIMIT = 4 * 1024
MOCK_DELTA_BYTES_LIMIT = 64 * 1024

ErrorCode = Literal[
    "PARAM_INVALID", "CAPABILITY_UNSUPPORTED", "MISSING_BUSINESS_PARAM", "AUTH_REQUIRED", "LOGIN_FAILED",
    "SERVICE_AUTH_FAILED", "ACCOUNT_DISABLED",
    "MERCHANT_SCOPE_REQUIRED", "EXECUTION_GRANT_INVALID", "EXECUTION_SCOPE_DENIED", "RESOURCE_NOT_FOUND",
    "FILE_NOT_FOUND", "METHOD_NOT_ALLOWED", "NOT_ACCEPTABLE", "EXECUTION_ALREADY_EXISTS",
    "REQUEST_CONTENT_CONFLICT", "CONVERSATION_BUSY", "EXECUTION_ALREADY_RUNNING", "INDEX_ALREADY_RUNNING",
    "DOCUMENT_STATE_CONFLICT", "INDEX_ATTEMPT_CONFLICT", "INDEX_ATTEMPT_EXHAUSTED",
    "INDEX_PREVIOUS_ATTEMPT_UNCERTAIN", "DOCUMENT_FILE_MISSING", "STATISTICS_POLICY_UNCONFIRMED",
    "FILE_TOO_LARGE", "REQUEST_MEDIA_TYPE_UNSUPPORTED", "FILE_TYPE_UNSUPPORTED", "DOCUMENT_NO_TEXT",
    "DOCUMENT_INVALID", "RATE_LIMITED", "INTERNAL_ERROR", "PERSISTENCE_FAILED", "AGENT_EXECUTION_FAILED",
    "MODEL_CALL_FAILED", "TOOL_CALL_FAILED", "UPSTREAM_PROTOCOL_ERROR", "EMBEDDING_FAILED", "INDEX_FAILED",
    "AGENT_UNAVAILABLE", "MODEL_UNAVAILABLE", "MILVUS_UNAVAILABLE", "AUTH_STATE_UNAVAILABLE",
    "INDEX_CONFIG_UNAVAILABLE", "DATA_SERVICE_UNAVAILABLE", "AGENT_TIMEOUT", "MODEL_TIMEOUT", "TOOL_TIMEOUT",
    "INDEX_TIMEOUT",
]


class SSEProtocolError(ValueError):
    pass


def _valid_utf8(value: str) -> str:
    try:
        value.encode("utf-8")
    except UnicodeEncodeError:
        raise ValueError("Text must contain valid Unicode scalar values") from None
    return value


def _delta_size(value: str) -> str:
    _valid_utf8(value)
    if len(value.encode("utf-8")) > DELTA_BYTES_LIMIT:
        raise ValueError("Delta text exceeds 4 KiB UTF-8")
    return value


Message = Annotated[str, Field(min_length=1, max_length=FRAME_BYTES_LIMIT), AfterValidator(_valid_utf8)]
DeltaText = Annotated[str, Field(min_length=1, max_length=DELTA_BYTES_LIMIT), AfterValidator(_delta_size)]
ErrorMessage = Annotated[str, Field(min_length=1, max_length=500), AfterValidator(_valid_utf8)]


class SSEModel(StrictModel):
    model_config = ConfigDict(revalidate_instances="always")


class StreamIdentity(SSEModel):
    requestId: RequestId
    execution_id: PositiveId
    conversation_id: PositiveId


class EventBase(StreamIdentity):
    seq: Annotated[int, Field(ge=1)]
    timestamp: UtcTime


class StatusEvent(EventBase):
    # 当前阶段没有工具或检索；accepted、persisting 由 Java 生成。
    stage: Literal["planning", "generating"]
    message: Message = Field(repr=False)


class DeltaEvent(EventBase):
    text: DeltaText = Field(repr=False)


class SourcesEvent(EventBase):
    # Mock 没有可信经营工具或知识检索来源，不能接收自报引用。
    items: tuple[()]


class MockDoneResult(SSEModel):
    model_provider: None
    model_name: None
    prompt_tokens: None
    completion_tokens: None
    model_usage: tuple[()]
    tool_calls: tuple[()]
    resolved_context: None
    error_code: ErrorCode | None
    error_message: ErrorMessage | None = Field(repr=False)


class ErrorEvent(EventBase):
    code: ErrorCode
    message: Message = Field(repr=False)
    # 显式由故障分类调用方决定，仅代表人工重试能力，不自动选值或重放。
    retryable: bool


class DoneEvent(EventBase):
    status: Literal["SUCCEEDED", "PARTIAL", "FAILED", "INTERRUPTED"]
    execution_result: MockDoneResult = Field(repr=False)

    @model_validator(mode="after")
    def validate_result(self) -> "DoneEvent":
        result = self.execution_result
        if self.status == "SUCCEEDED":
            if result.error_code is not None or result.error_message is not None:
                raise ValueError("Successful computation cannot contain an execution error")
        elif result.error_code is None or result.error_message is None:
            raise ValueError("Non-successful computation requires an explicit error code and message")
        return self


_TOKEN_MAX = (1 << 63) - 1
TokenCount = Annotated[str, Field(pattern=r"^(0|[1-9][0-9]{0,18})$")]


class ModelUsage(SSEModel):
    model_call_id: RequestId
    call_seq: Annotated[int, Field(ge=1, le=6)]
    provider: Literal["qwen", "deepseek"]
    model: Annotated[str, Field(min_length=1, max_length=128), AfterValidator(_valid_utf8)] | None
    finish_reason: Literal["stop", "tool_calls", "length", "content_filter"] | None
    prompt_tokens: TokenCount | None
    completion_tokens: TokenCount | None
    outcome: Literal["SUCCEEDED", "FAILED", "INTERRUPTED"]
    proposed_tool_count: Annotated[int, Field(ge=0, le=64)] | None

    @model_validator(mode="after")
    def validate_outcome(self):
        if self.model is not None and (not self.model.isprintable() or not self.model.strip()):
            raise ValueError("Invalid actual model")
        if self.outcome == "SUCCEEDED" and (
            self.model is None
            or not (
                (self.finish_reason == "stop" and self.proposed_tool_count == 0)
                or (self.finish_reason == "tool_calls" and self.proposed_tool_count)
            )
        ):
            raise ValueError("Invalid completed model call")
        return self


class SalesArguments(SSEModel):
    start_time: UtcTime
    end_time: UtcTime
    time_zone: Literal["Asia/Shanghai"]


class ToolReferenceEvent(SSEModel):
    tool_call_id: Annotated[str, Field(min_length=1, max_length=64), AfterValidator(_valid_utf8)]
    tool_seq: Annotated[int, Field(ge=1, le=5)]
    tool_name: Literal[
        "get_sales_summary", "list_products", "get_product_detail", "list_orders", "get_order_detail"
    ]
    arguments: SalesArguments | dict[str, Any]
    model_call_id: RequestId

    @model_validator(mode="after")
    def validate_p02(self):
        if self.tool_name == "get_sales_summary":
            if not isinstance(self.arguments, SalesArguments):
                raise ValueError("Sales summary tool requires SalesArguments")
            P02Request(tool_call_id=self.tool_call_id, **self.arguments.model_dump())
            return self
        if type(self.arguments) is not dict:
            raise ValueError("Business catalog tool requires object arguments")
        canonical = DEFAULT_TOOL_REGISTRY.validate_arguments(self.tool_name, self.arguments)
        if canonical != self.arguments:
            raise ValueError("Business catalog tool arguments must be canonical")
        return self


class KnowledgeQuoteEvent(SSEModel):
    document_id: PositiveId
    chunk_id: Annotated[str, Field(pattern=r"^[0-9a-f]{8}-[0-9a-f]{4}-5[0-9a-f]{3}-[89ab][0-9a-f]{3}-[0-9a-f]{12}$")]
    index_attempt: Annotated[int, Field(ge=1, le=4294967295)]
    index_config_id: Annotated[str, Field(pattern=r"^[A-Za-z0-9][A-Za-z0-9._-]{0,63}$")]
    page: Annotated[int, Field(ge=1, le=100)] | None
    heading: Annotated[str, Field(max_length=160), AfterValidator(_valid_utf8)] | None
    excerpt: Annotated[str, Field(min_length=1, max_length=512), AfterValidator(_valid_utf8)] = Field(repr=False)

    @model_validator(mode="after")
    def check_excerpt(self) -> "KnowledgeQuoteEvent":
        if not self.excerpt.strip() or len(self.excerpt.encode("utf-8")) > 512:
            raise ValueError("Invalid source excerpt")
        return self


class KnowledgeReport(SSEModel):
    tool_call_id: Annotated[str, Field(pattern=r"^[A-Za-z0-9_-]{1,64}$")] | None
    query: Annotated[str, Field(min_length=1, max_length=800), AfterValidator(_valid_utf8)] | None = Field(repr=False)
    quotes: Annotated[tuple[KnowledgeQuoteEvent, ...], Field(max_length=3)] = Field(repr=False)
    proof: Annotated[str, Field(pattern=r"^[0-9a-f]{64}$")] | None = Field(default=None, repr=False)
    proof_version: Literal[2] | None = Field(default=None, exclude_if=lambda value: value is None)

    def sign(self, key: str, request_id: str, execution_id: str, conversation_id: str, *,
             merchant_id: str | None = None, user_id: str | None = None) -> str:
        fields: list[str | None] = ["shoppilot.knowledge-finish.v1", request_id, execution_id, conversation_id]
        if self.proof_version == 2:
            if merchant_id is None or user_id is None:
                raise ValueError("Missing automatic knowledge identity")
            fields[0] = "shoppilot.knowledge-finish.v2"
            fields.extend((merchant_id, user_id, "knowledge.candidates.validate", "KNOWLEDGE_QA"))
        fields.extend((self.tool_call_id, self.query, str(len(self.quotes))))
        for quote in self.quotes:
            fields.extend((quote.document_id, quote.chunk_id, str(quote.index_attempt), quote.index_config_id,
                           str(quote.page) if quote.page is not None else None, quote.heading, quote.excerpt))
        mac = hmac.new(key.encode(), digestmod="sha256")
        for field in fields:
            data = None if field is None else field.encode()
            mac.update((-1 if data is None else len(data)).to_bytes(4, "big", signed=True))
            if data is not None:
                mac.update(data)
        return mac.hexdigest()


def model_totals(calls):
    prompt = completion = 0
    known = bool(calls)
    for call in calls:
        known &= call.prompt_tokens is not None and call.completion_tokens is not None
        prompt += int(call.prompt_tokens or "0")
        completion += int(call.completion_tokens or "0")
        if max(prompt, completion) > _TOKEN_MAX:
            raise ValueError("Token count overflow")
    return (str(prompt), str(completion)) if known else (None, None)


class RealDoneResult(SSEModel):
    model_provider: Literal["qwen", "deepseek"] | None
    model_name: str | None
    prompt_tokens: TokenCount | None
    completion_tokens: TokenCount | None
    model_usage: Annotated[tuple[ModelUsage, ...], Field(max_length=6)]
    tool_calls: Annotated[tuple[ToolReferenceEvent, ...], Field(max_length=5)]
    resolved_context: None
    error_code: ErrorCode | None
    error_message: ErrorMessage | None = Field(repr=False)
    knowledge: KnowledgeReport | None = Field(default=None, exclude_if=lambda value: value is None, repr=False)
    fast_path: Literal["GREETING", "CAPABILITY", "THANKS"] | None = Field(
        default=None, exclude_if=lambda value: value is None,
    )

    @model_validator(mode="after")
    def validate_reports(self):
        calls = {}
        actual = None
        for seq, usage in enumerate(self.model_usage, 1):
            if usage.call_seq != seq or usage.model_call_id in calls:
                raise ValueError("Invalid model call sequence")
            calls[usage.model_call_id] = usage
            if usage.model is not None:
                actual = usage
        if (self.model_provider, self.model_name) != ((actual.provider, actual.model) if actual else (None, None)):
            raise ValueError("Invalid reported actual model")
        if (self.prompt_tokens, self.completion_tokens) != model_totals(self.model_usage):
            raise ValueError("Invalid reported usage totals")
        seen = set()
        mentions = {}
        last_model_seq = 0
        for seq, ref in enumerate(self.tool_calls, 1):
            model = calls.get(ref.model_call_id)
            if (ref.tool_seq != seq or ref.tool_call_id in seen or model is None
                    or model.finish_reason != "tool_calls" or model.outcome != "SUCCEEDED"
                    or model.call_seq < last_model_seq):
                raise ValueError("Invalid tool reference")
            seen.add(ref.tool_call_id)
            last_model_seq = model.call_seq
            mentions[ref.model_call_id] = mentions.get(ref.model_call_id, 0) + 1
            if mentions[ref.model_call_id] > model.proposed_tool_count:
                raise ValueError("Too many references for the reported model call")
        return self


class RealDoneEvent(DoneEvent):
    status: Literal["SUCCEEDED", "FAILED", "INTERRUPTED"]
    execution_result: RealDoneResult = Field(repr=False)

    @model_validator(mode="after")
    def validate_success(self):
        result = self.execution_result
        if result.fast_path is not None:
            if (self.status != "SUCCEEDED" or result.knowledge is not None
                    or result.tool_calls or result.model_usage
                    or result.model_provider is not None or result.model_name is not None):
                raise ValueError("Fast-path execution requires zero model calls, zero tools, and SUCCEEDED status")
            return self
        if result.knowledge is not None:
            _knowledge_history(result, self.status)
            return self
        if self.status != "SUCCEEDED":
            return self
        if not result.model_usage or result.model_usage[-1].finish_reason != "stop":
            raise ValueError("Successful execution requires a final model answer")
        for seq, call in enumerate(result.model_usage, 1):
            expected_reason = "stop" if seq == len(result.model_usage) else "tool_calls"
            if (call.outcome != "SUCCEEDED" or call.finish_reason != expected_reason
                    or call.proposed_tool_count != sum(ref.model_call_id == call.model_call_id for ref in result.tool_calls)):
                raise ValueError("Incomplete successful model and tool history")
        return self


class SemanticModelUsage(ModelUsage):
    stage: Literal["INTERPRET", "REVIEW", "AGENT"]


class SemanticDoneResult(RealDoneResult):
    model_usage: Annotated[tuple[SemanticModelUsage, ...], Field(max_length=6)]


class SemanticDoneEvent(RealDoneEvent):
    execution_result: SemanticDoneResult = Field(repr=False)

    @model_validator(mode="after")
    def validate_success(self) -> "SemanticDoneEvent":
        if self.execution_result.fast_path is not None:
            if (self.status != "SUCCEEDED" or self.execution_result.knowledge is not None
                    or self.execution_result.tool_calls or self.execution_result.model_usage
                    or self.execution_result.model_provider is not None or self.execution_result.model_name is not None):
                raise ValueError("Fast-path semantic execution requires zero model calls, zero tools, and SUCCEEDED status")
            return self
        if self.execution_result.knowledge is not None:
            automatic = self.execution_result.knowledge.proof_version == 2
            if automatic and not isinstance(self, UnifiedDoneEvent):
                raise ValueError("Automatic knowledge requires unified SSE")
            calls = self.execution_result.model_usage
            semantic = calls[:2] if automatic else ()
            if automatic and (len(semantic) != 2 or any(
                (call.stage, call.finish_reason, call.outcome, call.proposed_tool_count)
                != (stage, "stop", "SUCCEEDED", 0)
                for call, stage in zip(semantic, ("INTERPRET", "REVIEW"), strict=True)
            )):
                raise ValueError("Knowledge route lacks semantic approval history")
            _knowledge_history(self.execution_result, self.status, skip=len(semantic))
            if any(call.stage != "AGENT" for call in calls[len(semantic):]):
                raise ValueError("Invalid knowledge stage")
            return self
        calls = self.execution_result.model_usage
        refs = self.execution_result.tool_calls
        if self.status == "SUCCEEDED" and len(calls) < 3:
            raise ValueError("Semantic success requires an Agent answer")
        for index, call in enumerate(calls):
            expected_stage = "INTERPRET" if index == 0 else "REVIEW" if index == 1 else "AGENT"
            if call.stage != expected_stage:
                raise ValueError("Invalid semantic model stage")
            count = sum(ref.model_call_id == call.model_call_id for ref in refs)
            if index < 2 and (count or call.proposed_tool_count not in (None, 0)):
                raise ValueError("Semantic stages cannot propose business tools")
            continued = index + 1 < len(calls)
            if continued or self.status == "SUCCEEDED":
                expected_reason = "tool_calls" if index >= 2 and continued else "stop"
                if call.outcome != "SUCCEEDED" or call.finish_reason != expected_reason:
                    raise ValueError("Invalid semantic model history")
            elif index < 2 and call.outcome == "SUCCEEDED" and call.finish_reason != "stop":
                raise ValueError("Invalid successful semantic stage")
            if self.status == "SUCCEEDED" and call.proposed_tool_count != count:
                raise ValueError("Incomplete successful tool history")
        return self


class UnifiedDoneEvent(SemanticDoneEvent):
    pass




class ContextDecision(SSEModel):
    binding: CurrentTurnBinding
    projection_digest: Digest
    relation_proposal: Literal["CONTINUE", "INDEPENDENT"]
    source_ref: None
    missing_slots: Annotated[list[Literal["TIME_RANGE"]], Field(min_length=1, max_length=1)]
    confirmed_context: ConfirmedContext
    reason: Literal["MISSING_TIME", "INVALID_ANSWER"]


class ContextDoneEvent(SemanticDoneEvent):
    status: Literal["SUCCEEDED", "FAILED", "INTERRUPTED", "CLARIFY_REQUIRED"]
    context_decision: ContextDecision | SalesEvidence | None = Field(repr=False)

    @model_validator(mode="after")
    def validate_result(self):
        if self.status != "CLARIFY_REQUIRED":
            if self.context_decision is not None and not (
                    self.status == "SUCCEEDED" and isinstance(self.context_decision, SalesEvidence)):
                raise ValueError("Unexpected context evidence")
            return super().validate_result()
        result = self.execution_result
        if not isinstance(self.context_decision, ContextDecision) or result.error_code is not None or result.error_message is not None:
            raise ValueError("Invalid clarification decision")
        return self

    @model_validator(mode="after")
    def validate_success(self):
        result = self.execution_result
        if result.knowledge is not None or len(result.tool_calls) > 1:
            raise ValueError("Unsupported context tool history")
        if isinstance(self.context_decision, SalesEvidence):
            if len(result.tool_calls) != 1:
                raise ValueError("Sales evidence requires one dispatched tool")
            request = result.tool_calls[0].arguments
            if (request.start_time, request.end_time, request.time_zone) != (
                    self.context_decision.start_time, self.context_decision.end_time, self.context_decision.time_zone):
                raise ValueError("Sales evidence contradicts tool interval")
        if self.status != "CLARIFY_REQUIRED":
            return super().validate_success()
        if result.tool_calls or len(result.model_usage) != 2 or any(
            (call.stage, call.finish_reason, call.outcome, call.proposed_tool_count) != (stage, "stop", "SUCCEEDED", 0)
            for call, stage in zip(result.model_usage, ("INTERPRET", "REVIEW"), strict=True)
        ):
            raise ValueError("Clarification requires two independent stages and zero tools")
        return self


def _knowledge_history(result: RealDoneResult, status: str, *, skip: int = 0) -> None:
    proof, calls = result.knowledge, result.model_usage[skip:]
    assert proof is not None
    if proof.proof_version == 2 and skip != 2:
        raise ValueError("Invalid automatic knowledge history")
    success = status == "SUCCEEDED"
    if result.tool_calls or len(calls) > 2:
        raise ValueError("Knowledge history cannot include business tools")
    if success:
        if (not calls or proof.tool_call_id is None or proof.query is None or proof.proof is None
                or (proof.quotes and len(calls) != 2)):
            raise ValueError("Knowledge success requires a completed search and cited answer evidence")
        if len({quote.chunk_id for quote in proof.quotes}) != len(proof.quotes):
            raise ValueError("Duplicate citations")
    elif proof.tool_call_id is not None or proof.query is not None or proof.quotes or proof.proof is not None:
        raise ValueError("Failed knowledge execution cannot report evidence")
    if success or len(calls) == 2:
        first = calls[0]
        if (first.finish_reason, first.proposed_tool_count, first.outcome) != ("tool_calls", 1, "SUCCEEDED"):
            raise ValueError("Missing knowledge tool proposal")
    if success and len(calls) == 2:
        final = calls[1]
        if (final.finish_reason, final.proposed_tool_count, final.outcome) != ("stop", 0, "SUCCEEDED"):
            raise ValueError("Invalid knowledge answer completion")


_EVENT_NAMES = {
    StatusEvent: "status", DeltaEvent: "delta", SourcesEvent: "sources", ErrorEvent: "error",
    DoneEvent: "done", RealDoneEvent: "done", SemanticDoneEvent: "done", UnifiedDoneEvent: "done", ContextDoneEvent: "done",
}


class SSEEncoder:
    def __init__(
        self, *, execution_id: str, conversation_id: str, request_id: str,
        real_validation: bool = False, semantic: bool = False, unified: bool = False, context_profile: bool = False,
    ) -> None:
        self._identity = StreamIdentity(execution_id=execution_id, conversation_id=conversation_id, requestId=request_id)
        self._next_seq = 1
        self._delta_bytes = 0
        self._has_answer = False
        self._error_code = None
        self._done_encoded = False
        self._done_type = (ContextDoneEvent if context_profile else UnifiedDoneEvent if unified else SemanticDoneEvent if semantic
                           else RealDoneEvent if real_validation else DoneEvent)

    @property
    def next_seq(self) -> int:
        return self._next_seq

    @property
    def delta_bytes(self) -> int:
        return self._delta_bytes

    @property
    def done_encoded(self) -> bool:
        return self._done_encoded

    def encode(self, event: EventBase) -> bytes:
        name = _EVENT_NAMES.get(type(event))
        if name is None:
            raise SSEProtocolError("Unsupported internal SSE event type")
        # 即使调用方使用了 model_construct，也不跳过严格模型及嵌套结果的校验。
        event = type(event).model_validate(event)
        if self._done_encoded:
            raise SSEProtocolError("No business event is allowed after encoded done")
        if (
            event.execution_id != self._identity.execution_id
            or event.conversation_id != self._identity.conversation_id
            or event.requestId != self._identity.requestId
            or event.seq != self._next_seq
        ):
            raise SSEProtocolError("Execution binding or next sequence mismatch")
        if self._error_code is not None and not isinstance(event, DoneEvent):
            raise SSEProtocolError("An error must be followed by done, without further business events")
        if self._next_seq == 1 and not isinstance(event, (StatusEvent, ErrorEvent)):
            raise SSEProtocolError("An internal Mock stream starts with status or an immediate error")
        total = self._delta_bytes
        if isinstance(event, DeltaEvent):
            total += len(event.text.encode("utf-8"))
            if total > MOCK_DELTA_BYTES_LIMIT:
                raise SSEProtocolError("Cumulative Mock delta text exceeds 64 KiB UTF-8")
        if isinstance(event, SourcesEvent) and self._delta_bytes:
            raise SSEProtocolError("Sources must precede answer deltas")
        if isinstance(event, DoneEvent):
            if type(event) is not self._done_type:
                raise SSEProtocolError("Internal stream mode mismatch")
            has_tools = isinstance(event, RealDoneEvent) and bool(
                event.execution_result.tool_calls or event.execution_result.knowledge,
            )
            if event.status in {"SUCCEEDED", "PARTIAL"} and not self._has_answer and not has_tools:
                raise SSEProtocolError("A successful or partial answer requires nonblank delta text")
            if event.status == "CLARIFY_REQUIRED" and (self._has_answer or self._delta_bytes or self._error_code is not None):
                raise SSEProtocolError("Clarification cannot carry upstream text or error")
            if event.status in {"SUCCEEDED", "CLARIFY_REQUIRED"}:
                if self._error_code is not None:
                    raise SSEProtocolError("An error cannot be followed by successful done")
            elif self._error_code is None or event.execution_result.error_code != self._error_code:
                raise SSEProtocolError("Failed, interrupted or partial done must match a preceding error")
        # 只有固定 event 名与 JSON 转义后的单行 data 进入协议，不拼接原始文本行。
        payload = json.dumps(event.model_dump(mode="json"), ensure_ascii=False, allow_nan=False,
                             separators=(",", ":"), sort_keys=True)
        encoded = f"event: {name}\ndata: {payload}\n\n".encode("utf-8")
        if len(encoded) > FRAME_BYTES_LIMIT:
            raise SSEProtocolError("Complete encoded SSE frame exceeds 16 KiB UTF-8")
        # 所有验证成功后才推进状态；编码失败不消耗 seq 或文本配额。
        self._next_seq += 1
        self._delta_bytes = total
        if isinstance(event, DeltaEvent):
            self._has_answer = self._has_answer or bool(event.text.strip())
        elif isinstance(event, ErrorEvent):
            self._error_code = event.code
        elif isinstance(event, DoneEvent):
            self._done_encoded = True
        return encoded

    def require_encoded_done(self) -> None:
        if not self._done_encoded:
            raise SSEProtocolError("End of input without valid encoded done is incomplete")


def encode_heartbeat() -> bytes:
    """仅提供注释帧；B3-2 决定调度、在途字节归属及发送确认。"""
    return b": heartbeat\n\n"


def split_delta_text(text: str) -> Iterator[str]:
    """按 Unicode 字符边界惰性切分；每段仍须通过同一执行的编码器累计校验。"""
    if not isinstance(text, str):
        raise SSEProtocolError("Delta input must be text")
    part, size = [], 0
    for character in text:
        try:
            width = len(character.encode("utf-8"))
        except UnicodeEncodeError:
            raise SSEProtocolError("Delta input contains invalid Unicode") from None
        if size + width > DELTA_BYTES_LIMIT:
            yield "".join(part)
            part, size = [], 0
        part.append(character)
        size += width
    if part:
        yield "".join(part)
