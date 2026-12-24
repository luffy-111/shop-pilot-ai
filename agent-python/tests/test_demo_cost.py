import asyncio
import json
from dataclasses import replace
from unittest.mock import AsyncMock

import httpx2
import pytest

from app.clients.qwen_provider import DispatchAuditStatus, ProviderError, QwenProvider, StructuredOutputMode
from app.core.llm_settings import LLMSettings
from app.execution.execution_registry import ExecutionRegistry
from app.schemas import DemoLimits, P01Context
from app.semantics.model_session import ModelCallBudgetExhausted, ProviderSemanticSession
from app.semantics.validator import SemanticValidator
from app.workers.agent_worker import AgentWorker, AgentWorkerError, _Run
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


async def _run_demo_worker(question: str, handler, *, settings: LLMSettings = SETTINGS):
    limits = DemoLimits(chats=4, tools=2)
    ctx = P01Context(
        demo_limits=limits,
        purpose="CHAT",
        merchant_id="1",
        user_id="1",
        execution_id="9001",
        conversation_id="901",
        requestId="11111111-1111-4111-8111-111111111111",
        question=question,
        allowed_actions=["context.read", "sales.read", "products.top.read", "refunds.read"],
        deadline_at="2099-01-01T00:05:00.000Z",
        grant_expires_at="2099-01-01T00:05:00.000Z",
        server_time="2099-01-01T00:00:00.000Z",
        time_policy=None,
        statistics_policy=None,
    )
    registry = ExecutionRegistry()
    reservation = await registry.reserve("9001")
    await registry.start_task(reservation, lambda: asyncio.sleep(0))
    net = await registry.begin_p01(reservation)
    await registry.confirm_closed(net)
    await registry.start_running(reservation, ctx)
    worker = AgentWorker(
        lambda: QwenProvider(settings, transport=httpx2.MockTransport(handler)),
        AsyncMock(),
        registry,
        semantics=SemanticValidator(),
        # 仅用于离线单进程 MockTransport 审计单测，不连接 Java 持久化门禁服务。
        allow_unguarded_demo=True,
    )
    return worker, reservation, ctx, limits


@run_async
@pytest.mark.parametrize("scenario", [
    "oversize_preflight",
    "provider_config_error",
    "http_503",
    "read_timeout",
    "sse_interrupted_before_usage",
    "sse_interrupted_after_usage",
    "dispatched_missing_usage",
])
async def test_dispatch_audit_distinguishes_logical_attempts_from_http_dispatches(scenario):
    sent = []

    def handle(request):
        sent.append(request)
        if scenario == "http_503":
            return httpx2.Response(503, json={"error": {"message": "offline"}})
        if scenario == "read_timeout":
            raise httpx2.ReadTimeout("offline")
        if scenario == "sse_interrupted_before_usage":
            first = chunk({"content": "partial"}, None, id="sse-cut-1", usage=None)
            return reply(Body([event(first)]))
        if scenario == "sse_interrupted_after_usage":
            first = chunk({"content": "partial"}, None, id="sse-cut-2", usage=None)
            end = chunk({"content": "done"}, "stop", id="sse-cut-2")
            return reply(Body([event(first), event(end)]))
        if scenario == "dispatched_missing_usage":
            end = chunk({"content": '{"action":"UNSUPPORTED"}'}, "stop", id="no-usage-1")
            end.pop("usage")
            return reply(Body([event(end), DONE]))
        return response()

    question = "查销售额 " + ("a" * 33000) if scenario == "oversize_preflight" else "帮我查一下昨天销售额"
    settings = replace(SETTINGS, model="deepseek-chat") if scenario == "provider_config_error" else SETTINGS
    worker, reservation, ctx, limits = await _run_demo_worker(question, handle, settings=settings)

    with pytest.raises(AgentWorkerError) as caught:
        await worker.run(reservation, ctx, grant="a" * 43)

    err = caught.value
    if scenario == "provider_config_error":
        assert err.code == "MODEL_INVALID_PARAMETERS"
        assert err.logical_call_attempts == 0
        assert err.transport_dispatch_attempts == 0
        assert err.failed_model_records == 0
        assert err.verified_usage_calls == 0
        assert err.billing_unknown_calls == 0
        assert len(sent) == 0 and limits.chat_dispatches == 0 and limits.billing_unknown is False
        return

    assert err.logical_call_attempts == 1
    assert err.failed_model_records == 1
    assert err.verified_usage_calls == 0
    assert len(err.model_usage) == 1
    record = err.model_usage[0]
    assert record.call_seq == 1 and record.outcome == "FAILED"

    if scenario == "oversize_preflight":
        # 超长请求在进入 HTTP 传输层前即被拒绝：逻辑预算保守记 1，但传输派发和费用未知均为 0/False。
        assert len(sent) == 0
        assert limits.chat_dispatches == 0
        assert limits.billing_unknown is False
        assert err.transport_dispatch_attempts == 0
        assert err.billing_unknown_calls == 0
        assert record.transport_dispatched is False
        assert record.transport_dispatch_seq is None
        assert record.usage_verified is False
        assert record.billing_unknown is False
        assert record.dispatch_status is DispatchAuditStatus.NOT_DISPATCHED
    else:
        # 503、ReadTimeout、SSE 中断、缺 Usage 均已进入 HTTP 传输层尝试，必须标记为已派发但费用未知。
        assert len(sent) == 1
        assert limits.chat_dispatches == 1
        assert limits.billing_unknown is True
        assert err.transport_dispatch_attempts == 1
        assert err.billing_unknown_calls == 1
        assert record.transport_dispatched is True
        assert record.transport_dispatch_seq == 1
        assert record.usage_verified is False
        assert record.billing_unknown is True
        assert record.dispatch_status is DispatchAuditStatus.DISPATCHED_BILLING_UNKNOWN
        if scenario == "sse_interrupted_after_usage":
            # 断流前观测到的用量仍保留供排查，但因流未正常收尾不得视为用量已验证。
            assert record.observation.usage.prompt_tokens == 15
        else:
            assert record.observation.usage.prompt_tokens is None


@run_async
async def test_logical_budget_not_refunded_and_transport_seq_tracks_actual_dispatches():
    sent = []

    def handle(request):
        sent.append(request)
        if len(sent) == 3:
            return httpx2.Response(503, json={"error": {"message": "offline"}})
        return demo_reply({"content": '{"ok":true}'})

    state = run_budget()
    limits = DemoLimits(chats=4, tools=2)
    oversize = [MESSAGES[0], {"role": "user", "content": "a" * 33000}]
    async with QwenProvider(SETTINGS, transport=httpx2.MockTransport(handle)) as provider:
        provider.bind_demo(limits)
        session = ProviderSemanticSession(provider, state, state.record_semantic)

        # 第 1 次逻辑调用：实际派发序号 1，用量已验证。
        await session.complete("INTERPRET", MESSAGES, mode=StructuredOutputMode.JSON_OBJECT)
        # 第 2 次逻辑调用：超长预检拒绝，不返还逻辑预算，不递增传输派发序号，不触发 BILLING_UNKNOWN。
        with pytest.raises(ProviderError):
            await session.complete("REVIEW", oversize, mode=StructuredOutputMode.JSON_OBJECT)
        assert limits.billing_unknown is False
        # 第 3 次逻辑调用：实际派发序号 2，用量已验证。
        await session.complete("REVIEW", MESSAGES, mode=StructuredOutputMode.JSON_OBJECT)
        # 第 4 次逻辑调用：实际派发序号 3，HTTP 503，进入 BILLING_UNKNOWN。
        with pytest.raises(ProviderError):
            await session.complete("REVIEW", MESSAGES, mode=StructuredOutputMode.JSON_OBJECT)
        # 第 5 次逻辑调用：保守逻辑预算已耗尽（第 2 次预检失败未返还额度）。
        with pytest.raises(ModelCallBudgetExhausted):
            await session.complete("REVIEW", MESSAGES, mode=StructuredOutputMode.JSON_OBJECT)

        assert provider.transport_dispatch_count == 3

    assert state.logical_call_attempts == 4
    assert state.transport_dispatch_attempts == 3
    assert state.failed_model_records == 2
    assert len(sent) == 3 and limits.chat_dispatches == 3 and limits.billing_unknown is True
    assert [(r.call_seq, r.transport_dispatched, r.transport_dispatch_seq, r.usage_verified, r.billing_unknown, r.dispatch_status)
            for r in state.model_usage] == [
        (1, True, 1, True, False, DispatchAuditStatus.DISPATCHED_USAGE_VERIFIED),
        (2, False, None, False, False, DispatchAuditStatus.NOT_DISPATCHED),
        (3, True, 2, True, False, DispatchAuditStatus.DISPATCHED_USAGE_VERIFIED),
        (4, True, 3, False, True, DispatchAuditStatus.DISPATCHED_BILLING_UNKNOWN),
    ]


def test_agent_complete_preserves_audit_and_sse_contract_unchanged():
    sent = []

    def handle(request):
        sent.append(request)
        return demo_reply({"content": "查询完成"})

    async def run_worker():
        limits = DemoLimits(chats=4, tools=2)
        ctx = P01Context(
            demo_limits=limits,
            purpose="CHAT",
            merchant_id="1",
            user_id="1",
            execution_id="9002",
            conversation_id="902",
            requestId="22222222-2222-4222-8222-222222222222",
            question="你好",
            allowed_actions=["context.read", "sales.read", "products.top.read", "refunds.read"],
            deadline_at="2099-01-01T00:05:00.000Z",
            grant_expires_at="2099-01-01T00:05:00.000Z",
            server_time="2099-01-01T00:00:00.000Z",
            time_policy=None,
            statistics_policy=None,
        )
        registry = ExecutionRegistry()
        reservation = await registry.reserve("9002")
        await registry.start_task(reservation, lambda: asyncio.sleep(0))
        net = await registry.begin_p01(reservation)
        await registry.confirm_closed(net)
        await registry.start_running(reservation, ctx)
        worker = AgentWorker(
            lambda: QwenProvider(SETTINGS, transport=httpx2.MockTransport(handle)),
            AsyncMock(),
            registry,
            allow_unguarded_demo=True,
        )
        return await worker.run(reservation, ctx, grant="a" * 43)

    result = asyncio.run(run_worker())

    assert result.logical_call_attempts == 1
    assert result.transport_dispatch_attempts == 1
    assert result.verified_usage_calls == 1
    assert result.billing_unknown_calls == 0
    assert result.failed_model_records == 0
    assert result.model_usage[0].transport_dispatch_seq == 1
    assert result.model_usage[0].dispatch_status is DispatchAuditStatus.DISPATCHED_USAGE_VERIFIED

    # 确认 SSE 对外终帧契约未被内部审计字段污染。
    sse_sent = []
    tool = {"index": 0, "id": "list-1", "type": "function",
            "function": {"name": "list_products", "arguments": '{"page":1,"size":10}'}}
    replies = [{"content": '{"action":"LIST_PRODUCTS"}'}, {"content": '{"verdict":"SUPPORTED"}'},
               {"tool_calls": [tool]}, {"content": "查询完成"}]

    def sse_handle(request):
        delta = replies[len(sse_sent)]
        sse_sent.append(request)
        return demo_reply(delta, "tool_calls" if "tool_calls" in delta else "stop")

    frames, _ = _run_j01_catalog(
        "我的店铺现在有什么商品？", [],
        lambda req: java_reply(data={"items": [], "page": 1, "size": 10, "total": "0", "has_data": False}),
        context_override={"demo_limits": {"chats": 4, "tools": 2}},
        provider_factory=lambda: QwenProvider(SETTINGS, transport=httpx2.MockTransport(sse_handle)),
    )
    done_usage = frames[-1][1]["execution_result"]["model_usage"]
    assert len(done_usage) == 4
    forbidden_keys = {"transport_dispatched", "transport_dispatch_seq", "usage_verified", "billing_unknown", "dispatch_status"}
    assert all(forbidden_keys.isdisjoint(item.keys()) for item in done_usage)


@run_async
async def test_ordinary_provider_tracks_dispatch_and_missing_usage_without_demo_block():
    sent = []
    observations = []

    def handle(request):
        sent.append(request)
        if len(sent) == 1:
            return demo_reply({"content": "有回执"})
        end = chunk({"content": "无用量"}, "stop", id="ordinary-2")
        end.pop("usage")
        return reply(Body([event(end), DONE]))

    async with QwenProvider(SETTINGS, transport=httpx2.MockTransport(handle)) as ordinary:
        first = await ordinary.complete(MESSAGES, remaining_seconds=3, on_observation=observations.append)
        second = await ordinary.complete(MESSAGES, remaining_seconds=3, on_observation=observations.append)
        assert ordinary.transport_dispatch_count == 2
    assert first.text == "有回执" and second.text == "无用量"
    assert len(sent) == 2 and len(observations) == 2
    assert observations[0].transport_dispatched is True and observations[0].transport_dispatch_seq == 1
    assert observations[0].usage_verified is True and observations[0].billing_unknown is False
    assert observations[0].dispatch_status is DispatchAuditStatus.DISPATCHED_USAGE_VERIFIED
    # 普通商家合同允许缺少 usage 成功返回，但内部审计仍诚实标记为已派发但费用未知。
    assert observations[1].transport_dispatched is True and observations[1].transport_dispatch_seq == 2
    assert observations[1].usage_verified is False and observations[1].billing_unknown is True
    assert observations[1].dispatch_status is DispatchAuditStatus.DISPATCHED_BILLING_UNKNOWN


@run_async
@pytest.mark.parametrize("fault", ["timeout", "cancel"])
async def test_worker_post_claim_remaining_failure_records_not_dispatched(fault):
    sent = []

    def handle(request):
        sent.append(request)
        return response()

    calls = 0

    async def remaining_seconds(_reservation):
        nonlocal calls
        calls += 1
        if calls == 1:
            return 30.0
        if fault == "timeout":
            return 0.0
        asyncio.current_task().cancel()
        await asyncio.sleep(0)
        return 30.0

    registry = AsyncMock(remaining_seconds=AsyncMock(side_effect=remaining_seconds))
    state = _Run(registry, None, asyncio.get_running_loop().time() + 30, model_limit=1, provider_name="deepseek")
    limits = DemoLimits(chats=4, tools=2)
    ctx = P01Context(
        demo_limits=limits,
        purpose="CHAT",
        merchant_id="1",
        user_id="1",
        execution_id="9010",
        conversation_id="910",
        requestId="33333333-3333-4333-8333-333333333333",
        question="你好",
        allowed_actions=["context.read", "sales.read", "products.top.read", "refunds.read"],
        deadline_at="2099-01-01T00:05:00.000Z",
        grant_expires_at="2099-01-01T00:05:00.000Z",
        server_time="2099-01-01T00:00:00.000Z",
        time_policy=None,
        statistics_policy=None,
    )
    worker = AgentWorker(lambda: QwenProvider(SETTINGS, transport=httpx2.MockTransport(handle)), AsyncMock(), registry)

    async with QwenProvider(SETTINGS, transport=httpx2.MockTransport(handle)) as provider:
        provider.bind_demo(limits)
        if fault == "timeout":
            with pytest.raises(AgentWorkerError) as caught:
                await worker._complete(provider, state, ctx, list(MESSAGES), ())
            assert caught.value.code == "EXECUTION_TIMEOUT"
        else:
            task = asyncio.create_task(worker._complete(provider, state, ctx, list(MESSAGES), ()))
            with pytest.raises(asyncio.CancelledError):
                await task
        assert provider.transport_dispatch_count == 0

    assert state.logical_call_attempts == 1
    assert state.transport_dispatch_attempts == 0
    assert state.failed_model_records == 1
    assert len(state.model_usage) == 1
    rec = state.model_usage[0]
    assert rec.call_seq == 1
    assert rec.outcome == ("FAILED" if fault == "timeout" else "INTERRUPTED")
    assert rec.transport_dispatched is False
    assert rec.transport_dispatch_seq is None
    assert rec.usage_verified is False
    assert rec.billing_unknown is False
    assert rec.dispatch_status is DispatchAuditStatus.NOT_DISPATCHED
    assert len(sent) == 0 and limits.chat_dispatches == 0 and limits.billing_unknown is False
    assert state.provider_calls_recorded == 0
    assert state.snapshot_timings(0.0, 1.0).provider_total_ms is None

    # 保守逻辑预算不得因预检阶段超时或取消而返还。
    registry.remaining_seconds = AsyncMock(return_value=30.0)
    with pytest.raises(ModelCallBudgetExhausted):
        await state.claim_model_call("AGENT")


@run_async
@pytest.mark.parametrize("fault", ["timeout", "cancel"])
async def test_semantic_session_post_claim_remaining_failure_records_not_dispatched(fault):
    sent = []

    def handle(request):
        sent.append(request)
        return response()

    calls = 0

    async def remaining_seconds(_reservation):
        nonlocal calls
        calls += 1
        # 第 1 次：checkpoint()；第 2 次：claim_model_call()；第 3 次：认领后的 _remaining()。
        if calls <= 2:
            return 30.0
        if fault == "timeout":
            return 0.0
        asyncio.current_task().cancel()
        await asyncio.sleep(0)
        return 30.0

    registry = AsyncMock(remaining_seconds=AsyncMock(side_effect=remaining_seconds))
    state = _Run(registry, None, asyncio.get_running_loop().time() + 30, model_limit=1, provider_name="deepseek")
    limits = DemoLimits(chats=4, tools=2)
    reports = []

    def capture(report):
        reports.append(report)
        state.record_semantic(report)

    async with QwenProvider(SETTINGS, transport=httpx2.MockTransport(handle)) as provider:
        provider.bind_demo(limits)
        session = ProviderSemanticSession(provider, state, capture)
        if fault == "timeout":
            with pytest.raises(AgentWorkerError) as caught:
                await session.complete("INTERPRET", MESSAGES, mode=StructuredOutputMode.JSON_OBJECT)
            assert caught.value.code == "EXECUTION_TIMEOUT"
        else:
            task = asyncio.create_task(session.complete("INTERPRET", MESSAGES, mode=StructuredOutputMode.JSON_OBJECT))
            with pytest.raises(asyncio.CancelledError):
                await task
        assert provider.transport_dispatch_count == 0

    assert len(reports) == 1 and reports[0].provider_started is False
    assert state.logical_call_attempts == 1
    assert state.transport_dispatch_attempts == 0
    assert state.failed_model_records == 1
    assert state.provider_calls_recorded == 0
    assert state.snapshot_timings(0.0, 1.0).provider_total_ms is None
    assert len(state.model_usage) == 1
    rec = state.model_usage[0]
    assert rec.stage == "INTERPRET" and rec.call_seq == 1
    assert rec.outcome == ("FAILED" if fault == "timeout" else "INTERRUPTED")
    assert rec.transport_dispatched is False
    assert rec.transport_dispatch_seq is None
    assert rec.usage_verified is False
    assert rec.billing_unknown is False
    assert rec.dispatch_status is DispatchAuditStatus.NOT_DISPATCHED
    assert len(sent) == 0 and limits.chat_dispatches == 0 and limits.billing_unknown is False

    # 保守逻辑预算不得返还。
    registry.remaining_seconds = AsyncMock(return_value=30.0)
    with pytest.raises(ModelCallBudgetExhausted):
        await state.claim_model_call("REVIEW")


@run_async
async def test_semantic_session_records_provider_timing_when_provider_started_before_http_rejection():
    sent = []
    reports = []

    def handle(request):
        sent.append(request)
        return response()

    state = run_budget()
    limits = DemoLimits(chats=4, tools=2)
    oversize = [MESSAGES[0], {"role": "user", "content": "a" * 33000}]

    def capture(report):
        reports.append(report)
        state.record_semantic(report)

    async with QwenProvider(SETTINGS, transport=httpx2.MockTransport(handle)) as provider:
        provider.bind_demo(limits)
        session = ProviderSemanticSession(provider, state, capture)
        with pytest.raises(ProviderError):
            await session.complete("INTERPRET", oversize, mode=StructuredOutputMode.JSON_OBJECT)
        assert provider.transport_dispatch_count == 0

    # Provider 已启动但在 HTTP 派发前超长拒绝：transport_dispatched=False，但 provider_started=True 须计入耗时。
    assert len(reports) == 1 and reports[0].provider_started is True
    assert state.logical_call_attempts == 1
    assert state.transport_dispatch_attempts == 0
    assert state.failed_model_records == 1
    assert state.provider_calls_recorded == 1
    timings = state.snapshot_timings(0.0, 1.0)
    assert timings.provider_total_ms is not None and timings.provider_total_ms >= 0
    assert timings.provider_first_token_ms is None
    assert state.model_usage[0].dispatch_status is DispatchAuditStatus.NOT_DISPATCHED
    assert state.model_usage[0].billing_unknown is False
    assert len(sent) == 0 and limits.billing_unknown is False


@run_async
async def test_semantic_session_success_preserves_provider_timing():
    sent = []
    reports = []

    def handle(request):
        sent.append(request)
        return demo_reply({"content": '{"ok":true}'})

    state = run_budget()
    limits = DemoLimits(chats=4, tools=2)

    def capture(report):
        reports.append(report)
        state.record_semantic(report)

    async with QwenProvider(SETTINGS, transport=httpx2.MockTransport(handle)) as provider:
        provider.bind_demo(limits)
        session = ProviderSemanticSession(provider, state, capture)
        completion = await session.complete("INTERPRET", MESSAGES, mode=StructuredOutputMode.JSON_OBJECT)
        assert completion.text == '{"ok":true}'

    assert len(reports) == 1 and reports[0].provider_started is True
    assert state.logical_call_attempts == 1
    assert state.transport_dispatch_attempts == 1
    assert state.failed_model_records == 0
    assert state.provider_calls_recorded == 1
    timings = state.snapshot_timings(0.0, 1.0)
    assert timings.provider_total_ms is not None and timings.provider_total_ms >= 0
    assert timings.provider_first_token_ms is not None and timings.provider_first_token_ms >= 0
    assert state.model_usage[0].dispatch_status is DispatchAuditStatus.DISPATCHED_USAGE_VERIFIED
    assert len(sent) == 1
