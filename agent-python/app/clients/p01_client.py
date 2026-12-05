import re

import httpx
from pydantic import ValidationError

from app.core.internal_auth import InternalServiceAuth
from app.schemas import P01Context, P01ErrorResponse, P01Request, P01Response, valid_request_id
from app.semantics.trusted_context import ContextP01Response


# 仅认可 Java P01 及其全局异常处理器已经定义的状态/错误码配对。
_P01_REJECTION_CODES_BY_STATUS = {
    400: frozenset({"PARAM_INVALID"}),
    401: frozenset({"SERVICE_AUTH_FAILED"}),
    403: frozenset({"EXECUTION_GRANT_INVALID", "EXECUTION_SCOPE_DENIED", "ACCOUNT_DISABLED"}),
    404: frozenset({"RESOURCE_NOT_FOUND"}),
    405: frozenset({"METHOD_NOT_ALLOWED"}),
    406: frozenset({"NOT_ACCEPTABLE"}),
    413: frozenset({"FILE_TOO_LARGE"}),
    415: frozenset({"REQUEST_MEDIA_TYPE_UNSUPPORTED"}),
    500: frozenset({"INTERNAL_ERROR"}),
    503: frozenset({"AUTH_STATE_UNAVAILABLE", "DATA_SERVICE_UNAVAILABLE"}),
}


class P01Uncertain(RuntimeError):
    """未取得可信授权结果；调用方不得自动重试。"""


class P01ProtocolError(P01Uncertain):
    pass


class P01Rejected(RuntimeError):
    def __init__(self, status_code: int, code: str, request_id: str) -> None:
        super().__init__("P01 explicitly rejected the request")
        self.status_code = status_code
        self.code = code
        self.request_id = request_id


class P01Client:
    def __init__(self, client: httpx.AsyncClient, authentication: InternalServiceAuth) -> None:
        self._client = client
        self._authentication = authentication

    async def fetch_context(self, request: P01Request, *, grant: str, request_id: str,
                            context_profile: bool = False) -> P01Context:
        if not valid_request_id(request_id):
            raise ValueError("A canonical execution requestId is required")
        if not isinstance(grant, str) or re.fullmatch(r"[A-Za-z0-9_-]{43}", grant) is None:
            raise ValueError("An opaque execution Grant is required")
        try:
            response = await self._client.post(
                "/internal/v1/agent/context",
                headers={
                    "Content-Type": "application/json",
                    "X-Service-Key": self._authentication.python_to_java_credential(),
                    "X-Execution-Grant": grant,
                    "X-Request-ID": request_id,
                    **({"X-ShopPilot-Internal-SSE": "p11-context-v1"} if context_profile else {}),
                },
                json=request.model_dump(),
                follow_redirects=False,
            )
        except httpx.RequestError:
            # 不传播可能附带请求头或响应内容的底层异常。
            raise P01Uncertain("P01 network result is uncertain") from None
        if response.headers.get("content-type", "").split(";", 1)[0].strip().lower() != "application/json":
            raise P01ProtocolError("Invalid P01 response")
        try:
            if response.status_code == 200:
                headers = response.headers.get_list("X-ShopPilot-Internal-SSE")
                if headers != (["p11-context-v1"] if context_profile else []):
                    raise P01ProtocolError("P01 profile mismatch")
                envelope = (ContextP01Response if context_profile else P01Response).model_validate_json(response.content)
                context = envelope.data
                if (
                    context.execution_id != request.execution_id
                    or context.conversation_id != request.conversation_id
                    or context.requestId != request_id
                    or response.headers.get("X-Request-ID") != request_id
                ):
                    raise P01ProtocolError("P01 execution binding mismatch")
                return context
            allowed_codes = _P01_REJECTION_CODES_BY_STATUS.get(response.status_code)
            if allowed_codes is not None:
                error = P01ErrorResponse.model_validate_json(response.content)
                if error.code not in allowed_codes:
                    raise P01ProtocolError("Invalid P01 error status/code pairing")
                response_request_id = response.headers.get("X-Request-ID")
                if not valid_request_id(response_request_id) or response_request_id != error.requestId:
                    raise P01ProtocolError("Invalid P01 error binding")
                raise P01Rejected(response.status_code, error.code, error.requestId)
        except ValidationError:
            raise P01ProtocolError("Invalid P01 response schema") from None
        raise P01ProtocolError("Unexpected P01 HTTP status")

