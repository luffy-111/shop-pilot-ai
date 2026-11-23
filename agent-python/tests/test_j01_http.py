"""仅在测试中适配前置服务；不创建生产 J01 或模拟成功 SSE。"""

import asyncio
from contextlib import asynccontextmanager
import json
from unittest.mock import AsyncMock, Mock
from uuid import UUID

import httpx
import pytest
from starlette.requests import Request
from starlette.responses import JSONResponse

import app.api.j01 as j01_module
from app.execution.execution_orchestrator import ExecutionOrchestrator
from app.execution.execution_registry import ExecutionState, ResourceKind
from app.core.internal_auth import InternalServiceAuth
from app.api.j01 import J01Preflight
from app.clients.p01_client import P01Client
from app.core.settings import Settings
from test_execution_orchestrator import (
    FAKE_GRANT, REQUEST_ID, FakeClock, HoldingReceiver, ObservedRegistry, ObservedWorker, run_async,
)
from test_j01 import body


JAVA_ERROR_ID = "11111111-1111-1111-1111-111111111111"
INCOMING_KEY, OUTGOING_KEY = "test-java-to-python", "test-python-to-java"
HEADERS = {
    "content-type": "application/json", "accept": "text/event-stream", "x-service-key": INCOMING_KEY,
    "x-execution-grant": FAKE_GRANT, "x-request-id": REQUEST_ID, "x-shoppilot-worker-mode": "mock",
}
# 独立于生产映射，逐项固定期望。
REJECTIONS = [
    (400, "PARAM_INVALID"), (401, "SERVICE_AUTH_FAILED"), (403, "EXECUTION_GRANT_INVALID"),
    (403, "EXECUTION_SCOPE_DENIED"), (403, "ACCOUNT_DISABLED"), (404, "RESOURCE_NOT_FOUND"),
    (405, "METHOD_NOT_ALLOWED"), (406, "NOT_ACCEPTABLE"), (413, "FILE_TOO_LARGE"),
    (415, "REQUEST_MEDIA_TYPE_UNSUPPORTED"), (500, "INTERNAL_ERROR"),
    (503, "AUTH_STATE_UNAVAILABLE"), (503, "DATA_SERVICE_UNAVAILABLE"),
]


def rejection(status, code):
    return httpx.Response(status, headers={"x-request-id": JAVA_ERROR_ID}, json={
        "code": code, "message": "private " + FAKE_GRANT, "data": {"private": INCOMING_KEY},
        "timestamp": "2026-11-11T02:00:00.123Z", "requestId": JAVA_ERROR_ID,
    })


def error_adapter(service, receiver, *, resources=None):
    async def application(scope, receive, send):
        result = await service.prepare(Request(scope, receive), receiver=receiver, resources=resources)
        assert isinstance(result, JSONResponse), "Only failure responses are sent by this test adapter"
        await result(scope, receive, send)
    return application


@asynccontextmanager
async def stack(handler):
    clock = FakeClock()
    registry = ObservedRegistry(clock)
    worker, receiver = ObservedWorker(), HoldingReceiver()
    auth = InternalServiceAuth(Settings(OUTGOING_KEY, INCOMING_KEY, "http://java.test"))
    async with httpx.AsyncClient(base_url="http://java.test", transport=httpx.MockTransport(handler)) as client:
        service = J01Preflight(auth, ExecutionOrchestrator(registry, P01Client(client, auth), worker=worker))
        yield service, registry, clock, worker, receiver, client
    await registry.shutdown()


def assert_error(response, status, code, *, request_id=None):
    assert response.status_code == status and response.headers["content-type"] == "application/json"
    envelope = response.json()
    assert set(envelope) == {"code", "message", "data", "timestamp", "requestId"}
    assert envelope["code"] == code and envelope["data"] is None
    assert response.headers["x-request-id"] == envelope["requestId"]
    assert str(UUID(envelope["requestId"])) == envelope["requestId"]
    if request_id is not None:
        assert envelope["requestId"] == request_id
    else:
        assert envelope["requestId"] not in {REQUEST_ID, JAVA_ERROR_ID}
    assert FAKE_GRANT not in response.text and INCOMING_KEY not in response.text
    assert "private" not in response.text and "detail" not in envelope
    assert "event:" not in response.text and "retryable" not in envelope
    if status == 401:
        assert response.headers["www-authenticate"] == 'ServiceKey realm="internal"'
    if status == 405:
        assert response.headers["allow"] == "POST"


@pytest.mark.parametrize("status,code", REJECTIONS)
@run_async
async def test_thirteen_trusted_rejections_keep_java_metadata_without_worker(context_data, status, code):
    calls = []

    def handler(request):
        calls.append(request)
        assert request.headers["x-service-key"] == OUTGOING_KEY
        assert request.headers["x-request-id"] == REQUEST_ID
        assert request.headers["x-execution-grant"] == FAKE_GRANT
        assert json.loads(request.content) == {"purpose": "CHAT", "execution_id": "801", "conversation_id": "701"}
        return rejection(status, code)

    async with stack(handler) as (service, registry, _, worker, receiver, _):
        async with httpx.AsyncClient(base_url="http://python.test", transport=httpx.ASGITransport(
            app=error_adapter(service, receiver),
        )) as caller:
            response = await caller.post("/internal/v1/agent/stream", headers=HEADERS, json=body(context_data))
        assert_error(response, status, code, request_id=JAVA_ERROR_ID)
        assert len(calls) == 1 and worker.calls == 0 and not receiver.entered.is_set()
        assert await registry.counts() == (0, 0)


@pytest.mark.parametrize("error_type", [
    httpx.ConnectError, httpx.ConnectTimeout, httpx.WriteError, httpx.WriteTimeout,
    httpx.ReadError, httpx.ReadTimeout, httpx.RemoteProtocolError,
])
@run_async
async def test_network_uncertainty_keeps_first_reservation_and_never_replays(context_data, error_type):
    calls = []

    def handler(request):
        calls.append(request)
        raise error_type("private " + FAKE_GRANT, request=request)

    async with stack(handler) as (service, registry, clock, worker, receiver, _):
        async with httpx.AsyncClient(base_url="http://python.test", transport=httpx.ASGITransport(
            app=error_adapter(service, receiver),
        )) as caller:
            response = await caller.post("/internal/v1/agent/stream", headers=HEADERS, json=body(context_data))
            assert_error(response, 500, "INTERNAL_ERROR")
            reservation, = registry.reservations
            first = await registry.snapshot(reservation)
            assert first.state is ExecutionState.RESERVED and first.reserved_at == 1000
            assert first.release_not_before == 1210 and first.resources == ()
            clock.now = 1209.999
            assert await registry.reclaim() == 0
            duplicate = await caller.post("/internal/v1/agent/stream", headers=HEADERS, json=body(context_data))
            assert_error(duplicate, 409, "EXECUTION_ALREADY_RUNNING")
            assert await registry.snapshot(reservation) == first
            clock.now = 1210
            assert await registry.reclaim() == 1
        assert len(calls) == 1 and calls[0].headers["x-request-id"] == REQUEST_ID
        assert worker.calls == 0 and not receiver.entered.is_set()
        assert await registry.counts() == (0, 0)


@pytest.mark.parametrize("case", [
    "bad-json", "bad-success-schema", "bad-error-schema", "mismatched-code", "unknown-code",
    "mismatched-id", "bad-media", "201", "204", "302", "307", "bound-success-id",
])
@run_async
async def test_untrusted_responses_map_to_protocol_error_with_separate_uuid(context_data, success_response, case):
    calls = []

    def handler(request):
        calls.append(request)
        if case == "bad-json":
            return httpx.Response(200, content=b"not-json", headers={"content-type": "application/json"})
        if case == "bad-success-schema":
            return httpx.Response(200, json={})
        if case == "bad-error-schema":
            return httpx.Response(403, json={"code": "EXECUTION_GRANT_INVALID"})
        if case == "mismatched-code":
            return rejection(500, "AUTH_STATE_UNAVAILABLE")
        if case == "unknown-code":
            return rejection(503, "UNAPPROVED_ERROR")
        if case == "mismatched-id":
            response = rejection(403, "EXECUTION_GRANT_INVALID")
            response.headers["x-request-id"] = REQUEST_ID
            return response
        if case == "bad-media":
            return httpx.Response(404, text="private proxy page " + FAKE_GRANT)
        if case == "bound-success-id":
            envelope = success_response | {"data": context_data | {"conversation_id": "702"}}
            return httpx.Response(200, headers={"x-request-id": REQUEST_ID}, json=envelope)
        return rejection(int(case), "INTERNAL_ERROR")

    async with stack(handler) as (service, registry, clock, worker, receiver, _):
        async with httpx.AsyncClient(base_url="http://python.test", transport=httpx.ASGITransport(
            app=error_adapter(service, receiver),
        )) as caller:
            response = await caller.post("/internal/v1/agent/stream", headers=HEADERS, json=body(context_data))
        assert_error(response, 502, "UPSTREAM_PROTOCOL_ERROR")
        reservation, = registry.reservations
        snapshot = await registry.snapshot(reservation)
        assert snapshot.state is ExecutionState.RESERVED and snapshot.release_not_before == snapshot.reserved_at + 210
        assert await registry.counts() == (0, 1)
        assert len(calls) == 1 and worker.calls == 0 and not receiver.entered.is_set()
        clock.now = 1210
        assert await registry.reclaim() == 1


@pytest.mark.parametrize("change,status,code", [
    ({"x-service-key": None}, 401, "SERVICE_AUTH_FAILED"),
    ({"x-service-key": ""}, 401, "SERVICE_AUTH_FAILED"),
    ({"x-service-key": "   "}, 401, "SERVICE_AUTH_FAILED"),
    ({"x-service-key": "wrong"}, 401, "SERVICE_AUTH_FAILED"),
    ({"x-service-key": OUTGOING_KEY}, 401, "SERVICE_AUTH_FAILED"),
    ({"content-type": "text/plain"}, 415, "REQUEST_MEDIA_TYPE_UNSUPPORTED"),
    ({"content-type": "application/json;charset=gbk"}, 415, "REQUEST_MEDIA_TYPE_UNSUPPORTED"),
    ({"accept": "application/json"}, 406, "NOT_ACCEPTABLE"),
    ({"accept": "text/event-stream;q=0, */*;q=1"}, 406, "NOT_ACCEPTABLE"),
    ({"x-request-id": "INVALID"}, 400, "PARAM_INVALID"),
    ({"x-request-id": None}, 400, "PARAM_INVALID"),
    ({"x-execution-grant": None}, 400, "PARAM_INVALID"),
    ({"x-execution-grant": "wrong"}, 400, "PARAM_INVALID"),
])
@run_async
async def test_headers_fail_without_reading_body_or_calling_p01(change, status, code):
    async with stack(lambda _: pytest.fail("Header failures must not call P01")) as (service, registry, _, worker, receiver, _):
        headers = HEADERS | change
        scope = {"type": "http", "method": "POST", "path": "/internal/v1/agent/stream",
                 "headers": [(key.encode(), value.encode()) for key, value in headers.items() if value is not None]}

        async def forbidden_receive():
            pytest.fail("Authentication and headers must be validated before reading JSON")

        response = await service.prepare(Request(scope, forbidden_receive), receiver=receiver)
        assert_error(httpx.Response(response.status_code, headers=response.headers, content=response.body), status, code)
        assert await registry.counts() == (0, 0) and worker.calls == 0


@pytest.mark.parametrize("name", list(HEADERS))
@run_async
async def test_duplicate_required_headers_are_rejected_before_body(name):
    async with stack(lambda _: pytest.fail("Duplicate Header must not reach P01")) as (service, registry, _, _, receiver, _):
        raw = [(key.encode(), value.encode()) for key, value in HEADERS.items()]
        raw.append((name.upper().encode(), HEADERS[name].encode()))
        scope = {"type": "http", "method": "POST", "headers": raw}

        async def forbidden_receive():
            pytest.fail("Duplicate headers must be rejected before reading JSON")

        result = await service.prepare(Request(scope, forbidden_receive), receiver=receiver)
        assert_error(httpx.Response(result.status_code, headers=result.headers, content=result.body), 400, "PARAM_INVALID")
        assert await registry.counts() == (0, 0)


@pytest.mark.parametrize("name,value", [
    ("x-service-key", b"illegal\r\nvalue"), ("x-request-id", b"illegal\x00value"),
    ("x-execution-grant", b"illegal\xffvalue"),
])
@run_async
async def test_illegal_raw_headers_never_reach_body_or_p01(name, value):
    async with stack(lambda _: pytest.fail("Illegal Header must not reach P01")) as (service, registry, _, _, receiver, _):
        raw = [(key.encode(), value.encode()) for key, value in HEADERS.items() if key != name]
        raw.append((name.encode(), value))

        async def forbidden_receive():
            pytest.fail("Illegal headers must be rejected before body access")

        result = await service.prepare(Request({"type": "http", "method": "POST", "headers": raw}, forbidden_receive), receiver=receiver)
        assert_error(httpx.Response(result.status_code, headers=result.headers, content=result.body), 400, "PARAM_INVALID")
        assert await registry.counts() == (0, 0)


@pytest.mark.parametrize("method", ["GET", "PUT", "DELETE", "PATCH", "HEAD", "OPTIONS"])
@run_async
async def test_wrong_method_preserves_allow_and_json_envelope(method):
    async with stack(lambda _: pytest.fail("Wrong method must not call P01")) as (service, _, _, _, receiver, _):
        async with httpx.AsyncClient(base_url="http://python.test", transport=httpx.ASGITransport(
            app=error_adapter(service, receiver),
        )) as caller:
            response = await caller.request(method, "/internal/v1/agent/stream", headers=HEADERS)
        if method == "HEAD":
            assert response.status_code == 405 and response.headers["allow"] == "POST"
            assert response.content == b""
        else:
            assert_error(response, 405, "METHOD_NOT_ALLOWED")


@pytest.mark.parametrize("payload", [b"{bad-json", b"", b"null", b"[]", b"{\"question\":1,\"question\":2}", b"\xff"])
@run_async
async def test_malformed_json_is_sanitized_400_not_fastapi_422(payload):
    async with stack(lambda _: pytest.fail("Malformed JSON must not call P01")) as (service, registry, _, _, receiver, _):
        async with httpx.AsyncClient(base_url="http://python.test", transport=httpx.ASGITransport(
            app=error_adapter(service, receiver),
        )) as caller:
            response = await caller.post("/internal/v1/agent/stream", headers=HEADERS, content=payload)
        assert_error(response, 400, "PARAM_INVALID")
        assert await registry.counts() == (0, 0)


@pytest.mark.parametrize("update", [{"extra": "private"}, {"user_id": 101}, {"history": {}}, {"purpose": "CHAT"}])
@run_async
async def test_invalid_schema_uses_five_fields_without_input_echo(context_data, update):
    async with stack(lambda _: pytest.fail("Bad schema must not call P01")) as (service, registry, _, _, receiver, _):
        async with httpx.AsyncClient(base_url="http://python.test", transport=httpx.ASGITransport(
            app=error_adapter(service, receiver),
        )) as caller:
            response = await caller.post("/internal/v1/agent/stream", headers=HEADERS, json=body(context_data) | update)
        assert_error(response, 400, "PARAM_INVALID")
        assert await registry.counts() == (0, 0)


@pytest.mark.parametrize("outcome", ["refused", "uncertain", "protocol", "binding", "resource", "deadline", "prepared"])
@run_async
async def test_no_response_start_before_p01_and_full_readiness(context_data, success_response, outcome):
    entered, finish, reached_prepared = (asyncio.Event() for _ in range(3))
    messages, handles = [], []

    async def handler(request):
        entered.set()
        await finish.wait()
        if outcome == "refused":
            return rejection(403, "EXECUTION_GRANT_INVALID")
        if outcome == "uncertain":
            raise httpx.ReadTimeout("private", request=request)
        if outcome == "protocol":
            return httpx.Response(200, json={})
        if outcome == "binding":
            return httpx.Response(200, headers={"x-request-id": REQUEST_ID}, json=success_response | {
                "data": context_data | {"merchant_id": "2"},
            })
        return httpx.Response(200, headers={"x-request-id": REQUEST_ID}, json=success_response)

    async with stack(handler) as (service, registry, clock, worker, receiver, _):
        @asynccontextmanager
        async def resources(reservation):
            if outcome == "resource":
                raise RuntimeError("private")
            if outcome == "deadline":
                clock.advance(180)
            yield

        async def application(scope, receive, send):
            result = await service.prepare(Request(scope, receive), receiver=receiver, resources=resources)
            if isinstance(result, JSONResponse):
                await result(scope, receive, send)
            else:
                handles.append(result)
                reached_prepared.set()
                try:
                    await asyncio.Event().wait()
                finally:
                    await result.cancel()

        async def receive():
            return {"type": "http.request", "body": json.dumps(body(context_data)).encode(), "more_body": False}

        async def send(message):
            messages.append(message)

        scope = {"type": "http", "method": "POST", "headers": [(k.encode(), v.encode()) for k, v in HEADERS.items()]}
        task = asyncio.create_task(application(scope, receive, send))
        await entered.wait()
        assert messages == [] and not task.done() and worker.calls == 0
        finish.set()
        if outcome == "prepared":
            await reached_prepared.wait()
            assert messages == [] and worker.calls == 0
            assert await registry.counts() == (1, 1)
            task.cancel()
            await asyncio.gather(task, return_exceptions=True)
            assert handles[0].task.done()
        else:
            await task
            expected = {"refused": 403, "uncertain": 500, "protocol": 502, "binding": 502, "resource": 500, "deadline": 504}[outcome]
            assert messages[0]["type"] == "http.response.start" and messages[0]["status"] == expected
            assert all(message.get("status") != 200 for message in messages)
        assert worker.calls == 0 and not receiver.entered.is_set()


@pytest.mark.parametrize("capacity,status,code", [
    ("duplicate", 409, "EXECUTION_ALREADY_RUNNING"), ("active", 429, "RATE_LIMITED"), ("registry", 429, "RATE_LIMITED"),
])
@run_async
async def test_http_admission_failure_cannot_issue_p01(context_data, capacity, status, code):
    async with stack(lambda _: pytest.fail("Admission rejection must not issue P01")) as (service, registry, _, worker, receiver, _):
        if capacity == "duplicate":
            await registry.reserve("801")
        else:
            for execution_id in range(1, 6 if capacity == "active" else 513):
                reservation = await registry.reserve(str(execution_id))
                if capacity == "registry":
                    lease = await registry.begin_p01(reservation)
                    await registry.p01_uncertain(reservation)
                    await registry.confirm_closed(lease)
                    assert await registry.return_slot(reservation)
        before = await registry.counts()
        async with httpx.AsyncClient(base_url="http://python.test", transport=httpx.ASGITransport(
            app=error_adapter(service, receiver),
        )) as caller:
            response = await caller.post("/internal/v1/agent/stream", headers=HEADERS, json=body(context_data))
        assert_error(response, status, code)
        assert await registry.counts() == before
        assert worker.calls == 0 and not receiver.entered.is_set()


@pytest.mark.parametrize("failure", ["confirmation", "local", "closed-client"])
@run_async
async def test_local_faults_and_cleanup_do_not_rewrite_trusted_rejection(context_data, monkeypatch, caplog, failure):
    async with stack(lambda _: rejection(403, "EXECUTION_GRANT_INVALID")) as (service, registry, _, worker, receiver, client):
        leases = []
        confirm = registry.confirm_closed
        if failure == "confirmation":
            async def fail_confirmation(lease):
                leases.append(lease)
                raise RuntimeError("private " + FAKE_GRANT)
            monkeypatch.setattr(registry, "confirm_closed", fail_confirmation)
        elif failure == "closed-client":
            await client.aclose()
        else:
            async def broken(*args, **kwargs):
                raise RuntimeError("private " + FAKE_GRANT)
            monkeypatch.setattr(service._orchestrator._p01_client, "fetch_context", broken)
        async with httpx.AsyncClient(base_url="http://python.test", transport=httpx.ASGITransport(
            app=error_adapter(service, receiver),
        )) as caller:
            response = await caller.post("/internal/v1/agent/stream", headers=HEADERS, json=body(context_data))
        if failure == "confirmation":
            assert_error(response, 403, "EXECUTION_GRANT_INVALID", request_id=JAVA_ERROR_ID)
            reservation, = registry.reservations
            snapshot = await registry.snapshot(reservation)
            assert snapshot.slot_held and snapshot.resources == (ResourceKind.P01_REQUEST,)
            assert await registry.counts() == (1, 1)
            assert "P01 resource cleanup unconfirmed" in caplog.text
            monkeypatch.setattr(registry, "confirm_closed", confirm)
            await registry.confirm_closed(leases[0])
            await registry.reconcile(reservation)
            assert await registry.counts() == (0, 0)
        else:
            assert_error(response, 500, "INTERNAL_ERROR")
            assert await registry.counts() == (0, 1)
        assert FAKE_GRANT not in caplog.text and INCOMING_KEY not in caplog.text
        assert worker.calls == 0 and not receiver.entered.is_set()


# 测试期望独立于生产常量；用 JSON 尾部空白精确构造实体大小。
TEST_BODY_LIMIT = 1_048_576


def padded_request_body(context_data, size):
    raw = json.dumps(body(context_data), ensure_ascii=False).encode("utf-8")
    assert len(raw) <= size
    return raw + b" " * (size - len(raw))


def body_request(chunks, *, extra_headers=(), headers=None, method="POST"):
    headers = HEADERS if headers is None else headers
    raw_headers = [(key.encode(), value.encode()) for key, value in headers.items() if value is not None]
    scope = {
        "type": "http", "http_version": "1.1", "method": method,
        "path": "/internal/v1/agent/stream", "headers": raw_headers + list(extra_headers),
    }
    reads = []

    async def receive():
        index = len(reads)
        assert index < len(chunks), "请求不能额外读取已经结束的实体"
        reads.append(len(chunks[index]))
        return {"type": "http.request", "body": chunks[index], "more_body": index + 1 < len(chunks)}

    return Request(scope, receive), reads


@pytest.mark.parametrize("size", [1_048_575, 1_048_576])
@pytest.mark.parametrize("split", [False, True])
@pytest.mark.parametrize("declare_length", [False, True])
@run_async
async def test_body_limit_accepts_exact_entity_bytes_without_request_body(
    context_data, monkeypatch, size, split, declare_length,
):
    raw = padded_request_body(context_data | {"question": "中文😀"}, size)
    cut = raw.index("😀".encode()) + 1
    chunks = [raw[:cut], raw[cut:cut + 2], raw[cut + 2:]] if split else [raw]
    length = [(b"content-length", str(size).encode())] if declare_length else []
    request, reads = body_request(chunks, extra_headers=length)
    forbidden_body = AsyncMock(side_effect=AssertionError("不能调用完整 Body 读取"))
    monkeypatch.setattr(Request, "body", forbidden_body)
    monkeypatch.setattr(Request, "json", forbidden_body)
    handler = Mock(return_value=rejection(403, "EXECUTION_GRANT_INVALID"))
    async with stack(handler) as (service, registry, _, worker, receiver, _):
        result = await service.prepare(request, receiver=receiver)
        assert_error(httpx.Response(result.status_code, headers=result.headers, content=result.body),
                     403, "EXECUTION_GRANT_INVALID", request_id=JAVA_ERROR_ID)
        assert reads == [len(chunk) for chunk in chunks] and sum(reads) == size
        assert not hasattr(request, "_body")
        forbidden_body.assert_not_called()
        assert handler.call_count == 1 and worker.calls == 0 and not receiver.entered.is_set()
        assert await registry.counts() == (0, 0)


@pytest.mark.parametrize("case", ["single", "last-chunk", "small-length", "chunked"])
@pytest.mark.parametrize("unread_tail", [False, True])
@run_async
async def test_body_limit_rejects_before_all_parsing_and_business(monkeypatch, case, unread_tail):
    chunks = [b"\xff" * (TEST_BODY_LIMIT + 1)] if case == "single" else [
        b"\xff" * TEST_BODY_LIMIT, b"x",
    ]
    assert sum(map(len, chunks)) == 1_048_577
    if unread_tail:
        chunks.append(b"unread-tail")
    extra = [(b"content-length", b"1")] if case == "small-length" else (
        [(b"transfer-encoding", b"chunked")] if case == "chunked" else []
    )
    request, reads = body_request(chunks, extra_headers=extra)
    additions = []
    decode = Mock(side_effect=AssertionError("超限不能解码"))

    class GuardedBody(bytearray):
        def extend(self, chunk):
            additions.append(len(self) + len(chunk))
            assert additions[-1] <= TEST_BODY_LIMIT, "必须先检查再追加"
            super().extend(chunk)

    GuardedBody.decode = decode
    parse = Mock(side_effect=AssertionError("超限不能解析 JSON"))
    schema = Mock(side_effect=AssertionError("超限不能验证 Schema"))
    prepare = AsyncMock(side_effect=AssertionError("超限不能进入编排"))
    reserve = AsyncMock(side_effect=AssertionError("超限不能准入"))
    full_body = AsyncMock(side_effect=AssertionError("禁止无界读取"))
    handler = Mock(side_effect=AssertionError("超限不能调用 P01"))
    async with stack(handler) as (service, registry, _, worker, receiver, _):
        with monkeypatch.context() as patch:
            patch.setattr(j01_module, "bytearray", GuardedBody, raising=False)
            patch.setattr(j01_module.json, "loads", parse)
            patch.setattr(j01_module.J01Request, "model_validate", schema)
            patch.setattr(service._orchestrator, "prepare", prepare)
            patch.setattr(registry, "reserve", reserve)
            patch.setattr(Request, "body", full_body)
            patch.setattr(Request, "json", full_body)
            result = await service.prepare(request, receiver=receiver)
        assert_error(httpx.Response(result.status_code, headers=result.headers, content=result.body),
                     400, "PARAM_INVALID")
        assert result.headers["connection"] == "close"
        assert len(reads) == (1 if case == "single" else 2)
        assert additions == ([] if case == "single" else [TEST_BODY_LIMIT])
        for sentinel in (decode, parse, schema, prepare, reserve, full_body, handler):
            sentinel.assert_not_called()
        assert not hasattr(request, "_body")
        assert worker.calls == 0 and not receiver.entered.is_set()
        assert await registry.counts() == (0, 0)


@pytest.mark.parametrize("length_headers", [
    [(b"content-length", b"1048577")],
    [(b"content-length", b"")],
    [(b"content-length", b"-1")],
    [(b"content-length", b"1.5")],
    [(b"content-length", b"invalid")],
    [(b"content-length", b"1, 1")],
    [(b"content-length", b"9" * 5000)],
    [(b"content-length", b"0"), (b"Content-Length", b"0")],
    [(b"content-length", b"0"), (b"transfer-encoding", b"chunked")],
])
@run_async
async def test_body_length_invalid_or_oversized_is_rejected_before_receive(length_headers):
    request, reads = body_request([], extra_headers=length_headers)
    async with stack(lambda _: pytest.fail("非法长度不能调用 P01")) as (service, registry, _, worker, receiver, _):
        result = await service.prepare(request, receiver=receiver)
        assert_error(httpx.Response(result.status_code, headers=result.headers, content=result.body), 400, "PARAM_INVALID")
        assert result.headers["connection"] == "close" and reads == []
        assert worker.calls == 0 and await registry.counts() == (0, 0)


@pytest.mark.parametrize("difference", [-1, 1])
@run_async
async def test_body_length_mismatch_never_reaches_json(context_data, monkeypatch, difference):
    raw = padded_request_body(context_data, 1024)
    request, reads = body_request([raw], extra_headers=[(b"content-length", str(len(raw) + difference).encode())])
    parse = Mock(side_effect=AssertionError("长度不一致不能解析"))
    async with stack(lambda _: pytest.fail("长度不一致不能调用 P01")) as (service, registry, _, worker, receiver, _):
        with monkeypatch.context() as patch:
            patch.setattr(j01_module.json, "loads", parse)
            result = await service.prepare(request, receiver=receiver)
        assert_error(httpx.Response(result.status_code, headers=result.headers, content=result.body), 400, "PARAM_INVALID")
        parse.assert_not_called()
        assert reads == [1024] and result.headers["connection"] == "close"
        assert worker.calls == 0 and await registry.counts() == (0, 0)


@pytest.mark.parametrize("change,method,status,code", [
    ({"x-service-key": "wrong"}, "POST", 401, "SERVICE_AUTH_FAILED"),
    ({"content-type": "text/plain"}, "POST", 415, "REQUEST_MEDIA_TYPE_UNSUPPORTED"),
    ({"accept": "application/json"}, "POST", 406, "NOT_ACCEPTABLE"),
    ({"x-request-id": "invalid"}, "POST", 400, "PARAM_INVALID"),
    ({"x-execution-grant": "wrong"}, "POST", 400, "PARAM_INVALID"),
    ({}, "GET", 405, "METHOD_NOT_ALLOWED"),
])
@run_async
async def test_body_limit_does_not_change_authentication_and_header_priority(change, method, status, code):
    request, reads = body_request([], headers=HEADERS | change, method=method,
                                  extra_headers=[(b"content-length", b"1048577")])
    async with stack(lambda _: pytest.fail("前置拒绝不能调用 P01")) as (service, registry, _, worker, receiver, _):
        result = await service.prepare(request, receiver=receiver)
        assert_error(httpx.Response(result.status_code, headers=result.headers, content=result.body), status, code)
        assert reads == [] and worker.calls == 0 and await registry.counts() == (0, 0)


def test_body_read_deadline_production_budget_is_ten_seconds():
    assert j01_module.BODY_READ_TIMEOUT_SECONDS == 10.0


@pytest.mark.parametrize("prefix", [[], [b"x"], [b"ab", b"cd"]], ids=["first-read", "one-byte", "mid-body"])
@pytest.mark.parametrize("version", ["1.0", "1.1", "2"])
@run_async
async def test_body_deadline_cancels_receive_and_closes_stream_before_error(monkeypatch, prefix, version):
    monkeypatch.setattr(j01_module, "BODY_READ_TIMEOUT_SECONDS", 0.03)
    request, _ = body_request([], extra_headers=[(b"content-length", b"1024")])
    request.scope["http_version"] = version
    reads, order, streams = [], [], []
    blocked = asyncio.Event()
    before = asyncio.all_tasks()
    original_stream = Request.stream

    def tracked_stream(value):
        stream = original_stream(value)
        streams.append(stream)
        return stream

    async def receive():
        index = len(reads)
        reads.append(asyncio.current_task())
        if index < len(prefix):
            return {"type": "http.request", "body": prefix[index], "more_body": True}
        assert index == len(prefix), "超时后不能继续 receive 或排空实体"
        try:
            await blocked.wait()
            pytest.fail("阻塞读取不能自行结束")
        except asyncio.CancelledError:
            order.append("receive-cancelled")
            raise
        finally:
            order.append("receive-exited")

    class UndecodableBody(bytearray):
        def decode(self, *args, **kwargs):
            pytest.fail("读取超时不能进行 UTF-8 解码")

    request = Request(request.scope, receive)
    parse = Mock(side_effect=AssertionError("超时不能解析 JSON"))
    schema = Mock(side_effect=AssertionError("超时不能验证 Schema"))
    prepare = AsyncMock(side_effect=AssertionError("超时不能进入编排"))
    reserve = AsyncMock(side_effect=AssertionError("超时不能进入 Registry"))
    full_body = AsyncMock(side_effect=AssertionError("不能进行完整 Body 读取"))
    handler = Mock(side_effect=AssertionError("超时不能调用 P01"))
    async with stack(handler) as (service, registry, _, worker, receiver, _):
        with monkeypatch.context() as patch:
            patch.setattr(Request, "stream", tracked_stream)
            patch.setattr(Request, "body", full_body)
            patch.setattr(Request, "json", full_body)
            patch.setattr(j01_module, "bytearray", UndecodableBody, raising=False)
            patch.setattr(j01_module.json, "loads", parse)
            patch.setattr(j01_module.J01Request, "model_validate", schema)
            patch.setattr(service._orchestrator, "prepare", prepare)
            patch.setattr(registry, "reserve", reserve)
            task = asyncio.create_task(service.prepare(request, receiver=receiver))
            try:
                result = await asyncio.wait_for(asyncio.shield(task), 2)
            finally:
                if not task.done():
                    task.cancel()
                await asyncio.gather(task, return_exceptions=True)
        order.append("response-ready")
        assert_error(httpx.Response(result.status_code, headers=result.headers, content=result.body), 500, "INTERNAL_ERROR")
        assert (result.headers.get("connection") == "close") if version != "2" else "connection" not in result.headers
        assert order == ["receive-cancelled", "receive-exited", "response-ready"]
        assert len(reads) == len(prefix) + 1 and all(reader is task for reader in reads)
        assert len(streams) == 1 and streams[0].ag_frame is None
        assert task.done() and not task.cancelled() and task.cancelling() == 0
        sent = []

        async def send(message):
            sent.append(message)

        await result(request.scope, receive, send)
        assert [message["type"] for message in sent] == ["http.response.start", "http.response.body"]
        assert sent[0]["status"] == 500 and not sent[1].get("more_body", False)
        assert len(reads) == len(prefix) + 1 and not blocked.is_set()
        assert asyncio.all_tasks() - before == set()
        for sentinel in (parse, schema, prepare, reserve, full_body, handler):
            sentinel.assert_not_called()
        assert worker.calls == 0 and not receiver.entered.is_set()
        assert await registry.counts() == (0, 0) and not hasattr(request, "_body")


@run_async
async def test_body_deadline_is_absolute_across_slow_chunks(context_data, monkeypatch):
    monkeypatch.setattr(j01_module, "BODY_READ_TIMEOUT_SECONDS", 0.3)
    raw = padded_request_body(context_data, 1024)
    parts = [raw[:1], raw[1:2], raw[2:3], raw[3:]]
    loop = asyncio.get_running_loop()
    gates = [asyncio.Event() for _ in parts]
    gates[0].set()
    delivered, reads, handles = [], [], []
    cancelled = asyncio.Event()

    async def receive():
        index = len(reads)
        reads.append(index)
        try:
            await gates[index].wait()
        except asyncio.CancelledError:
            cancelled.set()
            raise
        delivered.append(index)
        return {"type": "http.request", "body": parts[index], "more_body": index < 3}

    request, _ = body_request([], extra_headers=[(b"content-length", b"1024")])
    request = Request(request.scope, receive)
    handler = Mock(return_value=rejection(403, "EXECUTION_GRANT_INVALID"))
    async with stack(handler) as (service, registry, _, worker, receiver, _):
        start = loop.time()
        # 每次间隔只有预算的 0.4 倍；最后一块在总预算的 1.2 倍才到达。
        handles = [loop.call_at(start + index * 0.12, gates[index].set) for index in range(1, 4)]
        try:
            result = await asyncio.wait_for(service.prepare(request, receiver=receiver), 2)
        finally:
            for handle in handles:
                handle.cancel()
        assert_error(httpx.Response(result.status_code, headers=result.headers, content=result.body), 500, "INTERNAL_ERROR")
        assert delivered == [0, 1, 2] and reads == [0, 1, 2, 3]
        assert cancelled.is_set() and not gates[3].is_set()
        assert result.headers["connection"] == "close"
        handler.assert_not_called()
        assert worker.calls == 0 and not receiver.entered.is_set() and await registry.counts() == (0, 0)


@run_async
async def test_external_cancel_during_body_read_propagates_without_http_error(monkeypatch):
    entered, exited = asyncio.Event(), asyncio.Event()
    streams = []
    stream = Request.stream

    def tracked_stream(value):
        value = stream(value)
        streams.append(value)
        return value

    async def receive():
        entered.set()
        try:
            await asyncio.Event().wait()
        finally:
            exited.set()

    request, _ = body_request([], extra_headers=[(b"content-length", b"1024")])
    request = Request(request.scope, receive)
    monkeypatch.setattr(Request, "stream", tracked_stream)
    async with stack(lambda _: pytest.fail("外部取消不能调用 P01")) as (service, registry, _, worker, receiver, _):
        task = asyncio.create_task(service.prepare(request, receiver=receiver))
        try:
            await asyncio.wait_for(entered.wait(), 2)
            task.cancel()
            with pytest.raises(asyncio.CancelledError):
                await asyncio.wait_for(task, 2)
        finally:
            if not task.done():
                task.cancel()
            await asyncio.gather(task, return_exceptions=True)
        assert task.cancelled() and exited.is_set()
        assert len(streams) == 1 and streams[0].ag_frame is None
        assert worker.calls == 0 and not receiver.entered.is_set() and await registry.counts() == (0, 0)


@run_async
async def test_waiting_body_does_not_block_a_complete_concurrent_request(context_data, monkeypatch):
    monkeypatch.setattr(j01_module, "BODY_READ_TIMEOUT_SECONDS", 0.2)
    entered, exited = asyncio.Event(), asyncio.Event()

    async def receive():
        entered.set()
        try:
            await asyncio.Event().wait()
        finally:
            exited.set()

    request, _ = body_request([], extra_headers=[(b"content-length", b"1024")])
    stalled = Request(request.scope, receive)
    raw = padded_request_body(context_data, 1024)
    complete, reads = body_request([raw[:17], raw[17:]], extra_headers=[(b"content-length", b"1024")])
    handler = Mock(return_value=rejection(403, "EXECUTION_GRANT_INVALID"))
    async with stack(handler) as (service, registry, _, worker, receiver, _):
        task = asyncio.create_task(service.prepare(stalled, receiver=receiver))
        try:
            await asyncio.wait_for(entered.wait(), 2)
            result = await service.prepare(complete, receiver=receiver)
            assert_error(httpx.Response(result.status_code, headers=result.headers, content=result.body),
                         403, "EXECUTION_GRANT_INVALID", request_id=JAVA_ERROR_ID)
            assert not task.done() and reads == [17, 1007] and "connection" not in result.headers
            timeout_result = await asyncio.wait_for(task, 2)
        finally:
            if not task.done():
                task.cancel()
            await asyncio.gather(task, return_exceptions=True)
        assert_error(httpx.Response(timeout_result.status_code, headers=timeout_result.headers, content=timeout_result.body),
                     500, "INTERNAL_ERROR")
        assert exited.is_set() and handler.call_count == 1
        assert worker.calls == 0 and not receiver.entered.is_set() and await registry.counts() == (0, 0)
