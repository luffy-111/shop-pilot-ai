"""J01 建流前处理；本批不注册成功路由，也不生成 SSE 响应。"""

import asyncio
import json
import re
from collections.abc import Iterable
from contextlib import aclosing
from datetime import datetime, timezone
from typing import Literal, overload
from uuid import uuid4

from starlette.requests import Request
from starlette.responses import JSONResponse

from app.execution.execution_orchestrator import ExecutionDeadlineExceeded, ExecutionOrchestrator, PreparedExecution
from app.execution.execution_registry import AdmissionRejected
from app.core.internal_auth import InternalServiceAuth, ServiceAuthenticationError
from app.core.settings import WorkerMode
from app.clients.p01_client import P01ProtocolError, P01Rejected, P01Uncertain
from app.semantics.trusted_context import ContextJ01Request
from app.schemas import J01Request, valid_request_id


_MAX_BODY_BYTES = 1_048_576
BODY_READ_TIMEOUT_SECONDS = 10.0


class _RequestRejected(ValueError):
    def __init__(self, status: int, code: str, *, close_connection=False):
        self.status = status
        self.code = code
        self.close_connection = close_connection


@overload
def _single(headers: Iterable[tuple[bytes, bytes]], name: bytes, *, required: Literal[True] = True) -> str: ...


@overload
def _single(headers: Iterable[tuple[bytes, bytes]], name: bytes, *, required: Literal[False]) -> str | None: ...


def _single(headers: Iterable[tuple[bytes, bytes]], name: bytes, *, required: bool = True) -> str | None:
    values = [value for key, value in headers if key.lower() == name]
    if len(values) > 1:
        raise _RequestRejected(400, "PARAM_INVALID")
    if not values:
        if required:
            raise _RequestRejected(400, "PARAM_INVALID")
        return None
    value = values[0]
    if any(byte < 32 or byte > 126 for byte in value):
        raise _RequestRejected(400, "PARAM_INVALID")
    return value.decode("ascii")


def _accepts_events(value):
    matches = []
    for item in value.split(","):
        parts = [part.strip().lower() for part in item.split(";")]
        media, quality = parts[0], 1.0
        for parameter in parts[1:]:
            if not re.fullmatch(r"q=(?:0(?:\.[0-9]{0,3})?|1(?:\.0{0,3})?)", parameter):
                return False
            quality = float(parameter[2:])
        if media in {"text/event-stream", "text/*", "*/*"}:
            matches.append(({"text/event-stream": 2, "text/*": 1, "*/*": 0}[media], quality))
    return bool(matches) and max(matches)[1] > 0


def _unique_object(pairs):
    value = {}
    for key, item in pairs:
        if key in value:
            raise ValueError("Duplicate JSON member")
        value[key] = item
    return value


async def _read_body(request):
    try:
        length = _single(request.scope["headers"], b"content-length", required=False)
        declared = None
        if length is not None:
            if not re.fullmatch(r"[0-9]+", length) or any(
                key.lower() == b"transfer-encoding" for key, _ in request.scope["headers"]
            ):
                raise ValueError("Invalid entity framing")
            declared = int(length)
            if declared > _MAX_BODY_BYTES:
                raise ValueError("Entity too large")
    except ValueError:
        raise _RequestRejected(400, "PARAM_INVALID", close_connection=True) from None

    body = bytearray()
    loop = asyncio.get_running_loop()
    deadline = loop.time() + BODY_READ_TIMEOUT_SECONDS
    try:
        # 整段读取共用一个截止点；取消先结束 receive 和生成器，再转换超时响应。
        async with asyncio.timeout_at(deadline):
            async with aclosing(request.stream()) as stream:
                async for chunk in stream:
                    if loop.time() >= deadline:
                        raise TimeoutError
                    # 先计量再追加；超限不解码、不解析，也不排空后续实体。
                    if len(chunk) > _MAX_BODY_BYTES - len(body):
                        raise _RequestRejected(400, "PARAM_INVALID", close_connection=True)
                    body.extend(chunk)
    except TimeoutError:
        raise _RequestRejected(500, "INTERNAL_ERROR", close_connection=True) from None
    if declared is not None and len(body) != declared:
        raise _RequestRejected(400, "PARAM_INVALID", close_connection=True)
    return body


def _error(status, code, request_id, *, close_connection=False):
    headers = {"X-Request-ID": request_id}
    if close_connection:
        headers["Connection"] = "close"
    if status == 401:
        headers["WWW-Authenticate"] = 'ServiceKey realm="internal"'
    if status == 405:
        # J01 和 P01 的冻结方法均为 POST，不转发不可信响应 Header。
        headers["Allow"] = "POST"
    return JSONResponse(
        status_code=status, headers=headers,
        content={
            "code": code, "message": "Internal agent request failed", "data": None,
            "timestamp": datetime.now(timezone.utc).isoformat(timespec="milliseconds").replace("+00:00", "Z"),
            "requestId": request_id,
        },
    )


class J01Preflight:
    def __init__(self, authentication: InternalServiceAuth, orchestrator: ExecutionOrchestrator):
        self._authentication = authentication
        self._orchestrator = orchestrator

    async def prepare(
        self, request: Request, *, receiver, resources=None, before_p01=None, on_error=None,
        wait_on_cancel=True, worker_mode: WorkerMode = WorkerMode.MOCK, sse_request_profile: str | None = None,
    ) -> PreparedExecution | JSONResponse:
        error_id = str(uuid4())
        grant = body = payload = None
        failure = None
        close_connection = False
        try:
            headers = request.scope["headers"]
            # 显式检查原始 Header；认证通过前绝不读取 Body。
            key = _single(headers, b"x-service-key", required=False)
            try:
                self._authentication.verify_java_to_python(key)
            finally:
                key = None
            if request.method != "POST":
                raise _RequestRejected(405, "METHOD_NOT_ALLOWED")
            if _single(headers, b"x-shoppilot-worker-mode") != worker_mode:
                raise _RequestRejected(502, "UPSTREAM_PROTOCOL_ERROR", close_connection=True)
            if _single(headers, b"x-shoppilot-internal-sse", required=False) != sse_request_profile:
                raise _RequestRejected(502, "UPSTREAM_PROTOCOL_ERROR", close_connection=True)
            media = _single(headers, b"content-type")
            parts = [part.strip().lower() for part in media.split(";")]
            if parts[0] != "application/json" or any(
                part not in {'charset=utf-8', 'charset="utf-8"'} for part in parts[1:]
            ):
                raise _RequestRejected(415, "REQUEST_MEDIA_TYPE_UNSUPPORTED")
            if not _accepts_events(_single(headers, b"accept")):
                raise _RequestRejected(406, "NOT_ACCEPTABLE")
            execution_request_id = _single(headers, b"x-request-id")
            if not valid_request_id(execution_request_id):
                raise _RequestRejected(400, "PARAM_INVALID")
            grant = _single(headers, b"x-execution-grant")
            if re.fullmatch(r"[A-Za-z0-9_-]{43}", grant) is None:
                raise _RequestRejected(400, "PARAM_INVALID")
            body = await _read_body(request)
            try:
                model = ContextJ01Request if sse_request_profile == "p11-context-v1" else J01Request
                payload = model.model_validate(json.loads(body.decode("utf-8"), object_pairs_hook=_unique_object))
            except (ValueError, TypeError):
                raise _RequestRejected(400, "PARAM_INVALID") from None
            body = None
            return await self._orchestrator.prepare(
                payload, grant=grant, request_id=execution_request_id, receiver=receiver, resources=resources,
                before_p01=before_p01, on_error=on_error, wait_on_cancel=wait_on_cancel,
            )
        except ServiceAuthenticationError:
            failure = (401, "SERVICE_AUTH_FAILED", error_id)
        except _RequestRejected as error:
            failure = (error.status, error.code, error_id)
            # 未读完的 HTTP/1.x 实体不参与连接复用；不通过排空 Body 证明清理。
            close_connection = error.close_connection and request.scope.get("http_version", "1.1") in {"1.0", "1.1"}
        except P01Rejected as error:
            failure = (error.status_code, error.code, error.request_id)
        except P01ProtocolError:
            failure = (502, "UPSTREAM_PROTOCOL_ERROR", error_id)
        except P01Uncertain:
            failure = (500, "INTERNAL_ERROR", error_id)
        except AdmissionRejected as error:
            failure = (error.status_code, error.code, error_id)
        except ExecutionDeadlineExceeded:
            failure = (504, "AGENT_TIMEOUT", error_id)
        except Exception:
            failure = (500, "INTERNAL_ERROR", error_id)
        finally:
            grant = body = payload = None
        # 不返回原始验证错误、请求字段、Java message/data 或底层异常链。
        return _error(*failure, close_connection=close_connection)


class J01Endpoint:
    """直接保留 ASGI 接口，所有方法均经过前置服务的五字段错误处理。"""

    async def __call__(self, scope, receive, send):
        await scope["app"].state.sse_transport(scope, receive, send)
