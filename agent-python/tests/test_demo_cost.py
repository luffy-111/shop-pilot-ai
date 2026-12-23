import asyncio
import json
from dataclasses import replace
from unittest.mock import AsyncMock

import httpx2
import pytest

from app.clients.qwen_provider import ProviderError, QwenProvider, StructuredOutputMode
from app.core.llm_settings import LLMSettings
from app.semantics.model_session import ModelCallBudgetExhausted
from app.workers.agent_worker import _Run
from tests.test_execution_registry import run_async
from tests.demo_stream import chunk, demo_reply, event
from tests.test_qwen_provider import Body, DONE, TOOLS, reply
from tests.test_v1_1_batch02_catalog_tools import _run_j01_catalog, java_reply


SETTINGS = LLMSettings(api_key="offline", provider="deepseek", model="deepseek-flash",
                       base_url="https://api.deepseek.com", enable_thinking=False)
MESSAGES = [{"role": "system", "content": "规则"}, {"role": "user", "content": "商品 list 🍎"}]


def response():
    return demo_reply({"content": "{}"})


def test_demo_p01_through_planning_review_tool_and_summary():
    sent = []
    tool = {"index": 0, "id": "list-1", "type": "function",
            "function": {"name": "list_products", "arguments": '{"page":1,"size":10}'}}
    replies = [{"content": '{"action":"LIST_PRODUCTS"}'}, {"content": '{"verdict":"SUPPORTED"}'},
               {"tool_calls": [tool]}, {"content": "查询完成"}]

    def handle(request):
        delta = replies[len(sent)]
        sent.append(json.loads(request.content))
        return demo_reply(delta, "tool_calls" if "tool_calls" in delta else "stop")

    frames, dispatched = _run_j01_catalog(
        "我的店铺现在有什么商品？", [],
        lambda req: java_reply(data={"items": [], "page": 1, "size": 10, "total": "0", "has_data": False}),
        context_override={"demo_limits": {"chats": 4, "tools": 2}},
        provider_factory=lambda: QwenProvider(SETTINGS, transport=httpx2.MockTransport(handle)),
    )
    assert frames[-1][1]["status"] == "SUCCEEDED"
    assert len(sent) == 4 and len(dispatched) == 2
    assert all(body["max_tokens"] == 512 and "max_completion_tokens" not in body
               and body["thinking"] == {"type": "disabled"} for body in sent)
    assert "tools" in sent[2] and sent[3]["messages"][-1]["role"] == "tool"


@run_async
async def test_final_request_after_schema_adaptation_and_exact_byte_limit():
    sent = []

    def handle(request):
        sent.append(request.content)
        return response()

    async with QwenProvider(SETTINGS, transport=httpx2.MockTransport(handle)) as provider:
        provider.bind_demo()
        for opts in ({}, {"tools": TOOLS}, {"structured_output": StructuredOutputMode.JSON_SCHEMA}):
            await provider.complete(MESSAGES, remaining_seconds=3, **opts)
            body = json.loads(sent[-1])
            assert body["max_tokens"] == 512 and "max_completion_tokens" not in body
            assert body["thinking"] == {"type": "disabled"} and body["stream"] is True
            assert body["messages"][-1] == MESSAGES[-1]
        assert "JSON Schema" in body["messages"][0]["content"]
        assert "tools" in json.loads(sent[1])
        pad = "a" * (32768 - len(sent[2]))
        for extra in ("", "x"):
            messages = [MESSAGES[0], {"role": "user", "content": MESSAGES[1]["content"] + pad + extra}]
            if not extra:
                await provider.complete(messages, remaining_seconds=3, **opts)
                assert len(sent[-1]) == 32768
            else:
                with pytest.raises(ProviderError):
                    await provider.complete(messages, remaining_seconds=3, **opts)
        assert len(sent) == 4


@run_async
@pytest.mark.parametrize("part", ["system", "user", "assistant", "tool", "rag", "schema"])
async def test_rejects_oversize_before_transport(part):
    sent = []
    large = "文🌍" * 8192
    messages, tools = list(MESSAGES), []
    if part == "schema":
        tools = [{"type": "function", "function": {"name": "lookup", "description": large}}]
    elif part in ("tool", "rag"):
        messages.append({"role": "tool", "tool_call_id": "a",
                         "content": large if part == "tool" else json.dumps({"untrusted_excerpts": [large]})})
    else:
        messages.insert(0, {"role": part, "content": large})
    async with QwenProvider(SETTINGS, transport=httpx2.MockTransport(sent.append)) as provider:
        provider.bind_demo()
        with pytest.raises(ProviderError):
            await provider.complete(messages, remaining_seconds=3, tools=tools)
    assert not sent


@run_async
@pytest.mark.parametrize("change", [{"provider": "qwen"}, {"model": "other"}, {"enable_thinking": True},
                                    {"enable_thinking": None}, {"max_output_tokens": 513},
                                    {"base_url": "https://other.invalid"}])
async def test_unapproved_setting_cannot_bind(change):
    async with QwenProvider(replace(SETTINGS, **change), transport=httpx2.MockTransport(response)) as provider:
        with pytest.raises(ProviderError):
            provider.bind_demo()


@run_async
async def test_no_network_permission_for_demo():
    async with QwenProvider(SETTINGS) as provider:
        with pytest.raises(ProviderError):
            provider.bind_demo()


@run_async
async def test_reject_reasoning_content_and_preserve_ordinary_contract():
    sent = []

    def handle(request):
        sent.append(json.loads(request.content))
        return demo_reply({"reasoning_content": "unexpected", "content": "ok"})

    async with QwenProvider(SETTINGS, transport=httpx2.MockTransport(handle)) as provider:
        provider.bind_demo()
        with pytest.raises(ProviderError):
            await provider.complete(MESSAGES, remaining_seconds=3)
    async with QwenProvider(SETTINGS, transport=httpx2.MockTransport(handle)) as ordinary:
        await ordinary.complete(MESSAGES, remaining_seconds=3)
    assert sent[1]["max_completion_tokens"] == 512 and "max_tokens" not in sent[1]


def run_budget():
    return _Run(AsyncMock(remaining_seconds=AsyncMock(return_value=30)), None,
                asyncio.get_running_loop().time() + 30, model_limit=4)


@run_async
async def test_failure_timeout_fallback_and_fifth_call_share_one_budget():
    sent = []

    def handle(request):
        sent.append(request)
        if len(sent) == 1:
            return httpx2.Response(503, json={"error": {"message": "offline"}})
        if len(sent) == 2:
            raise httpx2.ReadTimeout("offline")
        return response()

    state = run_budget()
    async with QwenProvider(SETTINGS, transport=httpx2.MockTransport(handle)) as provider:
        # 普通调用仍验证失败和回退共享预算，演示计费未知时另测立即封锁。
        async def attempt(stage):
            await state.claim_model_call(stage)
            return await provider.complete(MESSAGES, remaining_seconds=3)

        for stage in ("INTERPRET", "REVIEW"):
            with pytest.raises(ProviderError):
                await attempt(stage)
        for _ in range(2):
            assert (await attempt("AGENT")).text == "{}"
        with pytest.raises(ModelCallBudgetExhausted):
            await attempt("AGENT")
    assert len(sent) == state.model_count == 4


@run_async
async def test_concurrent_claim_and_pending_cancellation():
    state = run_budget()
    claims = await asyncio.gather(*(state.claim_model_call("AGENT") for _ in range(20)), return_exceptions=True)
    assert sorted(x for x in claims if isinstance(x, int)) == [1, 2, 3, 4]
    assert sum(isinstance(x, ModelCallBudgetExhausted) for x in claims) == 16
    state = run_budget()

    async def cancelled():
        asyncio.current_task().cancel()
        await state.claim_model_call("AGENT")

    with pytest.raises(asyncio.CancelledError):
        await asyncio.create_task(cancelled())
    assert state.model_count == 0


@run_async
@pytest.mark.parametrize("counts", [dict(completion_tokens=513), dict(prompt_tokens=32769),
                                     dict(completion_tokens_details={"reasoning_tokens": 1})])
async def test_reject_unexpected_usage(counts):
    def handle(request):
        return demo_reply({"content": "{}"}, usage={"prompt_tokens": 15, "completion_tokens": 10} | counts)

    async with QwenProvider(SETTINGS, transport=httpx2.MockTransport(handle)) as provider:
        provider.bind_demo()
        with pytest.raises(ProviderError):
            await provider.complete(MESSAGES, remaining_seconds=3)

@run_async
@pytest.mark.parametrize("bad", [None, {}, [], {"prompt_tokens": 1}, {"completion_tokens": 1},
                                 *[{"prompt_tokens": 2, "completion_tokens": 1} | {k: v}
                                   for k in ("prompt_tokens", "completion_tokens")
                                   for v in (None, -1, True, 1.0, "1")],
                                 {"prompt_tokens": 2, "completion_tokens": 1, "total_tokens": 2}])
async def test_unknown_usage_stops_dispatch_and_never_borrows_previous(bad, caplog):
    sent = []
    observations = []

    def handle(request):
        sent.append(request)
        return response() if len(sent) == 1 else demo_reply({"content": "ok"}, usage=bad)

    async with QwenProvider(SETTINGS, transport=httpx2.MockTransport(handle)) as provider:
        provider.bind_demo()
        await provider.complete(MESSAGES, remaining_seconds=3)
        for _ in range(2):
            with pytest.raises(ProviderError):
                await provider.complete(MESSAGES, remaining_seconds=3, on_observation=observations.append)
    assert len(sent) == 2 and len(observations) == 1
    assert observations[0].usage.prompt_tokens is observations[0].usage.completion_tokens is None
    assert "BILLING_UNKNOWN" in caplog.text


@run_async
@pytest.mark.parametrize("fault", ["before", "after", "changed_id", "early", "absent", "503", "timeout", "replay"])
async def test_incomplete_dispatch_stays_charged(fault, caplog):
    sent, observed = [], []
    end = chunk({"content": "ok"}, id="current")

    def handle(request):
        sent.append(request)
        if fault == "503":
            return httpx2.Response(503, json={})
        if fault == "timeout":
            raise httpx2.ReadTimeout("offline")
        if fault == "replay":
            return reply(Body([event(end), DONE]))
        if fault == "absent":
            end.pop("usage")
        first = chunk({"content": "x"}, None, id="other" if fault == "changed_id" else "current")
        if fault != "early":
            first["usage"] = None
        return reply(Body([event(first)] + ([] if fault == "before" else [event(end)])
                          + ([] if fault in ("before", "after") else [DONE])))

    async with QwenProvider(SETTINGS, transport=httpx2.MockTransport(handle)) as provider:
        provider.bind_demo()
        if fault == "replay":
            await provider.complete(MESSAGES, remaining_seconds=3)
        for _ in range(2):
            with pytest.raises(ProviderError):
                await provider.complete(MESSAGES, remaining_seconds=3, on_observation=observed.append)
    assert len(sent) == 1 + (fault == "replay") and len(observed) == 1
    assert observed[0].usage.prompt_tokens == (15 if fault == "after" else None)
    assert "BILLING_UNKNOWN" in caplog.text


@run_async
async def test_four_actual_dispatches_then_refuse_fifth():
    sent = []

    def handle(request):
        sent.append(request)
        return demo_reply({"content": "ok"}, usage={"prompt_tokens": 0, "completion_tokens": 0})

    async with QwenProvider(SETTINGS, transport=httpx2.MockTransport(handle)) as provider:
        provider.bind_demo()
        for _ in range(4):
            assert (await provider.complete(MESSAGES, remaining_seconds=3)).usage.prompt_tokens == 0
        with pytest.raises(ProviderError):
            await provider.complete(MESSAGES, remaining_seconds=3)
    assert len(sent) == 4


@run_async
@pytest.mark.parametrize("model", ["deepseek-chat", "deepseek-flash-1214", "deepseek-flash-v2",
                                   "DeepSeek-V4.1-Flash-1214", "", None, "absent", "changed"])
async def test_every_chunk_requires_approved_model(model, caplog):
    sent = []

    def handle(request):
        sent.append(request)
        first = chunk({"content": "first"}, None, id="one", usage=None)
        last = chunk({"content": "last"}, id="one")
        if model == "changed":
            last["model"] = "other"
        elif model == "absent":
            first.pop("model")
        else:
            first["model"] = last["model"] = model
        return reply(Body([event(first), event(last), DONE]))

    async with QwenProvider(SETTINGS, transport=httpx2.MockTransport(handle)) as provider:
        provider.bind_demo()
        for _ in range(2):
            with pytest.raises(ProviderError):
                await provider.complete(MESSAGES, remaining_seconds=3)
    assert len(sent) == 1 and "BILLING_UNKNOWN" in caplog.text


@pytest.mark.parametrize("invalid_at", [1, 2, 3])
def test_demo_unknown_billing_survives_worker_and_sse_without_replanning(invalid_at, caplog):
    sent = []

    def handle(request):
        sent.append(request)
        if len(sent) == invalid_at:
            return demo_reply({"content": "{}"}, usage=None)
        return demo_reply({"content": '{"action":"LIST_PRODUCTS"}' if len(sent) == 1 else '{"verdict":"SUPPORTED"}'})

    frames, dispatched = _run_j01_catalog(
        "我的店铺现在有什么商品？", [], lambda request: pytest.fail("不得执行工具"),
        context_override={"demo_limits": {"chats": 4, "tools": 2}},
        provider_factory=lambda: QwenProvider(SETTINGS, transport=httpx2.MockTransport(handle)),
    )
    done = frames[-1][1]
    assert done["status"] == "FAILED" and len(dispatched) == 1
    result = done["execution_result"]
    records = result["model_usage"]
    assert len(sent) == len(records) == invalid_at and records[-1]["outcome"] == "FAILED"
    assert result["prompt_tokens"] is result["completion_tokens"] is None
    assert records[-1]["prompt_tokens"] is records[-1]["completion_tokens"] is None
    assert "BILLING_UNKNOWN" in caplog.text
