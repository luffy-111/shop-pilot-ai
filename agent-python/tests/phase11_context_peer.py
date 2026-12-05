"""用确定性模型替身启动正式 J01，P01、许可和 P02 保留真实回环 HTTP。"""

import asyncio
import json
import os

import httpx2

from phase09_j01_peer import YESTERDAY, run


async def model(payload):
    messages = payload["messages"]
    if "response_format" in payload:
        request = json.loads(messages[-1]["content"])
        question = request["question"]
        projection = request["trusted_projection"]
        answer = question == "昨天"
        assert answer or question == "帮我查一下销售额。"
        assert projection["turn_time_anchor"] == "2026-11-04T08:15:20.123Z"
        existing = projection["existing_answer"]
        if answer:
            assert existing["missing_slots"] == ["TIME_RANGE"]
            assert existing["confirmed_context"]["metrics"] == ["GROSS_SALES_AMOUNT"]
        else:
            assert existing is None
        candidate = {
            "intent": "BUSINESS_ANALYTICS", "relation": "CONTINUE" if answer else "INDEPENDENT",
            "relation_evidence": None, "source_execution_id": None, "has_other_conditions": False,
            "metrics": [] if answer else [{"metric": "GROSS_SALES_AMOUNT", "evidence": {"quote": "销售额", "occurrence": None}}],
            "time": {"kind": "YESTERDAY", "evidence": {"quote": "昨天", "occurrence": None}} if answer else None,
        }
        delta, reason = {"content": json.dumps(candidate)}, "stop"
    else:
        assert messages[1]["content"] == "昨天"
        facts = [json.loads(item["content"])["data"] for item in messages if item["role"] == "tool"]
        if facts:
            fact, = facts
            assert fact["interval"] == {**YESTERDAY, "boundary": "[start,end)"}
            assert fact["sales_amount"] == "7.25" and fact["basis"] == "PAID_AT_GROSS"
            delta, reason = {"content": "模型伪造金额 999.99 CNY"}, "stop"
        else:
            delta = {"tool_calls": [{"index": 0, "id": "p11-sales", "type": "function",
                                    "function": {"name": "get_sales_summary", "arguments": json.dumps(YESTERDAY)}}]}
            reason = "tool_calls"
    event = {"model": "phase11-fixture", "choices": [{"index": 0, "delta": delta, "finish_reason": reason}]}
    usage = {"choices": [], "usage": {"prompt_tokens": 6, "completion_tokens": 2}}
    wire = f"data: {json.dumps(event)}\n\ndata: {json.dumps(usage)}\n\ndata: [DONE]\n\n"
    return httpx2.Response(200, headers={"Content-Type": "text/event-stream"}, content=wire.encode())


if __name__ == "__main__":
    os.environ["J01_CONTEXT_ENABLED"] = "true"

    asyncio.run(run(semantic_model=model))
