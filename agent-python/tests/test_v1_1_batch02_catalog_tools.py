"""V1.1 Batch 02 专项测试：统一 ToolRegistry、四个只读商品/订单工具与 Legacy 自然语言路由。"""

import asyncio
from dataclasses import replace
import json

import httpx
import pytest

from app.clients.p01_client import P01Client
from app.clients.p02_client import P02Client
from app.clients.qwen_provider import Completion, ModelObservation, ToolCall, Usage
from app.core.internal_auth import InternalServiceAuth
from app.core.settings import SEMANTIC_SSE_PROFILE, Settings
from app.execution.execution_orchestrator import ExecutionOrchestrator
from app.semantics.catalog_router import resolve_catalog_time_window, should_route_catalog
from app.semantics.validator import SemanticValidator
from app.transport.event_buffer import EventBufferManager
from app.transport.sse_transport import SSETransport
from app.workers.agent_worker import AgentWorker
from app.workers.tool_registry import (
    DEFAULT_TOOL_REGISTRY, GET_ORDER_DETAIL_TOOL_NAME, GET_PRODUCT_DETAIL_TOOL_NAME,
    LIST_ORDERS_TOOL_NAME, LIST_PRODUCTS_TOOL_NAME,
)
from tests.test_b3_worker_integration import (
    BODY, CONTEXT, GRANT, HEADERS, P01, SERVICE_KEY, TRACE, FakeClock, ObservedRegistry,
    ScriptedProvider, incoming, java_reply,
)


CATALOG_ACTIONS_CONTEXT = {
    **CONTEXT.model_dump(),
    "allowed_actions": [
        "context.read", "sales.read", "products.top.read", "refunds.read", "products.read", "orders.read",
    ],
    "server_time": "2026-12-12T06:00:00.000Z",
    "deadline_at": "2026-12-12T06:03:00.000Z",
    "grant_expires_at": "2026-12-12T06:03:30.000Z",
}


class DeterministicFakeProvider(ScriptedProvider):
    """确定性 Fake Provider：驱动完整的 INTERPRET → REVIEW → AGENT 工具选择与回答链路。"""

    def bind_demo(self, limits):
        # 此替身直接返回固定结果，实际 HTTP 合同由 test_demo_cost 覆盖。
        pass

    async def complete(self, messages, *, remaining_seconds, tools=(), on_observation=None, **_extra):
        completion = await super().complete(
            messages, remaining_seconds=remaining_seconds, tools=tools, on_observation=on_observation,
        )
        if on_observation is not None:
            on_observation(ModelObservation(
                completion.model, completion.finish_reason, completion.usage, len(completion.tool_calls),
            ))
        return completion


def _stop_completion(text: str) -> Completion:
    return Completion(
        model="fake-qwen", finish_reason="stop", usage=Usage(prompt_tokens=10, completion_tokens=5),
        first_token_seconds=0.0, elapsed_seconds=0.0, text=text, tool_calls=(),
    )


def _tool_completion(call_id: str, name: str, arguments: dict) -> Completion:
    return Completion(
        model="fake-qwen", finish_reason="tool_calls", usage=Usage(prompt_tokens=12, completion_tokens=8),
        first_token_seconds=0.0, elapsed_seconds=0.0, text="",
        tool_calls=(ToolCall(id=call_id, name=name, arguments=json.dumps(arguments, ensure_ascii=False)),),
    )


def _run_j01_catalog(question: str, responses: list[Completion], java_handler, *, context_override=None, fast_path=True,
                     provider_factory=None):
    async def run():
        context = {**CATALOG_ACTIONS_CONTEXT, "question": question, **(context_override or {})}
        clock = FakeClock()
        registry = ObservedRegistry(monotonic=clock)
        provider = provider_factory() if provider_factory else DeterministicFakeProvider(responses)
        dispatched = []

        def handler(request: httpx.Request) -> httpx.Response:
            dispatched.append((request.url.path, json.loads(request.content)))
            assert request.headers["x-service-key"] == SERVICE_KEY
            assert request.headers["x-execution-grant"] == GRANT
            assert request.headers["x-request-id"] == TRACE
            if request.url.path == P01:
                return java_reply(data=context)
            return java_handler(request)

        auth = InternalServiceAuth(Settings(
            python_to_java_service_key=SERVICE_KEY,
            java_to_python_service_key=HEADERS["x-service-key"],
            java_internal_base_url="http://java.test",
        ))
        async with httpx.AsyncClient(
            base_url="http://java.test", transport=httpx.MockTransport(handler),
        ) as client:
            worker = AgentWorker(
                lambda: provider, P02Client(client, auth), registry,
                semantics=SemanticValidator(version=2), fast_path_enabled=fast_path,
                # 仅离线单进程商品/订单工具合同单测显式跳过持久化派发门禁服务。
                allow_unguarded_demo=True,
            )
            orchestrator = ExecutionOrchestrator(registry, P01Client(client, auth), agent_worker=worker)
            from app.api.j01 import J01Preflight
            preflight = J01Preflight(auth, orchestrator)
            buffers = EventBufferManager(registry)
            transport = SSETransport(registry, buffers, preflight, real_validation=True, semantic=True)
            request = incoming(
                body={
                    **BODY, "question": question, "deadline_at": context["deadline_at"],
                },
                headers={**HEADERS, "x-shoppilot-internal-sse": SEMANTIC_SSE_PROFILE},
                receive_disconnect=asyncio.Event(),
            )
            messages = []

            async def send(message):
                messages.append(message)

            await asyncio.wait_for(transport(request.scope, request.receive, send), 5)
            await registry.shutdown()
            await transport.reap()
            if transport._reaper is not None:
                await transport._reaper
            frames = [m["body"].splitlines() for m in messages[1:] if m["body"].startswith(b"event:")]
            return [(f[0].decode(), json.loads(f[1].removeprefix(b"data: "))) for f in frames], dispatched

    return asyncio.run(run())


def test_tool_registry_exposes_all_six_capabilities_and_enforces_validation():
    names = {spec.name for spec in DEFAULT_TOOL_REGISTRY.all_enabled()}
    assert names == {
        "get_sales_summary", "list_products", "get_product_detail",
        "list_orders", "get_order_detail", "search_store_knowledge",
    }
    # 分页硬上限 20
    with pytest.raises(ValueError):
        DEFAULT_TOOL_REGISTRY.validate_arguments(LIST_PRODUCTS_TOOL_NAME, {"page": 1, "size": 21})
    with pytest.raises(ValueError):
        DEFAULT_TOOL_REGISTRY.validate_arguments(LIST_ORDERS_TOOL_NAME, {"page": 1, "size": 50})
    # product_id 与 sku 严格互斥
    with pytest.raises(ValueError):
        DEFAULT_TOOL_REGISTRY.validate_arguments(GET_PRODUCT_DETAIL_TOOL_NAME, {})
    with pytest.raises(ValueError):
        DEFAULT_TOOL_REGISTRY.validate_arguments(GET_PRODUCT_DETAIL_TOOL_NAME, {"product_id": "1", "sku": "S1"})
    # order_id 与 order_no 严格互斥
    with pytest.raises(ValueError):
        DEFAULT_TOOL_REGISTRY.validate_arguments(GET_ORDER_DETAIL_TOOL_NAME, {})
    with pytest.raises(ValueError):
        DEFAULT_TOOL_REGISTRY.validate_arguments(GET_ORDER_DETAIL_TOOL_NAME, {"order_id": "1", "order_no": "O1"})


def test_catalog_router_distinguishes_products_orders_sales_and_knowledge():
    assert should_route_catalog("我的店铺现在有什么商品？") is True
    assert should_route_catalog("你好，帮我查一下名称包含苹果的在售商品") is True
    assert should_route_catalog("查看 SKU-001 的商品详情") is True
    assert should_route_catalog("我最近有哪些订单？") is True
    assert should_route_catalog("昨天有哪些已付款订单？") is True
    assert should_route_catalog("查看订单 ORD-2026-001 详情") is True
    # 常见订单口语查询应正确进入目录语义路由
    for phrase in (
        "看看我店铺的订单",
        "我店铺的订单",
        "本店订单",
        "我的订单",
        "帮我看看订单",
        "帮我看看本店的订单",
    ):
        assert should_route_catalog(phrase) is True, phrase
    # 销售汇总、退款统计、闲聊与知识库不被目录路由劫持
    for negative in (
        "昨天的销售额是多少？",
        "昨天有多少笔付款订单？",
        "我店铺的订单有多少笔？",
        "本店订单销售额是多少？",
        "我的订单总数是多少？",
        "我的订单退款金额是多少？",
        "知识库：本店商品退货规则是什么？",
        "知识库：本店订单退货规则是什么？",
        "你好？",
    ):
        assert should_route_catalog(negative) is False, negative

    # 上海时区时间窗口确定性计算
    start, end = resolve_catalog_time_window("YESTERDAY", "2026-12-12T06:00:00.000Z")
    assert (start, end) == ("2026-12-10T16:00:00.000Z", "2026-12-11T16:00:00.000Z")


def test_demo_starters_include_plan_and_review_in_four_call_budget():
    for question, tool, path in [
        ("我的店铺现在有什么商品？", "list_products", "products"),
        ("列出我的订单", "list_orders", "orders"),
    ]:
        frames, dispatched = _run_j01_catalog(
            question, [_stop_completion(json.dumps({"action": tool.upper()})),
                       _stop_completion(json.dumps({"verdict": "SUPPORTED"})),
                       _tool_completion("demo-1", tool, {"page": 1, "size": 10}), _stop_completion("已整理")],
            lambda req: java_reply(data={"items": [], "page": 1, "size": 10, "total": "0", "has_data": False}),
            context_override={"demo_limits": {"chats": 4, "tools": 2}},
        )
        assert dispatched[1:] == [(f"/internal/v1/tools/{path}/list", {"tool_call_id": "demo-1", "page": 1, "size": 10})]
        assert frames[-1][1]["status"] == "SUCCEEDED"


def test_demo_exhausted_model_budget_never_dispatches_tool():
    frames, dispatched = _run_j01_catalog(
        "列出我的订单", [_stop_completion(json.dumps({"action": "LIST_ORDERS"})),
                         _stop_completion(json.dumps({"verdict": "SUPPORTED"}))],
        lambda req: (_ for _ in ()).throw(AssertionError("不应派发")),
        context_override={"demo_limits": {"chats": 2, "tools": 1}},
    )
    assert len(dispatched) == 1
    assert frames[0][1]["code"] == "MODEL_CALL_FAILED"
    assert frames[-1][1]["status"] == "FAILED"
    assert len(frames[-1][1]["execution_result"]["model_usage"]) == 2


def test_demo_tool_limit_blocks_multi_call_before_dispatch():
    first = _tool_completion("demo-1", "list_orders", {"page": 1, "size": 10})
    second = _tool_completion("demo-2", "list_orders", {"page": 1, "size": 10})
    frames, dispatched = _run_j01_catalog(
        "列出我的订单",
        [_stop_completion(json.dumps({"action": "LIST_ORDERS"})),
         _stop_completion(json.dumps({"verdict": "SUPPORTED"})),
         replace(first, tool_calls=first.tool_calls + second.tool_calls)],
        lambda req: (_ for _ in ()).throw(AssertionError("不应派发")),
        context_override={"demo_limits": {"chats": 4, "tools": 1}},
    )
    assert len(dispatched) == 1
    assert frames[-1][1]["status"] == "FAILED"
    assert len(frames[-1][1]["execution_result"]["model_usage"]) == 3


def test_colloquial_order_query_routes_to_list_orders():
    plan = json.dumps({"action": "LIST_ORDERS"})
    review = json.dumps({"verdict": "SUPPORTED"})
    frames, dispatched = _run_j01_catalog(
        "看看我店铺的订单",
        [
            _stop_completion(plan),
            _stop_completion(review),
            _tool_completion("ord-colloquial-1", LIST_ORDERS_TOOL_NAME, {"page": 1, "size": 10}),
            _stop_completion("你的店铺目前还没有订单记录。"),
        ],
        lambda req: java_reply(data={"items": [], "page": 1, "size": 10, "total": "0", "has_data": False}),
    )
    assert dispatched[1] == (
        "/internal/v1/tools/orders/list",
        {"tool_call_id": "ord-colloquial-1", "page": 1, "size": 10},
    )
    done = frames[-1][1]
    assert done["status"] == "SUCCEEDED"
    assert done["execution_result"]["tool_calls"][0]["tool_name"] == "list_orders"


def test_legacy_natural_language_routes_list_products_and_empty_success():
    plan = json.dumps({"action": "LIST_PRODUCTS", "keyword": "苹果", "product_status": "ON_SALE"})
    review = json.dumps({"verdict": "SUPPORTED"})
    frames, dispatched = _run_j01_catalog(
        "你好，帮我查一下名称包含苹果的在售商品",
        [
            _stop_completion(plan),
            _stop_completion(review),
            _tool_completion("prod-1", LIST_PRODUCTS_TOOL_NAME, {"keyword": "苹果", "status": "ON_SALE", "page": 1, "size": 10}),
            _stop_completion("已整理完成"),
        ],
        lambda req: java_reply(data={
            "items": [{"id": "11", "sku": "SKU-APPLE", "name": "红富士苹果", "price": "19.90", "currency": "CNY", "status": "ON_SALE"}],
            "page": 1, "size": 10, "total": "1", "has_data": True,
        }),
    )
    assert dispatched[1] == (
        "/internal/v1/tools/products/list",
        {"tool_call_id": "prod-1", "keyword": "苹果", "status": "ON_SALE", "page": 1, "size": 10},
    )
    done = frames[-1][1]
    assert done["status"] == "SUCCEEDED"
    assert done["execution_result"]["tool_calls"][0]["tool_name"] == "list_products"
    assert len(done["execution_result"]["model_usage"]) == 4

    # 空商品列表属于正常 SUCCEEDED
    empty_plan = json.dumps({"action": "LIST_PRODUCTS"})
    empty_frames, _ = _run_j01_catalog(
        "我的店铺现在有什么商品？",
        [
            _stop_completion(empty_plan),
            _stop_completion(review),
            _tool_completion("prod-empty", LIST_PRODUCTS_TOOL_NAME, {"page": 1, "size": 10}),
            _stop_completion("ok"),
        ],
        lambda req: java_reply(data={"items": [], "page": 1, "size": 10, "total": "0", "has_data": False}),
    )
    assert empty_frames[-1][1]["status"] == "SUCCEEDED"


def test_legacy_natural_language_routes_product_detail_and_missing_param():
    plan = json.dumps({"action": "GET_PRODUCT_DETAIL", "sku": "SKU-001"})
    review = json.dumps({"verdict": "SUPPORTED"})
    frames, dispatched = _run_j01_catalog(
        "查看 SKU-001 的商品详情",
        [
            _stop_completion(plan),
            _stop_completion(review),
            _tool_completion("pdet-1", GET_PRODUCT_DETAIL_TOOL_NAME, {"sku": "SKU-001"}),
            _stop_completion("ok"),
        ],
        lambda req: java_reply(data={
            "found": True,
            "product": {
                "id": "12", "sku": "SKU-001", "name": "招牌拿铁", "price": "28.00", "currency": "CNY",
                "status": "ON_SALE", "created_at": "2026-12-01T00:00:00.000Z", "updated_at": "2026-12-10T00:00:00.000Z",
            },
        }),
    )
    assert dispatched[1] == ("/internal/v1/tools/products/detail", {"tool_call_id": "pdet-1", "sku": "SKU-001"})
    assert frames[-1][1]["status"] == "SUCCEEDED"

    # 缺少定位参数：返回 MISSING_BUSINESS_PARAM，不猜测 ID，不发 P02
    missing_plan = json.dumps({"action": "MISSING_PARAM"})
    miss_frames, miss_dispatched = _run_j01_catalog(
        "这个商品多少钱？",
        [_stop_completion(missing_plan), _stop_completion(review)],
        lambda req: pytest.fail("Should not call P02 when identifier is missing"),
    )
    assert len(miss_dispatched) == 1  # 仅 P01
    assert miss_frames[0][1]["code"] == "MISSING_BUSINESS_PARAM"
    assert miss_frames[-1][1]["status"] == "FAILED"


def test_legacy_natural_language_routes_list_orders_and_order_detail():
    plan = json.dumps({"action": "LIST_ORDERS", "order_status": "PAID", "time_window": "YESTERDAY"})
    review = json.dumps({"verdict": "SUPPORTED"})
    frames, dispatched = _run_j01_catalog(
        "昨天有哪些已付款订单？",
        [
            _stop_completion(plan),
            _stop_completion(review),
            _tool_completion("ord-1", LIST_ORDERS_TOOL_NAME, {
                "status": "PAID",
                "start_time": "2026-12-10T16:00:00.000Z",
                "end_time": "2026-12-11T16:00:00.000Z",
                "time_zone": "Asia/Shanghai",
                "page": 1,
                "size": 10,
            }),
            _stop_completion("ok"),
        ],
        lambda req: java_reply(data={
            "items": [{
                "id": "501", "order_no": "ORD-2026-501", "status": "PAID",
                "order_amount": "88.00", "paid_amount": "88.00", "currency": "CNY",
                "ordered_at": "2026-12-11T02:00:00.000Z", "paid_at": "2026-12-11T02:01:00.000Z",
            }],
            "page": 1, "size": 10, "total": "1", "has_data": True,
        }),
    )
    assert dispatched[1][0] == "/internal/v1/tools/orders/list"
    assert frames[-1][1]["status"] == "SUCCEEDED"

    # 订单详情
    det_plan = json.dumps({"action": "GET_ORDER_DETAIL", "order_no": "ORD-2026-501"})
    det_frames, det_dispatched = _run_j01_catalog(
        "查看订单 ORD-2026-501 详情",
        [
            _stop_completion(det_plan),
            _stop_completion(review),
            _tool_completion("odet-1", GET_ORDER_DETAIL_TOOL_NAME, {"order_no": "ORD-2026-501"}),
            _stop_completion("ok"),
        ],
        lambda req: java_reply(data={
            "found": True,
            "order": {
                "id": "501", "order_no": "ORD-2026-501", "status": "PAID",
                "order_amount": "88.00", "paid_amount": "88.00", "currency": "CNY",
                "ordered_at": "2026-12-11T02:00:00.000Z", "paid_at": "2026-12-11T02:01:00.000Z",
                "completed_at": None, "cancelled_at": None,
            },
            "items": [{
                "line_no": 1, "product_id": "11", "product_name": "红富士苹果",
                "unit_price": "44.00", "quantity": 2, "line_amount": "88.00",
            }],
            "items_total": 1, "items_truncated": False, "refunds": [],
        }),
    )
    assert det_dispatched[1] == ("/internal/v1/tools/orders/detail", {"tool_call_id": "odet-1", "order_no": "ORD-2026-501"})
    assert det_frames[-1][1]["status"] == "SUCCEEDED"


def test_unauthorized_catalog_scope_is_denied():
    from app.clients.p02_client import P02Error, P02FailureKind
    from app.schemas import P01Context

    # 1. 缺少 products.read 权限时，P02Client 本地拒绝，不发起 Java HTTP 请求
    legacy_ctx = P01Context.model_validate({
        **CATALOG_ACTIONS_CONTEXT,
        "allowed_actions": ["context.read", "sales.read", "products.top.read", "refunds.read"],
    })
    auth = InternalServiceAuth(Settings(
        python_to_java_service_key=SERVICE_KEY,
        java_to_python_service_key=HEADERS["x-service-key"],
        java_internal_base_url="http://java.test",
    ))

    async def check_p02():
        async with httpx.AsyncClient(
            base_url="http://java.test",
            transport=httpx.MockTransport(lambda req: pytest.fail("Unauthorized tool must never reach Java P02")),
        ) as client:
            p02 = P02Client(client, auth)
            with pytest.raises(P02Error) as err:
                await p02.call_business_tool(
                    tool_name=LIST_PRODUCTS_TOOL_NAME, tool_call_id="unauth-1",
                    arguments={"page": 1, "size": 10}, context=legacy_ctx, grant=GRANT, remaining_seconds=5.0,
                )
            assert err.value.kind is P02FailureKind.AUTHORIZATION

    asyncio.run(check_p02())

    # 2. evaluate_catalog_turn 在缺少 products.read 时亦返回 SCOPE_DENIED
    from app.semantics.catalog_router import _build_approved, CatalogPlan
    from app.semantics.decision import ExecutionBinding, RejectedIntent, RejectionKind
    binding = ExecutionBinding(
        legacy_ctx.execution_id, legacy_ctx.conversation_id, legacy_ctx.requestId,
        legacy_ctx.user_id, legacy_ctx.merchant_id,
    )
    decision = _build_approved(CatalogPlan(action="LIST_PRODUCTS"), legacy_ctx, binding)
    assert isinstance(decision, RejectedIntent) and decision.kind is RejectionKind.SCOPE_DENIED


def test_pagination_wording_distinguishes_out_of_range_more_pages_and_last_page():
    out_of_range_products = DEFAULT_TOOL_REGISTRY.format_answer(
        LIST_PRODUCTS_TOOL_NAME,
        {"page": 2, "size": 10},
        {"items": [], "page": 2, "size": 10, "total": "5", "has_data": True},
    )
    assert out_of_range_products == "共查询到 5 个商品，第 2 页没有更多数据，请查看更早的页码。"

    out_of_range_orders = DEFAULT_TOOL_REGISTRY.format_answer(
        LIST_ORDERS_TOOL_NAME,
        {"page": 3, "size": 10},
        {"items": [], "page": 3, "size": 10, "total": "12", "has_data": True},
    )
    assert out_of_range_orders == "共查询到 12 笔订单，第 3 页没有更多数据，请查看更早的页码。"

    has_more = DEFAULT_TOOL_REGISTRY.format_answer(
        LIST_PRODUCTS_TOOL_NAME,
        {"page": 1, "size": 1},
        {
            "items": [{"id": "1", "sku": "S1", "name": "苹果", "price": "9.90", "currency": "CNY", "status": "ON_SALE"}],
            "page": 1, "size": 1, "total": "3", "has_data": True,
        },
    )
    assert "第 1 页，当前展示第 1-1 个" in has_more
    assert "还有更多商品，可继续查看第 2 页" in has_more

    last_page = DEFAULT_TOOL_REGISTRY.format_answer(
        LIST_PRODUCTS_TOOL_NAME,
        {"page": 2, "size": 1},
        {
            "items": [{"id": "2", "sku": "S2", "name": "梨", "price": "8.80", "currency": "CNY", "status": "ON_SALE"}],
            "page": 2, "size": 1, "total": "2", "has_data": True,
        },
    )
    assert "第 2 页，当前展示第 2-2 个" in last_page
    assert "当前已是最后一页。" in last_page

    all_shown = DEFAULT_TOOL_REGISTRY.format_answer(
        LIST_PRODUCTS_TOOL_NAME,
        {"page": 1, "size": 10},
        {
            "items": [{"id": "1", "sku": "S1", "name": "苹果", "price": "9.90", "currency": "CNY", "status": "ON_SALE"}],
            "page": 1, "size": 10, "total": "1", "has_data": True,
        },
    )
    assert "第 1 页，当前展示第 1-1 个" in all_shown
    assert "已展示全部结果。" in all_shown


@pytest.mark.parametrize(("question", "plan", "arguments"), [
    ("列出最便宜商品", {"action": "LIST_PRODUCTS", "keyword": "最便宜"}, None),
    ("列出低价商品", {"action": "LIST_PRODUCTS", "keyword": "低价"}, None),
    ("列出最贵商品", {"action": "LIST_PRODUCTS", "keyword": "最贵"}, None),
    ("列出畅销商品", {"action": "LIST_PRODUCTS", "keyword": "畅销"}, None),
    ("列出热销商品", {"action": "LIST_PRODUCTS", "keyword": "热销"}, None),
    ("列出过去7天的商品", {"action": "LIST_PRODUCTS", "keyword": "过去7天"}, None),
    ("列出近7日商品", {"action": "LIST_PRODUCTS", "keyword": "近7日"}, None),
    ("列出“最便宜”商品", {"action": "LIST_PRODUCTS", "keyword": "最便宜"},
     {"keyword": "最便宜", "page": 1, "size": 10}),
    ("查询名称包含畅销的商品", {"action": "LIST_PRODUCTS", "keyword": "畅销"},
     {"keyword": "畅销", "page": 1, "size": 10}),
    ("查询名称包含热销的商品", {"action": "LIST_PRODUCTS", "keyword": "热销"},
     {"keyword": "热销", "page": 1, "size": 10}),
    ("列出销量最高商品", {"action": "LIST_PRODUCTS", "keyword": "销量最高"}, None),
    ("列出昨天商品", {"action": "LIST_PRODUCTS", "keyword": "昨天"}, None),
    ("列出全部商品", {"action": "LIST_PRODUCTS", "keyword": "全部"}, None),
    ("列出未付款商品", {"action": "LIST_PRODUCTS", "keyword": "未付款"}, None),
    ("列出最近7天的商品", {"action": "LIST_PRODUCTS", "keyword": "最近7天"}, None),
    ("列出已付款商品", {"action": "LIST_PRODUCTS", "keyword": "已付款"}, None),
    ("列出在售的销量最高商品", {"action": "LIST_PRODUCTS", "product_status": "ON_SALE", "keyword": "销量最高"}, None),
    ("列出苹果商品", {"action": "LIST_PRODUCTS", "keyword": "苹果"},
     {"keyword": "苹果", "page": 1, "size": 10}),
    ("列出“销量最高”商品", {"action": "LIST_PRODUCTS", "keyword": "销量最高"},
     {"keyword": "销量最高", "page": 1, "size": 10}),
    ("查询名称包含未付款的商品", {"action": "LIST_PRODUCTS", "keyword": "未付款"},
     {"keyword": "未付款", "page": 1, "size": 10}),
    ("列出在售的苹果商品", {"action": "LIST_PRODUCTS", "product_status": "ON_SALE"}, None),
    ("列出在售的苹果商品", {"action": "LIST_PRODUCTS", "keyword": "苹果"}, None),
    ("列出在售的苹果商品", {"action": "LIST_PRODUCTS", "keyword": "香蕉", "product_status": "ON_SALE"}, None),
    ("查看商品ID为123的商品详情", {"action": "GET_PRODUCT_DETAIL", "sku": "123"}, None),
    ("查看SKU为123的商品详情", {"action": "GET_PRODUCT_DETAIL", "product_id": "123"}, None),
    ("查看SKU为123的商品详情", {"action": "GET_PRODUCT_DETAIL", "sku": "124"}, None),
    ("查看商品ID为123的商品详情", {"action": "GET_PRODUCT_DETAIL", "product_id": "124"}, None),
    ("查看商品123详情", {"action": "GET_PRODUCT_DETAIL", "product_id": "123"}, None),
    ("查看商品ID为123的商品详情", {"action": "GET_PRODUCT_DETAIL", "product_id": "123", "keyword": "苹果"}, None),
    ("列出昨天下单的已付款订单", {"action": "LIST_ORDERS", "order_status": "PAID"}, None),
    ("列出昨天下单的已付款订单", {"action": "LIST_ORDERS", "time_window": "YESTERDAY"}, None),
    ("按付款时间列出昨天的已付款订单", {"action": "LIST_ORDERS", "order_status": "PAID", "time_window": "YESTERDAY"}, None),
    ("列出昨天付款的订单列表", {"action": "LIST_ORDERS", "time_window": "YESTERDAY"}, None),
    ("列出昨天已完成的订单列表", {"action": "LIST_ORDERS", "time_window": "YESTERDAY", "order_status": "PAID"}, None),
    ("列出昨天已完成的订单列表", {"action": "LIST_ORDERS", "time_window": "TODAY", "order_status": "COMPLETED"}, None),
    ("查看订单列表", {"action": "LIST_ORDERS", "order_status": "PAID"}, None),
    ("查看订单列表", {"action": "LIST_ORDERS", "time_window": "TODAY"}, None),
    ("列出价格低于20元的在售商品", {"action": "LIST_PRODUCTS", "product_status": "ON_SALE"}, None),
    ("列出在售商品和已付款订单", {"action": "LIST_PRODUCTS", "product_status": "ON_SALE"}, None),
    ("列出在售商品，同时告诉我退货规则", {"action": "LIST_PRODUCTS", "product_status": "ON_SALE"}, None),
    ("列出昨天的已付款订单和在售商品", {"action": "LIST_ORDERS", "time_window": "YESTERDAY", "order_status": "PAID"}, None),
    ("列出商品", {"action": "LIST_PRODUCTS", "product_status": "ON_SALE"}, None),
    ("列出商品", {"action": "LIST_PRODUCTS", "keyword": "苹果"}, None),
    ("列出商品", {"action": "LIST_ORDERS"}, None),
    ("列出商品", {"action": "LIST_PRODUCTS", "page": 3}, None),
    ("列出第2页商品", {"action": "LIST_PRODUCTS", "page": 1}, None),
    ("列出商品第2页", {"action": "LIST_PRODUCTS", "page": 2, "size": 10}, {"page": 2, "size": 10}),
    ("列出商品，每页5条", {"action": "LIST_PRODUCTS", "size": 5}, {"page": 1, "size": 5}),
    ("列出商品", {"action": "LIST_PRODUCTS", "size": 5}, None),
    ("查看SKU123的商品详情", {"action": "GET_PRODUCT_DETAIL", "sku": "123"}, None),
    ("查看SKU123的商品详情", {"action": "GET_PRODUCT_DETAIL", "sku": "SKU123"}, {"sku": "SKU123"}),
    ("列出价格低于20元的商品", {"action": "LIST_PRODUCTS", "keyword": "价格低于20元"}, None),
    ("查看订单号为ORD-123的订单详情", {"action": "GET_ORDER_DETAIL", "order_no": "ORD-456"}, None),
    ("列出第2页商品", {"action": "LIST_PRODUCTS", "page": 2}, {"page": 2, "size": 10}),
    ("查看商品列表", {"action": "LIST_PRODUCTS", "page": 1, "size": 10}, {"page": 1, "size": 10}),
    ("查看SKU为123的商品详情", {"action": "GET_PRODUCT_DETAIL", "sku": "123"}, {"sku": "123"}),
    ("查看商品ID为123的商品详情", {"action": "GET_PRODUCT_DETAIL", "product_id": "123"}, {"product_id": "123"}),
    ("列出在售的苹果商品", {"action": "LIST_PRODUCTS", "keyword": "苹果", "product_status": "ON_SALE"},
     {"keyword": "苹果", "status": "ON_SALE", "page": 1, "size": 10}),
    ("查询名称包含在售纪念款2026的商品", {"action": "LIST_PRODUCTS", "keyword": "在售纪念款2026"},
     {"keyword": "在售纪念款2026", "page": 1, "size": 10}),
    ("查询名称包含下架纪念款2026的商品", {"action": "LIST_PRODUCTS", "keyword": "下架纪念款2026"},
     {"keyword": "下架纪念款2026", "page": 1, "size": 10}),
    ("列出“订单与退货指南2”商品", {"action": "LIST_PRODUCTS", "keyword": "订单与退货指南2"},
     {"keyword": "订单与退货指南2", "page": 1, "size": 10}),
    ("列出昨天下单的已付款订单", {"action": "LIST_ORDERS", "time_window": "YESTERDAY", "order_status": "PAID"},
     {"status": "PAID", "page": 1, "size": 10, "start_time": "2026-12-10T16:00:00.000Z",
      "end_time": "2026-12-11T16:00:00.000Z", "time_zone": "Asia/Shanghai"}),
    # 保留对模糊时间问法“我最近有哪些订单？”的负向拒绝证据，同时验证 B-01 对齐问法“列出我的订单”。
    ("我最近有哪些订单？", {"action": "LIST_ORDERS"}, None),
    ("列出我的订单", {"action": "LIST_ORDERS"}, {"page": 1, "size": 10}),
])
def test_catalog_source_binding(monkeypatch, question, plan, arguments):
    from app.semantics.decision import ApprovedCatalogTool, RejectedIntent
    from app.workers import agent_worker

    decisions = []
    evaluate = agent_worker.evaluate_catalog_turn

    async def observe(*args, **kwargs):
        result = await evaluate(*args, **kwargs)
        decisions.append(result)
        return result

    monkeypatch.setattr(agent_worker, "evaluate_catalog_turn", observe)
    tool = plan["action"].lower()
    responses = [_stop_completion(json.dumps(plan)), _stop_completion('{"verdict":"SUPPORTED"}')]
    if arguments is not None:
        responses.extend([_tool_completion("bound", tool, arguments), _stop_completion("ok")])
    data = ({"found": False, "product": None} if tool == "get_product_detail" else
            {"items": [], "page": (arguments or {}).get("page", 1), "size": (arguments or {}).get("size", 10),
             "total": "0", "has_data": False})
    # 下架短语在默认快速路径属于写操作。另行验证目录层对名称的处理。
    frames, requests = _run_j01_catalog(
        question, responses, lambda _: java_reply(data=data), fast_path="下架" not in question,
    )
    decision, = decisions
    if arguments is None:
        assert isinstance(decision, RejectedIntent)
        assert len(requests) == 1 and requests[0][0] == P01
        assert frames[0][1]["code"] == "CAPABILITY_UNSUPPORTED"
        return
    assert isinstance(decision, ApprovedCatalogTool)
    assert (decision.tool_name, decision.arguments) == (tool, arguments)
    path = {"get_product_detail": "products/detail", "list_products": "products/list", "list_orders": "orders/list"}[tool]
    assert requests[1:] == [("/internal/v1/tools/" + path, {"tool_call_id": "bound", **arguments})]
    assert frames[-1][1]["status"] == "SUCCEEDED"


def test_catalog_write_guard_still_precedes_name_matching():
    frames, requests = _run_j01_catalog(
        "查询名称包含下架纪念款2026的商品", [], lambda _: pytest.fail("不能进入工具调用"),
    )
    assert len(requests) == 1 and requests[0][0] == P01
    assert frames[-1][1]["status"] == "FAILED"


@pytest.mark.parametrize("explicit", [False, True])
def test_inventory_name_and_fast_path_are_separate(explicit):
    from app.semantics.catalog_router import CatalogPlan, _matches_catalog_request

    question = "查询名称包含库存不足的商品" if explicit else "列出库存不足商品"
    plan = CatalogPlan(action="LIST_PRODUCTS", keyword="库存不足")
    assert _matches_catalog_request(question, plan) is explicit
    # 默认快速路径先于目录识别，连字面名称也会被拦截，不绕过该保护。
    frames, requests = _run_j01_catalog(question, [], lambda _: pytest.fail("不能进入工具调用"))
    assert len(requests) == 1 and requests[0][0] == P01
    assert frames[0][1]["code"] == "CAPABILITY_UNSUPPORTED"
    assert frames[-1][1]["status"] == "FAILED"
