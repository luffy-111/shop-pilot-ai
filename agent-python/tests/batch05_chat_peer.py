"""隔离 RAG 验收的聊天替身及一次性真实冒烟预算门禁。"""

import asyncio
import json
import os
from pathlib import Path

import httpx2

from app.clients.qwen_provider import QwenProvider


LIVE_QUERIES = ("退货规则是什么？", "SKU-431", "航天退税审批细则是什么？")
LIVE_EXCERPTS = ("退货规则：虚构门店允许在七天内退货。", "SKU-431 只能在虚构展台领取。")
ENDPOINT = "https://maas.qianwenaiapi.com/compatible-mode/v1/chat/completions"


class Batch05Chat:
    def __init__(self, mode):
        self.live = mode == "live"
        self.per_question = {}
        self.requests = self.completed = self.headers_sent = self.reserved = 0
        self.prompt_tokens = self.completion_tokens = 0
        self.stopped = False
        self.release = asyncio.Event()
        self.journal = None
        if self.live:
            self.journal = Path(os.environ["BATCH05_CHAT_JOURNAL"])
            with self.journal.open("x", encoding="utf-8") as stream:
                stream.write('{"event":"claimed"}\n')

    def record(self, **evidence):
        if self.journal is not None:
            with self.journal.open("a", encoding="utf-8") as stream:
                stream.write(json.dumps(evidence) + "\n")

    def usage(self):
        return {"requests": self.requests, "headers_sent": self.headers_sent, "completed": self.completed,
                "prompt_tokens": self.prompt_tokens, "completion_tokens": self.completion_tokens,
                "reserved_tokens": self.reserved, "stopped": self.stopped}

    async def pause(self, stage):
        assert not self.live
        self.release.clear()
        print(stage, flush=True)
        await asyncio.wait_for(self.release.wait(), 15)

    def provider(self, config):
        owner = self

        class BudgetTransport(httpx2.AsyncHTTPTransport):
            async def handle_async_request(self, request):
                body = json.loads(request.content)
                query = body["messages"][1]["content"]
                calls = owner.per_question.get(query, 0)
                max_output = body["max_completion_tokens"]
                reserve = len(request.content) + 1024 + max_output
                if (owner.stopped or str(request.url) != ENDPOINT or request.method != "POST"
                        or body["model"] != "qwen3.7-plus" or query not in LIVE_QUERIES or calls >= 2
                        or owner.requests >= 6 or type(max_output) is not int or not 1 <= max_output <= 768
                        or owner.reserved + reserve > 30_000):
                    raise RuntimeError("Batch 05 live request refused by the budget gate")
                if calls == 0:
                    assert len(body["messages"]) == 2 and [tool["function"]["name"] for tool in body["tools"]] == ["search_store_knowledge"]
                else:
                    assert len(body["messages"]) == 4 and not body.get("tools") and query != LIVE_QUERIES[2]
                    excerpts = json.loads(body["messages"][-1]["content"])["untrusted_excerpts"]
                    assert excerpts == [{"id": 1, "text": LIVE_EXCERPTS[LIVE_QUERIES.index(query)]}]
                owner.per_question[query] = calls + 1
                owner.requests += 1
                owner.reserved += reserve
                owner.record(event="reserved", scenario=LIVE_QUERIES.index(query) + 1, round=calls + 1, tokens=reserve)
                previous = request.extensions.get("trace")

                async def trace(event, info):
                    if event == "http11.send_request_headers.complete":
                        owner.headers_sent += 1
                        owner.record(event="headers_sent", request=owner.requests)
                    if previous is not None:
                        await previous(event, info)

                request.extensions["trace"] = trace
                response = await super().handle_async_request(request)
                owner.record(event="http_response", status=response.status_code)
                return response

        class ObservedProvider(QwenProvider):
            async def complete(self, messages, **options):
                try:
                    result = await super().complete(messages, **options)
                    if owner.live:
                        prompt, completion = result.usage.prompt_tokens, result.usage.completion_tokens
                        if (prompt is None or completion is None or result.model != "qwen3.7-plus"
                                or owner.prompt_tokens + owner.completion_tokens + prompt + completion > 30_000):
                            raise RuntimeError("Batch 05 live response could not be reconciled")
                        owner.prompt_tokens += prompt
                        owner.completion_tokens += completion
                        owner.record(event="completion", model=result.model, prompt_tokens=prompt,
                                     completion_tokens=completion, finish_reason=result.finish_reason)
                    owner.completed += 1
                    return result
                except BaseException:
                    if owner.live:
                        owner.stopped = True
                        owner.record(event="stop", request=owner.requests)
                    raise

        transport = (BudgetTransport(retries=0, trust_env=False, http2=False) if self.live
                     else httpx2.MockTransport(self.mock_reply))
        return ObservedProvider(config, transport=transport)

    async def mock_reply(self, request):
        self.requests += 1
        body = json.loads(request.content)
        messages = body["messages"]
        question = messages[1]["content"]
        fmt = body.get("response_format") or {}
        schema_name = (fmt.get("json_schema") or {}).get("name", "")
        tools = [tool["function"]["name"] for tool in body.get("tools", ())]
        finish = "stop"
        delta = {"content": "这是隔离模型替身。"}
        if schema_name == "catalog_plan_v1":
            delta = {"content": json.dumps({"action": "LIST_PRODUCTS"})}
        elif schema_name == "catalog_review_v1":
            delta = {"content": json.dumps({"verdict": "SUPPORTED"})}
        elif tools == ["list_products"] and len(messages) == 2:
            finish = "tool_calls"
            delta = {"tool_calls": [{"index": 0, "id": "catalog-fixture-1", "type": "function",
                                     "function": {"name": "list_products", "arguments": json.dumps({"page": 1, "size": 10})}}]}
        elif tools == ["search_store_knowledge"]:
            assert len(messages) == 2
            finish = "tool_calls"
            delta = {"tool_calls": [{"index": 0, "id": "knowledge-fixture-1", "type": "function",
                                     "function": {"name": tools[0], "arguments": json.dumps({"query": question})}}]}
        elif tools == ["get_sales_summary"] and len(messages) == 2:
            finish = "tool_calls"
            delta = {"tool_calls": [{"index": 0, "id": "sales-fixture-1", "type": "function",
                                     "function": {"name": tools[0], "arguments": json.dumps({
                                         "start_time": "2026-11-01T16:00:00.000Z", "end_time": "2026-11-03T16:00:00.000Z",
                                         "time_zone": "Asia/Shanghai",
                                     })}}]}
        elif messages[-1]["role"] == "tool" and not tools:
            tool_payload = json.loads(messages[-1]["content"])
            if "untrusted_excerpts" not in tool_payload:
                delta = {"content": tool_payload.get("answer", "查询完成")}
            else:
                excerpts = tool_payload["untrusted_excerpts"]
                assert excerpts and set(excerpts[0]) == {"id", "text"}
                if question == "模型期限":
                    raise httpx2.ReadTimeout("controlled model timeout", request=request)
                if question in {"生成期撤权", "生成期撤流", "生成期取消"}:
                    try:
                        await self.pause("generation-wait")
                    except asyncio.CancelledError:
                        if question == "生成期取消":
                            print("model-cancelled", flush=True)
                        raise
                delta = {"content": {"证据编号越界": '{"citations":[2]}', "证据编号重复": '{"citations":[1,1]}',
                                     "额外自由文本": '{"citations":[1],"answer":"伪造销售额999"}'}.get(question, '{"citations":[1]}')}
        payload = {"model": "qwen3.7-plus", "choices": [{"index": 0, "delta": delta, "finish_reason": finish}],
                   "usage": {"prompt_tokens": 6, "completion_tokens": 2}}
        return httpx2.Response(200, headers={"content-type": "text/event-stream"},
                               content=("data: " + json.dumps(payload) + "\n\ndata: [DONE]\n\n").encode())
