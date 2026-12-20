"""以正式 J01 lifespan 启动回环服务，仅替换 Qwen 网络传输。"""

import asyncio
import json
import os
import socket
import sys

import httpx2
import uvicorn

from app import main
from app.clients.qwen_provider import QwenProvider


INTERVAL = {"start_time": "2026-10-19T16:00:00.000Z", "end_time": "2026-11-03T16:00:00.000Z",
            "time_zone": "Asia/Shanghai"}
YESTERDAY = {**INTERVAL, "start_time": "2026-11-02T16:00:00.000Z"}
SALES_CASES = {
    "统计一下最近半个月的销售额": (INTERVAL, "12.50"),
    "昨天支付订单有多少": (YESTERDAY, "7.25"),
    "昨天销售额是多少": (YESTERDAY, "7.25"),
}
NO_TOOL_CASES = {"你好": "normal", "你是谁": "unknown-usage", "您好": "length", "早上好": "content-filter",
                 "晚上好": "missing-terminator", "昨天营业额": "model-declined"}


async def run(*, semantic_model=None, control=None, model_limit=None, live_provider=None, peer_port=0, demo=False):
    with socket.socket() as listener:
        listener.bind(("127.0.0.1", peer_port))
        print(listener.getsockname()[1], flush=True)
        origin = await asyncio.to_thread(sys.stdin.readline)
        assert origin.startswith("http://127.0.0.1:")
        os.environ.update(JAVA_INTERNAL_BASE_URL=origin.strip(), J01_WORKER_MODE="real",
                          J01_SEMANTIC_MODE="llm" if semantic_model is not None or live_provider is not None else "rules")
        if live_provider is None:
            os.environ.update(LLM_PROVIDER="qwen", LLM_API_KEY="synthetic-phase09-only",
                              LLM_BASE_URL="https://phase09.invalid/v1", LLM_MODEL="phase09-target")
            os.environ.pop("LLM_ENABLE_THINKING", None)
            if demo:
                os.environ.update(LLM_PROVIDER="deepseek", LLM_BASE_URL="https://api.deepseek.com",
                                  LLM_MODEL="deepseek-flash", LLM_ENABLE_THINKING="false")
        elif semantic_model is not None or control is None:
            raise ValueError("Live peer requires its own controls and cannot use a model fixture")
        calls = 0
        registry = None

        async def model(request):
            nonlocal calls
            assert str(request.url) == ("https://api.deepseek.com/chat/completions" if demo
                                        else "https://phase09.invalid/v1/chat/completions")
            assert calls < (model_limit or (80 if semantic_model is not None else 12))
            for name in ("JAVA_TO_PYTHON_SERVICE_KEY", "PYTHON_TO_JAVA_SERVICE_KEY"):
                assert os.environ[name].encode() not in request.content
            assert request.headers.get("x-execution-grant") is None
            calls += 1
            payload = json.loads(request.content)
            if semantic_model is not None:
                return await semantic_model(payload)
            messages = payload["messages"]
            question = next(item["content"] for item in messages if item["role"] == "user")
            scenario = NO_TOOL_CASES.get(question)
            usage = {"choices": [], "usage": {"prompt_tokens": 6, "completion_tokens": 2}}
            if scenario is not None:
                assert ("tools" in payload) is (scenario == "model-declined")
                delta = {"content": "Untrusted offline model text"}
                reason = {"length": "length", "content-filter": "content_filter"}.get(scenario, "stop")
                if scenario == "unknown-usage":
                    usage = {"choices": [], "usage": {"prompt_tokens": 0}}
            else:
                interval, amount = SALES_CASES[question]
                assert all(value in messages[0]["content"] for value in interval.values())
                assert [tool["function"]["name"] for tool in payload["tools"]] == ["get_sales_summary"]
                facts = [json.loads(item["content"])["data"] for item in messages if item["role"] == "tool"]
                if facts:
                    fact, = facts
                    assert fact["interval"] == {**interval, "boundary": "[start,end)"}
                    assert fact["basis"] == "PAID_AT_GROSS" and fact["currency"] == "CNY"
                    assert fact["sales_amount"] == amount and fact["paid_order_count"] == "1"
                    delta, reason = {"content": "模型伪造金额 999.99 CNY"}, "stop"
                else:
                    delta = {"tool_calls": [{"index": 0, "id": "phase09-sales", "type": "function",
                                            "function": {"name": "get_sales_summary", "arguments": json.dumps(interval)}}]}
                    reason = "tool_calls"
            choice = {"model": "phase09-actual", "choices": [{"index": 0, "delta": delta, "finish_reason": reason}]}
            wire = "".join(f"data: {json.dumps(event)}\n\n" for event in (choice, usage))
            if scenario != "missing-terminator":
                wire += "data: [DONE]\n\n"
            return httpx2.Response(200, headers={"Content-Type": "text/event-stream"}, content=wire.encode())

        main.QwenProvider = (lambda settings: QwenProvider(settings, transport=httpx2.MockTransport(model))) if live_provider is None else live_provider

        class Server(uvicorn.Server):
            async def startup(self, sockets=None):
                nonlocal registry
                await super().startup(sockets)
                if self.started:
                    registry = main.app.state.execution_registry
                    print("ready", flush=True)

        server = Server(uvicorn.Config(main.app, lifespan="on", access_log=False, log_level="error"))

        async def stop():
            while command := (await asyncio.to_thread(sys.stdin.readline)).strip():
                if command == "model-calls":
                    print(calls if live_provider is None else live_provider.requests, flush=True)
                elif control is not None:
                    print(json.dumps(control(command), ensure_ascii=True), flush=True)
                else:
                    raise AssertionError("Unknown peer control command")
            server.should_exit = True

        stopper = asyncio.create_task(stop())
        await server.serve(sockets=[listener])
        await stopper
        assert registry is not None and not server.server_state.connections and not server.server_state.tasks
        report = await registry.shutdown_report()
        count = calls if live_provider is None else live_provider.requests
        print(f"closed {count} {report.active_slots} {report.pending_tasks} {report.unconfirmed_resources}", flush=True)
        assert report.active_slots == report.pending_tasks == report.unconfirmed_resources == 0


if __name__ == "__main__":
    asyncio.run(run())
