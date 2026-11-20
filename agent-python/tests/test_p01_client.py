import asyncio
import json
import logging

import httpx
import pytest

from app.core.internal_auth import InternalServiceAuth
from app.clients.p01_client import P01Client, P01ProtocolError, P01Rejected, P01Uncertain
from app.schemas import P01Request
from app.core.settings import Settings


REQUEST_ID = "abcdefab-abcd-abcd-abcd-abcdefabcdef"
GRANT = "Ab_" + "x" * 40
REQUEST = P01Request(purpose="CHAT", execution_id="801", conversation_id="701")


# 独立列出负责人批准的期望值，不从生产映射生成测试结果。
EXPECTED_REJECTIONS = (
    (400, "PARAM_INVALID"), (401, "SERVICE_AUTH_FAILED"),
    (403, "EXECUTION_GRANT_INVALID"), (403, "EXECUTION_SCOPE_DENIED"), (403, "ACCOUNT_DISABLED"),
    (404, "RESOURCE_NOT_FOUND"), (405, "METHOD_NOT_ALLOWED"), (406, "NOT_ACCEPTABLE"),
    (413, "FILE_TOO_LARGE"), (415, "REQUEST_MEDIA_TYPE_UNSUPPORTED"), (500, "INTERNAL_ERROR"),
    (503, "AUTH_STATE_UNAVAILABLE"), (503, "DATA_SERVICE_UNAVAILABLE"),
)


def error_body(code="AUTH_STATE_UNAVAILABLE"):
    return {"code": code, "message": "拒绝", "data": None, "timestamp": "2026-11-11T02:00:00.123Z",
            "requestId": "11111111-1111-1111-1111-111111111111"}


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


@pytest.mark.parametrize("status,code", EXPECTED_REJECTIONS)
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


@pytest.mark.parametrize("status,code", [
    (status, code) for status in range(400, 600) for _, code in EXPECTED_REJECTIONS
    if (status, code) not in EXPECTED_REJECTIONS
])
def test_every_unapproved_error_status_code_pair_is_uncertain(status, code):
    calls = []

    def handler(request):
        calls.append(request)
        return reply(error_body(code), status)

    with pytest.raises(P01ProtocolError) as error:
        fetch(handler)
    assert type(error.value) is P01ProtocolError
    assert isinstance(error.value, P01Uncertain)
    assert len(calls) == 1


@pytest.mark.parametrize("status", [400, 503])
@pytest.mark.parametrize("code", [
    "UNFROZEN_ERROR", "AUTH_REQUIRED", "LOGIN_FAILED", "MERCHANT_SCOPE_REQUIRED", "PERSISTENCE_FAILED",
    "AGENT_UNAVAILABLE", "INDEX_CONFIG_UNAVAILABLE", "UPSTREAM_PROTOCOL_ERROR", "OK", "", "bad-code", None, 0,
])
def test_unknown_or_non_p01_error_code_is_not_a_rejection(status, code):
    calls = []

    def handler(request):
        calls.append(request)
        return reply(error_body(code), status)

    with pytest.raises(P01ProtocolError):
        fetch(handler)
    assert len(calls) == 1


@pytest.mark.parametrize("status", [199, 201, 204, 206, 302, 307, 308, 399, 600])
def test_unexpected_status_rejects_even_a_complete_error_envelope(status):
    calls = []

    def handler(request):
        calls.append(request)
        return reply(error_body(), status)

    with pytest.raises(P01ProtocolError):
        fetch(handler)
    assert len(calls) == 1


@pytest.mark.parametrize("field", ["code", "message", "data", "timestamp", "requestId"])
def test_error_envelope_requires_every_field(field):
    body = error_body()
    del body[field]
    with pytest.raises(P01ProtocolError):
        fetch(lambda request: httpx.Response(503, json=body, headers={"X-Request-ID": error_body()["requestId"]}))


@pytest.mark.parametrize("field,value", [
    ("code", 503), ("message", 1), ("data", []), ("timestamp", 1), ("timestamp", "invalid"),
    ("requestId", 1), ("requestId", None), ("requestId", "not-a-uuid"), ("requestId", REQUEST_ID.upper()),
    ("extra", "private " + GRANT),
])
def test_error_envelope_rejects_extra_fields_and_invalid_types(field, value, caplog):
    body = {**error_body(), field: value}
    with pytest.raises(P01ProtocolError) as error:
        fetch(lambda request: httpx.Response(503, json=body, headers={"X-Request-ID": error_body()["requestId"]}))
    assert GRANT not in str(error.value)
    assert GRANT not in caplog.text


@pytest.mark.parametrize("header", [None, "", "not-a-uuid", REQUEST_ID, REQUEST_ID.upper(), REQUEST_ID + "," + REQUEST_ID])
def test_error_header_request_id_must_be_valid_and_match_envelope(header):
    headers = {} if header is None else {"X-Request-ID": header}
    with pytest.raises(P01ProtocolError):
        fetch(lambda request: httpx.Response(503, json=error_body(), headers=headers))


@pytest.mark.parametrize("status", [404, 413, 503])
@pytest.mark.parametrize("media_type", ["text/html", "application/json"])
def test_html_or_proxy_error_pages_never_count_as_rejection(status, media_type, caplog):
    with pytest.raises(P01ProtocolError) as error:
        fetch(lambda request: httpx.Response(status, content="<html>private " + GRANT + "</html>",
                                             headers={"Content-Type": media_type, "X-Request-ID": REQUEST_ID}))
    assert GRANT not in str(error.value)
    assert GRANT not in caplog.text


@pytest.mark.parametrize("status", [400, 404, 413, 500, 503])
def test_recognized_status_with_invalid_error_json_is_protocol_error(status):
    with pytest.raises(P01ProtocolError):
        fetch(lambda request: httpx.Response(status, content=b'{"code":',
                                             headers={"Content-Type": "application/json", "X-Request-ID": REQUEST_ID}))


@pytest.mark.parametrize("kind", ["missing-data", "wrong-data", "null-question", "invalid-time"])
def test_success_schema_failure_stays_a_protocol_error(success_response, kind):
    if kind == "missing-data":
        del success_response["data"]
    elif kind == "wrong-data":
        success_response["data"] = []
    elif kind == "null-question":
        success_response["data"]["question"] = None
    else:
        success_response["timestamp"] = "invalid"
    with pytest.raises(P01ProtocolError):
        fetch(lambda request: reply(success_response))
