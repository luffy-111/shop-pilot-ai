"""按 DeepSeek 流式合同生成离线响应。"""
import json
from uuid import uuid4

import httpx2


def chunk(delta, reason="stop", **fields):
    return {"id": uuid4().hex, "model": "deepseek-flash",
            "choices": [{"index": 0, "delta": delta, "finish_reason": reason}],
            "usage": {"prompt_tokens": 15, "completion_tokens": 10}, **fields}


def event(data):
    return f"data: {json.dumps(data)}\n\n".encode()


def demo_reply(delta, reason="stop", **fields):
    return httpx2.Response(200, headers={"Content-Type": "text/event-stream"},
                           content=event(chunk(delta, reason, **fields)) + b"data: [DONE]\n\n")
