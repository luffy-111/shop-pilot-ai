"""只在隔离联验进程内观察真实 J01、P01、P02，模型使用既有离线替身。"""
import asyncio
import os

import httpx
from phase09_j01_peer import run
from v11_batch02_peer import semantic_model, _sse_reply


async def main():
    # 通过父进程专用管道同步，不记录请求头或授权内容。
    mode = ""
    audit = {}
    grant = None
    send = httpx.AsyncClient.send

    def control(command):
        nonlocal mode, grant
        if command == "audit":
            return audit
        if command == "grant":
            return grant
        mode = command
        grant = None
        audit.clear()
        audit.update(context=0, tools=0, provider=0, proposed=0)
        return True

    async def observe(client, request, **kwargs):
        nonlocal grant
        path = request.url.path
        if path.startswith("/internal/v1/tools/"):
            audit["tools"] += 1
        response = await send(client, request, **kwargs)
        if path == "/internal/v1/agent/context" and response.status_code == 200:
            grant = request.headers["x-execution-grant"]
            audit["context"] += 1
            if mode == "before":
                await asyncio.Event().wait()
        return response

    async def provider(payload):
        audit["provider"] += 1
        if mode in ("after", "direct"):
            await asyncio.Event().wait()
        # DeepSeek 将结构化 Schema 写入系统消息，响应格式不带千问的 Schema 名称。
        if payload.get("response_format", {}).get("type") == "json_object":
            assert audit["provider"] in (1, 2)
            return _sse_reply({"content": '{"action":"LIST_PRODUCTS"}' if audit["provider"] == 1
                               else '{"verdict":"SUPPORTED"}'})
        if payload.get("tools") and not any(m["role"] == "tool" for m in payload["messages"]):
            number = {"one": 1, "two": 2, "three": 3, "regular": 3}[mode]
            audit["proposed"] = number
            calls = [{"index": i, "id": f"list-{i}", "type": "function",
                      "function": {"name": "list_products", "arguments": '{"page":1,"size":10}'}}
                     for i in range(number)]
            return _sse_reply({"tool_calls": calls}, "tool_calls")
        return await semantic_model(payload)

    httpx.AsyncClient.send = observe
    os.environ["J01_FAST_PATH_ENABLED"] = "true"
    await run(semantic_model=provider, control=control, model_limit=64, peer_port=int(os.environ["PEER_PORT"]), demo=True)


if __name__ == "__main__":
    asyncio.run(main())
