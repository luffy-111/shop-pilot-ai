"""Mock 执行的内部 SSE 编码；不发送网络数据，不确认 done 交接或 Java 提交。"""

import json
from collections.abc import Iterator
from typing import Annotated, Literal

from pydantic import AfterValidator, ConfigDict, Field, model_validator

from app.transport.event_buffer import FRAME_BYTES_LIMIT
from app.schemas import PositiveId, RequestId, StrictModel, UtcTime


DELTA_BYTES_LIMIT = 4 * 1024
MOCK_DELTA_BYTES_LIMIT = 64 * 1024

ErrorCode = Literal[
    "PARAM_INVALID", "AUTH_REQUIRED", "LOGIN_FAILED", "SERVICE_AUTH_FAILED", "ACCOUNT_DISABLED",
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


_EVENT_NAMES = {
    StatusEvent: "status", DeltaEvent: "delta", SourcesEvent: "sources", ErrorEvent: "error", DoneEvent: "done",
}


class SSEEncoder:
    def __init__(self, *, execution_id: str, conversation_id: str, request_id: str) -> None:
        self._identity = StreamIdentity(execution_id=execution_id, conversation_id=conversation_id, requestId=request_id)
        self._next_seq = 1
        self._delta_bytes = 0
        self._has_answer = False
        self._error_code = None
        self._done_encoded = False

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
            if event.status in {"SUCCEEDED", "PARTIAL"} and not self._has_answer:
                raise SSEProtocolError("A successful or partial answer requires nonblank delta text")
            if event.status == "SUCCEEDED":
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
