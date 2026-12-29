"""V1.1 Batch 02 真实组件联验 Python Peer：运行正式 FastAPI + Uvicorn，仅以确定性替身替代外部 Qwen。"""

import asyncio
import json
import os
import re

import httpx2
from phase09_j01_peer import run

from evals.fixtures import CompletionFixture
from evals.fixtures_v2 import adapt_v1_reply


def _sse_reply(delta: dict, finish_reason: str = "stop", prompt_tokens: int = 12, completion_tokens: int = 8):
    choice = {
        "model": "v11-fake-qwen",
        "choices": [{"index": 0, "delta": delta, "finish_reason": finish_reason}],
    }
    usage = {"choices": [], "usage": {"prompt_tokens": prompt_tokens, "completion_tokens": completion_tokens}}
    wire = "".join(f"data: {json.dumps(event, ensure_ascii=False)}\n\n" for event in (choice, usage)) + "data: [DONE]\n\n"
    return httpx2.Response(200, headers={"Content-Type": "text/event-stream"}, content=wire.encode("utf-8"))


def _plan_for_question(question: str) -> dict:
    if "名称包含苹果" in question:
        return {"action": "LIST_PRODUCTS", "keyword": "苹果", "product_status": "ON_SALE"}
    if "有什么商品" in question or "列出我的商品" in question or "查一下我的商品" in question:
        return {"action": "LIST_PRODUCTS"}
    if "这个商品多少钱" in question:
        return {"action": "MISSING_PARAM"}
    sku_match = re.search(r"(SKU-[A-Za-z0-9-]+)", question)
    if sku_match:
        return {"action": "GET_PRODUCT_DETAIL", "sku": sku_match.group(1)}
    ord_match = re.search(r"(ORD-[A-Za-z0-9-]+)", question)
    if ord_match:
        return {"action": "GET_ORDER_DETAIL", "order_no": ord_match.group(1)}
    if "这个订单" in question:
        return {"action": "MISSING_PARAM"}
    if "待处理订单" in question or "待支付订单" in question:
        return {"action": "LIST_ORDERS", "order_status": "CREATED"}
    if "昨天有哪些已付款订单" in question:
        return {"action": "LIST_ORDERS", "order_status": "PAID", "time_window": "YESTERDAY"}
    if question == "列出我的订单" or "最近有哪些订单" in question:
        return {"action": "LIST_ORDERS"}
    return {"action": "UNSUPPORTED"}


async def semantic_model(payload: dict):
    messages = payload["messages"]
    system_prompt = messages[0]["content"]
    user_content = messages[1]["content"]
    fmt = payload.get("response_format") or {}
    schema_name = (fmt.get("json_schema") or {}).get("name", "")

    # 1. Batch 02 目录/订单语义规划 INTERPRET
    if schema_name == "catalog_plan_v1":
        return _sse_reply({"content": json.dumps(_plan_for_question(user_content), ensure_ascii=False)})

    # 2. Batch 02 目录/订单语义复核 REVIEW
    if schema_name == "catalog_review_v1":
        return _sse_reply({"content": json.dumps({"verdict": "SUPPORTED"})})

    # 3. 既有销售统计语义 INTERPRET / REVIEW（v2）
    if schema_name == "structured_intent_v2":
        question = user_content
        try:
            parsed = json.loads(user_content)
            if isinstance(parsed, dict) and isinstance(parsed.get("question"), str):
                question = parsed["question"]
        except ValueError:
            pass
        if "昨天卖了多少钱" in question:
            v1 = {
                "schema_version": 1,
                "intent_type": "SALES_ANALYSIS",
                "requested_metrics": [{"metric": "GROSS_SALES_AMOUNT", "evidence": {"quote": "卖了多少钱", "occurrence": None}}],
                "time_expression": {"kind": "YESTERDAY", "evidence": {"quote": "昨天", "occurrence": None}},
                "constraints": [],
                "clarification": None,
                "intent_evidence": [{"quote": question, "occurrence": None}],
            }
            v2 = adapt_v1_reply(question, CompletionFixture(json.dumps(v1, ensure_ascii=False))).text
            return _sse_reply({"content": v2})
        v1 = {
            "schema_version": 1, "intent_type": "BUSINESS_UNSUPPORTED",
            "requested_metrics": [], "time_expression": None,
            "constraints": [], "clarification": None,
            "intent_evidence": [{"quote": question, "occurrence": None}],
        }
        v2 = adapt_v1_reply(question, CompletionFixture(json.dumps(v1, ensure_ascii=False))).text
        return _sse_reply({"content": v2})

    # 4. AGENT 工具调用 / 最终答复阶段
    tools = payload.get("tools") or []
    tool_messages = [m for m in messages if m["role"] == "tool"]
    if tool_messages:
        last_tool = json.loads(tool_messages[-1]["content"])
        return _sse_reply({"content": last_tool.get("answer", "查询完成")})

    if tools:
        tool_name = tools[0]["function"]["name"]
        # 从系统提示词中读取已批准的规范参数（唯一允许的参数/区间）
        arg_match = re.search(r"唯一允许的(?:参数|区间)是\s*(\{.*?\})。", system_prompt)
        assert arg_match is not None, f"Missing approved arguments in system prompt: {system_prompt}"
        approved_args = json.loads(arg_match.group(1))
        call_id = f"fake-{tool_name}-1"
        return _sse_reply(
            {
                "tool_calls": [{
                    "index": 0,
                    "id": call_id,
                    "type": "function",
                    "function": {"name": tool_name, "arguments": json.dumps(approved_args, ensure_ascii=False)},
                }]
            },
            finish_reason="tool_calls",
        )

    return _sse_reply({"content": "你好，我是 ShopPilot AI 经营助手。"})


if __name__ == "__main__":
    os.environ["J01_FAST_PATH_ENABLED"] = "true"
    asyncio.run(run(semantic_model=semantic_model, model_limit=120))
