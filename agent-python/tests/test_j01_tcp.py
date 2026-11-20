"""仅连接 127.0.0.1 隔离端口的真实 Uvicorn/P01 测试服务。"""

import asyncio
import codecs
from contextlib import asynccontextmanager, contextmanager
import json
import socket

import httpx
import uvicorn

from app.execution.execution_registry import ExecutionState
from app.main import app
from app.transport.sse_transport import _StreamSession
from test_execution_orchestrator import run_async
from test_j01 import body
from test_j01_http import HEADERS, INCOMING_KEY, OUTGOING_KEY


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
