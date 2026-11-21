import asyncio
import json
import logging
import ssl

import httpcore
import httpx
import pytest
from pydantic import ValidationError

from app.clients import p02_client
from app.clients.p02_client import P02Client, P02Error, P02FailureKind, P02Request
from app.core.internal_auth import InternalServiceAuth
from app.core.settings import Settings
from app.schemas import P01Context


KEY = "fixture-python-to-java"
REVERSE_KEY = "fixture-java-to-python"
GRANT = "a" * 43
TRACE = "f51585b7-5937-4be1-9a09-9203332f7b13"
TEMP_TRACE = "f51585b7-5937-4be1-9a09-9203332f7b14"
ORIGIN = "http://java.test"
START = "2026-11-01T16:00:00.000Z"
END = "2026-11-03T16:00:00.000Z"
AUTH = InternalServiceAuth(Settings(KEY, REVERSE_KEY, ORIGIN))
REQUEST = P02Request(tool_call_id="sales-1", start_time=START, end_time=END, time_zone="Asia/Shanghai")
CONTEXT = P01Context(
    purpose="CHAT", merchant_id="10", user_id="20", execution_id="30", conversation_id="40", requestId=TRACE,
    question="fixture-private-prompt", allowed_actions=["context.read", "sales.read", "products.top.read", "refunds.read"],
    deadline_at="2026-11-01T16:03:00.000Z", grant_expires_at="2026-11-01T16:03:30.000Z", server_time=START,
    time_policy=None, statistics_policy=None,
)


def summary(amount="150.00", count="3"):
    return {
        "interval": {"start_time": START, "end_time": END, "time_zone": "Asia/Shanghai", "boundary": "[start,end)"},
        "currency": "CNY", "basis": "PAID_AT_GROSS", "sales_amount": amount, "paid_order_count": count,
        "has_data": count != "0", "daily": [
            {"business_date": "2026-11-02", "sales_amount": amount, "paid_order_count": count},
            {"business_date": "2026-11-03", "sales_amount": "0.00", "paid_order_count": "0"},
        ],
    }


def envelope(*, code="OK", data=None, trace=TRACE):
    return {
        "code": code, "message": "fixture", "data": summary() if data is None and code == "OK" else data,
        "timestamp": START, "requestId": trace,
    }


def reply(body=None, *, http_status=200):
    body = envelope() if body is None else body
    return httpx.Response(http_status, json=body, headers={"X-Request-ID": body["requestId"]})


def http_client(handler, **options):
    return httpx.AsyncClient(base_url=ORIGIN, transport=httpx.MockTransport(handler), trust_env=False, **options)


def fetch(handler, *, request=REQUEST, context=CONTEXT, grant=GRANT, remaining_seconds=2, authentication=AUTH):
    async def run():
        async with http_client(handler) as client:
            return await P02Client(client, authentication).fetch_sales_summary(
                request, context=context, grant=grant, remaining_seconds=remaining_seconds,
            )
    return asyncio.run(run())


def no_request(_request):
    pytest.fail("Invalid or expired P02 requests must not reach transport")


def test_constructs_exact_request_from_trusted_context_and_ignores_client_defaults():
    async def run():
        seen = []

        def handler(request):
            seen.append(request)
            assert request.method == "POST"
            assert str(request.url) == f"{ORIGIN}/internal/v1/tools/sales-summary"
            assert request.headers["X-Service-Key"] == KEY
            assert request.headers["X-Execution-Grant"] == GRANT
            assert request.headers["X-Request-ID"] == TRACE
            assert request.headers["Content-Type"] == request.headers["Accept"] == "application/json"
            assert request.headers["Accept-Encoding"] == "identity"
            assert "authorization" not in request.headers and "cookie" not in request.headers
            assert request.extensions["timeout"] == {part: 2 for part in ("connect", "read", "write", "pool")}
            assert json.loads(request.content) == REQUEST.model_dump()
            return reply()

        async with http_client(
            handler, auth=("fixture-user", "fixture-pass"), cookies={"session": "fixture"},
            params={"merchant_id": "999"}, headers={
                "Authorization": "Bearer fixture-user-token", "X-Service-Key": REVERSE_KEY, "X-Request-ID": TEMP_TRACE,
            },
        ) as client:
            result = await P02Client(client, AUTH).fetch_sales_summary(
                REQUEST, context=CONTEXT, grant=GRANT, remaining_seconds=2,
            )
            assert result.model_dump() == summary()
            assert len(seen) == 1 and not client.is_closed

    asyncio.run(run())


@pytest.mark.parametrize("context,grant", [
    (None, GRANT),
    (dict(CONTEXT), GRANT),
    (P01Context.model_construct(), GRANT),
    (CONTEXT.model_copy(update={"requestId": "invalid"}), GRANT),
    (CONTEXT.model_copy(update={"purpose": "INDEX"}), GRANT),
    (CONTEXT.model_copy(update={"allowed_actions": ["context.read"]}), GRANT),
    (CONTEXT.model_copy(update={"deadline_at": START}), GRANT),
    (CONTEXT, None),
    (CONTEXT, "a" * 42),
    (CONTEXT, "a" * 42 + "+"),
])
def test_rejects_missing_or_invalid_context_and_grant_locally(context, grant):
    with pytest.raises(P02Error) as error:
        fetch(no_request, context=context, grant=grant)
    assert error.value.kind is P02FailureKind.AUTHORIZATION and error.value.code == "EXECUTION_GRANT_INVALID"
    assert error.value.status_code is None and error.value.__context__ is None


@pytest.mark.parametrize("value", ["", "x" * 65, 123, None])
def test_rejects_invalid_tool_call_id(value):
    with pytest.raises(ValidationError):
        P02Request.model_validate(REQUEST.model_dump() | {"tool_call_id": value})


@pytest.mark.parametrize("changes", [
    {"start_time": "2026-11-01T16:00:00Z"},
    {"start_time": "2026-11-01T16:00:00.000+00:00"},
    {"start_time": "2026-02-30T16:00:00.000Z"},
    {"start_time": "1970-01-01T00:00:00.000Z"},
    {"start_time": END},
    {"start_time": "2026-11-04T16:00:00.000Z"},
    {"end_time": "3001-01-19T00:00:00.001Z"},
    {"end_time": "2027-11-03T16:00:00.001Z"},
    {"end_time": None},
    {"time_zone": "UTC"},
    {"merchant_id": "99"}, {"user_id": "99"}, {"execution_id": "99"}, {"grant": GRANT},
])
def test_rejects_unsupported_intervals_and_request_fields(changes):
    body = REQUEST.model_dump() | changes
    with pytest.raises(ValidationError):
        P02Request.model_validate(body)


@pytest.mark.parametrize("field", ["start_time", "end_time", "time_zone"])
def test_requires_explicit_interval(field):
    body = REQUEST.model_dump()
    del body[field]
    with pytest.raises(ValidationError):
        P02Request.model_validate(body)


def test_accepts_java_range_endpoints_and_366_days():
    for start, end in [
        ("1970-01-01T00:00:01.000Z", "1970-01-01T00:00:01.001Z"),
        ("2026-11-01T16:00:00.000Z", "2027-11-02T16:00:00.000Z"),
        ("3001-01-18T23:59:59.999Z", "3001-01-19T00:00:00.000Z"),
    ]:
        assert P02Request.model_validate(REQUEST.model_dump() | {"start_time": start, "end_time": end}).end_time == end


def test_revalidates_request_and_utf8_before_sending():
    for request in (REQUEST.model_copy(update={"tool_call_id": "a" * 65}),
                    REQUEST.model_copy(update={"tool_call_id": "\ud800"}), dict(REQUEST)):
        with pytest.raises(P02Error) as error:
            fetch(no_request, request=request)
        assert error.value.kind is P02FailureKind.INVALID_REQUEST and error.value.__context__ is None


def test_unsafe_service_key_is_rejected_before_sending():
    authentication = InternalServiceAuth(Settings(KEY + "\n" + GRANT, REVERSE_KEY, ORIGIN))
    with pytest.raises(P02Error) as failure:
        fetch(no_request, authentication=authentication)
    assert failure.value.kind is P02FailureKind.AUTHORIZATION and failure.value.code == "SERVICE_AUTH_FAILED"
    assert KEY not in str(failure.value) and GRANT not in str(failure.value)


def test_request_byte_limit_checks_utf8_and_keeps_java_codepoint_length(monkeypatch):
    request = P02Request.model_validate(REQUEST.model_dump() | {"tool_call_id": "店" * 64})
    outgoing = []

    def handler(http_request):
        outgoing.append(http_request.content)
        assert json.loads(http_request.content)["tool_call_id"] == "店" * 64
        return reply()

    fetch(handler, request=request)
    exact = len(outgoing[0])
    monkeypatch.setattr(p02_client, "MAX_REQUEST_BYTES", exact)
    fetch(handler, request=request)
    monkeypatch.setattr(p02_client, "MAX_REQUEST_BYTES", exact - 1)
    with pytest.raises(P02Error) as error:
        fetch(no_request, request=request)
    assert error.value.kind is P02FailureKind.INVALID_REQUEST


@pytest.mark.parametrize("amount,count,has_data", [
    ("150.00", "3", True), ("0.00", "0", False), ("0.00", "1", True),
    ("123456789012345678901234567.89", "9007199254740993", True),
])
def test_returns_authoritative_strings_and_distinguishes_zero_payment(amount, count, has_data):
    result = fetch(lambda _: reply(envelope(data=summary(amount, count))))
    assert result.has_data is has_data
    assert result.sales_amount == amount and result.paid_order_count == count
    assert result.daily[0].sales_amount == amount and result.daily[0].paid_order_count == count


@pytest.mark.parametrize("location,value", [
    (("currency",), "USD"), (("basis",), "PAID_AT_NET"),
    (("interval", "time_zone"), "UTC"), (("interval", "boundary"), "[start,end]"),
    (("interval", "start_time"), "2026-11-01T16:00:00.001Z"),
    (("interval", "end_time"), "2026-11-03T16:00:00.001Z"),
    (("sales_amount",), 150.0), (("sales_amount",), "-1.00"), (("sales_amount",), "150.001"),
    (("paid_order_count",), 3), (("paid_order_count",), "03"), (("paid_order_count",), "-3"),
    (("has_data",), "true"), (("has_data",), False), (("daily",), []),
    (("daily", 1, "business_date"), "2026-11-02"), (("daily", 1, "business_date"), "2026-02-30"),
    (("daily", 1, "business_date"), "2026-11-05"), (("daily", 1, "sales_amount"), "1.00"),
    (("daily", 1, "paid_order_count"), "1.0"), (("daily", 0, "merchant_id"), "10"),
    (("execution_id",), "30"),
])
def test_rejects_invalid_success_data(location, value):
    data = summary()
    current = data
    for key in location[:-1]:
        current = current[key]
    current[location[-1]] = value
    with pytest.raises(P02Error) as error:
        fetch(lambda _: reply(envelope(data=data)))
    assert error.value.kind is P02FailureKind.PROTOCOL and error.value.__context__ is None


@pytest.mark.parametrize("status,code,kind", [
    (400, "PARAM_INVALID", P02FailureKind.INVALID_REQUEST),
    (401, "SERVICE_AUTH_FAILED", P02FailureKind.AUTHORIZATION),
    (403, "EXECUTION_GRANT_INVALID", P02FailureKind.AUTHORIZATION),
    (403, "EXECUTION_SCOPE_DENIED", P02FailureKind.AUTHORIZATION),
    (403, "ACCOUNT_DISABLED", P02FailureKind.AUTHORIZATION),
    (409, "STATISTICS_POLICY_UNCONFIRMED", P02FailureKind.REJECTED),
    (500, "INTERNAL_ERROR", P02FailureKind.UNAVAILABLE),
    (503, "AUTH_STATE_UNAVAILABLE", P02FailureKind.UNAVAILABLE),
    (503, "DATA_SERVICE_UNAVAILABLE", P02FailureKind.UNAVAILABLE),
    (504, "TOOL_TIMEOUT", P02FailureKind.TIMEOUT),
])
def test_maps_matching_status_and_error_code_even_with_temporary_trace(status, code, kind):
    seen = []

    def handler(request):
        seen.append(request.headers["X-Request-ID"])
        body = envelope(code=code, trace=TEMP_TRACE, data={"private": GRANT})
        body["message"] = KEY + GRANT
        return reply(body, http_status=status)

    with pytest.raises(P02Error) as failure:
        fetch(handler)
    error = failure.value
    assert (error.kind, error.code, error.status_code, error.response_closed) == (kind, code, status, True)
    assert seen == [TRACE] and CONTEXT.requestId == TRACE
    assert KEY not in str(error) and GRANT not in str(error) and TEMP_TRACE not in repr(vars(error))


@pytest.mark.parametrize("status,code", [(200, "TOOL_TIMEOUT"), (403, "SERVICE_AUTH_FAILED"), (500, "TOOL_TIMEOUT"),
                                               (503, "OK"), (504, "DATA_SERVICE_UNAVAILABLE")])
def test_rejects_status_code_mismatches(status, code):
    with pytest.raises(P02Error) as failure:
        fetch(lambda _: reply(envelope(code=code), http_status=status))
    assert failure.value.kind is P02FailureKind.PROTOCOL


def test_does_not_follow_redirects():
    requests = []

    def handler(request):
        requests.append(request)
        return httpx.Response(307, headers={"Location": "https://untrusted.test/tool"})

    with pytest.raises(P02Error) as failure:
        fetch(handler)
    assert failure.value.kind is P02FailureKind.PROTOCOL and len(requests) == 1


@pytest.mark.parametrize("success,body_id,header_ids", [
    (True, TRACE, []), (True, TRACE, [TRACE, TRACE]), (True, TEMP_TRACE, [TEMP_TRACE]),
    (True, TRACE, [TEMP_TRACE]), (False, TEMP_TRACE, [TRACE]), (False, "invalid", ["invalid"]),
])
def test_binds_response_trace_and_requires_a_single_header(success, body_id, header_ids):
    body = envelope(code="OK" if success else "SERVICE_AUTH_FAILED", trace=body_id)
    headers = [("X-Request-ID", value) for value in header_ids]
    with pytest.raises(P02Error) as error:
        fetch(lambda _: httpx.Response(200 if success else 401, json=body, headers=headers))
    assert error.value.kind is P02FailureKind.PROTOCOL


@pytest.mark.parametrize("body", [
    b"not-json", b'{"code":"OK","code":"OK"}', b'{"x":NaN}', b"\xff", b'{"code":"OK"} {}',
    json.dumps(envelope()).encode("utf-16"),
])
def test_rejects_invalid_json_and_duplicate_keys(body):
    with pytest.raises(P02Error) as failure:
        fetch(lambda _: httpx.Response(200, content=body, headers={
            "Content-Type": "application/json", "X-Request-ID": TRACE,
        }))
    assert failure.value.kind is P02FailureKind.PROTOCOL and failure.value.__context__ is None


class ResponseStream(httpx.AsyncByteStream):
    def __init__(self, chunks=(), *, gate=None, close=None):
        self.chunks = chunks
        self.gate = gate
        self.close = close
        self.reads = 0
        self.close_calls = 0

    async def __aiter__(self):
        for chunk in self.chunks:
            self.reads += 1
            yield chunk
        if self.gate is not None:
            await self.gate()

    async def aclose(self):
        self.close_calls += 1
        if self.close is not None:
            await self.close()


def streamed(stream, **extra_headers):
    return httpx.Response(200, stream=stream, headers={
        "Content-Type": "application/json", "X-Request-ID": TRACE, **extra_headers,
    })


def test_response_stream_counts_actual_bytes_and_leaves_excess_unread():
    raw = json.dumps(envelope()).encode()
    padding = b" " * (p02_client.MAX_RESPONSE_BYTES - len(raw))
    exact = ResponseStream([raw, padding])
    assert fetch(lambda _: streamed(exact)).paid_order_count == "3"
    assert exact.reads == 2 and exact.close_calls == 1

    too_large = ResponseStream([raw, padding, b" ", b"unread"])
    with pytest.raises(P02Error) as failure:
        fetch(lambda _: streamed(too_large, **{"Content-Length": str(len(raw))}))
    assert failure.value.kind is P02FailureKind.PROTOCOL
    assert too_large.reads == 3 and too_large.close_calls == 1


@pytest.mark.parametrize("headers", [
    {"Content-Length": str(p02_client.MAX_RESPONSE_BYTES + 1)},
    {"Content-Encoding": "gzip"}, {"Content-Type": "text/html"},
])
def test_invalid_headers_close_without_reading_body(headers):
    stream = ResponseStream([b"unread"])
    with pytest.raises(P02Error) as failure:
        fetch(lambda _: streamed(stream, **headers))
    assert failure.value.kind is P02FailureKind.PROTOCOL
    assert stream.reads == 0 and stream.close_calls == 1


@pytest.mark.parametrize("transport_error,kind", [
    (httpx.ConnectError, P02FailureKind.UNAVAILABLE), (httpx.ReadError, P02FailureKind.UNAVAILABLE),
    (httpx.RemoteProtocolError, P02FailureKind.PROTOCOL), (httpx.ReadTimeout, P02FailureKind.TIMEOUT),
])
def test_classifies_transport_errors_without_retry_or_sensitive_chain(transport_error, kind):
    calls = []

    def handler(request):
        calls.append(request)
        raise transport_error(KEY + GRANT, request=request)

    with pytest.raises(P02Error) as failure:
        fetch(handler)
    error = failure.value
    assert error.kind is kind and len(calls) == 1 and error.response_closed is None
    assert error.__context__ is None and error.__cause__ is None and KEY not in str(error) and GRANT not in str(error)


def test_tls_connect_failure_does_not_expose_its_underlying_exception():
    def handler(request):
        raise httpx.ConnectError(KEY, request=request) from ssl.SSLError(GRANT)

    with pytest.raises(P02Error) as failure:
        fetch(handler)
    error = failure.value
    assert error.kind is P02FailureKind.UNAVAILABLE and error.response_closed is None
    assert error.__context__ is None and error.__cause__ is None and KEY not in str(error) and GRANT not in str(error)


@pytest.mark.parametrize("remaining", [0, -1, float("nan"), float("inf")])
def test_inactive_budget_fails_without_request(remaining):
    with pytest.raises(P02Error) as error:
        fetch(no_request, remaining_seconds=remaining)
    assert error.value.kind is P02FailureKind.TIMEOUT


@pytest.mark.parametrize("phase", ["headers", "body"])
def test_absolute_deadline_cancels_wait_in_headers_or_body(phase):
    async def run():
        exited = asyncio.Event()

        async def blocked():
            try:
                await asyncio.Event().wait()
            finally:
                exited.set()

        stream = ResponseStream([b"{ "], gate=blocked)
        calls = []

        async def handler(_request):
            calls.append(True)
            if phase == "headers":
                await blocked()
            return streamed(stream)

        async with http_client(handler) as client:
            with pytest.raises(P02Error) as error:
                await asyncio.wait_for(P02Client(client, AUTH).fetch_sales_summary(
                    REQUEST, context=CONTEXT, grant=GRANT, remaining_seconds=.1,
                ), 1)
        assert error.value.kind is P02FailureKind.TIMEOUT and error.value.code == "TOOL_TIMEOUT"
        assert exited.is_set() and len(calls) == 1
        assert stream.close_calls == (phase == "body")
        assert error.value.response_closed is (True if phase == "body" else None)

    asyncio.run(run())


@pytest.mark.parametrize("phase", ["headers", "body", "close"])
def test_external_cancellation_propagates_and_closes_acquired_response(phase):
    async def run():
        entered = asyncio.Event()

        async def block():
            entered.set()
            await asyncio.Event().wait()

        stream = ResponseStream([json.dumps(envelope()).encode()], gate=block if phase == "body" else None,
                                close=block if phase == "close" else None)

        async def handler(_request):
            if phase == "headers":
                await block()
            return streamed(stream)

        async with http_client(handler) as client:
            task = asyncio.create_task(P02Client(client, AUTH).fetch_sales_summary(
                REQUEST, context=CONTEXT, grant=GRANT, remaining_seconds=2,
            ))
            await asyncio.wait_for(entered.wait(), 1)
            task.cancel("execution cancelled")
            with pytest.raises(asyncio.CancelledError, match="execution cancelled"):
                await asyncio.wait_for(task, 1)
            assert task.cancelled()
            assert stream.close_calls == (phase != "headers")

    asyncio.run(run())


@pytest.mark.parametrize("fault", ["exception", "internal_cancel", "timeout"])
def test_close_failure_cannot_publish_success(fault, monkeypatch, caplog):
    async def close():
        if fault == "exception":
            raise httpx.CloseError(KEY)
        if fault == "internal_cancel":
            raise asyncio.CancelledError(GRANT)
        await asyncio.Event().wait()

    monkeypatch.setattr(p02_client, "_RESPONSE_CLOSE_SECONDS", .05)
    stream = ResponseStream([json.dumps(envelope()).encode()], close=close)
    with pytest.raises(P02Error) as failure:
        fetch(lambda _: streamed(stream))
    assert failure.value.kind is P02FailureKind.CLEANUP_UNCONFIRMED
    assert failure.value.response_closed is False and stream.close_calls == 1
    assert KEY not in caplog.text and GRANT not in caplog.text


def test_deadline_is_rechecked_after_closing_before_returning(monkeypatch):
    async def run():
        loop = asyncio.get_running_loop()
        real_time = loop.time
        caller = asyncio.current_task()
        elapsed = False

        def clock():
            return real_time() + (3 if elapsed and asyncio.current_task() is caller else 0)

        async def close():
            nonlocal elapsed
            elapsed = True

        stream = ResponseStream([json.dumps(envelope()).encode()], close=close)
        with monkeypatch.context() as patch:
            patch.setattr(loop, "time", clock)
            async with http_client(lambda _: streamed(stream)) as client:
                with pytest.raises(P02Error) as error:
                    await P02Client(client, AUTH).fetch_sales_summary(
                        REQUEST, context=CONTEXT, grant=GRANT, remaining_seconds=2,
                    )
        assert error.value.kind is P02FailureKind.TIMEOUT and error.value.response_closed is True

    asyncio.run(run())


class Http11Network(httpcore.AsyncMockBackend):
    def __init__(self, *, read, close):
        super().__init__([])
        self.read_body = read
        self.close_behavior = close
        self.reading = asyncio.Event()
        self.closing = asyncio.Event()
        self.release_close = asyncio.Event()
        self.connects = 0
        self.posts = 0
        self.physical_closes = 0
        self.closed = False
        self.close_exited = asyncio.Event()

    async def connect_tcp(self, host, port, **_kwargs):
        assert (host, port) == ("java.test", 80)
        self.connects += 1
        return Http11Stream(self)


class Http11Stream(httpcore.AsyncMockStream):
    def __init__(self, network):
        super().__init__([])
        self.network = network
        self.headers_read = False

    async def write(self, buffer, timeout=None):
        if buffer.startswith(b"POST "):
            self.network.posts += 1

    async def read(self, max_bytes, timeout=None):
        if not self.headers_read:
            self.headers_read = True
            body = json.dumps(envelope()).encode()
            length = len(body) if self.network.read_body == "success" else 100
            connection = "Connection: close\r\n" if self.network.read_body == "success" else ""
            headers = (f"HTTP/1.1 200 OK\r\nContent-Type: application/json\r\n"
                       f"X-Request-ID: {TRACE}\r\nContent-Length: {length}\r\n{connection}\r\n").encode()
            return headers + body if self.network.read_body == "success" else headers
        self.network.reading.set()
        if self.network.read_body == "network_error":
            raise httpcore.ReadError("synthetic read error")
        if self.network.read_body == "protocol_error":
            raise httpcore.RemoteProtocolError("synthetic protocol error")
        if self.network.read_body == "socket_timeout":
            raise httpcore.ReadTimeout("synthetic socket timeout")
        if self.network.read_body == "internal_cancel":
            raise asyncio.CancelledError("synthetic internal cancel")
        await asyncio.Event().wait()

    async def aclose(self):
        network = self.network
        network.physical_closes += 1
        if network.physical_closes > 1:
            return
        network.closing.set()
        try:
            if network.close_behavior == "error":
                raise OSError("synthetic physical close error")
            if network.close_behavior == "blocked":
                await network.release_close.wait()
            network.closed = True
        finally:
            network.close_exited.set()


@pytest.mark.parametrize(("trigger", "close", "expected", "confirmed"), [
    ("cancel", "ok", asyncio.CancelledError, True),
    ("cancel", "error", asyncio.CancelledError, False),
    ("deadline", "ok", P02FailureKind.TIMEOUT, True),
    ("deadline", "error", P02FailureKind.TIMEOUT, False),
    ("deadline", "blocked", P02FailureKind.TIMEOUT, False),
    ("cancel", "blocked", asyncio.CancelledError, False),
    ("cancel_again", "blocked", asyncio.CancelledError, False),
    ("network_error", "error", P02FailureKind.UNAVAILABLE, False),
    ("network_error", "blocked", P02FailureKind.UNAVAILABLE, False),
    ("protocol_error", "error", P02FailureKind.PROTOCOL, False),
    ("socket_timeout", "error", P02FailureKind.TIMEOUT, False),
    ("internal_cancel", "error", P02FailureKind.CLEANUP_UNCONFIRMED, False),
    ("success", "ok", None, True),
], ids=[
    "external-cancel", "external-cancel-close-error", "deadline", "deadline-close-error",
    "deadline-close-blocked", "external-cancel-close-blocked", "cancel-again-during-close",
    "network-error", "network-error-deadline-during-close", "protocol-error", "socket-timeout",
    "internal-cancel", "success",
])
def test_http11_physical_cleanup_preserves_request_outcome(trigger, close, expected, confirmed, monkeypatch):
    async def run():
        # 只替换网络后端，HTTPX、连接池、h11 和响应自动清理均走实际路径。
        network = Http11Network(read=trigger, close=close)
        transport = httpx.AsyncHTTPTransport(trust_env=False, retries=0)
        transport._pool._network_backend = network
        async with httpx.AsyncClient(base_url=ORIGIN, transport=transport, trust_env=False) as client:
            task = asyncio.create_task(P02Client(client, AUTH).fetch_sales_summary(
                REQUEST, context=CONTEXT, grant=GRANT,
                remaining_seconds=.15 if trigger in {"deadline", "network_error"} else 2,
            ))
            try:
                if trigger.startswith("cancel"):
                    await asyncio.wait_for(network.reading.wait(), 1)
                    task.cancel("execution cancelled")
                if trigger == "cancel_again":
                    await asyncio.wait_for(network.closing.wait(), 1)
                    assert not task.done() and not network.close_exited.is_set()
                    task.cancel("cancelled again during physical close")
                done, _ = await asyncio.wait({task}, timeout=1.5)
                assert done, "P02 remained stuck in HTTP Core physical close"
                if expected is asyncio.CancelledError:
                    with pytest.raises(asyncio.CancelledError, match="cancelled"):
                        task.result()
                    assert task.cancelled()
                elif expected is not None:
                    with pytest.raises(P02Error) as error:
                        task.result()
                    assert error.value.kind is expected
                    assert error.value.response_closed is confirmed
                    assert error.value.code == ("TOOL_TIMEOUT" if expected is P02FailureKind.TIMEOUT else None)
                else:
                    assert task.result().sales_amount == "150.00"
                assert (network.connects, network.posts, network.physical_closes) == (1, 1, 1)
                assert network.close_exited.is_set() and network.closed is confirmed
                if expected is not asyncio.CancelledError:
                    assert task.cancelling() == 0
            finally:
                network.release_close.set()
                await asyncio.wait_for(asyncio.gather(task, return_exceptions=True), 1)

    monkeypatch.setattr(p02_client, "_RESPONSE_CLOSE_SECONDS", .25)
    asyncio.run(run())


def test_disables_sensitive_transport_debug_for_p02_only(caplog):
    caplog.set_level(logging.DEBUG)
    transport_log = logging.getLogger("httpcore.http11")

    def handler(_request):
        transport_log.debug("synthetic response headers %s", KEY + GRANT)
        return reply(envelope(code="AUTH_STATE_UNAVAILABLE", data={"private": GRANT}), http_status=503)

    with pytest.raises(P02Error):
        fetch(handler)
    transport_log.debug("unrelated transport diagnostics")
    assert KEY not in caplog.text and GRANT not in caplog.text
    assert "unrelated transport diagnostics" in caplog.text
