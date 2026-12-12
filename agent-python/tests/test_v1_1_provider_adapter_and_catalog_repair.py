"""V1.1 离线 Provider Adapter（Qwen + DeepSeek）与 Catalog 语义契约修复专项验收。"""

import asyncio
import json
import logging

import httpx
import httpx2
import pytest

from app.clients.p01_client import P01Client
from app.clients.p02_client import P02Client
from app.clients.qwen_provider import ProviderError, ProviderErrorCode, QwenProvider
from app.core.internal_auth import InternalServiceAuth
from app.core.llm_settings import LLMSettings
from app.core.settings import SEMANTIC_SSE_PROFILE, ConfigurationError, Settings
from app.execution.execution_orchestrator import ExecutionOrchestrator
from app.knowledge.indexing import DIMENSION, EMBEDDING_URL, MODEL as EMBEDDING_MODEL, PROVIDER as EMBEDDING_PROVIDER
from app.semantics.catalog_router import CatalogPlan, CatalogReview, _build_approved
from app.semantics.decision import ApprovedCatalogTool, ExecutionBinding, RejectedIntent, RejectionKind
from app.semantics.output_format import (
    CATALOG_PLAN_SCHEMA_NAME, CATALOG_REVIEW_SCHEMA_NAME, StructuredOutputMode, structured_response_format,
)
from app.semantics.validator import SemanticValidator
from app.transport.event_buffer import EventBufferManager
from app.transport.sse_transport import SSETransport
from app.workers.agent_worker import AgentWorker
from app.workers.tool_registry import LIST_PRODUCTS_TOOL_NAME
from tests.test_b3_worker_integration import (
    BODY, CONTEXT, GRANT, HEADERS, P01, SERVICE_KEY, TRACE, FakeClock, ObservedRegistry, incoming, java_reply,
)
from tests.test_v1_1_batch02_catalog_tools import CATALOG_ACTIONS_CONTEXT, _run_j01_catalog, _stop_completion, _tool_completion


def _sse_bytes(chunks: list[dict]) -> bytes:
    return "".join(f"data: {json.dumps(item, ensure_ascii=False)}\n\n" for item in chunks).encode("utf-8") + b"data: [DONE]\n\n"


def test_llm_settings_supports_qwen_and_deepseek_with_fail_closed_validation():
    qwen = LLMSettings.from_env({"LLM_PROVIDER": "qwen", "LLM_API_KEY": "test-qwen-cred"})
    assert qwen.provider == "qwen"
    assert qwen.base_url == "https://maas.qianwenaiapi.com/compatible-mode/v1"
    assert qwen.model == "qwen3.7-plus"
    assert "test-qwen-cred" not in repr(qwen)

    ds = LLMSettings.from_env({
        "LLM_PROVIDER": "deepseek",
        "LLM_API_KEY": "test-ds-cred",
        "LLM_ENABLE_THINKING": "false",
    })
    assert ds.provider == "deepseek"
    assert ds.base_url == "https://api.deepseek.com"
    assert ds.model == "deepseek-flash"
    assert ds.enable_thinking is False
    assert "test-ds-cred" not in repr(ds)

    # DeepSeek 不支持 Qwen 专用 thinking_budget
    with pytest.raises(ConfigurationError):
        LLMSettings.from_env({
            "LLM_PROVIDER": "deepseek",
            "LLM_API_KEY": "test-ds-cred",
            "LLM_ENABLE_THINKING": "true",
            "LLM_THINKING_BUDGET": "96",
        })

    # 未知厂商必须 Fail-Closed 拒绝
    with pytest.raises(ConfigurationError):
        LLMSettings.from_env({"LLM_PROVIDER": "unknown-vendor", "LLM_API_KEY": "test-cred"})

    # Embedding 独立绑定千问，不受 DeepSeek Chat 配置影响
    assert EMBEDDING_PROVIDER == "qwen"
    assert EMBEDDING_MODEL == "text-embedding-v4"
    assert DIMENSION == 1024
    assert EMBEDDING_URL == "https://maas.qianwenaiapi.com/compatible-mode/v1/embeddings"


def test_deepseek_provider_adapter_converts_thinking_json_object_and_streaming_tools(caplog):
    captured: list[tuple[str, dict]] = []

    def mock_deepseek(request: httpx2.Request) -> httpx2.Response:
        body = json.loads(request.content.decode("utf-8"))
        captured.append((str(request.url), body))
        if len(captured) == 1:
            # 结构化输出响应（json_object）
            return httpx2.Response(
                200,
                headers={"Content-Type": "text/event-stream"},
                content=_sse_bytes([
                    {"model": "deepseek-flash", "choices": [{"index": 0, "delta": {"role": "assistant", "content": '{"action":"LIST_PRODUCTS","keyword":"苹果","product_status":"ON_SALE","product_id":null,"sku":null,"order_status":null,"time_window":null,"order_id":null,"order_no":null,"page":null,"size":null}'}, "finish_reason": "stop"}]},
                    {"model": "deepseek-flash", "choices": [], "usage": {"prompt_tokens": 180, "completion_tokens": 36}},
                ]),
            )
        # 流式分片 Function Calling 响应
        return httpx2.Response(
            200,
            headers={"Content-Type": "text/event-stream"},
            content=_sse_bytes([
                {"model": "deepseek-flash", "choices": [{"index": 0, "delta": {"role": "assistant", "tool_calls": [{"index": 0, "id": "call_ds_1", "type": "function", "function": {"name": "list_products", "arguments": '{"keyword":'}}]}, "finish_reason": None}]},
                {"model": "deepseek-flash", "choices": [{"index": 0, "delta": {"tool_calls": [{"index": 0, "function": {"arguments": '"苹果","page":1,"size":10}'}}]}, "finish_reason": "tool_calls"}]},
                {"model": "deepseek-flash", "choices": [], "usage": {"prompt_tokens": 210, "completion_tokens": 22}},
            ]),
        )

    settings = LLMSettings(
        provider="deepseek",
        api_key="sk-secret-do-not-log-12345",
        base_url="https://api.deepseek.com",
        model="deepseek-flash",
        enable_thinking=False,
        max_output_tokens=512,
    )

    async def run():
        async with QwenProvider(settings, transport=httpx2.MockTransport(mock_deepseek)) as provider:
            assert provider.provider_name == "deepseek"
            comp1 = await provider.complete(
                [{"role": "system", "content": "规划器"}, {"role": "user", "content": "查苹果商品"}],
                remaining_seconds=10.0,
                structured_output=StructuredOutputMode.JSON_SCHEMA,
                schema_version=CATALOG_PLAN_SCHEMA_NAME,
            )
            assert comp1.model == "deepseek-flash"
            assert comp1.finish_reason == "stop"
            assert comp1.usage.prompt_tokens == 180 and comp1.usage.completion_tokens == 36
            plan = CatalogPlan.model_validate_json(comp1.text)
            assert plan.action == "LIST_PRODUCTS" and plan.keyword == "苹果"

            comp2 = await provider.complete(
                [{"role": "system", "content": "助手"}, {"role": "user", "content": "查苹果商品"}],
                remaining_seconds=10.0,
                tools=({"type": "function", "function": {"name": "list_products", "parameters": {"type": "object"}}},),
            )
            assert comp2.finish_reason == "tool_calls"
            assert len(comp2.tool_calls) == 1
            assert comp2.tool_calls[0].id == "call_ds_1"
            assert comp2.tool_calls[0].name == "list_products"
            assert json.loads(comp2.tool_calls[0].arguments) == {"keyword": "苹果", "page": 1, "size": 10}

    with caplog.at_level(logging.DEBUG):
        asyncio.run(run())

    # 校验请求 URL、DeepSeek 专有 thinking 参数、json_object 转换与密钥零泄露
    assert captured[0][0] == "https://api.deepseek.com/chat/completions"
    assert captured[0][1]["thinking"] == {"type": "disabled"}
    assert "enable_thinking" not in captured[0][1]
    assert "thinking_budget" not in captured[0][1]
    assert captured[0][1]["response_format"] == {"type": "json_object"}
    assert "json" in captured[0][1]["messages"][0]["content"].lower()
    assert "sk-secret-do-not-log-12345" not in caplog.text


def test_qwen_provider_keeps_enable_thinking_and_json_schema_backwards_compatible():
    captured: list[tuple[str, dict]] = []

    def mock_qwen(request: httpx2.Request) -> httpx2.Response:
        captured.append((str(request.url), json.loads(request.content.decode("utf-8"))))
        return httpx2.Response(
            200,
            headers={"Content-Type": "text/event-stream"},
            content=_sse_bytes([
                {"model": "qwen3.7-plus", "choices": [{"index": 0, "delta": {"role": "assistant", "content": '{"verdict":"SUPPORTED","reason_code":"NONE"}'}, "finish_reason": "stop"}]},
                {"model": "qwen3.7-plus", "choices": [], "usage": {"prompt_tokens": 120, "completion_tokens": 14}},
            ]),
        )

    settings = LLMSettings(
        provider="qwen",
        api_key="qwen-secret-xyz",
        base_url="https://maas.qianwenaiapi.com/compatible-mode/v1",
        model="qwen3.7-plus",
        enable_thinking=False,
    )

    async def run():
        async with QwenProvider(settings, transport=httpx2.MockTransport(mock_qwen)) as provider:
            assert provider.provider_name == "qwen"
            comp = await provider.complete(
                [{"role": "system", "content": "复核"}, {"role": "user", "content": "{}"}],
                remaining_seconds=10.0,
                structured_output=StructuredOutputMode.JSON_SCHEMA,
                schema_version=CATALOG_REVIEW_SCHEMA_NAME,
            )
            review = CatalogReview.model_validate_json(comp.text)
            assert review.verdict == "SUPPORTED" and review.reason_code == "NONE"

    asyncio.run(run())
    assert captured[0][0] == "https://maas.qianwenaiapi.com/compatible-mode/v1/chat/completions"
    assert captured[0][1]["enable_thinking"] is False
    assert "thinking" not in captured[0][1]
    assert captured[0][1]["response_format"]["type"] == "json_schema"
    assert captured[0][1]["response_format"]["json_schema"]["strict"] is True


def test_provider_timeout_terminates_cleanly_without_secret_leak():
    def mock_timeout(request: httpx2.Request) -> httpx2.Response:
        raise httpx2.ReadTimeout("simulated timeout", request=request)

    settings = LLMSettings(provider="deepseek", api_key="sk-timeout-secret", base_url="https://api.deepseek.com", model="deepseek-flash")

    async def run():
        async with QwenProvider(settings, transport=httpx2.MockTransport(mock_timeout)) as provider:
            with pytest.raises(ProviderError) as exc:
                await provider.complete([{"role": "user", "content": "hi"}], remaining_seconds=5.0)
            assert exc.value.code is ProviderErrorCode.TIMEOUT
            assert "sk-timeout-secret" not in str(exc.value)

    asyncio.run(run())


def test_deepseek_provider_name_propagates_through_agent_worker_and_sse_done():
    async def run():
        ctx = {**CATALOG_ACTIONS_CONTEXT, "question": "我的店铺现在有什么商品？"}
        clock = FakeClock()
        registry = ObservedRegistry(monotonic=clock)

        replies = iter([
            _sse_bytes([
                {"model": "deepseek-flash", "choices": [{"index": 0, "delta": {"content": '{"action":"LIST_PRODUCTS","page":1,"size":20}'}, "finish_reason": "stop"}]},
                {"model": "deepseek-flash", "choices": [], "usage": {"prompt_tokens": 100, "completion_tokens": 18}},
            ]),
            _sse_bytes([
                {"model": "deepseek-flash", "choices": [{"index": 0, "delta": {"content": '{"verdict":"SUPPORTED","reason_code":"NONE"}'}, "finish_reason": "stop"}]},
                {"model": "deepseek-flash", "choices": [], "usage": {"prompt_tokens": 90, "completion_tokens": 12}},
            ]),
            _sse_bytes([
                {"model": "deepseek-flash", "choices": [{"index": 0, "delta": {"tool_calls": [{"index": 0, "id": "ds-prod-1", "type": "function", "function": {"name": "list_products", "arguments": '{"page":1,"size":10}'}}]}, "finish_reason": "tool_calls"}]},
                {"model": "deepseek-flash", "choices": [], "usage": {"prompt_tokens": 120, "completion_tokens": 20}},
            ]),
            _sse_bytes([
                {"model": "deepseek-flash", "choices": [{"index": 0, "delta": {"content": "查询完成"}, "finish_reason": "stop"}]},
                {"model": "deepseek-flash", "choices": [], "usage": {"prompt_tokens": 140, "completion_tokens": 10}},
            ]),
        ])

        def mock_ds(_req: httpx2.Request) -> httpx2.Response:
            return httpx2.Response(200, headers={"Content-Type": "text/event-stream"}, content=next(replies))

        ds_settings = LLMSettings(
            provider="deepseek", api_key="sk-ds-test", base_url="https://api.deepseek.com",
            model="deepseek-flash", enable_thinking=False,
        )

        def java_handler(request: httpx.Request) -> httpx.Response:
            if request.url.path == P01:
                return java_reply(data=ctx)
            return java_reply(data={"items": [], "page": 1, "size": 10, "total": "0", "has_data": False})

        auth = InternalServiceAuth(Settings(
            python_to_java_service_key=SERVICE_KEY,
            java_to_python_service_key=HEADERS["x-service-key"],
            java_internal_base_url="http://java.test",
        ))
        async with httpx.AsyncClient(base_url="http://java.test", transport=httpx.MockTransport(java_handler)) as client:
            worker = AgentWorker(
                lambda: QwenProvider(ds_settings, transport=httpx2.MockTransport(mock_ds)),
                P02Client(client, auth), registry,
                semantics=SemanticValidator(version=2), fast_path_enabled=True,
            )
            orchestrator = ExecutionOrchestrator(registry, P01Client(client, auth), agent_worker=worker)
            from app.api.j01 import J01Preflight
            transport = SSETransport(registry, EventBufferManager(registry), J01Preflight(auth, orchestrator), real_validation=True, semantic=True)
            req = incoming(
                body={**BODY, "question": ctx["question"], "deadline_at": ctx["deadline_at"]},
                headers={**HEADERS, "x-shoppilot-internal-sse": SEMANTIC_SSE_PROFILE},
                receive_disconnect=asyncio.Event(),
            )
            messages = []

            async def send(message):
                messages.append(message)

            await asyncio.wait_for(transport(req.scope, req.receive, send), 5)
            await registry.shutdown()
            await transport.reap()
            if transport._reaper is not None:
                await transport._reaper
            done = [json.loads(m["body"].splitlines()[1].removeprefix(b"data: "))
                    for m in messages[1:] if m["body"].startswith(b"event: done")][0]
            assert done["status"] == "SUCCEEDED"
            assert done["execution_result"]["model_provider"] == "deepseek"
            assert done["execution_result"]["model_name"] == "deepseek-flash"
            assert all(u["provider"] == "deepseek" for u in done["execution_result"]["model_usage"])

    asyncio.run(run())


def test_catalog_contract_repair_replays_historical_qwen_failures_and_enforces_closed_review():
    # 1. Schema required 覆盖全部属性（消除多可选 anyOf 解码停滞）
    plan_schema = structured_response_format(StructuredOutputMode.JSON_SCHEMA, CATALOG_PLAN_SCHEMA_NAME)["json_schema"]["schema"]
    assert set(plan_schema["required"]) == set(plan_schema["properties"])
    review_schema = structured_response_format(StructuredOutputMode.JSON_SCHEMA, CATALOG_REVIEW_SCHEMA_NAME)["json_schema"]["schema"]
    assert set(review_schema["required"]) == {"verdict", "reason_code"}
    assert "reason" not in review_schema["properties"]

    # 2. 历史自由长文本 reason 必须被严格拒绝（extra=forbid）
    with pytest.raises(ValueError):
        CatalogReview.model_validate({"verdict": "CONFLICT", "reason": "自由长文本推理..."})

    # 3. 历史 Qwen A1/A6 输出（用户未提分页但模型自带 page=1, size=20）经程序默认分页归一化后顺利通过
    frames, dispatched = _run_j01_catalog(
        "我的店铺现在有什么商品？",
        [
            _stop_completion(json.dumps({"action": "LIST_PRODUCTS", "page": 1, "size": 20})),
            _stop_completion(json.dumps({"verdict": "SUPPORTED", "reason_code": "NONE"})),
            _tool_completion("p1", LIST_PRODUCTS_TOOL_NAME, {"page": 1, "size": 10}),
            _stop_completion("ok"),
        ],
        lambda _req: java_reply(data={"items": [], "page": 1, "size": 10, "total": "0", "has_data": False}),
    )
    assert frames[-1][1]["status"] == "SUCCEEDED"
    assert dispatched[1][1] == {"tool_call_id": "p1", "page": 1, "size": 10}

    # 4. 历史 Qwen A5 错误输出（把 ORD-M1-PAID 误填为 order_id）被 REVIEW 与确定性校验双重拒绝
    from app.schemas import P01Context
    ctx = P01Context.model_validate({**CATALOG_ACTIONS_CONTEXT, "question": "查看订单 ORD-M1-PAID 详情。"})
    binding = ExecutionBinding(ctx.execution_id, ctx.conversation_id, ctx.requestId, ctx.user_id, ctx.merchant_id)
    bad_a5 = _build_approved(CatalogPlan(action="GET_ORDER_DETAIL", order_id="ORD-M1-PAID"), ctx, binding)
    assert isinstance(bad_a5, RejectedIntent) and bad_a5.kind is RejectionKind.INVALID_MODEL_OUTPUT

    # 5. 显式分页请求（“查看第 2 页商品”）必须保留 page=2
    explicit_page_plan = _build_approved(CatalogPlan(action="LIST_PRODUCTS", page=2), ctx, binding)
    assert isinstance(explicit_page_plan, ApprovedCatalogTool) and explicit_page_plan.arguments["page"] == 2


def test_replay_all_eight_historical_qwen_outputs_a1_to_a8():
    """重放首轮真实 Qwen A1–A8 原始输出，明确区分四类处理结果（不篡改任何历史原件）。"""
    from app.schemas import P01Context
    from app.semantics.catalog_router import _decode_strict_json
    from app.semantics.intent_v2 import StructuredIntentV2

    base_ctx = P01Context.model_validate({
        **CATALOG_ACTIONS_CONTEXT,
        "question": "昨天有哪些已付款订单？",
        "server_time": "2026-12-12T07:55:00.000Z",
        "deadline_at": "2026-12-12T07:58:00.000Z",
        "grant_expires_at": "2026-12-12T07:58:30.000Z",
    })
    binding = ExecutionBinding(
        base_ctx.execution_id, base_ctx.conversation_id, base_ctx.requestId,
        base_ctx.user_id, base_ctx.merchant_id,
    )

    # 类别 1：可合法解析的旧 INTERPRET 输出（A1、A2、A3、A4、A6、A7）
    raw_a1_a6 = '{\n  "action": "LIST_PRODUCTS",\n  "keyword": null,\n  "product_status": null,\n  "page": 1,\n  "size": 20\n}'
    raw_a2 = '{\n  "action": "LIST_PRODUCTS",\n  "keyword": "苹果",\n  "product_status": "ON_SALE"\n}'
    raw_a3 = '{\n  "action": "GET_PRODUCT_DETAIL",\n  "sku": "SKU-M1-APPLE"\n}'
    raw_a4 = '{\n  "action": "LIST_ORDERS",\n  "order_status": "PAID",\n  "time_window": "YESTERDAY"\n}'
    raw_a7 = (
        '{"schema_version":2,"objectives":[{"id":1,"role":"PRIMARY","kind":"SALES_ANALYSIS","necessity":"REQUIRED",'
        '"source":{"segment_id":1,"start":0,"end":9},"metrics":[{"metric":"GROSS_SALES_AMOUNT","evidence":{"quote":"销售额","occurrence":1}}],'
        '"time":{"kind":"YESTERDAY","evidence":{"quote":"昨天","occurrence":1}}}],"constraints":[],"deliveries":[],'
        '"segments":[{"source":{"segment_id":1,"start":0,"end":9},"role":"PRIMARY","objective_id":1}],"clarification":null}'
    )

    # A1 / A6：历史自带 page=1, size=20 可被解析，且经主链路默认分页归一化为 page=1, size=10
    p1 = CatalogPlan.model_validate(_decode_strict_json(raw_a1_a6))
    assert p1.action == "LIST_PRODUCTS" and p1.page == 1 and p1.size == 20
    a1_frames, a1_dispatched = _run_j01_catalog(
        "我的店铺现在有什么商品？",
        [
            _stop_completion(raw_a1_a6),
            _stop_completion(json.dumps({"verdict": "SUPPORTED", "reason_code": "NONE"})),
            _tool_completion("replay-a1", LIST_PRODUCTS_TOOL_NAME, {"page": 1, "size": 10}),
            _stop_completion("ok"),
        ],
        lambda _req: java_reply(data={"items": [], "page": 1, "size": 10, "total": "0", "has_data": False}),
    )
    assert a1_frames[-1][1]["status"] == "SUCCEEDED"
    assert a1_dispatched[1][1] == {"tool_call_id": "replay-a1", "page": 1, "size": 10}

    # A2：keyword="苹果", status="ON_SALE"
    d2 = _build_approved(CatalogPlan.model_validate(_decode_strict_json(raw_a2)), base_ctx, binding)
    assert isinstance(d2, ApprovedCatalogTool) and d2.tool_name == "list_products"
    assert d2.arguments == {"keyword": "苹果", "status": "ON_SALE", "page": 1, "size": 10}

    # A3：sku="SKU-M1-APPLE"
    d3 = _build_approved(CatalogPlan.model_validate(_decode_strict_json(raw_a3)), base_ctx, binding)
    assert isinstance(d3, ApprovedCatalogTool) and d3.tool_name == "get_product_detail"
    assert d3.arguments == {"sku": "SKU-M1-APPLE"}

    # A4：status="PAID" + 昨天北京时间自然日（2026-12-10T16:00:00Z ~ 2026-12-11T16:00:00Z）
    d4 = _build_approved(CatalogPlan.model_validate(_decode_strict_json(raw_a4)), base_ctx, binding)
    assert isinstance(d4, ApprovedCatalogTool) and d4.tool_name == "list_orders"
    assert d4.arguments == {
        "status": "PAID",
        "start_time": "2026-12-10T16:00:00.000Z",
        "end_time": "2026-12-11T16:00:00.000Z",
        "time_zone": "Asia/Shanghai",
        "page": 1,
        "size": 10,
    }

    # A7：原 Legacy 销售统计 structured_intent_v2 保持 100% 兼容
    parsed_a7 = StructuredIntentV2.model_validate(_decode_strict_json(raw_a7))
    assert parsed_a7.schema_version == 2 and parsed_a7.objectives[0].kind == "SALES_ANALYSIS"

    # 类别 2：必须拒绝的旧业务错误输出（A5：把非数字订单号 ORD-M1-PAID 误填为 order_id）
    raw_a5 = '{\n  "action": "GET_ORDER_DETAIL",\n  "order_id": "ORD-M1-PAID"\n}'
    d5 = _build_approved(CatalogPlan.model_validate(_decode_strict_json(raw_a5)), base_ctx, binding)
    assert isinstance(d5, RejectedIntent) and d5.kind is RejectionKind.INVALID_MODEL_OUTPUT

    # 类别 3：因旧版 Schema 与新版封闭枚举 Schema 不兼容而必须拒绝的历史 REVIEW 输出（A1–A6 均含已删除字段 reason）
    old_reviews = [
        '{"verdict":"CONFLICT","reason":"候选计划中包含了原文未提及的分页参数 page=1 和 size=20"}',
        '{"verdict":"CONFLICT","reason":"候选计划中的 action 字段值 LIST_PRODUCTS 拼写错误..."}',
        '{"verdict":"CONFLICT","reason":"候选计划中 product_id 为 null，但原文提供了明确的 SKU"}',
        '{"verdict":"CONFLICT","reason":"题目只说了冲突时输出 CONFLICT，没有说如果正确输出什么..."}',
        '{"verdict":"CONFLICT","reason":"候选将其放入 order_id 是错误的映射"}',
    ]
    for raw_old_review in old_reviews:
        with pytest.raises(ValueError):
            CatalogReview.model_validate(_decode_strict_json(raw_old_review))

    # 类别 4：超时截断/不完整 JSON（A8 真实 60s 超时残片）必须被严格拒绝
    raw_a8_truncated = '{\n  "action": "MISSING_PARAM",\n  "product_id": null'
    with pytest.raises(ValueError):
        _decode_strict_json(raw_a8_truncated)
