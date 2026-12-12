"""Python → Java P02 销售统计客户端。"""

import asyncio
import json
import logging
import math
import re
from collections.abc import Callable
from contextlib import aclosing
from contextvars import ContextVar
from dataclasses import dataclass
from datetime import date
from enum import StrEnum
from typing import Annotated, Literal

import httpcore
import httpx
from pydantic import AfterValidator, Field, model_validator

from app.core.internal_auth import InternalServiceAuth
from app.schemas import P01Context, P01ErrorResponse, RequestId, StrictModel, UtcTime, valid_request_id
from app.schemas import valid_p02_interval as valid_p02_interval


_PATH = "/internal/v1/tools/sales-summary"
MAX_REQUEST_BYTES = 1024
MAX_RESPONSE_BYTES = 128 * 1024
_RESPONSE_CLOSE_SECONDS = 1.0
_in_p02 = ContextVar("in_p02", default=False)
_logger = logging.getLogger(__name__)


def _allow_http_log(_record: logging.LogRecord) -> bool:
    return not _in_p02.get()


# HTTP Core 的调试追踪可能包含原始响应头。
for _name in ("httpx", "httpcore.connection", "httpcore.http11", "httpcore.http2", "httpcore.proxy", "httpcore.socks"):
    logging.getLogger(_name).addFilter(_allow_http_log)


class P02Request(StrictModel):
    tool_call_id: Annotated[str, Field(min_length=1, max_length=64)]
    start_time: UtcTime
    end_time: UtcTime
    time_zone: Literal["Asia/Shanghai"]

    @model_validator(mode="after")
    def validate_interval(self) -> "P02Request":
        if not valid_p02_interval(self.start_time, self.end_time):
            raise ValueError("Invalid P02 interval")
        return self


def _business_date(value: str) -> str:
    date.fromisoformat(value)
    return value


_BusinessDate = Annotated[str, Field(pattern=r"^[0-9]{4}-[0-9]{2}-[0-9]{2}$"), AfterValidator(_business_date)]
_Amount = Annotated[str, Field(pattern=r"^(0|[1-9][0-9]*)\.[0-9]{2}$")]
_OrderCount = Annotated[str, Field(pattern=r"^(0|[1-9][0-9]*)$")]


class P02Interval(StrictModel):
    start_time: UtcTime
    end_time: UtcTime
    time_zone: Literal["Asia/Shanghai"]
    boundary: Literal["[start,end)"]


class P02DailySales(StrictModel):
    business_date: _BusinessDate
    sales_amount: _Amount
    paid_order_count: _OrderCount


class P02SalesSummary(StrictModel):
    interval: P02Interval
    currency: Literal["CNY"]
    basis: Literal["PAID_AT_GROSS"]
    sales_amount: _Amount
    paid_order_count: _OrderCount
    has_data: bool
    daily: Annotated[list[P02DailySales], Field(min_length=1, max_length=368)]

    @model_validator(mode="after")
    def validate_presence(self) -> "P02SalesSummary":
        if self.has_data != (self.paid_order_count != "0") or (not self.has_data and self.sales_amount != "0.00"):
            raise ValueError("Invalid P02 data presence")
        previous = None
        for row in self.daily:
            day = date.fromisoformat(row.business_date).toordinal()
            if previous is not None and day != previous + 1:
                raise ValueError("Invalid P02 daily order")
            if row.paid_order_count == "0" and row.sales_amount != "0.00":
                raise ValueError("Invalid P02 empty daily row")
            previous = day
        if self.has_data != any(row.paid_order_count != "0" for row in self.daily):
            raise ValueError("Invalid P02 daily presence")
        return self


class _P02Success(StrictModel):
    code: Literal["OK"]
    message: str
    data: P02SalesSummary
    timestamp: UtcTime
    requestId: RequestId


class P02FailureKind(StrEnum):
    INVALID_REQUEST = "invalid_request"
    AUTHORIZATION = "authorization"
    REJECTED = "rejected"
    UNAVAILABLE = "unavailable"
    TIMEOUT = "timeout"
    PROTOCOL = "protocol"
    CLEANUP_UNCONFIRMED = "cleanup_unconfirmed"


class P02Error(RuntimeError):
    """只暴露固定错误分类。response_closed 为 True、False 或暂无关闭证据的 None。"""

    def __init__(self, kind: P02FailureKind, *, code: str | None = None, status_code: int | None = None) -> None:
        super().__init__(f"P02 sales summary failed ({kind.value})")
        self.kind = kind
        self.code = code
        self.status_code = status_code
        self.response_closed: bool | None = None


_ERRORS = {
    400: (P02FailureKind.INVALID_REQUEST, {"PARAM_INVALID"}),
    401: (P02FailureKind.AUTHORIZATION, {"SERVICE_AUTH_FAILED"}),
    403: (P02FailureKind.AUTHORIZATION, {"EXECUTION_GRANT_INVALID", "EXECUTION_SCOPE_DENIED", "ACCOUNT_DISABLED"}),
    409: (P02FailureKind.REJECTED, {"STATISTICS_POLICY_UNCONFIRMED"}),
    500: (P02FailureKind.UNAVAILABLE, {"INTERNAL_ERROR"}),
    503: (P02FailureKind.UNAVAILABLE, {"AUTH_STATE_UNAVAILABLE", "DATA_SERVICE_UNAVAILABLE"}),
    504: (P02FailureKind.TIMEOUT, {"TOOL_TIMEOUT"}),
}


class P02ConnectionState(StrEnum):
    NOT_ESTABLISHED = "not_established"
    ESTABLISHED = "established"
    UNKNOWN = "unknown"


@dataclass
class P02CloseReceipt:
    """当前工具请求的关闭证据，由运行中的调用和 Registry 观察者交接。"""

    closing: bool = False
    confirmed: bool | None = None
    connection: P02ConnectionState = P02ConnectionState.NOT_ESTABLISHED

    @property
    def releasable(self) -> bool:
        return self.confirmed is True or self.connection is P02ConnectionState.NOT_ESTABLISHED

    def observe_transport(self, event: str, error: BaseException | None) -> None:
        if event in {"connection.connect_tcp.complete", "http11.send_request_headers.started",
                     "http2.send_request_headers.started"}:
            self.connection = P02ConnectionState.ESTABLISHED
        elif self.connection is not P02ConnectionState.ESTABLISHED:
            if event == "connection.connect_tcp.started":
                self.connection = P02ConnectionState.UNKNOWN
            elif event == "connection.connect_tcp.failed" and isinstance(
                error, (httpcore.ConnectError, httpcore.ConnectTimeout),
            ):
                # 直连后端的 TCP 调用已失败退出，未交付流。TLS 和读写异常不会进入此分支。
                self.connection = P02ConnectionState.NOT_ESTABLISHED


class P02Client:
    """接收受信任生命周期创建的 HTTP 客户端，单次调用仅持有自己的响应。"""

    def __init__(self, client: httpx.AsyncClient, authentication: InternalServiceAuth) -> None:
        origin = client.base_url
        if (origin.scheme not in {"http", "https"} or not origin.host or origin.path not in {"", "/"}
                or origin.username or origin.password or origin.query or origin.fragment or origin.port == 0):
            raise ValueError("A valid Java internal service origin is required")
        self._client = client
        self._url = origin.copy_with(path=_PATH, query=None, fragment=None)
        self._authentication = authentication

    async def fetch_sales_summary(
        self, request: P02Request, *, context: P01Context, grant: str, remaining_seconds: float,
        on_dispatch: Callable[[], None] | None = None, close_receipt: P02CloseReceipt | None = None,
    ) -> P02SalesSummary:
        """context 和 grant 由可信运行时提供，remaining_seconds 来自当前执行预算。"""
        if isinstance(remaining_seconds, bool) or not isinstance(remaining_seconds, (int, float)):
            raise P02Error(P02FailureKind.INVALID_REQUEST, code="PARAM_INVALID")
        if not math.isfinite(remaining_seconds) or remaining_seconds <= 0:
            raise P02Error(P02FailureKind.TIMEOUT, code="TOOL_TIMEOUT")
        _execution_request_id(context, grant, "sales.read")
        body = None
        if type(request) is P02Request:
            try:
                body = P02Request.model_validate(dict(request)).model_dump()
            except ValueError:
                pass
        if body is None:
            raise P02Error(P02FailureKind.INVALID_REQUEST, code="PARAM_INVALID")
        return await self._dispatch_tool(
            path=_PATH,
            body=body,
            required_action="sales.read",
            context=context,
            grant=grant,
            remaining_seconds=remaining_seconds,
            on_dispatch=on_dispatch,
            close_receipt=close_receipt,
            permit_request=request if getattr(context, "context_bound", False) else None,
            parser=lambda response, raw, req_id: _parse_response(response, raw, request, req_id),
        )

    async def call_business_tool(
        self,
        *,
        tool_name: str,
        tool_call_id: str,
        arguments: dict,
        context: P01Context,
        grant: str,
        remaining_seconds: float,
        on_dispatch: Callable[[], None] | None = None,
        close_receipt: P02CloseReceipt | None = None,
    ) -> dict:
        """通过统一安全 P02 HTTP 通道调用商品/订单只读工具，并严格校验 Java 返回信封与结构。"""
        from app.workers.tool_registry import DEFAULT_TOOL_REGISTRY
        spec = DEFAULT_TOOL_REGISTRY.get(tool_name)
        if spec is None or spec.java_path is None or spec.validate_arguments is None or spec.validate_result is None:
            raise P02Error(P02FailureKind.AUTHORIZATION, code="EXECUTION_SCOPE_DENIED")
        if not isinstance(tool_call_id, str) or not 1 <= len(tool_call_id) <= 64:
            raise P02Error(P02FailureKind.INVALID_REQUEST, code="PARAM_INVALID")
        try:
            canonical = spec.validate_arguments(arguments)
        except ValueError:
            raise P02Error(P02FailureKind.INVALID_REQUEST, code="PARAM_INVALID") from None
        body = {"tool_call_id": tool_call_id, **canonical}
        return await self._dispatch_tool(
            path=spec.java_path,
            body=body,
            required_action=spec.required_action,
            context=context,
            grant=grant,
            remaining_seconds=remaining_seconds,
            on_dispatch=on_dispatch,
            close_receipt=close_receipt,
            permit_request=None,
            parser=lambda response, raw, req_id: _parse_business_tool_response(response, raw, req_id, spec.validate_result),
        )

    async def _dispatch_tool(
        self,
        *,
        path: str,
        body: dict,
        required_action: str,
        context: P01Context,
        grant: str,
        remaining_seconds: float,
        on_dispatch: Callable[[], None] | None,
        close_receipt: P02CloseReceipt | None,
        permit_request: P02Request | None,
        parser: Callable[[httpx.Response, bytes, str], object],
    ):
        if isinstance(remaining_seconds, bool) or not isinstance(remaining_seconds, (int, float)):
            raise P02Error(P02FailureKind.INVALID_REQUEST, code="PARAM_INVALID")
        if not math.isfinite(remaining_seconds) or remaining_seconds <= 0:
            raise P02Error(P02FailureKind.TIMEOUT, code="TOOL_TIMEOUT")
        loop = asyncio.get_running_loop()
        deadline = loop.time() + remaining_seconds
        request_id = _execution_request_id(context, grant, required_action)
        outbound = self._build_json_request(path, body, grant, request_id, remaining_seconds)

        response = None
        response_closed = None
        failure = None
        cancelled = None
        read_error = None
        close_failed = False
        close_completed = False
        close_budget = None
        reading = True
        task = asyncio.current_task()
        cancellations = task.cancelling()
        request_budget = asyncio.timeout_at(deadline)

        async def trace(event: str, info: dict) -> None:
            nonlocal read_error, close_failed, close_completed, close_budget
            if close_receipt is not None:
                close_receipt.observe_transport(event, info.get("exception"))
            if event == "http11.receive_response_body.failed":
                read_error = info["exception"]
            elif event == "http11.response_closed.started":
                # HTTP Core 在传播读取异常前会在当前任务中关闭响应。
                if close_receipt is None:
                    close_budget = asyncio.timeout(_RESPONSE_CLOSE_SECONDS)
                    await close_budget.__aenter__()
                else:
                    close_receipt.closing = True
                    if reading and not request_budget.expired():
                        request_budget.reschedule(None)
            elif event in {"http11.response_closed.complete", "http11.response_closed.failed"}:
                error = info.get("exception")
                close_failed |= error is not None
                close_completed |= event == "http11.response_closed.complete"
                budget, close_budget = close_budget, None
                if budget is not None:
                    await budget.__aexit__(type(error) if error is not None else None, error, None)

        outbound.extensions["trace"] = trace
        token = _in_p02.set(True)
        try:
            async with request_budget:
                if permit_request is not None:
                    outbound.headers["X-ShopPilot-Dispatch-Attempt"] = await self._context_permit(
                        permit_request, grant, request_id, remaining_seconds,
                    )
                if loop.time() >= deadline:
                    raise TimeoutError
                if on_dispatch is not None:
                    on_dispatch()
                if close_receipt is not None:
                    close_receipt.connection = P02ConnectionState.UNKNOWN
                response = await self._client.send(outbound, stream=True, auth=None, follow_redirects=False)
                if close_receipt is not None:
                    close_receipt.connection = P02ConnectionState.ESTABLISHED
                result = parser(response, await _read_body(response), request_id)
        except asyncio.CancelledError as error:
            cancelled = error
            failure = P02Error(P02FailureKind.UNAVAILABLE)
        except P02Error as error:
            failure = error
        except httpx.TimeoutException:
            failure = P02Error(P02FailureKind.TIMEOUT, code="TOOL_TIMEOUT")
        except TimeoutError:
            if close_failed and not request_budget.expired():
                failure = P02Error(P02FailureKind.CLEANUP_UNCONFIRMED)
            else:
                failure = P02Error(P02FailureKind.TIMEOUT, code="TOOL_TIMEOUT")
        except (httpx.ProtocolError, httpx.DecodingError, httpx.StreamError, ValueError, RecursionError):
            failure = P02Error(P02FailureKind.PROTOCOL)
        except (httpx.RequestError, OSError):
            failure = P02Error(P02FailureKind.UNAVAILABLE)
        finally:
            reading = False
            try:
                if response is not None:
                    if close_receipt is not None:
                        close_receipt.closing = True
                    response_closed = await _close_response(response, bounded=close_receipt is None)
                elif close_receipt is not None and close_completed:
                    response_closed = True
                if close_failed:
                    response_closed = False
                if close_receipt is not None:
                    close_receipt.confirmed = response_closed
                if response_closed is False:
                    _logger.warning("P02 response cleanup unconfirmed")
            finally:
                _in_p02.reset(token)

        # 请求和清理超时退出时会撤销各自的取消计数，剩下的是调用方的取消。
        if task.cancelling() > cancellations:
            if cancelled is not None:
                raise cancelled
            if isinstance(read_error, asyncio.CancelledError) and not request_budget.expired():
                raise read_error
            raise asyncio.CancelledError
        if isinstance(read_error, httpcore.ProtocolError):
            failure = P02Error(P02FailureKind.PROTOCOL)
        elif isinstance(read_error, (httpcore.NetworkError, OSError)):
            failure = P02Error(P02FailureKind.UNAVAILABLE)
        elif (isinstance(read_error, httpcore.TimeoutException) or request_budget.expired()
              or (failure is None and loop.time() >= deadline)):
            failure = P02Error(P02FailureKind.TIMEOUT, code="TOOL_TIMEOUT")
        elif close_failed and isinstance(read_error, asyncio.CancelledError):
            failure = P02Error(P02FailureKind.CLEANUP_UNCONFIRMED)
        elif failure is None and not response_closed:
            failure = P02Error(P02FailureKind.CLEANUP_UNCONFIRMED)
        if failure is not None:
            failure.response_closed = response_closed
            raise failure
        return result

    def _build_json_request(self, path: str, body: dict, grant: str, request_id: str, timeout: float) -> httpx.Request:
        key = self._authentication.python_to_java_credential()
        if not key or key.strip() != key or any(not 32 <= ord(char) <= 126 for char in key):
            raise P02Error(P02FailureKind.AUTHORIZATION, code="SERVICE_AUTH_FAILED")
        try:
            url = self._url.copy_with(path=path, query=None, fragment=None)
            # 显式 Request 隔离共享客户端的默认 Authorization、Cookie 与 Query。
            outbound = httpx.Request("POST", url, json=body, headers={
                "X-Service-Key": key,
                "X-Execution-Grant": grant,
                "X-Request-ID": request_id,
                "Content-Type": "application/json",
                "Accept": "application/json",
                "Accept-Encoding": "identity",
            }, extensions={"timeout": httpx.Timeout(timeout).as_dict()})
        except ValueError:
            pass
        else:
            if len(outbound.content) <= MAX_REQUEST_BYTES:
                return outbound
        raise P02Error(P02FailureKind.INVALID_REQUEST, code="PARAM_INVALID")

    def _build_request(self, request: P02Request, grant: str, request_id: str, timeout: float) -> httpx.Request:
        if type(request) is not P02Request:
            raise P02Error(P02FailureKind.INVALID_REQUEST, code="PARAM_INVALID")
        body = P02Request.model_validate(dict(request)).model_dump()
        return self._build_json_request(_PATH, body, grant, request_id, timeout)

    async def _context_permit(self, request: P02Request, grant: str, request_id: str, timeout: float) -> str:
        outbound = self._build_request(request, grant, request_id, timeout)
        outbound.url = self._url.copy_with(path=_PATH + "/permit")
        response = await self._client.send(outbound, stream=True, auth=None, follow_redirects=False)
        try:
            payload = json.loads((await _read_body(response)).decode("utf-8"),
                                 object_pairs_hook=_unique_object, parse_constant=_invalid_constant)
            if (response.status_code != 200 or type(payload) is not dict
                    or payload.keys() != {"code", "message", "data", "timestamp", "requestId"}
                    or payload["code"] != "OK" or payload["requestId"] != request_id
                    or response.headers.get_list("x-request-id") != [request_id]
                    or type(payload["data"]) is not dict or payload["data"].keys() != {"attempt_id"}):
                raise P02Error(P02FailureKind.AUTHORIZATION, code="EXECUTION_SCOPE_DENIED")
            attempt = payload["data"]["attempt_id"]
            if not valid_request_id(attempt):
                raise P02Error(P02FailureKind.PROTOCOL)
            return attempt
        finally:
            if not await _close_response(response):
                raise P02Error(P02FailureKind.CLEANUP_UNCONFIRMED)


def _execution_request_id(context: P01Context, grant: str, required_action: str = "sales.read") -> str:
    from app.semantics.trusted_context import ContextP01Context
    if type(context) in (P01Context, ContextP01Context) and isinstance(grant, str) and re.fullmatch(r"[A-Za-z0-9_-]{43}", grant):
        try:
            verified = type(context).model_validate(context.model_dump())
            if type(verified) is ContextP01Context:
                verified.verified_turn()
        except ValueError:
            pass
        else:
            if required_action in verified.allowed_actions:
                return verified.requestId
    raise P02Error(P02FailureKind.AUTHORIZATION, code="EXECUTION_GRANT_INVALID")


def _parse_business_tool_response(
    response: httpx.Response, raw: bytes, request_id: str, validate_result: Callable[[dict], dict],
) -> dict:
    try:
        payload = json.loads(raw.decode("utf-8"), object_pairs_hook=_unique_object, parse_constant=_invalid_constant)
    except (UnicodeDecodeError, ValueError):
        raise P02Error(P02FailureKind.PROTOCOL) from None
    if response.status_code == 200:
        if (type(payload) is not dict
                or payload.keys() != {"code", "message", "data", "timestamp", "requestId"}
                or payload["code"] != "OK" or payload["requestId"] != request_id
                or response.headers.get_list("x-request-id") != [request_id]
                or type(payload["data"]) is not dict):
            raise P02Error(P02FailureKind.PROTOCOL)
        try:
            return validate_result(payload["data"])
        except ValueError:
            raise P02Error(P02FailureKind.PROTOCOL) from None
    expected = _ERRORS.get(response.status_code)
    if expected is None:
        raise P02Error(P02FailureKind.PROTOCOL, status_code=response.status_code)
    try:
        error = P01ErrorResponse.model_validate(payload)
    except ValueError:
        raise P02Error(P02FailureKind.PROTOCOL, status_code=response.status_code) from None
    kind, codes = expected
    if error.code not in codes:
        raise P02Error(P02FailureKind.PROTOCOL, status_code=response.status_code)
    if response.headers.get_list("x-request-id") != [error.requestId]:
        raise P02Error(P02FailureKind.PROTOCOL, status_code=response.status_code)
    raise P02Error(kind, code=error.code, status_code=response.status_code)


async def _read_body(response: httpx.Response) -> bytes:
    media = response.headers.get_list("content-type")
    lengths = response.headers.get_list("content-length")
    if (len(media) != 1 or media[0].split(";", 1)[0].strip().lower() != "application/json"
            or response.headers.get("content-encoding", "identity").strip().lower() != "identity"
            or (lengths and (len(lengths) != 1 or not re.fullmatch(r"[0-9]+", lengths[0])
                             or int(lengths[0]) > MAX_RESPONSE_BYTES))):
        raise P02Error(P02FailureKind.PROTOCOL)
    if response.is_stream_consumed:
        if len(response.content) > MAX_RESPONSE_BYTES:
            raise P02Error(P02FailureKind.PROTOCOL)
        return response.content
    body = bytearray()
    # 让调用方在独立清理段确认关闭，避免读迭代器到达 EOF 时先关闭响应。
    async with aclosing(response.stream.__aiter__()) as chunks:
        async for chunk in chunks:
            if len(chunk) > MAX_RESPONSE_BYTES - len(body):
                raise P02Error(P02FailureKind.PROTOCOL)
            body.extend(chunk)
    return bytes(body)


def _parse_response(response: httpx.Response, body: bytes, request: P02Request, request_id: str) -> P02SalesSummary:
    response_ids = response.headers.get_list("x-request-id")
    if len(response_ids) != 1 or not valid_request_id(response_ids[0]):
        raise P02Error(P02FailureKind.PROTOCOL)
    payload = json.loads(body.decode("utf-8"), object_pairs_hook=_unique_object, parse_constant=_invalid_constant)
    if response.status_code == 200:
        envelope = _P02Success.model_validate(payload)
        interval = envelope.data.interval
        if (envelope.requestId == response_ids[0] == request_id and interval.start_time == request.start_time
                and interval.end_time == request.end_time and interval.time_zone == request.time_zone):
            return envelope.data
    elif response.status_code in _ERRORS:
        envelope = P01ErrorResponse.model_validate(payload)
        kind, codes = _ERRORS[response.status_code]
        if envelope.requestId == response_ids[0] and envelope.code in codes:
            raise P02Error(kind, code=envelope.code, status_code=response.status_code)
    raise P02Error(P02FailureKind.PROTOCOL)


def _unique_object(pairs: list[tuple[str, object]]) -> dict:
    result = dict(pairs)
    if len(result) != len(pairs):
        raise ValueError("Duplicate P02 JSON property")
    return result


def _invalid_constant(_value: str) -> object:
    raise ValueError("Invalid P02 JSON constant")


async def _close_response(response: httpx.Response, *, bounded: bool = True) -> bool:
    task = asyncio.current_task()
    cancellations = task.cancelling()
    try:
        async with asyncio.timeout(_RESPONSE_CLOSE_SECONDS if bounded else None):
            await response.aclose()
    except asyncio.CancelledError:
        if task.cancelling() > cancellations:
            raise
        return False
    except Exception:
        return False
    return True
