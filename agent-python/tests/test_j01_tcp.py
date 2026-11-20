"""仅连接 127.0.0.1 隔离端口的真实 Uvicorn/P01 测试服务。"""

import asyncio
import codecs
from contextlib import asynccontextmanager, contextmanager
import json
import socket
from unittest.mock import AsyncMock
from urllib.parse import urlsplit

import httpx
import pytest
import uvicorn
from starlette.requests import Request

import app.api.j01 as j01_module
from app.execution.execution_registry import ExecutionState
from app.core.internal_auth import InternalServiceAuth
from app.main import app
from app.transport.sse_transport import _StreamSession
from test_execution_orchestrator import run_async
from test_j01 import body
from test_j01_http import HEADERS, INCOMING_KEY, OUTGOING_KEY, assert_error, padded_request_body


class TestServer(uvicorn.Server):
    __test__ = False

    def __init__(self, config):
        super().__init__(config)
        self.ready = asyncio.Event()

    async def startup(self, sockets=None):
        await super().startup(sockets=sockets)
        self.ready.set()

    @contextmanager
    def capture_signals(self):
        # 测试不改宿主进程的信号处理器。
        yield


@asynccontextmanager
async def serve(application, *, lifespan="off"):
    listener = socket.socket(socket.AF_INET, socket.SOCK_STREAM)
    listener.bind(("127.0.0.1", 0))
    listener.listen(128)
    server = TestServer(uvicorn.Config(
        application, host="127.0.0.1", port=listener.getsockname()[1], http="h11", loop="asyncio",
        lifespan=lifespan, log_config=None, access_log=False, timeout_graceful_shutdown=5,
    ))
    task = asyncio.create_task(server.serve(sockets=[listener]))
    try:
        await asyncio.wait_for(server.ready.wait(), 5)
        assert server.started and not task.done()
        yield f"http://127.0.0.1:{listener.getsockname()[1]}"
    finally:
        server.should_exit = True
        try:
            await asyncio.wait_for(asyncio.shield(task), 10)
        finally:
            listener.close()
        assert task.done() and not server.server_state.tasks and not server.server_state.connections


@asynccontextmanager
async def services(success_response, monkeypatch):
    calls = []

    async def java(scope, receive, send):
        headers = dict(scope["headers"])
        assert scope["path"] == "/internal/v1/agent/context" and scope["method"] == "POST"
        assert headers[b"x-service-key"] == OUTGOING_KEY.encode()
        assert headers[b"x-request-id"] == HEADERS["x-request-id"].encode()
        raw = bytearray()
        while True:
            message = await receive()
            raw.extend(message.get("body", b""))
            if not message.get("more_body"):
                break
        assert json.loads(raw) == {"purpose": "CHAT", "execution_id": "801", "conversation_id": "701"}
        calls.append(scope["path"])
        await send({"type": "http.response.start", "status": 200, "headers": [
            (b"content-type", b"application/json"), (b"x-request-id", HEADERS["x-request-id"].encode()),
        ]})
        await send({"type": "http.response.body", "body": json.dumps(success_response).encode()})

    async with serve(java) as java_url:
        monkeypatch.setenv("PYTHON_TO_JAVA_SERVICE_KEY", OUTGOING_KEY)
        monkeypatch.setenv("JAVA_TO_PYTHON_SERVICE_KEY", INCOMING_KEY)
        monkeypatch.setenv("JAVA_INTERNAL_BASE_URL", java_url)
        async with serve(app, lifespan="on") as agent_url:
            yield agent_url, calls
        assert not hasattr(app.state, "execution_registry")
        assert not hasattr(app.state, "event_buffers")
        assert not hasattr(app.state, "sse_transport")


@run_async
async def test_tcp_uvicorn_multiframe_utf8_chunks_and_normal_done(context_data, success_response, monkeypatch):
    async with services(success_response, monkeypatch) as (origin, calls):
        registry, buffers, transport = app.state.execution_registry, app.state.event_buffers, app.state.sse_transport
        async with httpx.AsyncClient(base_url=origin, trust_env=False) as client:
            async with client.stream("POST", "/internal/v1/agent/stream", headers=HEADERS, json=body(context_data)) as response:
                assert response.status_code == 200
                assert response.headers["content-type"].startswith("text/event-stream")
                assert response.headers["x-request-id"] == HEADERS["x-request-id"]
                decoder = codecs.getincrementaldecoder("utf-8")()
                pending, events, chunks = "", [], 0
                async for chunk in response.aiter_bytes(chunk_size=7):
                    chunks += 1
                    pending += decoder.decode(chunk)
                    while "\n\n" in pending:
                        frame, pending = pending.split("\n\n", 1)
                        kind, data = frame.split("\n", 1)
                        assert kind.startswith("event: ") and data.startswith("data: ")
                        events.append((kind[7:], json.loads(data[6:])))
                pending += decoder.decode(b"", final=True)
                assert pending == "" and chunks > len(events)
        await transport.reap()
        assert [kind for kind, _ in events] == ["status", "status", "delta", "done"]
        assert [event["seq"] for _, event in events] == [1, 2, 3, 4]
        assert "🧪" in events[1][1]["message"] and "尚未查询真实经营数据" in events[2][1]["text"]
        assert events[-1][1]["status"] == "SUCCEEDED"
        assert events[-1][1]["execution_result"]["prompt_tokens"] is None
        assert len(calls) == 1
        assert await registry.counts() == (0, 1)
        assert (await buffers.snapshot()).bytes_used == 0 and not transport._sessions


@run_async
async def test_tcp_client_disconnect_after_first_frame_cleans_resources(context_data, success_response, monkeypatch):
    blocked, stopped = asyncio.Event(), asyncio.Event()
    emit = _StreamSession.emit

    async def controlled_output(self, event_type, **fields):
        await emit(self, event_type, **fields)
        if fields.get("stage") == "planning":
            blocked.set()
            try:
                await asyncio.Event().wait()
            finally:
                stopped.set()

    monkeypatch.setattr(_StreamSession, "emit", controlled_output)
    async with services(success_response, monkeypatch) as (origin, calls):
        registry, buffers, transport = app.state.execution_registry, app.state.event_buffers, app.state.sse_transport
        async with httpx.AsyncClient(base_url=origin, trust_env=False) as client:
            async with client.stream("POST", "/internal/v1/agent/stream", headers=HEADERS, json=body(context_data)) as response:
                assert response.status_code == 200
                async for line in response.aiter_lines():
                    if line.startswith("data: "):
                        assert json.loads(line[6:])["seq"] == 1
                        break
                await blocked.wait()
        await asyncio.wait_for(stopped.wait(), 5)
        # 等待真实 Uvicorn 请求任务结束，再核对资源；不以 cancel 请求代替结束。
        owners = {session.owner for session in transport._sessions if session.owner is not None}
        if owners:
            done, pending = await asyncio.wait(owners, timeout=5)
            assert not pending
        await transport.reap()
        assert len(calls) == 1
        assert await registry.counts() == (0, 1)
        assert (await registry.snapshot(next(iter(registry._entries.values())).reservation)).state is ExecutionState.ABANDONED
        assert (await buffers.snapshot()).buffers == 0 and (await buffers.snapshot()).bytes_used == 0
        assert not transport._sessions


def observe_body_stream(monkeypatch):
    trace = {"streams": 0, "received": 0}
    stream = Request.stream

    async def observed(request):
        trace["streams"] += 1
        async for chunk in stream(request):
            trace["received"] += len(chunk)
            yield chunk

    monkeypatch.setattr(Request, "stream", observed)
    forbidden = AsyncMock(side_effect=AssertionError("J01 不能使用无界 Body 读取"))
    monkeypatch.setattr(Request, "body", forbidden)
    monkeypatch.setattr(Request, "json", forbidden)
    return trace, forbidden


@asynccontextmanager
async def raw_connection(origin):
    reader, writer = await asyncio.open_connection("127.0.0.1", urlsplit(origin).port)
    try:
        yield reader, writer
    finally:
        writer.close()
        await asyncio.wait_for(writer.wait_closed(), 5)


def raw_headers(extra, *, update=None):
    headers = [(key.encode(), value.encode()) for key, value in (HEADERS | (update or {})).items()]
    return b"POST /internal/v1/agent/stream HTTP/1.1\r\nHost: 127.0.0.1\r\n" + b"".join(
        key + b": " + value + b"\r\n" for key, value in headers + list(extra)
    ) + b"\r\n"


async def raw_error_response(reader):
    header = await asyncio.wait_for(reader.readuntil(b"\r\n\r\n"), 5)
    lines = header.split(b"\r\n")
    status = int(lines[0].split()[1])
    headers = httpx.Headers([
        (name, value.strip()) for name, value in (line.split(b":", 1) for line in lines[1:] if line)
    ])
    # 测试只接收小型错误信封；同时支持 h11 自己生成的 chunked 错误响应。
    data = bytearray()
    if "content-length" in headers:
        length = int(headers["content-length"])
        assert 0 <= length <= 4096
        data.extend(await asyncio.wait_for(reader.readexactly(length), 5))
    elif headers.get("transfer-encoding") == "chunked":
        while True:
            line = await asyncio.wait_for(reader.readline(), 5)
            length = int(line.strip(), 16)
            assert length <= 4096 - len(data)
            if length == 0:
                assert await asyncio.wait_for(reader.readline(), 5) == b"\r\n"
                break
            data.extend(await asyncio.wait_for(reader.readexactly(length), 5))
            assert await asyncio.wait_for(reader.readexactly(2), 5) == b"\r\n"
    else:
        while chunk := await asyncio.wait_for(reader.read(4097 - len(data)), 5):
            assert len(chunk) <= 4096 - len(data)
            data.extend(chunk)
    return httpx.Response(status, headers=headers, content=bytes(data))


@pytest.mark.parametrize("size", [1_048_575, 1_048_576])
@pytest.mark.parametrize("chunked", [False, True])
@run_async
async def test_tcp_body_limit_accepts_length_and_chunked_boundaries(context_data, success_response, monkeypatch, size, chunked):
    trace, forbidden = observe_body_stream(monkeypatch)
    raw = padded_request_body(context_data, size)

    async def chunks():
        for offset in range(0, len(raw), 65536):
            yield raw[offset:offset + 65536]

    async with services(success_response, monkeypatch) as (origin, calls):
        async with httpx.AsyncClient(base_url=origin, trust_env=False) as client:
            response = await client.post("/internal/v1/agent/stream", headers=HEADERS,
                                         content=chunks() if chunked else raw)
        assert response.status_code == 200
        assert response.headers["content-type"].startswith("text/event-stream")
        assert "event: done\n" in response.text and len(calls) == 1
        assert trace == {"streams": 1, "received": size}
        forbidden.assert_not_called()
        await app.state.sse_transport.reap()
        assert (await app.state.execution_registry.counts())[0] == 0
        assert (await app.state.event_buffers.snapshot()).bytes_used == 0


@pytest.mark.parametrize("declared", [True, False])
@run_async
async def test_tcp_body_limit_rejection_closes_connection_without_draining(context_data, success_response, monkeypatch, declared):
    trace, forbidden = observe_body_stream(monkeypatch)
    async with services(success_response, monkeypatch) as (origin, calls):
        async with raw_connection(origin) as (reader, writer):
            extra = [(b"content-length", b"1048577")] if declared else [(b"transfer-encoding", b"chunked")]
            writer.write(raw_headers(extra))
            await writer.drain()
            if not declared:
                chunk = b" " * 65536
                for _ in range(16):
                    writer.write(b"10000\r\n" + chunk + b"\r\n")
                    await writer.drain()
                writer.write(b"1\r\nx\r\n")
                await writer.drain()
                # 故意不发送结束 chunk；服务必须立即拒绝，不能等待或排空剩余实体。
            response = await raw_error_response(reader)
            assert_error(response, 400, "PARAM_INVALID")
            assert response.headers["connection"] == "close"
            assert await asyncio.wait_for(reader.read(1), 5) == b""
        assert trace == {"streams": 0 if declared else 1, "received": 0 if declared else 1_048_577}
        forbidden.assert_not_called()
        assert calls == [] and await app.state.execution_registry.counts() == (0, 0)
        assert (await app.state.event_buffers.snapshot()).buffers == 0
        assert not app.state.sse_transport._sessions


@pytest.mark.parametrize("update,status,code", [
    ({"x-service-key": "wrong"}, 401, "SERVICE_AUTH_FAILED"),
    ({"content-type": "text/plain"}, 415, "REQUEST_MEDIA_TYPE_UNSUPPORTED"),
])
@run_async
async def test_tcp_body_limit_keeps_auth_and_header_priority(success_response, monkeypatch, update, status, code):
    trace, forbidden = observe_body_stream(monkeypatch)
    async with services(success_response, monkeypatch) as (origin, calls):
        async with raw_connection(origin) as (reader, writer):
            writer.write(raw_headers([(b"content-length", b"1048577")], update=update))
            await writer.drain()
            response = await raw_error_response(reader)
            assert_error(response, status, code)
        assert trace == {"streams": 0, "received": 0}
        forbidden.assert_not_called()
        assert calls == [] and await app.state.execution_registry.counts() == (0, 0)


@pytest.mark.parametrize("length_headers", [
    [(b"content-length", b"-1")],
    [(b"content-length", b"1"), (b"content-length", b"2")],
])
@run_async
async def test_tcp_invalid_framing_is_rejected_by_h11_before_j01(success_response, monkeypatch, length_headers):
    entered = []
    verify = InternalServiceAuth.verify_java_to_python

    def observed(authentication, key):
        entered.append(True)
        return verify(authentication, key)

    monkeypatch.setattr(InternalServiceAuth, "verify_java_to_python", observed)
    async with services(success_response, monkeypatch) as (origin, calls):
        async with raw_connection(origin) as (reader, writer):
            writer.write(raw_headers(length_headers))
            await writer.drain()
            response = await raw_error_response(reader)
            assert response.status_code == 400
            assert response.headers["content-type"].startswith("text/plain")
            assert response.content == b"Invalid HTTP request received."
            assert await asyncio.wait_for(reader.read(1), 5) == b""
        assert entered == [] and calls == []
        assert await app.state.execution_registry.counts() == (0, 0)


def observe_deadline_stream(monkeypatch):
    trace = {"streams": [], "bytes": 0, "cancelled": 0, "exited": 0, "started_at": None}
    original = Request.stream

    def stream(request):
        trace["started_at"] = asyncio.get_running_loop().time()
        receive = request._receive

        async def tracked_receive():
            try:
                message = await receive()
                trace["bytes"] += len(message.get("body", b""))
                return message
            except asyncio.CancelledError:
                trace["cancelled"] += 1
                raise
            finally:
                trace["exited"] += 1

        request._receive = tracked_receive
        value = original(request)
        trace["streams"].append(value)
        return value

    monkeypatch.setattr(Request, "stream", stream)
    return trace


@pytest.mark.parametrize("version", [b"HTTP/1.0", b"HTTP/1.1"])
@run_async
async def test_tcp_incomplete_content_length_times_out_and_closes_without_business(
    context_data, success_response, monkeypatch, version,
):
    assert j01_module.BODY_READ_TIMEOUT_SECONDS == 10.0
    monkeypatch.setattr(j01_module, "BODY_READ_TIMEOUT_SECONDS", 0.2)
    trace = observe_deadline_stream(monkeypatch)
    async with services(success_response, monkeypatch) as (origin, calls):
        forbidden = AsyncMock(side_effect=AssertionError("不完整 Body 不能进入编排"))
        with monkeypatch.context() as patch:
            patch.setattr(app.state.execution_orchestrator, "prepare", forbidden)
            async with raw_connection(origin) as (reader, writer):
                header = raw_headers([(b"content-length", b"1024")]).replace(b"HTTP/1.1", version, 1)
                writer.write(header + b"x")
                await writer.drain()
                # 不发送剩余 1023 字节，也不关闭客户端的发送方向。
                response = await raw_error_response(reader)
                assert_error(response, 500, "INTERNAL_ERROR")
                assert response.headers["connection"] == "close"
                assert await asyncio.wait_for(reader.read(1), 2) == b""
        forbidden.assert_not_called()
        assert calls == [] and trace["bytes"] == 1
        assert trace["cancelled"] == 1 and trace["exited"] == 2
        assert len(trace["streams"]) == 1 and trace["streams"][0].ag_frame is None
        assert await app.state.execution_registry.counts() == (0, 0)
        assert (await app.state.event_buffers.snapshot()).buffers == 0
        assert not app.state.sse_transport._sessions
        # 超时请求的清理不能影响另一个完整请求。
        async with httpx.AsyncClient(base_url=origin, trust_env=False) as client:
            complete = await client.post("/internal/v1/agent/stream", headers=HEADERS, json=body(context_data))
        assert complete.status_code == 200 and "event: done\n" in complete.text
        assert len(calls) == 1
        await app.state.sse_transport.reap()
        assert (await app.state.execution_registry.counts())[0] == 0
        assert (await app.state.event_buffers.snapshot()).bytes_used == 0


@run_async
async def test_tcp_slow_chunked_body_cannot_renew_absolute_deadline(success_response, monkeypatch):
    assert j01_module.BODY_READ_TIMEOUT_SECONDS == 10.0
    budget = 0.6
    monkeypatch.setattr(j01_module, "BODY_READ_TIMEOUT_SECONDS", budget)
    trace = observe_deadline_stream(monkeypatch)
    loop = asyncio.get_running_loop()
    async with services(success_response, monkeypatch) as (origin, calls):
        forbidden = AsyncMock(side_effect=AssertionError("慢速 Body 超时不能进入编排"))
        with monkeypatch.context() as patch:
            patch.setattr(app.state.execution_orchestrator, "prepare", forbidden)
            async with raw_connection(origin) as (reader, writer):
                start = loop.time()
                writer.write(raw_headers([(b"transfer-encoding", b"chunked")]) + b"1\r\nx\r\n")
                await writer.drain()
                for fraction in (0.4, 0.8):
                    gate = asyncio.Event()
                    handle = loop.call_at(start + budget * fraction, gate.set)
                    try:
                        await asyncio.wait_for(gate.wait(), 2)
                    finally:
                        handle.cancel()
                    writer.write(b"1\r\ny\r\n")
                    await writer.drain()
                # 不发结束 chunk；逐块刷新超时会等到 1.8 倍预算，不能通过此断言。
                async with asyncio.timeout_at(start + budget * 1.5):
                    response = await raw_error_response(reader)
                    assert await reader.read(1) == b""
                assert_error(response, 500, "INTERNAL_ERROR")
                assert response.headers["connection"] == "close"
        forbidden.assert_not_called()
        assert calls == [] and trace["bytes"] == 3 and trace["cancelled"] == 1
        assert len(trace["streams"]) == 1 and trace["streams"][0].ag_frame is None
        assert await app.state.execution_registry.counts() == (0, 0)
        assert (await app.state.event_buffers.snapshot()).buffers == 0
        assert not app.state.sse_transport._sessions
