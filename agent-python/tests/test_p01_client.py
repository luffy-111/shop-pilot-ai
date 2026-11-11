import asyncio
import json
import logging

import httpx
import pytest

from app.internal_auth import InternalServiceAuth
from app.p01_client import P01Client, P01ProtocolError, P01Rejected, P01Uncertain
from app.schemas import P01Request
from app.settings import Settings


REQUEST_ID = "abcdefab-abcd-abcd-abcd-abcdefabcdef"
GRANT = "Ab_" + "x" * 40
REQUEST = P01Request(purpose="CHAT", execution_id="801", conversation_id="701")


def fetch(handler):
    async def run():
        async with httpx.AsyncClient(base_url="http://java.test", transport=httpx.MockTransport(handler)) as client:
            authentication = InternalServiceAuth(Settings("python-secret", "java-secret", "http://java.test"))
            return await P01Client(client, authentication).fetch_context(REQUEST, grant=GRANT, request_id=REQUEST_ID)
    return asyncio.run(run())


def reply(body, status=200):
    return httpx.Response(status, json=body, headers={"X-Request-ID": body["requestId"]})


def test_headers_body_and_java_context_are_preserved(success_response, caplog):
    calls = []
    caplog.set_level(logging.DEBUG)

    def handler(request):
        calls.append(request)
        assert str(request.url) == "http://java.test/internal/v1/agent/context"
        assert request.headers["Content-Type"] == "application/json"
        assert request.headers["X-Service-Key"] == "python-secret"
        assert request.headers["X-Execution-Grant"] == GRANT
        assert request.headers["X-Request-ID"] == REQUEST_ID
        assert json.loads(request.content) == {"purpose": "CHAT", "execution_id": "801", "conversation_id": "701"}
        return reply(success_response)

    context = fetch(handler)
    assert context.merchant_id == "1"
    assert context.user_id == "101"
    assert context.question == success_response["data"]["question"]
    assert len(calls) == 1
    assert GRANT not in caplog.text
    assert "python-secret" not in caplog.text
    assert "java-secret" not in caplog.text


@pytest.mark.parametrize("status,code", [
    (400, "PARAM_INVALID"), (401, "SERVICE_AUTH_FAILED"),
    (403, "EXECUTION_GRANT_INVALID"), (403, "EXECUTION_SCOPE_DENIED"), (503, "AUTH_STATE_UNAVAILABLE"),
])
def test_explicit_rejection_preserves_code_and_never_retries(status, code):
    calls = []
    error_id = "11111111-1111-1111-1111-111111111111"

    def handler(request):
        calls.append(request)
        return reply({"code": code, "message": "拒绝", "data": None,
                      "timestamp": "2026-11-11T02:00:00.123Z", "requestId": error_id}, status)

    with pytest.raises(P01Rejected) as error:
        fetch(handler)
    assert error.value.status_code == status
    assert error.value.code == code
    assert error.value.request_id == error_id
    assert len(calls) == 1


@pytest.mark.parametrize("failure", [httpx.ConnectError, httpx.ReadTimeout, httpx.ReadError, httpx.RemoteProtocolError, httpx.DecodingError])
def test_uncertain_network_result_never_retries_or_leaks(failure, caplog):
    calls = []

    def handler(request):
        calls.append(request)
        raise failure("private " + GRANT + " python-secret", request=request)

    with pytest.raises(P01Uncertain) as error:
        fetch(handler)
    assert len(calls) == 1
    assert GRANT not in str(error.value)
    assert "python-secret" not in str(error.value)
    assert GRANT not in caplog.text
    assert error.value.__suppress_context__


@pytest.mark.parametrize("binding", ["execution_id", "conversation_id", "requestId", "header"])
def test_success_must_match_requested_execution(success_response, binding):
    if binding in {"execution_id", "conversation_id"}:
        success_response["data"][binding] = "999"
    elif binding == "requestId":
        success_response["data"][binding] = success_response["requestId"] = "11111111-1111-1111-1111-111111111111"

    def handler(request):
        response = reply(success_response)
        if binding == "header":
            response.headers["X-Request-ID"] = "11111111-1111-1111-1111-111111111111"
        return response

    with pytest.raises(P01ProtocolError):
        fetch(handler)


@pytest.mark.parametrize("kind", ["extra", "html", "invalid-json", "redirect", "invalid-error"])
def test_untrusted_or_lost_response_is_not_an_explicit_authorization_result(success_response, kind, caplog):
    calls = []

    def handler(request):
        calls.append(request)
        if kind == "extra":
            success_response["data"]["debug"] = GRANT
            return reply(success_response)
        if kind == "html":
            return httpx.Response(200, text=GRANT)
        if kind == "invalid-json":
            return httpx.Response(200, content=GRANT, headers={"Content-Type": "application/json"})
        if kind == "redirect":
            return httpx.Response(307, headers={"Location": "http://other.test/", "Content-Type": "application/json"})
        return httpx.Response(503, json={"private": GRANT})

    with pytest.raises(P01ProtocolError) as error:
        fetch(handler)
    assert len(calls) == 1
    assert GRANT not in str(error.value)
    assert GRANT not in caplog.text
