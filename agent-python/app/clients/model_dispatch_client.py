"""跨 Worker 模型调用防重与派发状态客户端；调用 Java 内部持久化门禁。"""

import re
from dataclasses import dataclass
from typing import Literal, Protocol

import httpx

from app.core.internal_auth import InternalServiceAuth
from app.core.strict_json import parse_strict_json_object
from app.schemas import valid_request_id


CLAIM_PATH = "/internal/v1/agent/model-dispatches/claim"
DISPATCH_PATH = "/internal/v1/agent/model-dispatches/dispatch"
COMPLETE_PATH = "/internal/v1/agent/model-dispatches/complete"

DispatchStage = Literal["INTERPRET", "REVIEW", "AGENT", "EMBEDDING"]
CompleteStatus = Literal["NOT_DISPATCHED", "USAGE_VERIFIED", "BILLING_UNKNOWN"]


@dataclass(frozen=True, slots=True)
class ModelDispatchClaim:
    execution_id: str
    call_seq: int
    claim_token: str
    stage: DispatchStage
    limit: int
    remaining_calls: int


@dataclass(frozen=True, slots=True)
class ModelDispatchLease:
    execution_id: str
    call_seq: int
    transport_dispatch_seq: int


class ModelDispatchRejected(RuntimeError):
    """Java 门禁明确拒绝本次模型调用认领或派发（重复序号、额度耗尽、费用未知封锁或授权失效）。"""

    def __init__(self, status_code: int, code: str) -> None:
        super().__init__(f"Model dispatch rejected ({status_code}: {code})")
        self.status_code = status_code
        self.code = code


class ModelDispatchUnavailable(RuntimeError):
    """Java 门禁不可达或响应异常；调用方须 fail-closed，不得继续向供应商发起 HTTP 请求。"""


class ModelDispatchGuard(Protocol):
    async def claim(
        self, *, execution_id: str, request_id: str, grant: str, stage: DispatchStage,
        requested_call_seq: int | None = None,
    ) -> ModelDispatchClaim: ...

    async def mark_dispatched(
        self, *, execution_id: str, request_id: str, grant: str, call_seq: int, claim_token: str,
    ) -> ModelDispatchLease: ...

    async def complete(
        self, *, execution_id: str, request_id: str, grant: str, call_seq: int, claim_token: str,
        dispatch_status: CompleteStatus, prompt_tokens: int | None = None,
        completion_tokens: int | None = None, error_code: str | None = None,
    ) -> None: ...


class ModelDispatchClient:
    """复用 Python→Java 双向服务密钥与执行 Grant，向 Java MySQL 持久化门禁申请/推进模型调用状态。"""

    def __init__(self, client: httpx.AsyncClient, authentication: InternalServiceAuth) -> None:
        self._client = client
        self._authentication = authentication

    async def claim(
        self, *, execution_id: str, request_id: str, grant: str, stage: DispatchStage,
        requested_call_seq: int | None = None,
    ) -> ModelDispatchClaim:
        payload: dict[str, object] = {"stage": stage}
        if requested_call_seq is not None:
            payload["call_seq"] = requested_call_seq
        data = await self._post(CLAIM_PATH, request_id=request_id, grant=grant, body=payload)
        if (
            data.get("execution_id") != execution_id
            or type(data.get("call_seq")) is not int
            or not isinstance(data.get("claim_token"), str)
            or data.get("stage") != stage
            or (stage == "EMBEDDING" and (
                data["call_seq"] != 0 or data.get("limit") != 1 or data.get("remaining_calls") != 0
                or re.fullmatch(r"[0-9a-f]{32}", data["claim_token"]) is None
                or data.get("transport_dispatch_seq") is not None
                or data.get("billing_unknown") is not False or data.get("usage_verified") is not False
            ))
            or (stage != "EMBEDDING" and data["call_seq"] < 1)
            or data.get("dispatch_status") != "NOT_DISPATCHED"
            or data.get("transport_dispatched") is not False
            or type(data.get("limit")) is not int
            or type(data.get("remaining_calls")) is not int
        ):
            raise ModelDispatchUnavailable("Invalid claim response")
        return ModelDispatchClaim(
            execution_id=execution_id,
            call_seq=data["call_seq"],
            claim_token=data["claim_token"],
            stage=stage,
            limit=data["limit"],
            remaining_calls=data["remaining_calls"],
        )

    async def mark_dispatched(
        self, *, execution_id: str, request_id: str, grant: str, call_seq: int, claim_token: str,
    ) -> ModelDispatchLease:
        data = await self._post(
            DISPATCH_PATH,
            request_id=request_id,
            grant=grant,
            body={"call_seq": call_seq, "claim_token": claim_token},
        )
        if (
            data.get("execution_id") != execution_id
            or type(data.get("call_seq")) is not int or data["call_seq"] != call_seq
            or (call_seq == 0 and (
                data.get("transport_dispatch_seq") != 0
                or data.get("billing_unknown") is not False or data.get("usage_verified") is not False
            ))
            or type(data.get("transport_dispatch_seq")) is not int
            or data.get("dispatch_status") != "DISPATCHED"
            or data.get("transport_dispatched") is not True
        ):
            raise ModelDispatchUnavailable("Invalid dispatch response")
        return ModelDispatchLease(
            execution_id=execution_id,
            call_seq=call_seq,
            transport_dispatch_seq=data["transport_dispatch_seq"],
        )

    async def complete(
        self, *, execution_id: str, request_id: str, grant: str, call_seq: int, claim_token: str,
        dispatch_status: CompleteStatus, prompt_tokens: int | None = None,
        completion_tokens: int | None = None, error_code: str | None = None,
    ) -> None:
        payload: dict[str, object] = {
            "call_seq": call_seq,
            "claim_token": claim_token,
            "dispatch_status": dispatch_status,
        }
        if prompt_tokens is not None:
            payload["prompt_tokens"] = prompt_tokens
        if completion_tokens is not None:
            payload["completion_tokens"] = completion_tokens
        if error_code is not None:
            payload["error_code"] = error_code
        data = await self._post(COMPLETE_PATH, request_id=request_id, grant=grant, body=payload)
        if (
            data.get("execution_id") != execution_id
            or type(data.get("call_seq")) is not int or data["call_seq"] != call_seq
            or data.get("dispatch_status") != dispatch_status
            or (call_seq == 0 and dispatch_status != "NOT_DISPATCHED" and (
                data.get("transport_dispatched") is not True
                or type(data.get("transport_dispatch_seq")) is not int or data["transport_dispatch_seq"] != 0
                or data.get("billing_unknown") is not (dispatch_status == "BILLING_UNKNOWN")
                or data.get("usage_verified") is not (dispatch_status == "USAGE_VERIFIED")
            ))
        ):
            raise ModelDispatchUnavailable("Invalid complete response")

    async def _post(self, path: str, *, request_id: str, grant: str, body: dict[str, object]) -> dict[str, object]:
        if not valid_request_id(request_id) or not isinstance(grant, str) or re.fullmatch(r"[A-Za-z0-9_-]{43}", grant) is None:
            raise ModelDispatchRejected(403, "EXECUTION_GRANT_INVALID")
        try:
            response = await self._client.post(
                path,
                headers={
                    "Content-Type": "application/json",
                    "X-Service-Key": self._authentication.python_to_java_credential(),
                    "X-Execution-Grant": grant,
                    "X-Request-ID": request_id,
                },
                json=body,
                follow_redirects=False,
            )
        except httpx.RequestError:
            raise ModelDispatchUnavailable("Model dispatch guard unreachable") from None
        if response.headers.get("content-type", "").split(";", 1)[0].strip().lower() != "application/json":
            raise ModelDispatchUnavailable("Invalid guard content-type")
        try:
            envelope = parse_strict_json_object(response.content.decode("utf-8"))
        except (ValueError, UnicodeError, RecursionError):
            raise ModelDispatchUnavailable("Invalid guard JSON") from None
        code = envelope.get("code")
        if response.status_code == 200 and code == "OK" and isinstance(envelope.get("data"), dict):
            if response.headers.get("X-Request-ID") != request_id or envelope.get("requestId") != request_id:
                raise ModelDispatchUnavailable("Guard requestId mismatch")
            return envelope["data"]
        if response.status_code in {400, 401, 403, 409} and isinstance(code, str):
            raise ModelDispatchRejected(response.status_code, code)
        raise ModelDispatchUnavailable(f"Guard failed with status {response.status_code}")
