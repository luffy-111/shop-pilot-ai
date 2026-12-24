"""独立的千问 Chat Completions 客户端，供受管 Worker 或显式冒烟测试使用。"""

import asyncio
import json
import logging
import math
import re
import ssl
from collections.abc import AsyncGenerator, AsyncIterator, Awaitable, Callable, Sequence
from contextlib import AsyncExitStack, aclosing
from contextvars import ContextVar
from dataclasses import dataclass, field
from enum import StrEnum
from types import TracebackType
from typing import Self, cast

import httpcore2
import httpx2
from openai import APIConnectionError, APITimeoutError, AsyncOpenAI, Omit, OpenAIError, omit
from openai.types.chat import ChatCompletionAssistantMessageParam, ChatCompletionMessageParam, ChatCompletionToolParam
from openai.types.chat.completion_create_params import ResponseFormat

from app.core.llm_settings import LLMSettings
from app.core.strict_json import parse_strict_json_object, reject_duplicate_keys, reject_invalid_constant
from app.schemas import DemoLimits
from app.semantics.intent_json import MAX_INTENT_BYTES
from app.semantics.output_format import SchemaVersion, StructuredOutputMode, structured_response_format


MAX_CALL_SECONDS = 60.0
# 最终 JSON 请求体的工程边界，不能替代供应商的完整模板计费证明。
DEMO_REQUEST_BYTES = 32 * 1024
DEMO_OUTPUT_TOKENS = 512
DEMO_MODEL = "deepseek-flash"
CLEANUP_WAIT_SECONDS = 1.0
MAX_WIRE_BYTES = 2 * 1024 * 1024
MAX_EVENT_BYTES = 256 * 1024
MAX_REASONING_BYTES = 128 * 1024
MAX_ERROR_BYTES = 16 * 1024
logger = logging.getLogger(__name__)
_model_io = ContextVar("qwen_model_io", default=False)
_pending_client_closes: set[asyncio.Task[bool]] = set()


def _allow_dependency_log(_record: logging.LogRecord) -> bool:
    return not _model_io.get()


# 固定版本的 SDK 和传输库会在这些 logger 输出响应头及底层异常。
for _name in ("openai._base_client", "openai._response", "httpx2", "httpcore2.connection", "httpcore2.http11"):
    logging.getLogger(_name).addFilter(_allow_dependency_log)


class ProviderErrorCode(StrEnum):
    AUTHENTICATION = "authentication"
    MODEL_UNAVAILABLE = "model_unavailable"
    QUOTA = "quota"
    RATE_LIMIT = "rate_limit"
    UPSTREAM = "upstream"
    NETWORK = "network"
    TIMEOUT = "timeout"
    PROTOCOL = "protocol"
    INVALID_PARAMETERS = "invalid_parameters"
    INCOMPLETE = "incomplete"
    CLEANUP_UNCONFIRMED = "cleanup_unconfirmed"


class CleanupStatus(StrEnum):
    OPEN = "open"
    PENDING = "pending"
    UNCONFIRMED = "unconfirmed"
    CLOSED = "closed"


class DispatchAuditStatus(StrEnum):
    """内部调用派发与计费审计状态；进入传输层不代表供应商已受理或已扣款。"""
    NOT_DISPATCHED = "not_dispatched"
    DISPATCHED_USAGE_VERIFIED = "usage_verified"
    DISPATCHED_BILLING_UNKNOWN = "billing_unknown"


@dataclass(frozen=True)
class Usage:
    prompt_tokens: int | None = None
    completion_tokens: int | None = None


@dataclass(frozen=True)
class ModelObservation:
    model: str | None = None
    finish_reason: str | None = None
    usage: Usage = Usage()
    proposed_tool_count: int | None = None
    reasoning_tokens: int | None = None
    first_token_seconds: float | None = None
    # 内部审计字段，不对外暴露到公开 API 或 SSE 契约。
    # transport_dispatched=True 仅表示通过预检并进入 HTTP 传输层尝试，不等同于供应商已接收或已扣款。
    transport_dispatched: bool = False
    transport_dispatch_seq: int | None = None
    usage_verified: bool = False
    billing_unknown: bool = False

    @property
    def dispatch_status(self) -> DispatchAuditStatus:
        """区分未进入传输层、已派发且用量已验证、已派发但费用未知三种内部审计状态。"""
        if not self.transport_dispatched:
            return DispatchAuditStatus.NOT_DISPATCHED
        if self.usage_verified and not self.billing_unknown:
            return DispatchAuditStatus.DISPATCHED_USAGE_VERIFIED
        return DispatchAuditStatus.DISPATCHED_BILLING_UNKNOWN


class ProviderError(RuntimeError):
    def __init__(self, code: ProviderErrorCode, *, finish_reason: str | None = None, usage: Usage = Usage()):
        super().__init__(f"Qwen model call failed ({code.value})")
        self.code = code
        self.finish_reason = finish_reason
        self.usage = usage
        self.observation: ModelObservation | None = None


@dataclass(frozen=True)
class ToolCall:
    id: str
    name: str
    arguments: str = field(repr=False)


class _QwenAssistantMessage(ChatCompletionAssistantMessageParam, total=False):
    reasoning_content: str


@dataclass(frozen=True)
class Completion:
    model: str
    finish_reason: str
    usage: Usage
    first_token_seconds: float
    elapsed_seconds: float
    text: str = field(repr=False)
    tool_calls: tuple[ToolCall, ...]
    _reasoning: str | None = field(default=None, repr=False, compare=False)

    def tool_followup_message(self) -> _QwenAssistantMessage:
        """仅用于当前执行的下一次模型请求，不能用于 SSE 或持久化。"""
        if not self.tool_calls:
            raise ValueError("Tool follow-up requires a completed tool call")
        message: _QwenAssistantMessage = {
            "role": "assistant",
            "content": self.text or None,
            "tool_calls": [
                {"id": call.id, "type": "function", "function": {"name": call.name, "arguments": call.arguments}}
                for call in self.tool_calls
            ],
        }
        if self._reasoning is not None:
            message["reasoning_content"] = self._reasoning
        return message


class _HTTPRejection(OpenAIError):
    def __init__(self, code: ProviderErrorCode):
        super().__init__(code.value)
        self.code = code


def _error_code(status: int | None, envelope: object) -> ProviderErrorCode:
    error = envelope.get("error", envelope) if isinstance(envelope, dict) else {}
    code = error.get("code") if isinstance(error, dict) else None
    code = code.casefold() if isinstance(code, str) else ""
    if code in {"insufficient_quota", "throttling.allocationquota", "arrearage", "isv.out_of_service"} or status == 402:
        return ProviderErrorCode.QUOTA
    if code in {"invalidapikey", "invalid_api_key"} or status == 401:
        return ProviderErrorCode.AUTHENTICATION
    if code in {"modelnotfound", "model_not_found", "accessdenied", "access_denied"} or status in {403, 404}:
        return ProviderErrorCode.MODEL_UNAVAILABLE
    if code == "throttling.ratequota" or status == 429:
        return ProviderErrorCode.RATE_LIMIT
    if status in {408, 504}:
        return ProviderErrorCode.TIMEOUT
    if status is not None and status >= 500:
        return ProviderErrorCode.UPSTREAM
    if code == "invalidparameter.notsupportenablethinking" or status in {400, 422}:
        return ProviderErrorCode.INVALID_PARAMETERS
    return ProviderErrorCode.PROTOCOL


_unique_object = reject_duplicate_keys
_invalid_constant = reject_invalid_constant
_json_object = parse_strict_json_object


def _identity_encoding(response: httpx2.Response) -> bool:
    return response.headers.get("content-encoding", "identity").strip().lower() == "identity"


def _error_envelope(body: bytearray) -> dict[str, object] | None:
    try:
        return _json_object(body.decode("utf-8"))
    except (ValueError, RecursionError):
        return None


def _response_chunks(response: httpx2.Response) -> AsyncGenerator[bytes, None]:
    # SDK 异步传输的流迭代器支持 aclose；HTTPX 对 __aiter__ 的声明未包含该方法。
    stream = response.stream
    if not isinstance(stream, httpx2.AsyncByteStream):
        raise ProviderError(ProviderErrorCode.PROTOCOL)
    return cast(AsyncGenerator[bytes, None], stream.__aiter__())


async def _events(
    response: httpx2.Response, chunks: AsyncIterator[bytes], check_stopped: Callable[[], None],
) -> AsyncGenerator[bytes, None]:
    media_type = response.headers.get("content-type", "").split(";", 1)[0].strip().lower()
    if media_type != "text/event-stream" or not _identity_encoding(response):
        raise ProviderError(ProviderErrorCode.PROTOCOL)
    pending = bytearray()
    data = bytearray()
    size = 0
    async for chunk in chunks:
        check_stopped()
        size += len(chunk)
        if size > MAX_WIRE_BYTES:
            raise ProviderError(ProviderErrorCode.PROTOCOL)
        for pos, part in enumerate(chunk.split(b"\n")):
            if pos:
                line = pending.removesuffix(b"\r")
                pending.clear()
                if not line:
                    if data:
                        event = bytes(data[:-1])
                        data.clear()
                        yield event
                elif line.startswith(b"data:"):
                    payload = line[5:].removeprefix(b" ")
                    if len(payload) + 1 > MAX_EVENT_BYTES - len(data):
                        raise ProviderError(ProviderErrorCode.PROTOCOL)
                    data.extend(payload)
                    data.append(10)
            if len(part) > MAX_EVENT_BYTES - len(pending):
                raise ProviderError(ProviderErrorCode.PROTOCOL)
            pending.extend(part)


def _text(value: object) -> str:
    if value is None:
        return ""
    if not isinstance(value, str):
        raise ValueError("Invalid text field")
    value.encode("utf-8", errors="strict")
    return value


def _token_count(value: object) -> int | None:
    if value is None:
        return None
    if type(value) is not int or not 0 <= value <= 2**63 - 1:
        raise ValueError("Invalid token count")
    return value


@dataclass
class _ToolParts:
    id: str = ""
    name: str = ""
    arguments: list[str] = field(default_factory=list)

    def append(self, fragment: dict[str, object]) -> None:
        if fragment.get("type") not in (None, "function"):
            raise ValueError("Invalid tool call type")
        self.id += _text(fragment.get("id"))
        function = fragment.get("function")
        if function is not None:
            if not isinstance(function, dict):
                raise ValueError("Invalid function delta")
            self.name += _text(function.get("name"))
            self.arguments.append(_text(function.get("arguments")))
        if len(self.id) > 256 or len(self.name) > 64:
            raise ValueError("Tool metadata exceeds its limit")

    def complete(self) -> ToolCall:
        args = "".join(self.arguments)
        if re.fullmatch(r"[\x21-\x7e]{1,256}", self.id) is None or re.fullmatch(r"[A-Za-z0-9_-]{1,64}", self.name) is None:
            raise ValueError("Incomplete tool metadata")
        _json_object(args)
        return ToolCall(self.id, self.name, args)


class _CompletionState:
    def __init__(self, keep_reasoning: bool, *, structured: bool = False, demo: DemoLimits | None = None):
        self._demo = demo
        self._response_id: str | None = None
        self.model: str | None = None
        self.reason: str | None = None
        self.usage = Usage()
        self.reasoning_tokens: int | None = None
        self.proposed_tool_count: int | None = None
        self.text: list[str] = []
        self.tools: dict[int, _ToolParts] = {}
        self.first_token: float | None = None
        self._reasoning: list[str] = []
        self._reasoning_size = 0
        self._keep_reasoning = keep_reasoning
        self._structured = structured
        self._text_size = 0

    def add(self, chunk: dict[str, object], elapsed: float) -> str:
        if "error" in chunk:
            raise ProviderError(_error_code(None, chunk))
        if chunk.get("object", "chat.completion.chunk") != "chat.completion.chunk":
            raise ValueError("Invalid completion object")
        if self._demo:
            response_id = chunk.get("id")
            if not isinstance(response_id, str) or not response_id.strip() or len(response_id) > 128:
                raise ValueError("Missing response id")
            if self._response_id is None:
                if not self._demo.accept_response(response_id):
                    raise ValueError("Replayed response")
                self._response_id = response_id
            elif response_id != self._response_id:
                raise ValueError("Response id changed")
        model = chunk.get("model")
        if self._demo and model != DEMO_MODEL:
            raise ValueError("Unapproved demo response model")
        if model is not None:
            if not isinstance(model, str) or not model.isprintable() or not model.strip() or len(model) > 128:
                raise ValueError("Invalid actual model")
            if self.model is not None and self.model != model:
                raise ValueError("Model changed within one call")
            self.model = model
        usage = chunk.get("usage")
        if usage is not None:
            if not isinstance(usage, dict):
                raise ValueError("Invalid usage")
            # 每个 usage 都是同一次调用的快照，后续快照覆盖之前的值。
            prompt = _token_count(usage.get("prompt_tokens"))
            total = _token_count(usage.get("completion_tokens"))
            details = usage.get("completion_tokens_details")
            count = details.get("reasoning_tokens") if isinstance(details, dict) else None
            if self._demo:
                # DeepSeek 在同一流的终止选择块返回最终用量。
                choices = chunk.get("choices")
                if (not isinstance(choices, list) or len(choices) != 1 or not isinstance(choices[0], dict)
                        or choices[0].get("finish_reason") not in ("stop", "tool_calls", "length", "content_filter")
                        or self.reason is not None or _token_count(count) not in (None, 0)
                        or prompt is None or prompt > 32768 or total is None or total > DEMO_OUTPUT_TOKENS
                        or ("total_tokens" in usage and _token_count(usage["total_tokens"]) != prompt + total)):
                    raise ProviderError(ProviderErrorCode.PROTOCOL)
            self.usage = Usage(prompt, total)
            self.reasoning_tokens = count if type(count) is int and total is not None and 0 <= count <= total else None
        choices = chunk.get("choices")
        if choices == [] and usage is not None:
            return ""
        if not isinstance(choices, list) or len(choices) != 1 or self.reason is not None:
            raise ValueError("Invalid choice sequence")
        choice = choices[0]
        if not isinstance(choice, dict) or type(choice.get("index")) is not int or choice["index"] != 0:
            raise ValueError("Invalid choice index")
        self.reason = choice.get("finish_reason")
        if self.reason not in (None, "stop", "tool_calls", "length", "content_filter"):
            raise ValueError("Unknown finish reason")
        delta = choice.get("delta")
        if delta is None and self.reason is not None:
            delta = {}
        if not isinstance(delta, dict) or delta.get("role") not in (None, "assistant") or delta.get("function_call") is not None:
            raise ValueError("Invalid assistant delta")
        text = _text(delta.get("content"))
        reasoning = _text(delta.get("reasoning_content"))
        if self._demo and reasoning:
            raise ProviderError(ProviderErrorCode.PROTOCOL)
        fragments = delta.get("tool_calls")
        if fragments is not None:
            if not isinstance(fragments, list) or (fragments and not self._keep_reasoning):
                raise ValueError("Unexpected tool call")
            for fragment in fragments:
                self._add_tool(fragment)
        if reasoning and self._keep_reasoning:
            self._reasoning_size += len(reasoning.encode("utf-8"))
            if self._reasoning_size > MAX_REASONING_BYTES:
                raise ValueError("Reasoning exceeds its limit")
            self._reasoning.append(reasoning)
        if self.first_token is None and (text or reasoning or fragments):
            self.first_token = elapsed
        if text:
            if self._structured:
                self._text_size += len(text.encode("utf-8"))
                if self._text_size > MAX_INTENT_BYTES:
                    raise ValueError("Structured result exceeds its limit")
            self.text.append(text)
        return text

    def _add_tool(self, fragment: object) -> None:
        if not isinstance(fragment, dict) or type(fragment.get("index")) is not int or not 0 <= fragment["index"] < 64:
            raise ValueError("Invalid tool index")
        self.tools.setdefault(fragment["index"], _ToolParts()).append(fragment)

    def complete(self, elapsed: float) -> Completion:
        if self._demo and self.usage.prompt_tokens is None:
            raise ProviderError(ProviderErrorCode.PROTOCOL)
        if self.reason in ("length", "content_filter"):
            raise ProviderError(ProviderErrorCode.INCOMPLETE, finish_reason=self.reason, usage=self.usage)
        if self.model is None or self.reason is None or self.first_token is None:
            raise ValueError("Incomplete completion")
        text = "".join(self.text)
        if self.reason == "stop" and (not text.strip() or self.tools):
            raise ValueError("Invalid text completion")
        if self.reason == "tool_calls" and (not self.tools or sorted(self.tools) != list(range(len(self.tools)))):
            raise ValueError("Incomplete tool calls")
        tools = tuple(self.tools[index].complete() for index in sorted(self.tools))
        if len({tool.id for tool in tools}) != len(tools):
            raise ValueError("Duplicate tool call ID")
        self.proposed_tool_count = len(tools)
        reasoning = "".join(self._reasoning) if tools else None
        return Completion(self.model, self.reason, self.usage, self.first_token, elapsed, text, tools, reasoning)

    def observation(self) -> ModelObservation:
        reason = self.reason if self.reason in ("stop", "tool_calls", "length", "content_filter") else None
        return ModelObservation(self.model, reason, self.usage, self.proposed_tool_count,
                                self.reasoning_tokens, self.first_token)


@dataclass
class _Call:
    started: float
    budget: float
    state: _CompletionState
    # 主结果就绪后，调用者只等待剩余的清理工作。
    outcome: asyncio.Future[Completion | ProviderError]
    resources: AsyncExitStack = field(default_factory=AsyncExitStack)
    stopped: bool = False
    stop_token: object = field(default_factory=object, repr=False)
    cleanup_failed: bool = False
    dispatch: int = 0
    transport_dispatched: bool = False
    transport_dispatch_seq: int | None = None
    before_transport: Callable[[], Awaitable[int | None]] | None = None
    core_request_started: bool = False
    response_seen: bool = False
    core_close_completed: bool = False
    tls_error_before_close: bool = False

    def observation(self, *, succeeded: bool) -> ModelObservation:
        """结合当前传输派发与终态，生成带内部审计语义的模型观测快照。"""
        base = self.state.observation()
        usage_verified = (
            self.transport_dispatched
            and succeeded
            and base.usage.prompt_tokens is not None
            and base.usage.completion_tokens is not None
        )
        billing_unknown = self.transport_dispatched and not usage_verified
        return ModelObservation(
            base.model,
            base.finish_reason,
            base.usage,
            base.proposed_tool_count,
            base.reasoning_tokens,
            base.first_token_seconds,
            transport_dispatched=self.transport_dispatched,
            transport_dispatch_seq=self.transport_dispatch_seq,
            usage_verified=usage_verified,
            billing_unknown=billing_unknown,
        )

    @property
    def deadline(self) -> float:
        return self.started + self.budget

    def publish(self, result: Completion | ProviderError) -> None:
        if asyncio.get_running_loop().time() >= self.deadline:
            result = ProviderError(ProviderErrorCode.TIMEOUT, usage=self.state.usage)
        self.outcome.set_result(result)

    def fail_cleanup(self, phase: str) -> None:
        if not self.cleanup_failed:
            self.cleanup_failed = True
            logger.warning("Qwen response cleanup unconfirmed: phase=%s", phase)

    def stop(self, operation: asyncio.Task[None]) -> None:
        if not self.stopped:
            self.stopped = True
            operation.cancel(self.stop_token)

    def check_stopped(self) -> None:
        if self.stopped:
            raise asyncio.CancelledError(self.stop_token)

    def _owns_stop(self, error: BaseException) -> bool:
        return (isinstance(error, asyncio.CancelledError) and len(error.args) == 1
                and error.args[0] is self.stop_token)

    def is_stop_signal(self, error: BaseException) -> bool:
        # 响应尚未交给 HTTPX 时，内部停止信号也可能打断连接池的清理。
        if not self._owns_stop(error):
            return False
        if error.__context__ is None and error.__cause__ is None:
            return not self.core_request_started or self.response_seen or self.core_close_completed
        if not self.core_close_completed or self.cleanup_failed:
            return False
        # AnyIO 在 TLS WANT_READ/WRITE 的 except 分支内等待网络。已确认响应关闭后，
        # 这些流控信号与 GeneratorExit 都不改变本次 owned cancel 的含义。
        pending = [error.__context__, error.__cause__]
        seen = {id(error)}
        for _ in range(8):
            if not pending:
                return True
            wrapped = pending.pop()
            if wrapped is None or id(wrapped) in seen:
                continue
            tls_wait = ((isinstance(wrapped, ssl.SSLWantReadError) and wrapped.errno == ssl.SSL_ERROR_WANT_READ)
                        or (isinstance(wrapped, ssl.SSLWantWriteError) and wrapped.errno == ssl.SSL_ERROR_WANT_WRITE))
            if not tls_wait and not isinstance(wrapped, GeneratorExit) and not self._owns_stop(wrapped):
                return False
            seen.add(id(wrapped))
            pending.extend((wrapped.__context__, wrapped.__cause__))
        return not pending

    async def trace_httpcore(self, event: str, info: dict[str, object]) -> None:
        # 关闭回执直接来自 HTTP Core，避免把提前设置的内部关闭标志当作回执。
        if event.endswith(".response_closed.failed"):
            self.fail_cleanup("httpcore_response_close")
        elif event.endswith(".response_closed.complete"):
            self.core_close_completed = True
        elif event == "connection.start_tls.failed":
            # AnyIO 关闭物理连接后才映射握手异常，此处只保留有类型证据的分类。
            error = info.get("exception")
            if isinstance(error, asyncio.CancelledError):
                self.tls_error_before_close = isinstance(_httpcore_error_before_close(error, tls=True), ssl.SSLError)

    def check_deadline(self) -> None:
        if asyncio.get_running_loop().time() >= self.deadline:
            raise ProviderError(ProviderErrorCode.TIMEOUT, usage=self.state.usage)

    def failure(self, error: BaseException) -> ProviderError:
        if self.tls_error_before_close:
            self.fail_cleanup("tls_handshake_unwind")
            return ProviderError(ProviderErrorCode.NETWORK, usage=self.state.usage)
        if (primary := _httpcore_error_before_close(error)) is not None:
            self.fail_cleanup("transport_unwind")
            error = primary
        elif isinstance(error, asyncio.CancelledError):
            self.fail_cleanup("foreign_cancellation")
            return ProviderError(ProviderErrorCode.CLEANUP_UNCONFIRMED, usage=self.state.usage)
        return _provider_error(error, self.state.usage)


class QwenProvider:
    def __init__(self, settings: LLMSettings, *, transport: httpx2.AsyncBaseTransport | None = None):
        self._settings = settings
        self._demo: DemoLimits | None = None
        self._offline_transport = type(transport) is httpx2.MockTransport
        self._transport_dispatch_count = 0
        self._call: _Call | None = None
        self._operation: asyncio.Task[None] | None = None
        self._closing: asyncio.Task[bool] | None = None
        self._uses_httpcore = transport is None or isinstance(transport, httpx2.AsyncHTTPTransport)
        self._client = AsyncOpenAI(
            api_key=settings.api_key,
            admin_api_key="",
            organization="",
            project="",
            base_url=settings.base_url,
            max_retries=0,
            default_headers={"Accept": "text/event-stream", "Accept-Encoding": "identity"},
            http_client=httpx2.AsyncClient(
                transport=transport, follow_redirects=False, trust_env=False,
                event_hooks={"request": [self._observe_request], "response": [self._check_response]},
            ),
        )

    def bind_demo(self, limits: DemoLimits | None = None) -> None:
        """仅供本次执行使用。真实计费未获准前，禁止 Demo 使用网络传输。"""
        settings = self._settings
        if (not self._offline_transport or settings.provider != "deepseek"
                or settings.base_url != "https://api.deepseek.com" or settings.model != DEMO_MODEL
                or settings.enable_thinking is not False or settings.thinking_budget is not None
                or settings.max_output_tokens != DEMO_OUTPUT_TOKENS):
            raise ProviderError(ProviderErrorCode.INVALID_PARAMETERS)
        if self._demo is not None:
            raise ProviderError(ProviderErrorCode.INVALID_PARAMETERS)
        self._demo = limits or DemoLimits(chats=4, tools=2)

    @property
    def provider_name(self) -> str:
        """返回经配置验证的真实模型厂商标识（qwen 或 deepseek）。"""
        return self._settings.provider

    @property
    def transport_dispatch_count(self) -> int:
        """返回本 Provider 实例已通过预检并进入 HTTP 传输层尝试的次数。"""
        return self._transport_dispatch_count

    async def __aenter__(self) -> Self:
        return self

    @property
    def cleanup_status(self) -> CleanupStatus:
        if self._closing is None:
            return CleanupStatus.OPEN
        if not self._closing.done():
            return CleanupStatus.PENDING
        if self._closing.cancelled() or not self._closing.result():
            return CleanupStatus.UNCONFIRMED
        return CleanupStatus.CLOSED

    async def wait_closed(self) -> CleanupStatus:
        """在同一事件循环中有界等待已启动的关闭，不重试关闭或请求。"""
        if self._closing is not None:
            await asyncio.wait((self._closing,), timeout=CLEANUP_WAIT_SECONDS)
        return self.cleanup_status

    async def __aexit__(
        self, _exc_type: type[BaseException] | None, exc: BaseException | None, _traceback: TracebackType | None,
    ) -> None:
        try:
            if self._closing is None:
                self._start_closing()
            await self.wait_closed()
        finally:
            if self.cleanup_status is CleanupStatus.PENDING:
                logger.warning("Qwen client cleanup still pending")
        if exc is None and self.cleanup_status is not CleanupStatus.CLOSED:
            raise ProviderError(ProviderErrorCode.CLEANUP_UNCONFIRMED)

    def _start_closing(self) -> None:
        if self._closing is None:
            self._closing = asyncio.create_task(self._close_client(self._call, self._operation), name="qwen-client-close")
            # 即使调用方退出了上下文，也保留关闭任务的强引用直到实际退出。
            _pending_client_closes.add(self._closing)
            self._closing.add_done_callback(_pending_client_closes.discard)

    async def _close_client(self, call: _Call | None, operation: asyncio.Task[None] | None) -> bool:
        token = _model_io.set(True)
        try:
            if operation is not None:
                await asyncio.wait((operation,))
                self._call = self._operation = None
            await self._client.close()
            return call is None or not call.cleanup_failed
        except asyncio.CancelledError:
            logger.warning("Qwen client cleanup interrupted")
            raise
        except Exception:
            logger.warning("Qwen client cleanup unconfirmed")
            return False
        finally:
            _model_io.reset(token)

    async def complete(
        self, messages: Sequence[ChatCompletionMessageParam], *, remaining_seconds: float,
        tools: Sequence[ChatCompletionToolParam] = (),
        on_text: Callable[[str], Awaitable[None]] | None = None,
        on_observation: Callable[[ModelObservation], None] | None = None,
        before_transport: Callable[[], Awaitable[int | None]] | None = None,
        structured_output: StructuredOutputMode | None = None,
        schema_version: SchemaVersion = 1,
    ) -> Completion:
        """流式交付文本；只有流完整结束才返回可校验的工具调用。取消保留 CancelledError。"""
        if self._closing is not None:
            if self.cleanup_status is CleanupStatus.CLOSED:
                raise RuntimeError("Qwen provider is closed")
            raise ProviderError(ProviderErrorCode.CLEANUP_UNCONFIRMED)
        if self._operation is not None:
            raise RuntimeError("Qwen provider already has an active call")
        if self._demo and not self._demo.can_chat():
            raise ProviderError(ProviderErrorCode.INVALID_PARAMETERS)
        if structured_output is not None and (tools or on_text is not None):
            raise ValueError("Structured calls cannot expose tools or partial output")
        response_format, adapted_messages = self._adapt_structured_request(messages, structured_output, schema_version)
        if not math.isfinite(remaining_seconds) or remaining_seconds <= 0:
            raise ProviderError(ProviderErrorCode.TIMEOUT)
        loop = asyncio.get_running_loop()
        started = loop.time()
        budget = min(remaining_seconds, MAX_CALL_SECONDS)
        call = _Call(started, budget, _CompletionState(
            keep_reasoning=bool(tools), structured=structured_output is not None, demo=self._demo,
        ), loop.create_future(), before_transport=before_transport)
        self._call = call
        operation = asyncio.create_task(self._run_call(call, adapted_messages, tools, on_text, response_format), name="qwen-model-call")
        self._operation = operation
        succeeded = False
        try:
            try:
                await asyncio.wait((call.outcome, operation), timeout=max(0, call.deadline - loop.time()),
                                   return_when=asyncio.FIRST_COMPLETED)
            except asyncio.CancelledError:
                if not call.outcome.done():
                    call.stop(operation)
                await self._settle_call(call, operation)
                raise

            if not call.outcome.done() and not operation.done():
                call.stop(operation)
                await self._settle_call(call, operation)
                raise ProviderError(ProviderErrorCode.TIMEOUT, usage=call.state.usage)

            await self._settle_call(call, operation)
            if not call.outcome.done():
                operation.result()
                raise AssertionError("Qwen call ended without an outcome")
            result = call.outcome.result()
            if isinstance(result, ProviderError):
                raise result
            if not operation.done() or call.cleanup_failed:
                raise ProviderError(ProviderErrorCode.CLEANUP_UNCONFIRMED, usage=call.state.usage)
            call.check_deadline()
            succeeded = True
            return result
        except ProviderError as error:
            error.observation = call.observation(succeeded=False)
            raise
        finally:
            if self._demo and call.dispatch and not succeeded:
                self._demo.mark_billing_unknown()
                logger.warning("BILLING_UNKNOWN demo chat dispatch=%d", call.dispatch)
            observed = call.observation(succeeded=succeeded)
            if operation.done():
                self._call = self._operation = None
            if on_observation is not None:
                on_observation(observed)

    async def _settle_call(self, call: _Call, operation: asyncio.Task[None]) -> None:
        try:
            await asyncio.wait((operation,), timeout=CLEANUP_WAIT_SECONDS)
        finally:
            if not operation.done() or call.cleanup_failed:
                self._start_closing()
                if not operation.done():
                    logger.warning("Qwen response cleanup still pending")

    async def _run_call(
        self, call: _Call, messages: Sequence[ChatCompletionMessageParam], tools: Sequence[ChatCompletionToolParam],
        on_text: Callable[[str], Awaitable[None]] | None, response_format: ResponseFormat | Omit,
    ) -> None:
        token = _model_io.set(True)
        try:
            result: Completion | ProviderError
            try:
                result = await self._read(call, messages, tools, on_text, response_format)
            except _HTTPRejection:
                # 响应 hook 已记录 HTTP 主错误，HTTPX 负责退出其关闭路径。
                return
            except (Exception, asyncio.CancelledError) as error:
                if call.stopped or call.outcome.done():
                    if call.outcome.done() or not call.is_stop_signal(error):
                        call.fail_cleanup("read_unwind")
                    return
                result = call.failure(error)
            call.publish(result)
        finally:
            try:
                await call.resources.aclose()
            except asyncio.CancelledError:
                call.fail_cleanup("resource_stack_cancelled")
                raise
            except Exception:
                call.fail_cleanup("resource_stack_close")
            finally:
                _model_io.reset(token)

    def _adapt_structured_request(
        self,
        messages: Sequence[ChatCompletionMessageParam],
        structured_output: StructuredOutputMode | None,
        schema_version: SchemaVersion,
    ) -> tuple[ResponseFormat | Omit, Sequence[ChatCompletionMessageParam]]:
        """按厂商差异适配结构化输出参数，同时保持本地严格 Pydantic 校验不变。"""
        if structured_output is None:
            return omit, messages
        fmt = structured_response_format(structured_output, schema_version)
        if self._settings.provider == "deepseek" and structured_output is StructuredOutputMode.JSON_SCHEMA:
            # DeepSeek 官方标准端点支持 response_format={"type": "json_object"}，需提示词明确包含 json 与目标 Schema。
            schema_body = fmt["json_schema"]["schema"] if isinstance(fmt, dict) and "json_schema" in fmt else {}
            schema_hint = (
                "\n必须仅输出严格合法的 json 对象（严禁 Markdown 代码块或多余说明），"
                f"字段与枚举必须完全符合以下 JSON Schema：{json.dumps(schema_body, ensure_ascii=False, separators=(',', ':'))}"
            )
            adapted: list[ChatCompletionMessageParam] = list(messages)
            if adapted and adapted[0].get("role") == "system" and isinstance(adapted[0].get("content"), str):
                adapted[0] = {"role": "system", "content": adapted[0]["content"] + schema_hint}
            else:
                adapted.insert(0, {"role": "system", "content": schema_hint.lstrip()})
            return {"type": "json_object"}, adapted
        return fmt, messages

    def _vendor_extra_body(self) -> dict[str, object] | None:
        """将项目统一配置 LLM_ENABLE_THINKING 转换为各厂商官方支持参数。"""
        extra_body: dict[str, object] = {}
        if self._settings.provider == "deepseek":
            if self._settings.enable_thinking is not None:
                extra_body["thinking"] = {"type": "enabled" if self._settings.enable_thinking else "disabled"}
        else:
            if self._settings.enable_thinking is not None:
                extra_body["enable_thinking"] = self._settings.enable_thinking
            if self._settings.thinking_budget is not None:
                extra_body["thinking_budget"] = self._settings.thinking_budget
        return extra_body or None

    async def _read(
        self, call: _Call, messages: Sequence[ChatCompletionMessageParam], tools: Sequence[ChatCompletionToolParam],
        on_text: Callable[[str], Awaitable[None]] | None, response_format: ResponseFormat | Omit,
    ) -> Completion:
        loop = asyncio.get_running_loop()
        call.check_deadline()
        extra_body = self._vendor_extra_body()
        response = await call.resources.enter_async_context(self._client.chat.completions.with_streaming_response.create(
            model=self._settings.model, messages=messages, tools=tools or omit, response_format=response_format,
            stream=True, stream_options={"include_usage": True},
            max_tokens=DEMO_OUTPUT_TOKENS if self._demo else omit,
            max_completion_tokens=omit if self._demo else self._settings.max_output_tokens, timeout=call.budget,
            extra_headers={"OpenAI-Organization": omit, "OpenAI-Project": omit},
            extra_body=extra_body,
        ))
        call.check_stopped()
        # identity 实体直接读取 HTTPX stream，关闭交给 SDK 上下文。
        # aiter_bytes() 会在 finally 中关闭响应，可能覆盖读取本身的异常。
        raw = response.http_response
        chunks = await call.resources.enter_async_context(aclosing(_response_chunks(raw)))
        events = await call.resources.enter_async_context(aclosing(_events(raw, chunks, call.check_stopped)))
        async for event in events:
            call.check_stopped()
            call.check_deadline()
            if event == b"[DONE]":
                return call.state.complete(loop.time() - call.started)
            text = call.state.add(_json_object(event.decode("utf-8")), loop.time() - call.started)
            if text and on_text is not None:
                call.check_deadline()
                await on_text(text)
                call.check_stopped()
            call.check_deadline()
        raise ProviderError(ProviderErrorCode.PROTOCOL, usage=call.state.usage)

    async def _observe_request(self, request: httpx2.Request) -> None:
        call = self._call
        assert call is not None
        call.check_stopped()
        call.check_deadline()
        if self._demo and len(request.content) > DEMO_REQUEST_BYTES:
            raise ProviderError(ProviderErrorCode.INVALID_PARAMETERS)
        before_transport = getattr(call, "before_transport", None)
        if before_transport is not None:
            # 跨 Worker 持久化派发门禁：仅在本地预检全部通过、即将进入 HTTP 传输层前申请派发租约。
            # 若门禁拒绝或不可达，必须 fail-closed，不向供应商发送任何 HTTP 请求。
            try:
                remote_seq = await before_transport()
            except ProviderError:
                raise
            except Exception:
                raise ProviderError(ProviderErrorCode.INVALID_PARAMETERS) from None
        else:
            remote_seq = None
        if self._demo:
            if call.dispatch:
                raise ProviderError(ProviderErrorCode.INVALID_PARAMETERS)
            call.dispatch = self._demo.claim_chat()
            if not call.dispatch:
                raise ProviderError(ProviderErrorCode.INVALID_PARAMETERS)
            self._transport_dispatch_count += 1
            call.transport_dispatch_seq = remote_seq if remote_seq is not None else call.dispatch
        else:
            self._transport_dispatch_count += 1
            call.transport_dispatch_seq = remote_seq if remote_seq is not None else self._transport_dispatch_count
        # 通过预检后即将进入 HTTP 传输层尝试；不代表供应商已接收请求或发生最终扣款。
        call.transport_dispatched = True
        if self._uses_httpcore:
            call.core_request_started = True
            request.extensions["trace"] = call.trace_httpcore

    async def _check_response(self, response: httpx2.Response) -> None:
        # 在 SDK 读取非 2xx 响应之前解析有界错误体，先记录主错误再进入清理。
        call = self._call
        assert call is not None
        call.response_seen = True
        call.check_stopped()
        if response.is_success:
            return
        async with AsyncExitStack() as stream:
            envelope = None
            if _identity_encoding(response):
                body = bytearray()
                chunks = await stream.enter_async_context(aclosing(_response_chunks(response)))
                try:
                    async for chunk in chunks:
                        call.check_stopped()
                        if len(chunk) > MAX_ERROR_BYTES - len(body):
                            break
                        body.extend(chunk)
                    else:
                        envelope = _error_envelope(body)
                except Exception as error:
                    result = call.failure(error)
                    call.publish(result)
                    raise _HTTPRejection(result.code) from None
            code = _error_code(response.status_code, envelope)
            call.publish(ProviderError(code))
        raise _HTTPRejection(code)


def _provider_error(error: BaseException, usage: Usage) -> ProviderError:
    # 仅保留分类，避免传播 SDK 异常中的响应、请求或凭据。
    if isinstance(error, ProviderError):
        return error
    if isinstance(error, (TimeoutError, APITimeoutError, httpx2.TimeoutException, httpcore2.TimeoutException)):
        return ProviderError(ProviderErrorCode.TIMEOUT, usage=usage)
    if isinstance(error, (APIConnectionError, httpx2.NetworkError, httpx2.ProxyError,
                          httpcore2.NetworkError, httpcore2.ProxyError)):
        return ProviderError(ProviderErrorCode.NETWORK, usage=usage)
    return ProviderError(ProviderErrorCode.PROTOCOL, usage=usage)


def _httpcore_error_before_close(error: BaseException, *, tls: bool = False) -> Exception | None:
    # 有界检查包装链，显式映射的同一个异常不能当作关闭前的另一故障。
    for _ in range(8):
        cause = error.__cause__
        primary = error.__context__
        if primary is not cause and primary is not error:
            if isinstance(primary, (httpcore2.TimeoutException, httpcore2.NetworkError, httpcore2.ProtocolError)):
                return primary
            if (tls and isinstance(primary, ssl.SSLError)
                    and not isinstance(primary, (ssl.SSLWantReadError, ssl.SSLWantWriteError))):
                return primary
        if cause is None or cause is error:
            break
        error = cause
    return None
