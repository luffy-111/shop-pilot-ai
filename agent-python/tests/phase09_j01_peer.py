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
from phase08_agent_runner import INTERVAL


async def run():
    with socket.socket() as listener:
        listener.bind(("127.0.0.1", 0))
        print(listener.getsockname()[1], flush=True)
        origin = await asyncio.to_thread(sys.stdin.readline)
        assert origin.startswith("http://127.0.0.1:")
        os.environ.update(JAVA_INTERNAL_BASE_URL=origin.strip(), J01_WORKER_MODE="real",
                          LLM_PROVIDER="qwen", LLM_API_KEY="synthetic-phase09-only",
                          LLM_BASE_URL="https://phase09.invalid/v1", LLM_MODEL="phase09-target")
        os.environ.pop("LLM_ENABLE_THINKING", None)
        calls = 0
        registry = None

        async def model(request):
            nonlocal calls
            assert str(request.url) == "https://phase09.invalid/v1/chat/completions" and calls < 7
            for name in ("JAVA_TO_PYTHON_SERVICE_KEY", "PYTHON_TO_JAVA_SERVICE_KEY"):
                assert os.environ[name].encode() not in request.content
            assert request.headers.get("x-execution-grant") is None
            calls += 1
            messages = json.loads(request.content)["messages"]
            question = next(item["content"] for item in messages if item["role"] == "user")
            usage = {"choices": [], "usage": {"prompt_tokens": 6, "completion_tokens": 2}}
            if question in {"normal", "unknown-usage", "length", "content-filter", "missing-terminator"}:
                delta = {"content": "Untrusted offline model text"}
                reason = {"length": "length", "content-filter": "content_filter"}.get(question, "stop")
                if question == "unknown-usage":
                    usage = {"choices": [], "usage": {"prompt_tokens": 0}}
            elif calls == 1:
                delta = {"tool_calls": [{"index": 0, "id": "phase09-sales", "type": "function",
                                         "function": {"name": "get_sales_summary", "arguments": json.dumps(INTERVAL)}}]}
                reason = "tool_calls"
            else:
                facts = [json.loads(item["content"])["data"] for item in messages if item["role"] == "tool"]
                assert len(facts) == 1 and facts[0]["sales_amount"] == "12.50" and facts[0]["paid_order_count"] == "1"
                delta, reason = {"content": "模型伪造金额 999.99 CNY"}, "stop"
            choice = {"model": "phase09-actual", "choices": [{"index": 0, "delta": delta, "finish_reason": reason}]}
            wire = "".join(f"data: {json.dumps(event)}\n\n" for event in (choice, usage))
            if question != "missing-terminator":
                wire += "data: [DONE]\n\n"
            return httpx2.Response(200, headers={"Content-Type": "text/event-stream"}, content=wire.encode())

        main.QwenProvider = lambda settings: QwenProvider(settings, transport=httpx2.MockTransport(model))

        class Server(uvicorn.Server):
            async def startup(self, sockets=None):
                nonlocal registry
                await super().startup(sockets)
                if self.started:
                    registry = main.app.state.execution_registry
                    print("ready", flush=True)

        server = Server(uvicorn.Config(main.app, lifespan="on", access_log=False, log_level="error"))

        async def stop():
            await asyncio.to_thread(sys.stdin.readline)
            server.should_exit = True

        stopper = asyncio.create_task(stop())
        await server.serve(sockets=[listener])
        await stopper
        assert registry is not None and not server.server_state.connections and not server.server_state.tasks
        report = await registry.shutdown_report()
        print(f"closed {calls} {report.active_slots} {report.pending_tasks} {report.unconfirmed_resources}", flush=True)
        assert report.active_slots == report.pending_tasks == report.unconfirmed_resources == 0


if __name__ == "__main__":
    asyncio.run(run())
