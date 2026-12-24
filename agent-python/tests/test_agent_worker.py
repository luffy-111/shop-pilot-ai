import asyncio
import json
import logging
import math
from collections.abc import Callable
from contextlib import asynccontextmanager
from datetime import datetime, timedelta, timezone
from types import SimpleNamespace

import httpx
import httpx2
import pytest

from app.clients.p02_client import P02Client
from app.clients.qwen_provider import CleanupStatus, Completion, QwenProvider, ToolCall, Usage
from app.core.internal_auth import InternalServiceAuth
from app.core.llm_settings import LLMSettings
from app.core.settings import Settings
from app.execution.execution_registry import ExecutionRegistry, ResourceKind
from app.schemas import P01Context
from app.workers.agent_worker import AgentWorker, AgentWorkerError
from app.workers.sales_summary_tool import SALES_TOOL_NAME, explicit_sales_interval, sales_interval


QUESTION = "请统计 2026 年 11 月 2 日至 3 日的销售额。"
GRANT = "q" * 43
SERVICE_KEY = "synthetic-java-service-credential"
MODEL_KEY = "synthetic-qwen-credential"
TRACE = "f51585b7-5937-4be1-9a09-9203332f7b13"
START = "2026-11-01T16:00:00.000Z"
END = "2026-11-03T16:00:00.000Z"
ARGS = {"start_time": START, "end_time": END, "time_zone": "Asia/Shanghai"}
ORIGIN = "http://java.test"
AUTH = InternalServiceAuth(Settings(SERVICE_KEY, "synthetic-reverse-key", ORIGIN))
CONTEXT = P01Context(
    purpose="CHAT", merchant_id="12345", user_id="34567", execution_id="45678", conversation_id="56789",
    requestId=TRACE, question=QUESTION, allowed_actions=["context.read", "sales.read", "products.top.read", "refunds.read"],
    deadline_at="2026-11-01T16:03:00.000Z", grant_expires_at="2026-11-01T16:03:30.000Z", server_time=START,
    time_policy=None, statistics_policy=None,
)


def sales_data(amount, count):
    return {
        "interval": {**ARGS, "boundary": "[start,end)"},
        "currency": "CNY", "basis": "PAID_AT_GROSS", "sales_amount": amount, "paid_order_count": count,
        "has_data": count != "0",
        "daily": [
            {"business_date": "2026-11-02", "sales_amount": amount, "paid_order_count": count},
            {"business_date": "2026-11-03", "sales_amount": "0.00", "paid_order_count": "0"},
        ],
    }


def java_reply(*, status=200, code="OK", data=None):
    return httpx.Response(status, json={
        "code": code, "message": "fixture", "data": data,
        "timestamp": START, "requestId": TRACE,
    }, headers={"X-Request-ID": TRACE})


def model_event(delta=None, finish=None):
    data = {"model": "synthetic-model", "choices": [{"index": 0, "delta": delta or {}, "finish_reason": finish}]}
    return b"data: " + json.dumps(data).encode() + b"\n\n"


def model_reply(*chunks):
    return httpx2.Response(200, headers={"content-type": "text/event-stream"},
                           content=b"".join(chunks) + b"data: [DONE]\n\n")


async def reserve(context, clock):
    registry = ExecutionRegistry(monotonic=clock)
    reservation = await registry.reserve(context.execution_id)
    p01_lease = await registry.begin_p01(reservation)
    await registry.confirm_closed(p01_lease)
    await registry.start_running(reservation, context)
    return registry, reservation


@asynccontextmanager
async def offline(model_handler, java_handler, *, context=CONTEXT, clock=None, semantics=None, knowledge=None, grant=GRANT):
    registry, reservation = await reserve(context, clock or asyncio.get_running_loop().time)
    providers = []

    def create_provider():
        settings = (LLMSettings(MODEL_KEY, provider="deepseek", model="deepseek-flash",
                                base_url="https://api.deepseek.com", enable_thinking=False)
                    if context.demo_limits is not None else LLMSettings(MODEL_KEY))
        provider = QwenProvider(settings, transport=httpx2.MockTransport(model_handler))
        providers.append(provider)
        return provider

    async with httpx.AsyncClient(base_url=ORIGIN, transport=httpx.MockTransport(java_handler), trust_env=False) as client:
        worker = AgentWorker(
            create_provider, P02Client(client, AUTH), registry, semantics=semantics, knowledge=knowledge,
            # 仅离线单进程单测辅助函数显式允许不挂载 Java 持久化门禁服务。
            allow_unguarded_demo=True,
        )
        yield SimpleNamespace(
            run=lambda: worker.run(reservation, context, grant=grant),
            registry=registry, reservation=reservation, providers=providers,
        )


def unexpected(_request):
    pytest.fail("Unexpected offline HTTP request")


@pytest.mark.parametrize(("question", "amount", "count", "use_model_answer"), [
    (QUESTION, "150.35", "3", True),
    ("2026-11-02/2026-11-03", "150.35", "3", True),
    ("请统计（北京时间）2026-11-02/2026-11-03 的销售额。", "150.35", "3", True),
    ("请核对 150.35 CNY 是否为 2026-11-02 至 2026-11-03 的销售额。", "150.35", "3", True),
    (f"请核对 UTC 区间 [{START} 至 {END}) 的销售额。", "150.35", "3", True),
    (QUESTION, "9007199254740993.01", "2", False),
    (QUESTION, "0.00", "0", False),
    (QUESTION, "0.00", "1", True),
])
def test_business_acceptance_uses_actual_qwen_and_p02_adapters(question, amount, count, use_model_answer, caplog):
    data = sales_data(amount, count)
    facts = (
        f"统计区间 [{START}, {END})（Asia/Shanghai）：销售额 {amount} CNY，支付订单 {count} 笔，"
        "统计口径 PAID_AT_GROSS。"
    )
    if count == "0":
        facts += "该区间没有支付订单。"
    final_text = "统计结果如下：\n" + facts if use_model_answer else "销售额 99.99 USD，支付订单 9 笔。"
    model_requests, java_requests = [], []

    def model_handler(request):
        body = json.loads(request.content)
        model_requests.append(body)
        assert request.headers["authorization"] == f"Bearer {MODEL_KEY}"
        assert not {"x-service-key", "x-execution-grant", "x-request-id"}.intersection(request.headers)
        for private in (GRANT, SERVICE_KEY, TRACE, CONTEXT.user_id, CONTEXT.execution_id, CONTEXT.merchant_id):
            assert private not in request.content.decode()
        assert [tool["function"]["name"] for tool in body["tools"]] == [SALES_TOOL_NAME]
        assert set(body["tools"][0]["function"]["parameters"]["properties"]) == set(ARGS)
        if len(model_requests) == 1:
            assert body["messages"][-1] == {"role": "user", "content": question}
            assert all(value in body["messages"][0]["content"] for value in ARGS.values())
            raw = json.dumps(ARGS)
            return model_reply(
                model_event({"reasoning_content": "hidden synthetic reasoning"}),
                model_event({"tool_calls": [{
                    "index": 0, "id": "call-", "type": "function",
                    "function": {"name": "get_sales_", "arguments": raw[:19]},
                }]}),
                model_event({"tool_calls": [{
                    "index": 0, "id": "sales", "function": {"name": "summary", "arguments": raw[19:]},
                }]}, "tool_calls"),
            )
        assistant, tool = body["messages"][-2:]
        assert assistant["reasoning_content"] == "hidden synthetic reasoning"
        assert json.loads(assistant["tool_calls"][0]["function"]["arguments"]) == ARGS
        assert tool["role"] == "tool" and tool["tool_call_id"] == "call-sales"
        assert json.loads(tool["content"]) == {"data": data, "answer": facts}
        return model_reply(model_event({"content": final_text}, "stop"))

    def java_handler(request):
        java_requests.append(request)
        assert request.method == "POST" and request.url.path == "/internal/v1/tools/sales-summary"
        assert request.headers["x-service-key"] == SERVICE_KEY
        assert request.headers["x-execution-grant"] == GRANT
        assert request.headers["x-request-id"] == TRACE
        assert MODEL_KEY not in str(request.headers)
        assert json.loads(request.content) == {"tool_call_id": "call-sales", **ARGS}
        return java_reply(data=data)

    async def run():
        async with offline(model_handler, java_handler, context=CONTEXT.model_copy(update={"question": question})) as harness:
            result = await harness.run()
            assert result.answer == (final_text if use_model_answer else facts)
            assert result.sales_verified and result.model_calls == 2 and len(result.tool_calls) == 1
            record = result.tool_calls[0]
            assert record.call_id == "call-sales" and record.tool_name == SALES_TOOL_NAME and record.error_code is None
            assert record.arguments.model_dump() == {"tool_call_id": "call-sales", **ARGS}
            assert record.result.model_dump() == data
            assert "hidden synthetic reasoning" not in repr(result)
            assert harness.providers[0].cleanup_status is CleanupStatus.CLOSED
            assert (await harness.registry.snapshot(harness.reservation)).resources == ()

    caplog.set_level(logging.DEBUG)
    asyncio.run(asyncio.wait_for(run(), 5))
    assert (len(model_requests), len(java_requests)) == (2, 1)
    assert all(secret not in caplog.text for secret in (GRANT, SERVICE_KEY, MODEL_KEY, "hidden synthetic reasoning"))


def test_ordinary_answer_has_no_verified_sales():
    def model_handler(request):
        body = json.loads(request.content)
        assert "tools" not in body
        return model_reply(model_event({"content": "你好，我可以帮助你分析经营情况。"}, "stop"))

    async def run():
        async with offline(model_handler, unexpected, context=CONTEXT.model_copy(update={"question": "你好"})) as harness:
            result = await harness.run()
            assert result.answer == "你好，我可以帮助你分析经营情况。"
            assert not result.sales_verified and not result.tool_calls and result.model_calls == 1

    asyncio.run(asyncio.wait_for(run(), 5))


def tool_reply(arguments=ARGS, *, name=SALES_TOOL_NAME, call_id="sales-1"):
    return model_reply(model_event({"tool_calls": [{
        "index": 0, "id": call_id, "type": "function",
        "function": {"name": name, "arguments": json.dumps(arguments)},
    }]}, "tool_calls"))


@pytest.mark.parametrize("question", [
    "2026-11-02/2026-11-03 12:00",
    "2026-11-02/2026-11-03/2026-11-04",
    "请统计 12:30:15 2026-11-02/2026-11-03 的销售额",
    "请统计 2026-11-02/2026-11-03 12：30：15.001 的销售额",
    "2026-11-02/2026-11-03 T12",
    "2026年11月2日至3日中午",
    "2026年11月2日至3日 12点15分30秒",
    "2026年11月2日至3日十二点三十分",
    "2026-11-02/2026-11-03+08:00",
    "UTC+0800 2026-11-02/2026-11-03",
    "2026-11-02/2026-11-03 按 America/New_York",
    "UTC 2026-11-02/2026-11-03",
    "2026-11-02/2026-11-03Z",
    f"请查 {START}/{END}+08:00 的销售额",
    "2026年11月2日至3日至4日",
    "2026-11-02/2026-11-03/04",
    "请查 2026-11-02/2026-11-03 或 2026年11月4日到5日",
    "2026-11-02/2026-11-03 或 2026/11/04 到 2026/11/05",
    "2026-11-02/2026-11-03 或 11/04",
    "Check 2026-11-02/2026-11-03 or Nov 4",
    "请查 2026-11-02/2026-11-03 或最近七天",
    "请查上个月，或者 2026-11-02/2026-11-03",
], ids=[
    "reported-clock-suffix", "reported-third-date", "clock-prefix", "fullwidth-clock", "detached-hour-marker",
    "chinese-noon", "chinese-clock", "chinese-spelled-clock", "day-offset", "offset-prefix",
    "iana-time-zone", "conflicting-utc-day", "day-with-z", "utc-endpoint-with-offset",
    "chinese-third-date", "abbreviated-third-date", "conflicting-supported-ranges",
    "conflicting-unsupported-range", "conflicting-slash-date", "conflicting-text-month",
    "conflicting-relative-suffix", "conflicting-relative-prefix",
])
def test_incomplete_temporal_expression_cannot_authorize_sales(question):
    async def run():
        context = CONTEXT.model_copy(update={"question": f"{question} 的销售额"})
        async with offline(unexpected, unexpected, context=context) as harness:
            with pytest.raises(AgentWorkerError, match="SALES_INTERVAL_INVALID") as failed:
                await harness.run()
            assert failed.value.model_usage == failed.value.tool_calls == failed.value.tool_references == ()
            assert harness.providers == []
            assert (await harness.registry.snapshot(harness.reservation)).resources == ()

    asyncio.run(asyncio.wait_for(run(), 5))


@pytest.mark.parametrize(("name", "arguments", "question", "actions", "error"), [
    ("refund_summary", ARGS, QUESTION, CONTEXT.allowed_actions, "UNKNOWN_TOOL"),
    (SALES_TOOL_NAME, ARGS, QUESTION, ["context.read"], "TOOL_SCOPE_DENIED"),
    (SALES_TOOL_NAME, {**ARGS, "merchant_id": "99"}, QUESTION, CONTEXT.allowed_actions, "TOOL_ARGUMENTS_INVALID"),
    (SALES_TOOL_NAME, {**ARGS, "user_id": "99"}, QUESTION, CONTEXT.allowed_actions, "TOOL_ARGUMENTS_INVALID"),
    (SALES_TOOL_NAME, {**ARGS, "execution_id": "99"}, QUESTION, CONTEXT.allowed_actions, "TOOL_ARGUMENTS_INVALID"),
    (SALES_TOOL_NAME, {**ARGS, "tool_call_id": "fake"}, QUESTION, CONTEXT.allowed_actions, "TOOL_ARGUMENTS_INVALID"),
    (SALES_TOOL_NAME, {**ARGS, "time_zone": "UTC"}, QUESTION, CONTEXT.allowed_actions, "TOOL_ARGUMENTS_INVALID"),
    (SALES_TOOL_NAME, {**ARGS, "end_time": START}, QUESTION, CONTEXT.allowed_actions, "TOOL_ARGUMENTS_INVALID"),
    (SALES_TOOL_NAME, {**ARGS, "estimation": "arbitrary"}, QUESTION, CONTEXT.allowed_actions, "TOOL_ARGUMENTS_INVALID"),
    (SALES_TOOL_NAME, {**ARGS, "end_time": "2026-11-04T16:00:00.000Z"},
     QUESTION, CONTEXT.allowed_actions, "TOOL_INTERVAL_MISMATCH"),
    (SALES_TOOL_NAME, ARGS, "最近七天的营业额", CONTEXT.allowed_actions, "TOOL_INTERVAL_MISMATCH"),
])
def test_rejects_model_proposals_before_any_p02_request(name, arguments, question, actions, error):
    context = CONTEXT.model_copy(update={"question": question, "allowed_actions": actions})

    def model_handler(request):
        payload = json.loads(request.content)
        assert "tools" in payload and "sales.read" in actions
        return tool_reply(arguments, name=name)

    async def run():
        async with offline(model_handler, unexpected, context=context) as harness:
            with pytest.raises(AgentWorkerError) as caught:
                await harness.run()
            failure = caught.value
            assert failure.__context__ is None
            assert failure.code == error
            if "sales.read" in actions:
                record, = failure.tool_calls
                assert (record.call_id, record.tool_name, record.error_code, record.result) == (
                    "sales-1", name, error, None,
                )
            else:
                assert failure.tool_calls == failure.model_usage == ()
                assert harness.providers == []
            assert (await harness.registry.snapshot(harness.reservation)).resources == ()

    asyncio.run(asyncio.wait_for(run(), 5))


@pytest.mark.parametrize(("status", "code", "expected"), [
    (403, "EXECUTION_GRANT_INVALID", "TOOL_AUTHORIZATION"),
    (504, "TOOL_TIMEOUT", "TOOL_TIMEOUT"),
    (503, "DATA_SERVICE_UNAVAILABLE", "TOOL_UNAVAILABLE"),
])
def test_p02_failure_stops_model_loop_and_preserves_sanitized_record(status, code, expected):
    calls = []

    def model_handler(_request):
        calls.append("model")
        return tool_reply()

    def java_handler(_request):
        calls.append("java")
        return java_reply(status=status, code=code, data={"private": SERVICE_KEY})

    async def run():
        async with offline(model_handler, java_handler) as harness:
            with pytest.raises(AgentWorkerError) as caught:
                await harness.run()
            assert caught.value.code == expected and caught.value.__context__ is None
            record, = caught.value.tool_calls
            assert record.result is None and record.error_code == code and record.arguments.start_time == START
            assert (await harness.registry.snapshot(harness.reservation)).resources == ()

    asyncio.run(asyncio.wait_for(run(), 5))
    assert calls == ["model", "java"]


def test_valid_sales_payload_with_failed_http_close_is_not_usable():
    class CloseFails(httpx.AsyncByteStream):
        async def __aiter__(self):
            yield java_reply(data=sales_data("500.00", "5")).content

        async def aclose(self):
            raise httpx.CloseError("synthetic close failure")

    calls = []

    def model_handler(_request):
        calls.append("model")
        return tool_reply()

    def java_handler(_request):
        calls.append("java")
        return httpx.Response(200, stream=CloseFails(), headers={
            "X-Request-ID": TRACE, "Content-Type": "application/json",
        })

    async def run():
        async with offline(model_handler, java_handler) as harness:
            with pytest.raises(AgentWorkerError) as caught:
                await harness.run()
            assert caught.value.code == "TOOL_CLEANUP_UNCONFIRMED"
            record, = caught.value.tool_calls
            assert record.result is None and record.error_code == "CLEANUP_UNCONFIRMED"
            assert harness.providers[0].cleanup_status is CleanupStatus.CLOSED
            assert (await harness.registry.snapshot(harness.reservation)).resources == (ResourceKind.TOOL_CONNECTION,)

    asyncio.run(asyncio.wait_for(run(), 5))
    assert calls == ["model", "java"]


class ScriptedProvider:
    def __init__(self, responses, *, exit_status=CleanupStatus.CLOSED):
        self.responses = iter(responses)
        self.exit_status = exit_status
        self.cleanup_status = CleanupStatus.OPEN
        self.budgets = []

    async def __aenter__(self):
        return self

    async def __aexit__(self, *_exc_info):
        self.cleanup_status = self.exit_status

    async def complete(self, _messages, *, remaining_seconds, tools, on_observation=None):
        self.budgets.append(remaining_seconds)
        response = next(self.responses)
        return response() if callable(response) else response


def proposals(*ids):
    return Completion("synthetic", "tool_calls", Usage(), 0, 0, "", tuple(
        ToolCall(call_id, SALES_TOOL_NAME, json.dumps(ARGS)) for call_id in ids
    ))


FINAL = Completion("synthetic", "stop", Usage(), 0, 0, "模型答复", ())


@pytest.mark.parametrize(("context", "code"), [
    (CONTEXT.model_copy(update={"question": "你好"}), "EXPLICIT_INTERVAL_REQUIRED"),
    (CONTEXT.model_copy(update={"allowed_actions": ["context.read"]}), "TOOL_SCOPE_DENIED"),
])
def test_worker_rejects_sales_calls_even_if_provider_bypasses_its_protocol_guard(context, code):
    async def run():
        provider = ScriptedProvider([proposals("sales-1")])
        registry, reservation = await reserve(context, asyncio.get_running_loop().time)
        async with httpx.AsyncClient(base_url=ORIGIN, transport=httpx.MockTransport(unexpected)) as client:
            worker = AgentWorker(lambda: provider, P02Client(client, AUTH), registry)
            with pytest.raises(AgentWorkerError) as caught:
                await worker.run(reservation, context, grant=GRANT)
            assert caught.value.code == code
            if code == "TOOL_SCOPE_DENIED":
                assert caught.value.tool_calls == caught.value.model_usage == ()
                assert provider.budgets == []
            else:
                record, = caught.value.tool_calls
                assert record.call_id == "sales-1" and record.error_code == code and record.result is None

    asyncio.run(asyncio.wait_for(run(), 5))


@pytest.mark.parametrize(("responses", "model_count", "tools_count", "error"), [
    ([*(proposals(f"sales-{i}") for i in range(5)), FINAL], 6, 5, None),
    ([proposals("one", "two", "three", "four", "five", "six")], 1, 0, "TOOL_CALL_LIMIT"),
    ([*(proposals(f"sales-{i}") for i in range(6))], 6, 5, "MODEL_CALL_LIMIT"),
    ([proposals("same", "same")], 1, 0, "DUPLICATE_TOOL_CALL"),
    ([proposals("same"), proposals("same")], 2, 1, "DUPLICATE_TOOL_CALL"),
])
def test_model_and_tool_limits_prevent_any_excess_post(responses, model_count, tools_count, error):
    posts = []

    def java_handler(request):
        posts.append(json.loads(request.content))
        return java_reply(data=sales_data("1.00", "1"))

    async def run():
        provider = ScriptedProvider(responses)
        registry, reservation = await reserve(CONTEXT, asyncio.get_running_loop().time)
        async with httpx.AsyncClient(base_url=ORIGIN, transport=httpx.MockTransport(java_handler)) as client:
            worker = AgentWorker(lambda: provider, P02Client(client, AUTH), registry)
            if error:
                with pytest.raises(AgentWorkerError) as caught:
                    await worker.run(reservation, CONTEXT, grant=GRANT)
                assert caught.value.code == error and len(caught.value.tool_calls) == tools_count
            else:
                result = await worker.run(reservation, CONTEXT, grant=GRANT)
                assert result.model_calls == model_count and len(result.tool_calls) == tools_count
            assert provider.budgets == [60] * model_count

    asyncio.run(asyncio.wait_for(run(), 5))
    assert len(posts) == tools_count


def _freeze_task_clock(
    loop: asyncio.AbstractEventLoop,
    monkeypatch: pytest.MonkeyPatch,
    *,
    real_time: Callable[[], float] | None = None,
) -> tuple[float, Callable[[], float]]:
    """冻结当前事件循环内协程读取的时钟为二进制精确整数秒，保留事件循环真实超时看门狗。"""
    original = loop.time
    source = real_time or original
    # Windows GetTickCount64()/1000.0 在跨 2^k 边界时加 59.5 会因十进制毫秒尾数向下舍入 1 ULP；
    # 向上取整为精确整数秒后，>= real_time() 且与 59.5 / 180.0 的加减在 IEEE-754 中完全精确。
    started = float(math.ceil(source()))

    def task_time() -> float:
        return started if asyncio.current_task(loop=loop) is not None else source()

    monkeypatch.setattr(loop, "time", task_time)
    return started, original


@pytest.mark.parametrize("expire_during_tool", [False, True])
def test_each_operation_uses_remaining_registry_budget_and_expired_result_is_withheld(expire_during_tool, monkeypatch):
    tick = 1000.0
    tool_budgets = []

    def first_completion():
        nonlocal tick
        tick = 1120.5
        return proposals("sales-1")

    def java_handler(request):
        nonlocal tick
        tool_budgets.append(request.extensions["timeout"]["read"])
        tick = 1180 if expire_during_tool else 1160
        return java_reply(data=sales_data("5.00", "1"))

    async def run():
        loop = asyncio.get_running_loop()
        _, original_time = _freeze_task_clock(loop, monkeypatch)
        try:
            provider = ScriptedProvider([first_completion, FINAL])
            registry, reservation = await reserve(CONTEXT, lambda: tick)
            async with httpx.AsyncClient(base_url=ORIGIN, transport=httpx.MockTransport(java_handler)) as client:
                worker = AgentWorker(lambda: provider, P02Client(client, AUTH), registry)
                if expire_during_tool:
                    with pytest.raises(AgentWorkerError) as error:
                        await worker.run(reservation, CONTEXT, grant=GRANT)
                    assert error.value.code == "EXECUTION_TIMEOUT"
                    assert error.value.tool_calls[0].result.sales_amount == "5.00"
                    assert provider.budgets == [60]
                else:
                    assert (await worker.run(reservation, CONTEXT, grant=GRANT)).sales_verified
                    assert provider.budgets == [60, 20]
        finally:
            monkeypatch.undo()
            assert loop.time == original_time

    asyncio.run(asyncio.wait_for(run(), 5))
    assert tool_budgets == [59.5]


@pytest.mark.parametrize("virtual_uptime", [70.003, 100.003, 200.001, 460.002, 1000.004])
@pytest.mark.parametrize("expire_during_tool", [False, True])
def test_remaining_budget_is_deterministic_across_monotonic_exponent_boundaries(
    virtual_uptime, expire_during_tool, monkeypatch,
):
    """回归验证：模拟 Windows 冷启动 VM 跨 2^k 指数边界的毫秒开机时长，预算断言与时钟恢复均保持确定性。"""
    tick = 1000.0
    tool_budgets = []

    def first_completion():
        nonlocal tick
        tick = 1120.5
        return proposals("sales-1")

    def java_handler(request):
        nonlocal tick
        tool_budgets.append(request.extensions["timeout"]["read"])
        tick = 1180 if expire_during_tool else 1160
        return java_reply(data=sales_data("5.00", "1"))

    async def run():
        loop = asyncio.get_running_loop()
        original_time = loop.time
        base = original_time()

        def shifted_uptime() -> float:
            return virtual_uptime + (original_time() - base)

        started, _ = _freeze_task_clock(loop, monkeypatch, real_time=shifted_uptime)
        assert started == float(math.ceil(virtual_uptime))

        async def execute():
            provider = ScriptedProvider([first_completion, FINAL])
            registry, reservation = await reserve(CONTEXT, lambda: tick)
            async with httpx.AsyncClient(base_url=ORIGIN, transport=httpx.MockTransport(java_handler)) as client:
                worker = AgentWorker(lambda: provider, P02Client(client, AUTH), registry)
                if expire_during_tool:
                    with pytest.raises(AgentWorkerError) as error:
                        await worker.run(reservation, CONTEXT, grant=GRANT)
                    assert error.value.code == "EXECUTION_TIMEOUT"
                    assert error.value.tool_calls[0].result.sales_amount == "5.00"
                    assert provider.budgets == [60]
                else:
                    assert (await worker.run(reservation, CONTEXT, grant=GRANT)).sales_verified
                    assert provider.budgets == [60, 20]

        try:
            # 将 5 秒真实时间看门狗登记在 shifted_uptime 时钟域内，避免宿主机真实开机时长低于 virtual_uptime 时提前触发。
            await asyncio.wait_for(execute(), 5)
        finally:
            monkeypatch.undo()
            assert loop.time == original_time

    asyncio.run(run())
    assert tool_budgets == [59.5]


def test_model_never_starts_after_registry_expiry():
    now = 0

    async def run():
        nonlocal now
        registry, reservation = await reserve(CONTEXT, lambda: now)
        now = 180
        worker = AgentWorker(lambda: pytest.fail("Model provider should not be created"), None, registry)
        with pytest.raises(AgentWorkerError, match="EXECUTION_TIMEOUT"):
            await worker.run(reservation, CONTEXT, grant=GRANT)

    asyncio.run(asyncio.wait_for(run(), 5))


def test_execution_deadline_cancels_inflight_tool_and_stops_followup():
    async def run():
        context = CONTEXT.model_copy(update={"deadline_at": "2026-11-01T16:00:00.200Z"})
        provider = ScriptedProvider([proposals("sales-1"), FINAL])
        registry, reservation = await reserve(context, asyncio.get_running_loop().time)
        tool_entered, tool_exited = asyncio.Event(), asyncio.Event()

        async def java_handler(_request):
            tool_entered.set()
            try:
                await asyncio.Event().wait()
            finally:
                tool_exited.set()

        async with httpx.AsyncClient(base_url=ORIGIN, transport=httpx.MockTransport(java_handler)) as client:
            worker = AgentWorker(lambda: provider, P02Client(client, AUTH), registry)
            with pytest.raises(AgentWorkerError) as caught:
                await worker.run(reservation, context, grant=GRANT)
        assert caught.value.code == "EXECUTION_TIMEOUT" and len(provider.budgets) == 1
        assert tool_entered.is_set()
        await tool_exited.wait()
        record, = caught.value.tool_calls
        assert record.error_code == "CANCELLED" and record.result is None
        assert (await registry.snapshot(reservation)).resources == (ResourceKind.TOOL_CONNECTION,)

    asyncio.run(asyncio.wait_for(run(), 5))


@pytest.mark.parametrize("phase", ["model", "tool"])
def test_cancellation_stops_calls_and_never_releases_unconfirmed_tool_lease(phase):
    async def run():
        entered, exited = asyncio.Event(), asyncio.Event()
        calls = []

        async def block():
            entered.set()
            try:
                await asyncio.Event().wait()
            finally:
                exited.set()

        async def model_handler(_request):
            calls.append("model")
            if phase == "model":
                await block()
            return tool_reply()

        async def java_handler(_request):
            calls.append("java")
            await block()

        async with offline(model_handler, java_handler) as harness:
            task = await harness.registry.start_task(harness.reservation, harness.run)
            try:
                await asyncio.wait_for(entered.wait(), 2)
                snapshot = await harness.registry.snapshot(harness.reservation)
                expected = {ResourceKind.MODEL_CONNECTION, ResourceKind.TASK}
                if phase == "tool":
                    expected.add(ResourceKind.TOOL_CONNECTION)
                assert set(snapshot.resources) == expected
                await harness.registry.request_cancel(harness.reservation)
                with pytest.raises(asyncio.CancelledError):
                    await asyncio.wait_for(task, 2)
                assert task.cancelled() and exited.is_set()
                assert harness.providers[0].cleanup_status is CleanupStatus.CLOSED
                await harness.registry.reconcile(harness.reservation)
                snapshot = await harness.registry.snapshot(harness.reservation)
                assert snapshot.resources == (() if phase == "model" else (ResourceKind.TOOL_CONNECTION,))
                assert snapshot.slot_held is (phase == "tool")
            finally:
                if not task.done():
                    task.cancel()
                    await asyncio.gather(task, return_exceptions=True)
        assert calls == (["model"] if phase == "model" else ["model", "java"])

    asyncio.run(asyncio.wait_for(run(), 5))


def test_provider_without_close_confirmation_cannot_publish_success():
    async def run():
        context = CONTEXT.model_copy(update={"question": "你好"})
        registry, reservation = await reserve(context, asyncio.get_running_loop().time)
        provider = ScriptedProvider([FINAL], exit_status=CleanupStatus.UNCONFIRMED)
        worker = AgentWorker(lambda: provider, None, registry)
        with pytest.raises(AgentWorkerError, match="MODEL_CLEANUP_UNCONFIRMED"):
            await worker.run(reservation, context, grant=GRANT)
        assert (await registry.snapshot(reservation)).resources == (ResourceKind.MODEL_CONNECTION,)

    asyncio.run(asyncio.wait_for(run(), 5))


@pytest.mark.parametrize("question", [
    "2026-11-02/2026-11-03",
    f"{START} 到 {END}",
    "请统计2026年11月2日至2026年11月3日的销售额",
    QUESTION,
])
def test_supported_absolute_ranges(question):
    assert explicit_sales_interval(question) == ARGS


@pytest.mark.parametrize("question", [
    "最近七天", "11月2日至3日", "2026年2月30日至31日", "2026年11月3日至2日",
    "1990年6月2日至3日", "2025-01-01/2026-12-31", "2026-11-02/2026-11-03 或 2026-11-05/2026-11-06",
])
def test_relative_ambiguous_and_unsupported_ranges_have_no_tool_parameters(question):
    assert explicit_sales_interval(question) is None


NOW = "2026-11-04T08:15:20.123Z"


@pytest.mark.parametrize(("expression", "now", "start", "end"), [
    ("昨天", NOW, "2026-11-02", "2026-11-03"),
    ("前天", NOW, "2026-11-01", "2026-11-02"),
    ("今天", NOW, "2026-11-03", NOW),
    ("本周", NOW, "2026-11-01", NOW),
    ("上周", NOW, "2026-10-25", "2026-11-01"),
    ("本月", NOW, "2026-10-31", NOW),
    ("这个月", NOW, "2026-10-31", NOW),
    ("上个月", NOW, "2026-09-30", "2026-10-31"),
    ("最近 7 天", NOW, "2026-10-27", "2026-11-03"),
    ("最近七天", NOW, "2026-10-27", "2026-11-03"),
    ("最近 15 天", NOW, "2026-10-19", "2026-11-03"),
    ("最近十五天", NOW, "2026-10-19", "2026-11-03"),
    ("最近半个月", NOW, "2026-10-19", "2026-11-03"),
    ("上个月", "2027-01-01T01:00:00.000Z", "2026-11-30", "2026-12-31"),
    ("昨天", "2024-02-29T16:00:00.000Z", "2024-02-28", "2024-02-29"),
    ("昨天", "2026-11-03T15:59:59.999Z", "2026-11-01", "2026-11-02"),
    ("昨天", "2026-11-03T16:00:00.000Z", "2026-11-02", "2026-11-03"),
])
def test_relative_sales_periods_use_frozen_shanghai_anchor(expression, now, start, end):
    question = f"{expression}的营业额是多少？"
    expected = {
        "start_time": f"{start}T16:00:00.000Z",
        "end_time": end if "T" in end else f"{end}T16:00:00.000Z",
        "time_zone": "Asia/Shanghai",
    }
    assert sales_interval(question, server_time=now) == expected
    anchor = datetime.fromisoformat(now)
    context = CONTEXT.model_copy(update={
        "question": question,
        "server_time": now,
        "deadline_at": (anchor + timedelta(minutes=3)).isoformat(timespec="milliseconds").replace("+00:00", "Z"),
        "grant_expires_at": (anchor + timedelta(minutes=4)).isoformat(timespec="milliseconds").replace("+00:00", "Z"),
    })
    shanghai = timezone(timedelta(hours=8))
    first = datetime.fromisoformat(expected["start_time"]).astimezone(shanghai).date()
    last = (datetime.fromisoformat(expected["end_time"]) - timedelta(milliseconds=1)).astimezone(shanghai).date()
    data = sales_data("7.25", "1")
    data["interval"] = {**expected, "boundary": "[start,end)"}
    data["daily"] = [
        {"business_date": (first + timedelta(days=offset)).isoformat(),
         "sales_amount": "7.25" if offset == 0 else "0.00", "paid_order_count": "1" if offset == 0 else "0"}
        for offset in range((last - first).days + 1)
    ]
    posts = []

    def model_handler(request):
        messages = json.loads(request.content)["messages"]
        assert all(value in messages[0]["content"] for value in expected.values())
        if messages[-1]["role"] == "tool":
            assert json.loads(messages[-1]["content"])["data"] == data
            return model_reply(model_event({"content": "Unverified offline answer"}, "stop"))
        return tool_reply(expected)

    def java_handler(request):
        assert request.method == "POST" and request.url.path == "/internal/v1/tools/sales-summary"
        posts.append(json.loads(request.content))
        return java_reply(data=data)

    async def run():
        async with offline(model_handler, java_handler, context=context) as harness:
            result = await harness.run()
            assert result.sales_verified and "7.25 CNY" in result.answer and "PAID_AT_GROSS" in result.answer
            assert (await harness.registry.snapshot(harness.reservation)).resources == ()
        assert posts == [{"tool_call_id": "sales-1", **expected}]

    asyncio.run(asyncio.wait_for(run(), 5))


@pytest.mark.parametrize("question", [
    "昨天或前天", "2026-11-02/2026-11-03 和最近半个月", "上周末", "本周三", "上周周一", "本月初", "昨天中午",
    "从昨天起", "昨天 UTC", "最近 7 天不含前天", "2026-02-30/2026-03-01", "3002-01-01/3002-01-02",
    "1970-01-01T00:00:00.000Z 到 1970-01-02T00:00:00.000Z",
])
def test_relative_parser_rejects_partial_conflicting_and_out_of_range_periods(question):
    assert sales_interval(question, server_time=NOW) is None


def test_today_at_shanghai_midnight_has_no_nonempty_p02_interval():
    assert sales_interval("今天销售额", server_time="2026-11-03T16:00:00.000Z") is None


@pytest.mark.parametrize(("question", "code"), [
    ("帮我分析一下销售情况", "SALES_INTERVAL_INVALID"),
    ("昨天的退款金额", "UNSUPPORTED_INTENT"),
    ("昨天的销售额和退款金额", "UNSUPPORTED_INTENT"),
    ("昨天取消了多少订单", "UNSUPPORTED_INTENT"),
    ("昨天有多少未付款订单", "UNSUPPORTED_INTENT"),
    ("昨天卖了多少件商品", "UNSUPPORTED_INTENT"),
    ("如何上传文件", "UNSUPPORTED_INTENT"),
])
def test_unresolved_sales_and_unsupported_business_do_not_start_a_model(question, code):
    async def run():
        context = CONTEXT.model_copy(update={"question": question})
        async with offline(unexpected, unexpected, context=context) as harness:
            with pytest.raises(AgentWorkerError, match=code) as failed:
                await harness.run()
            assert failed.value.model_usage == failed.value.tool_references == ()
            assert harness.providers == []

    asyncio.run(asyncio.wait_for(run(), 5))


@pytest.mark.parametrize("question", [
    QUESTION, "统计一下最近半个月的销售额", "昨天卖了多少钱？", "最近 7 天有多少支付订单？",
    "最近半个月有多少支付订单",
])
def test_model_stop_without_tool_cannot_complete_sales(question):
    def model_handler(request):
        assert json.loads(request.content)["tools"][0]["function"]["name"] == SALES_TOOL_NAME
        return model_reply(model_event({"content": "销售额 999.99 CNY"}, "stop"))

    async def run():
        context = CONTEXT.model_copy(update={"question": question})
        async with offline(model_handler, unexpected, context=context) as harness:
            with pytest.raises(AgentWorkerError, match="SALES_RESULT_REQUIRED") as failed:
                await harness.run()
            assert failed.value.tool_calls == failed.value.tool_references == ()
            assert [call.observation.finish_reason for call in failed.value.model_usage] == ["stop"]
            assert (await harness.registry.snapshot(harness.reservation)).resources == ()

    asyncio.run(asyncio.wait_for(run(), 5))
