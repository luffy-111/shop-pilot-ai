"""B3-3 Part 3：仅由隔离 Java 集成测试启动的本地 ASGI 对端。"""

import asyncio
import hashlib
import json
import logging
import os
import sys
from collections import Counter
from dataclasses import asdict
from hmac import compare_digest

import httpx
import httpx2
from starlette.applications import Starlette
from starlette.datastructures import Headers
from starlette.responses import JSONResponse
from starlette.routing import Route

from app.api.j01 import J01Endpoint, J01Preflight
from app.clients.p01_client import P01Client
from app.clients.p02_client import P02Client
from app.clients.qwen_provider import QwenProvider
from app.core.internal_auth import InternalServiceAuth
from app.core.llm_settings import LLMSettings
from app.core.settings import Settings
from app.execution.execution_orchestrator import ExecutionOrchestrator
from app.execution.execution_registry import ExecutionRegistry, ExecutionState, ResourceKind
from app.transport.event_buffer import EventBufferManager
from app.transport.sse_encoder import DeltaEvent, RealDoneEvent, SSEEncoder, StatusEvent
from app.transport.sse_transport import SSETransport
from app.workers.agent_worker import AgentWorker
from phase08_agent_runner import INTERVAL
from test_j01_tcp import serve


J01 = "/internal/v1/agent/stream"
P01 = "/internal/v1/agent/context"
P02 = "/internal/v1/tools/sales-summary"
MODEL = "https://fixture.invalid/v1/chat/completions"
GREETING = "你好，我是 ShopPilot AI 经营助手。"
SPOOFED = "伪造销售额 999.99 CNY，支付订单 999 笔。"
_BEFORE_DONE = {"done-cancel", "pending", "unknown"}
_SHUTDOWN_WAIT_SECONDS = 10
_CASES = {"sales", "multi", "no-tool", "unsafe", "interrupt", "omitted", "extra", "seq", "args",
          "binding", "pending", "unknown", "done-cancel", "deadline-eof", "cancel-proof", "ready-expired", "db-timeout"}


class ObservedRegistry(ExecutionRegistry):
    def __init__(self):
        super().__init__()
        self.closed = Counter()
        self.terminal_evidence = 0
        self._running_execution_ids: set[str] = set()
        self.abandoned_execution_ids: set[str] = set()
        self.reservations = self.running = 0

    async def reserve(self, execution_id):
        reservation = await super().reserve(execution_id)
        self.reservations += 1
        return reservation

    async def start_running(self, reservation, context):
        await super().start_running(reservation, context)
        assert self._entry(reservation).state is ExecutionState.RUNNING
        self._running_execution_ids.add(reservation.execution_id)
        self.running += 1

    async def confirm_closed(self, lease):
        await super().confirm_closed(lease)
        self.closed[lease.kind.value] += 1

    async def terminal(self, reservation, *, done_sent):
        await super().terminal(reservation, done_sent=done_sent)
        self.terminal_evidence += 1

    def _signal_stop(self, entry):
        # 在 Registry 锁内观察实际状态，连接租约仍在时才记录。
        execution_id = entry.reservation.execution_id
        if (execution_id in self._running_execution_ids and entry.state is ExecutionState.ABANDONED
                and any(resource.kind is ResourceKind.CONNECTION for resource in entry.resources.values())):
            self.abandoned_execution_ids.add(execution_id)
        super()._signal_stop(entry)


class OfflineTransport(httpx2.MockTransport):
    closed = False

    async def aclose(self):
        await super().aclose()
        self.closed = True


class Peer:
    def __init__(self, case, settings, control):
        assert case in _CASES
        origin = httpx.URL(settings.java_internal_base_url)
        assert origin.scheme == "http" and origin.host == "127.0.0.1" and origin.port
        self.case, self.settings, self.control = case, settings, control
        self.registry = ObservedRegistry()
        self.providers = []
        self.received = self.sent = self.injected = self.models = 0
        self.start_status = None
        self.grant = self.trace = self.grant_digest = None
        self.binding = {}
        self.http = []
        self.returned_facts = []
        self.reached = {key: asyncio.Event() for key in ("multi", "done", "eof")}
        self.releases = {key: asyncio.Event() for key in self.reached}
        self.stop = asyncio.Event()
        self.done = asyncio.Event()
        self.max_tools = 0 if case in {"no-tool", "unsafe"} else 2 if case in {"multi", "omitted"} else 1
        self.max_models = 3 if case == "multi" else 2 if self.max_tools else 1
        self.seed_text = None

    async def java_request(self, request):
        route = request.url.path
        assert request.method == "POST" and str(request.url) == self.settings.java_internal_base_url + route
        assert route in {P01, P02}
        assert request.headers["x-service-key"] == self.settings.python_to_java_service_key
        assert request.headers["x-execution-grant"] == self.grant and request.headers["x-request-id"] == self.trace
        payload = json.loads(request.content)
        if route == P01:
            assert not self.http
            self.binding = {"execution_id": payload["execution_id"], "conversation_id": payload["conversation_id"]}
            assert payload == {**self.binding, "purpose": "CHAT"}
        else:
            assert self.http and self.http[0] == {"path": P01, "status": 200}
            count = sum(entry["path"] == P02 for entry in self.http)
            assert self.models and count < self.max_tools
            assert payload == {**INTERVAL, "tool_call_id": f"b33-sales-{count + 1}"}

    async def java_response(self, response):
        assert response.headers["x-request-id"] == self.trace
        self.http.append({"path": response.request.url.path, "status": response.status_code})

    async def model(self, request):
        assert request.method == "POST" and str(request.url) == MODEL
        assert self.http[0] == {"path": P01, "status": 200} and self.models < self.max_models
        for private in (self.grant, self.trace, self.settings.python_to_java_service_key,
                        self.settings.java_to_python_service_key):
            assert all(private.encode() not in data for data in (request.content, *(v for _, v in request.headers.raw)))
        self.models += 1
        value = json.loads(request.content)
        assert value["model"] == "b33-requested-model"
        facts = [json.loads(m["content"])["data"] for m in value["messages"] if m["role"] == "tool"]
        self.returned_facts = [{"amount": f["sales_amount"], "orders": f["paid_order_count"]} for f in facts]
        if not self.max_tools:
            delta = {"content": GREETING if self.case == "no-tool" else SPOOFED}
            reason = "stop"
        elif self.models == 1 or self.case == "multi" and self.models == 2:
            if self.models == 2:
                assert self.returned_facts == [{"amount": "12.50", "orders": "1"}]
                await self.pause("multi")
            calls = [1, 2] if self.case == "omitted" else [self.models]
            delta = {"tool_calls": [
                {"index": index, "id": f"b33-sales-{number}", "type": "function",
                 "function": {"name": "get_sales_summary", "arguments": json.dumps(INTERVAL)}}
                for index, number in enumerate(calls)
            ]}
            reason = "tool_calls"
        else:
            assert len(facts) == self.max_tools
            self.seed_text = SPOOFED
            delta, reason = {"content": self.seed_text}, "stop"
        event = {"model": f"b33-actual-{self.models}",
                 "choices": [{"index": 0, "delta": delta, "finish_reason": reason}]}
        usage = {"choices": [], "usage": {"prompt_tokens": (0, 7, 11)[self.models - 1],
                                          "completion_tokens": (2, 3, 5)[self.models - 1]}}
        payload = f"data: {json.dumps(event)}\n\ndata: {json.dumps(usage)}\n\ndata: [DONE]\n\n"
        return httpx2.Response(200, headers={"Content-Type": "text/event-stream"}, content=payload.encode())

    def provider(self):
        transport = OfflineTransport(self.model)
        result = QwenProvider(LLMSettings(api_key="b33-test-offline-only", base_url="https://fixture.invalid/v1",
                                          model="b33-requested-model"), transport=transport)
        self.providers.append((result, transport))
        return result

    async def pause(self, name):
        self.reached[name].set()
        await asyncio.wait_for(self.releases[name].wait(), 25)

    async def control_request(self, request):
        if not compare_digest(request.headers.get("x-b33-control", ""), self.control):
            return JSONResponse({}, status_code=403)
        action = request.path_params["action"]
        phase = request.path_params["phase"]
        if action == "wait" and phase in self.reached:
            await asyncio.wait_for(self.reached[phase].wait(), 20)
        elif action == "release" and phase in self.releases:
            self.releases[phase].set()
        elif action == "stop" and phase == "peer":
            if self.received:
                try:
                    await asyncio.wait_for(self.done.wait(), _SHUTDOWN_WAIT_SECONDS)
                except TimeoutError:
                    return JSONResponse({"shutdown": "unconfirmed"}, status_code=504)
            self.stop.set()
        else:
            return JSONResponse({}, status_code=404)
        return JSONResponse({"ok": True})

    async def j01(self, scope, receive, send):
        if self.stop.is_set():
            await JSONResponse({}, status_code=503)(scope, receive, send)
            return
        self.received += 1
        assert self.received == 1
        headers = Headers(scope=scope)
        assert headers["x-service-key"] == self.settings.java_to_python_service_key
        self.grant, self.trace = headers["x-execution-grant"], headers["x-request-id"]
        self.grant_digest = hashlib.sha256(self.grant.encode()).hexdigest()
        status_event = None

        async def observe(message):
            nonlocal status_event
            if message["type"] == "http.response.start":
                self.start_status = message["status"]
            data = message.get("body", b"")
            if data.startswith(b"event: status\n"):
                status_event = json.loads(data.split(b"data: ", 1)[1])
            if self.case == "unsafe" and data.startswith(b"event: delta\n"):
                # 正式无工具流已替换模型原文；在测试传输边界模拟不可信的上游。
                delta = json.loads(data.split(b"data: ", 1)[1])
                assert delta["text"] == GREETING
                forged = DeltaEvent.model_validate({**delta, "text": SPOOFED})
                message = {**message, "body": f"event: delta\ndata: {forged.model_dump_json()}\n\n".encode()}
                self.injected += 1
            if data.startswith(b"event: done\n"):
                if self.case in _BEFORE_DONE:
                    await self.pause("done")
                if self.seed_text is not None:
                    message = await self.inject_model_frame(message, status_event, send)
                self.sent += 1
            if message["type"] == "http.response.body" and not message.get("more_body", False) and self.case == "deadline-eof":
                await self.pause("eof")
            await send(message)

        try:
            await J01Endpoint()(scope, receive, observe)
        finally:
            self.done.set()

    async def inject_model_frame(self, message, status_event, send):
        # Worker 的正常销售路径不会发送模型正文。测试把离线模型实际给出的正文放回传输流来挑战 Java 门禁。
        terminal = json.loads(message["body"].split(b"data: ", 1)[1])
        header = {key: terminal[key] for key in ("requestId", "execution_id", "conversation_id", "timestamp")}
        encoder = SSEEncoder(execution_id=header["execution_id"], conversation_id=header["conversation_id"],
                             request_id=header["requestId"], real_validation=True)
        encoder.encode(StatusEvent(**status_event))
        frame = encoder.encode(DeltaEvent(**header, seq=2, text=self.seed_text))
        await send({"type": "http.response.body", "body": frame, "more_body": True})
        self.injected += 1
        if self.case == "interrupt":
            await send({"type": "http.response.body", "body": b"", "more_body": False})
            # 已截断的 done 不得由真实 SSETransport 确认交接。
            raise OSError("B3-3 fixture cut before done")
        terminal["seq"] = 3
        data = terminal["execution_result"]
        refs = data["tool_calls"]
        if self.case == "omitted":
            refs.pop()
            data["model_usage"][0]["proposed_tool_count"] = 1
        elif self.case == "extra":
            refs.append({**refs[0], "tool_call_id": "b33-sales-phantom", "tool_seq": 2})
            data["model_usage"][0]["proposed_tool_count"] = 2
        elif self.case == "args":
            refs[0]["arguments"]["end_time"] = "2026-11-04T16:00:00.000Z"
        encoded = encoder.encode(RealDoneEvent.model_validate_json(json.dumps(terminal)))
        if self.case == "seq":
            refs[0]["tool_seq"] = 2
        elif self.case == "binding":
            terminal["execution_id"] = str(int(terminal["execution_id"]) + 1)
        if self.case in {"seq", "binding"}:
            # 专门让真实 Java Decoder/Validator 拒绝 wire 故障。
            encoded = f"event: done\ndata: {json.dumps(terminal)}\n\n".encode()
        return {**message, "body": encoded}


async def main(case):
    settings = Settings.from_env()
    peer = Peer(case, settings, os.environ["SHOPPILOT_B33_TEST_CONTROL"])
    auth = InternalServiceAuth(settings)
    buffers = EventBufferManager(peer.registry)
    async with httpx.AsyncClient(
        base_url=settings.java_internal_base_url, trust_env=False, follow_redirects=False,
        transport=httpx.AsyncHTTPTransport(retries=0, trust_env=False),
        event_hooks={"request": [peer.java_request], "response": [peer.java_response]},
    ) as client:
        orchestrator = ExecutionOrchestrator(peer.registry, P01Client(client, auth),
                                             agent_worker=AgentWorker(peer.provider, P02Client(client, auth), peer.registry))
        transport = SSETransport(peer.registry, buffers, J01Preflight(auth, orchestrator), real_validation=True)
        # Starlette 的 ASGI endpoint 对象直接调用生产 J01Endpoint。
        class Endpoint:
            async def __call__(self, scope, receive, send):
                await peer.j01(scope, receive, send)

        app = Starlette(routes=[Route(J01, Endpoint()), Route("/__b33/{action}/{phase}", peer.control_request, methods=["POST"])])
        app.state.sse_transport = transport
        async with serve(app) as origin:
            print(json.dumps({"ready": origin}), flush=True)
            await asyncio.wait_for(peer.stop.wait(), 45)
        await peer.registry.shutdown()
        await transport.reap()
        if transport._reaper is not None:
            await transport._reaper
    report = asdict(await peer.registry.shutdown_report())
    assert report["pending_tasks"] == report["active_slots"] == report["unconfirmed_resources"] == 0
    assert not transport._sessions and (await buffers.snapshot()).bytes_used == 0
    assert client.is_closed and all(p.cleanup_status.value == "closed" and t.closed for p, t in peer.providers)
    result = {
        "mode": case, **peer.binding, "request_id": peer.trace, "grant_digest": peer.grant_digest,
        "j01": peer.received, "j01_status": peer.start_status, "java_http": peer.http, "model_calls": peer.models,
        "model_cleanup": [p.cleanup_status.value for p, _ in peer.providers], "java_client_closed": client.is_closed,
        "injected": peer.injected, "wire_done": peer.sent, "done_ack": peer.registry.terminal_evidence,
        "abandoned": len(peer.registry.abandoned_execution_ids),
        "abandoned_execution_ids": sorted(peer.registry.abandoned_execution_ids),
        "registry": report, "closed": dict(peer.registry.closed),
        "reservation": peer.registry.reservations, "running": peer.registry.running, "tool_facts": peer.returned_facts,
    }
    payload = json.dumps(result)
    assert all(secret is None or secret not in payload for secret in (peer.grant, settings.python_to_java_service_key,
                                                    settings.java_to_python_service_key, peer.control))
    print(payload, flush=True)


if __name__ == "__main__":
    logging.disable(logging.CRITICAL)
    sys.stdout.reconfigure(encoding="utf-8")
    try:
        asyncio.run(main(sys.argv[1]))
    except Exception as error:
        print(json.dumps({"error": type(error).__name__}), flush=True)
        sys.exit(1)
