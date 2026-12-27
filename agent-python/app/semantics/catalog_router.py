"""Batch 02 Legacy 自然语言商品与订单语义规划器（INTERPRET → REVIEW 双阶段）。

仅在自然语言请求明确涉及商品或订单目录查询（且非纯销售汇总、非知识库前缀）时接管，
严格通过 Provider 完成 INTERPRET 与 REVIEW，再由确定性 Python 完成上海时区区间计算、
互斥参数校验与 ToolRegistry 规范化，不触碰既有销售统计、RAG 或已冻结的 Typed v3 契约。
"""

from datetime import datetime, time, timedelta, timezone
import json
import re
from typing import Any, Literal
import unicodedata

from pydantic import Field

from app.clients.qwen_provider import ProviderError, ProviderErrorCode
from app.schemas import P01Context, StrictModel
from app.semantics.decision import (
    ApprovedCatalogTool, ExecutionBinding, RejectedIntent, RejectionKind, SemanticDecision,
)
from app.semantics.model_session import ModelCallBudgetExhausted, SemanticModelSession, check_cancellation
from app.semantics.output_format import CATALOG_PLAN_SCHEMA_NAME, CATALOG_REVIEW_SCHEMA_NAME, StructuredOutputMode
from app.workers.tool_registry import (
    DEFAULT_TOOL_REGISTRY, GET_ORDER_DETAIL_TOOL_NAME, GET_PRODUCT_DETAIL_TOOL_NAME,
    LIST_ORDERS_TOOL_NAME, LIST_PRODUCTS_TOOL_NAME,
)


_SHOP_TZ = timezone(timedelta(hours=8))

# 严格区分销售汇总（销售额/付款订单数）与商品/订单目录查询，不破坏既有 get_sales_summary 路由。
_SALES_SUMMARY_SIGNAL = re.compile(
    r"销售额|营业额|营收|卖[了出]?多少|销售汇总|销售统计|多少笔|几笔|多少单|几单|有多少"
    r"|付款订单数|支付订单数|订单总数|订单数量|单数|笔数|成交[额单数]",
)
_PRODUCT_SIGNAL = re.compile(r"商品|产品|货品|sku|在售|下架", re.IGNORECASE)
_ORDER_CATALOG_SIGNAL = re.compile(
    r"订单列表|订单详情|订单明细|订单号|订单编号|查[看寻一下]?订单|有哪些订单|有什么订单|最近(?:的)?订单"
    r"|待(?:支付|付款|处理)(?:的)?订单|已(?:支付|付款|完成|取消)(?:的)?订单|取消(?:的)?订单|新建(?:的)?订单"
    r"|(?:帮我)?(?:看[看一看]?|展示|列出)(?:一下)?(?:(?:我(?:们)?(?:店铺|店里|店)?|本店|店铺)的?)?订单(?!退[款货])"
    r"|(?:我(?:们)?(?:店铺|店里|店)|本店|店铺|我的)(?:的)?订单(?!退[款货])"
    r"|ORD[-_A-Za-z0-9]+|订单\s*[0-9]+|这个订单|该订单",
    re.IGNORECASE,
)
_PAGINATION_SIGNAL = re.compile(
    r"第\s*[0-9一二三四五六七八九十两]+\s*页|分页|每页|页码|下一页|上一页|前\s*[0-9一二三四五六七八九十两]+\s*(?:个|条|笔|件)|page|size|limit",
    re.IGNORECASE,
)

CatalogAction = Literal[
    "LIST_PRODUCTS",
    "GET_PRODUCT_DETAIL",
    "LIST_ORDERS",
    "GET_ORDER_DETAIL",
    "MISSING_PARAM",
    "UNSUPPORTED",
]
CatalogTimeWindow = Literal[
    "TODAY",
    "YESTERDAY",
    "DAY_BEFORE_YESTERDAY",
    "LAST_WEEK",
    "LAST_MONTH",
    "RECENT_7_DAYS",
]


class CatalogPlan(StrictModel):
    action: CatalogAction
    keyword: str | None = Field(default=None, max_length=64)
    product_status: Literal["ON_SALE", "OFF_SHELF"] | None = None
    product_id: str | None = Field(default=None, max_length=19)
    sku: str | None = Field(default=None, max_length=64)
    order_status: Literal["CREATED", "PAID", "COMPLETED", "CANCELLED"] | None = None
    time_window: CatalogTimeWindow | None = None
    order_id: str | None = Field(default=None, max_length=19)
    order_no: str | None = Field(default=None, max_length=64)
    page: int | None = None
    size: int | None = None


CatalogReviewReason = Literal[
    "NONE",
    "FABRICATED_FILTER",
    "WRONG_ACTION",
    "WRONG_IDENTIFIER_TYPE",
    "MISSING_IDENTIFIER",
    "UNSUPPORTED_REQUEST",
]


class CatalogReview(StrictModel):
    verdict: Literal["SUPPORTED", "CONFLICT"]
    reason_code: CatalogReviewReason = "NONE"


_INTERPRET_SYSTEM = (
    "你是 ShopPilot AI 商家经营语义规划器，仅输出符合 catalog_plan_v1 的 json 对象。\n"
    "合法 action 枚举仅有 6 项：\n"
    "1) LIST_PRODUCTS：查询商品列表；可选 keyword（商品名称关键词）、product_status（ON_SALE 或 OFF_SHELF）、page、size。\n"
    "2) GET_PRODUCT_DETAIL：查询单个商品详情；product_id（纯数字ID，如\"123\"）与 sku（含字母或连字符编码，如\"SKU-M1-APPLE\"）严格二选一，另一个必须为 null；未提供任何商品标识时必须输出 action=\"MISSING_PARAM\"，严禁猜测。\n"
    "3) LIST_ORDERS：查询订单列表；可选 order_status（CREATED=待处理/待支付、PAID=已付款/已支付、COMPLETED=已完成、CANCELLED=已取消）、time_window（TODAY/YESTERDAY/DAY_BEFORE_YESTERDAY/LAST_WEEK/LAST_MONTH/RECENT_7_DAYS）、page、size。\n"
    "4) GET_ORDER_DETAIL：查询单个订单详情；order_id（纯数字ID，如\"456\"）与 order_no（含字母/前缀订单号，如\"ORD-M1-PAID\"）严格二选一，另一个必须为 null；未提供任何订单标识时必须输出 action=\"MISSING_PARAM\"，严禁猜测。\n"
    "5) MISSING_PARAM：询问单个商品/订单但缺少具体 ID/SKU/订单号（例如“这个商品多少钱？”），其余字段全部填 null。\n"
    "6) UNSUPPORTED：库存、利润、成本、写操作或不支持场景，其余字段全部填 null。\n"
    "强制约束：分页由系统默认处理，用户未明确说出页码或条数时 page 和 size 必须为 null；严禁编造筛选词、SKU、订单号或时间戳。\n"
    "示例：{\"action\":\"LIST_PRODUCTS\",\"keyword\":\"苹果\",\"product_status\":\"ON_SALE\",\"product_id\":null,\"sku\":null,\"order_status\":null,\"time_window\":null,\"order_id\":null,\"order_no\":null,\"page\":null,\"size\":null}"
)

_REVIEW_SYSTEM = (
    "你是 ShopPilot AI 语义复核器，仅输出符合 catalog_review_v1 的 json 对象，包含 verdict 与 reason_code 两个封闭枚举字段。\n"
    "合法 action 枚举为：LIST_PRODUCTS、GET_PRODUCT_DETAIL、LIST_ORDERS、GET_ORDER_DETAIL、MISSING_PARAM、UNSUPPORTED。\n"
    "判定规则：\n"
    "- 若候选计划的 action 与用户原文意图一致、字段类型正确且无编造筛选词/标识符，必须输出 {\"verdict\":\"SUPPORTED\",\"reason_code\":\"NONE\"}。\n"
    "- 字段约定：未提及的字段为 null 属于正常；LIST_PRODUCTS 的 keyword 表示按商品名称筛选；GET_PRODUCT_DETAIL 的 product_id（纯数字）与 sku（如 SKU-...）互斥二选一，另一个为 null 且 keyword 为 null 属正确；GET_ORDER_DETAIL 的 order_id（纯数字）与 order_no（如 ORD-...）互斥二选一，另一个为 null 属正确；LIST_ORDERS 的 CREATED=待支付/待处理、PAID=已付款/已支付；缺少商品/订单标识时候选输出 action=\"MISSING_PARAM\" 且全为 null 属正确，必须输出 SUPPORTED。\n"
    "- 仅当存在以下明确缺陷时输出 {\"verdict\":\"CONFLICT\",\"reason_code\":\"...\"}：\n"
    "  FABRICATED_FILTER（编造了原文未提及的筛选词/状态/时间窗口或无依据分页）、\n"
    "  WRONG_ACTION（动作与用户意图明显不符）、\n"
    "  WRONG_IDENTIFIER_TYPE（把 SKU-... 误填为 product_id 或把 ORD-... 误填为 order_id）、\n"
    "  MISSING_IDENTIFIER（应报 MISSING_PARAM 却猜测了标识符）、\n"
    "  UNSUPPORTED_REQUEST（把库存/利润/写操作误放行为查询）。"
)


def should_route_catalog(question: str) -> bool:
    """判断自然语言问题是否应进入商品/订单目录语义路由（不拦截知识库或纯销售汇总）。"""
    if not isinstance(question, str):
        return False
    raw = unicodedata.normalize("NFKC", question).strip()
    if not raw or raw.startswith("知识库:"):
        return False
    if _SALES_SUMMARY_SIGNAL.search(raw):
        return False
    return bool(_PRODUCT_SIGNAL.search(raw) or _ORDER_CATALOG_SIGNAL.search(raw))


def resolve_catalog_time_window(window: CatalogTimeWindow, server_time_utc: str) -> tuple[str, str]:
    """按 Asia/Shanghai 自然日将相对时间枚举确定性换算为 UTC 毫秒 [start_time, end_time)。"""
    now_utc = datetime.fromisoformat(server_time_utc.replace("Z", "+00:00"))
    today = now_utc.astimezone(_SHOP_TZ).date()
    if window == "TODAY":
        start_day, end_day = today, today + timedelta(days=1)
    elif window == "YESTERDAY":
        start_day, end_day = today - timedelta(days=1), today
    elif window == "DAY_BEFORE_YESTERDAY":
        start_day, end_day = today - timedelta(days=2), today - timedelta(days=1)
    elif window == "LAST_WEEK":
        this_monday = today - timedelta(days=today.weekday())
        start_day, end_day = this_monday - timedelta(days=7), this_monday
    elif window == "LAST_MONTH":
        first_this_month = today.replace(day=1)
        last_prev_month = first_this_month - timedelta(days=1)
        start_day, end_day = last_prev_month.replace(day=1), first_this_month
    elif window == "RECENT_7_DAYS":
        start_day, end_day = today - timedelta(days=7), today
    else:
        raise ValueError("Unsupported time window")
    start_utc = datetime.combine(start_day, time.min, tzinfo=_SHOP_TZ).astimezone(timezone.utc)
    end_utc = datetime.combine(end_day, time.min, tzinfo=_SHOP_TZ).astimezone(timezone.utc)
    return (
        start_utc.strftime("%Y-%m-%dT%H:%M:%S.%f")[:-3] + "Z",
        end_utc.strftime("%Y-%m-%dT%H:%M:%S.%f")[:-3] + "Z",
    )


def _decode_strict_json(raw: str) -> dict[str, Any]:
    def unique_pairs(pairs):
        obj = {}
        for k, v in pairs:
            if k in obj:
                raise ValueError("Duplicate JSON key")
            obj[k] = v
        return obj

    parsed = json.loads(raw, object_pairs_hook=unique_pairs)
    if type(parsed) is not dict:
        raise ValueError("JSON root must be object")
    return parsed


_PRODUCT_STATES = {"在售": "ON_SALE", "已上架": "ON_SALE", "下架": "OFF_SHELF", "已下架": "OFF_SHELF"}
_ORDER_STATES = {
    "待支付": "CREATED", "待付款": "CREATED", "待处理": "CREATED", "已付款": "PAID",
    "已支付": "PAID", "已完成": "COMPLETED", "已取消": "CANCELLED",
}
_WINDOWS = {
    "今天": "TODAY", "昨天": "YESTERDAY", "前天": "DAY_BEFORE_YESTERDAY",
    "上周": "LAST_WEEK", "上个月": "LAST_MONTH", "上月": "LAST_MONTH",
    "最近7天": "RECENT_7_DAYS", "最近七天": "RECENT_7_DAYS",
}
_REQUEST_PREFIX = re.compile(
    r"(?:你好[，, ]*)?(?:请|麻烦)?(?:帮我|给我)?(?:查看|查询|列出|展示|看看|查|看)?(?:一下)?\s*"
    r"(?:(?:我的店铺|我店铺|店铺|本店|我的)的?)?(?:现在)?(?:有什么|有哪些)?\s*"
)
_DETAIL_PATTERNS = (
    ("product_id", r"商品\s*(?i:id)\s*[为是:：]?\s*([0-9]+)\s*(?:的?商品)?(?:详情)?"),
    ("sku", r"(?:商品)?(?i:sku)(?:\s*[为是:：]\s*|\s+)([A-Za-z0-9_][A-Za-z0-9_-]*)\s*(?:的?商品)?(?:详情)?"),
    ("sku", r"(?:商品)?((?i:sku)(?:-[A-Za-z0-9_-]+|[0-9]+))\s*(?:的?商品)?(?:详情)?"),
    ("order_id", r"订单\s*(?i:id)\s*[为是:：]?\s*([0-9]+)(?:的?订单)?(?:详情)?"),
    ("order_no", r"订单(?:号|编号)\s*[为是:：]?\s*([A-Za-z0-9_-]+)(?:的?订单)?(?:详情)?"),
    ("order_no", r"(?:订单\s*)?((?i:ord)-[A-Za-z0-9_-]+)\s*(?:详情)?"),
)


# 仅适用于未标明名称的文本。复用已有时间、订单状态词，避免把筛选和排序要求绑定为名称。
_BARE_PRODUCT_QUALIFIER = re.compile(
    rf"{'|'.join(_WINDOWS)}|{'|'.join(_ORDER_STATES)}"
    r"|库存|缺货|销量|排行|排名|全部|所有|全量|未付[款费]|未支付"
    r"|^(?:最便宜|低价|最贵|畅销|热销)$"
    r"|(?:最近|近|过去)[0-9一二三四五六七八九十两]+[天日周月]|本周|本月"
)


def _product_fields(text: str) -> dict[str, str] | None:
    # 先确定名称槽位。引号内是字面名称，不把其中的订单、状态词当作独立条件。
    match = re.fullmatch(r"(.*?)(?:商品|货品|产品)(?:列表)?", text)
    if not match:
        return None
    body = match[1]
    fields = {}
    state = "|".join(_PRODUCT_STATES)
    leading = re.match(rf"({state})的?", body)
    if leading:
        fields["product_status"] = _PRODUCT_STATES[leading[1]]
        body = body[leading.end():]
    if body:
        named = re.match(r"(?:名称|名字|关键词)(?:包含|含有|为|是)", body)
        if named:
            body = body[named.end():]
        trailing = re.fullmatch(rf"(.+?)的({state})的?", body)
        if trailing:
            if fields:
                return None
            fields["product_status"] = _PRODUCT_STATES[trailing[2]]
            body = trailing[1]
        body = body.removesuffix("的").strip()
        quoted = re.fullmatch(r'“([^”]+)”|"([^"]+)"|「([^」]+)」', body)
        if quoted:
            keyword = next(value for value in quoted.groups() if value)
        else:
            # 裸名称只能是单一词组。条件、连接结构和歧义标识须另行解释。
            if (not re.fullmatch(r"[\w-]{1,64}", body) or (not named and body.isdecimal())
                    or re.search(r"的|和|与|以及|同时|订单|退货|商品|价格|低于|高于|大于|小于|排除|仅限|[0-9]元|(?i:sku|id)", body)
                    or (not named and (re.search(state, body) or _BARE_PRODUCT_QUALIFIER.search(body)))):
                return None
            keyword = body
        fields["keyword"] = keyword
    return fields


def _order_fields(text: str) -> dict[str, str] | None:
    match = re.fullmatch(
        rf"(?:(?:按下单时间)?({'|'.join(_WINDOWS)})(?:下单|创建)?(?:的|有哪些|有什么)?)?"
        rf"(?:({'|'.join(_ORDER_STATES)})的?)?订单(?:列表|明细)?", text,
    )
    if not match:
        return None
    fields = {}
    if match[1]:
        fields["time_window"] = _WINDOWS[match[1]]
    if match[2]:
        fields["order_status"] = _ORDER_STATES[match[2]]
    return fields


def _matches_catalog_request(question: str, plan: CatalogPlan) -> bool:
    """按原文独立绑定单个目录动作，未解释的条件或多出的候选字段均不批准。"""
    text = _REQUEST_PREFIX.sub("", question.strip().rstrip("。！!?？"), count=1)
    actual = plan.model_dump(exclude_none=True, exclude={"action"})
    if plan.action in ("GET_PRODUCT_DETAIL", "GET_ORDER_DETAIL"):
        for field, pattern in _DETAIL_PATTERNS:
            match = re.fullmatch(pattern, text)
            if match:
                expected = "GET_PRODUCT_DETAIL" if field in ("sku", "product_id") else "GET_ORDER_DETAIL"
                return plan.action == expected and actual == {field: match[1]}
        return False

    # 页码与条数只绑定在列表边界，不能把名称中的数字解释为分页。
    pagination = {}
    for key, pattern in (("page", r"第\s*([1-9][0-9]{0,8})\s*页"), ("size", r"每页\s*([1-9][0-9]?)\s*[条个件笔]")):
        match = re.search(rf"^{pattern}|{pattern}$", text)
        if match:
            pagination[key] = int(match[1] or match[2])
            text = (text[:match.start()] + text[match.end():]).strip(" ，,")
    fields = _product_fields(text) if plan.action == "LIST_PRODUCTS" else _order_fields(text)
    # 原文仅指定一个分页参数时，另一个参数可以显式携带工具默认值。
    for key, default in (("page", 1), ("size", 10)):
        if key not in pagination and actual.get(key) == default:
            del actual[key]
    return fields is not None and actual == {**fields, **pagination}


def _build_approved(
    plan: CatalogPlan, context: P01Context, binding: ExecutionBinding,
) -> SemanticDecision:
    if plan.action == "MISSING_PARAM":
        return RejectedIntent(RejectionKind.CLARIFICATION_REQUIRED, "MISSING_CATALOG_IDENTIFIER")
    if plan.action == "UNSUPPORTED":
        return RejectedIntent(RejectionKind.UNSUPPORTED, "CATALOG_UNSUPPORTED")

    if plan.action == "LIST_PRODUCTS":
        tool_name = LIST_PRODUCTS_TOOL_NAME
        required_action: Literal["products.read", "orders.read"] = "products.read"
        raw_args: dict[str, Any] = {}
        if plan.keyword is not None:
            raw_args["keyword"] = plan.keyword
        if plan.product_status is not None:
            raw_args["status"] = plan.product_status
        if plan.page is not None:
            raw_args["page"] = plan.page
        if plan.size is not None:
            raw_args["size"] = plan.size
    elif plan.action == "GET_PRODUCT_DETAIL":
        tool_name = GET_PRODUCT_DETAIL_TOOL_NAME
        required_action = "products.read"
        if (plan.product_id is None) == (plan.sku is None):
            return RejectedIntent(RejectionKind.CLARIFICATION_REQUIRED, "MISSING_PRODUCT_IDENTIFIER")
        raw_args = {"product_id": plan.product_id} if plan.product_id is not None else {"sku": plan.sku}
    elif plan.action == "LIST_ORDERS":
        tool_name = LIST_ORDERS_TOOL_NAME
        required_action = "orders.read"
        raw_args = {}
        if plan.order_status is not None:
            raw_args["status"] = plan.order_status
        if plan.time_window is not None:
            start_time, end_time = resolve_catalog_time_window(plan.time_window, context.server_time)
            raw_args["start_time"] = start_time
            raw_args["end_time"] = end_time
            raw_args["time_zone"] = "Asia/Shanghai"
        if plan.page is not None:
            raw_args["page"] = plan.page
        if plan.size is not None:
            raw_args["size"] = plan.size
    elif plan.action == "GET_ORDER_DETAIL":
        tool_name = GET_ORDER_DETAIL_TOOL_NAME
        required_action = "orders.read"
        if (plan.order_id is None) == (plan.order_no is None):
            return RejectedIntent(RejectionKind.CLARIFICATION_REQUIRED, "MISSING_ORDER_IDENTIFIER")
        raw_args = {"order_id": plan.order_id} if plan.order_id is not None else {"order_no": plan.order_no}
    else:
        return RejectedIntent(RejectionKind.UNSUPPORTED, "CATALOG_UNSUPPORTED")

    if required_action not in context.allowed_actions:
        return RejectedIntent(RejectionKind.SCOPE_DENIED, "TOOL_SCOPE_DENIED")
    try:
        canonical = DEFAULT_TOOL_REGISTRY.validate_arguments(tool_name, raw_args)
    except ValueError:
        return RejectedIntent(RejectionKind.INVALID_MODEL_OUTPUT, "INVALID_CATALOG_ARGUMENTS")
    return ApprovedCatalogTool(binding, tool_name, required_action, canonical)


async def evaluate_catalog_turn(
    context: P01Context,
    binding: ExecutionBinding,
    session: SemanticModelSession,
    *,
    mode: StructuredOutputMode = StructuredOutputMode.JSON_SCHEMA,
) -> SemanticDecision:
    """在 Legacy 语义主链上通过 INTERPRET + REVIEW 双阶段解析商品/订单自然语言请求。"""
    if not binding.matches(context):
        return RejectedIntent(RejectionKind.SCOPE_DENIED, "EXECUTION_BINDING_MISMATCH")
    if context.server_time >= min(context.deadline_at, context.grant_expires_at):
        return RejectedIntent(RejectionKind.TIMEOUT, "CONTEXT_EXPIRED")

    try:
        check_cancellation()
        await session.checkpoint()
        interpret_completion = await session.complete(
            "INTERPRET",
            [
                {"role": "system", "content": _INTERPRET_SYSTEM},
                {"role": "user", "content": context.question},
            ],
            mode=mode,
            schema_version=CATALOG_PLAN_SCHEMA_NAME,
        )
        plan = CatalogPlan.model_validate(_decode_strict_json(interpret_completion.text))
        # 默认分页由程序负责：仅兼容默认值及历史首屏 20 条的输出。其他无依据的页码或条数保留供原文核对。
        if plan.action in ("LIST_PRODUCTS", "LIST_ORDERS") and not _PAGINATION_SIGNAL.search(context.question):
            if plan.page in (None, 1) and plan.size in (None, 10, 20):
                plan = plan.model_copy(update={"page": None, "size": None})
        check_cancellation()
        await session.checkpoint()
        review_completion = await session.complete(
            "REVIEW",
            [
                {"role": "system", "content": _REVIEW_SYSTEM},
                {
                    "role": "user",
                    "content": json.dumps(
                        {"question": context.question, "candidate": plan.model_dump(mode="json")},
                        ensure_ascii=False,
                    ),
                },
            ],
            mode=mode,
            schema_version=CATALOG_REVIEW_SCHEMA_NAME,
        )
        review = CatalogReview.model_validate(_decode_strict_json(review_completion.text))
    except TimeoutError:
        return RejectedIntent(RejectionKind.TIMEOUT, "EXECUTION_BUDGET_ELAPSED")
    except ModelCallBudgetExhausted:
        return RejectedIntent(RejectionKind.MODEL_FAILURE, "MODEL_CALL_BUDGET_EXHAUSTED")
    except ProviderError as failure:
        if failure.code is ProviderErrorCode.TIMEOUT:
            return RejectedIntent(RejectionKind.TIMEOUT, "MODEL_TIMEOUT")
        return RejectedIntent(RejectionKind.MODEL_FAILURE, failure.code.name)
    except ValueError:
        return RejectedIntent(RejectionKind.INVALID_MODEL_OUTPUT, "INVALID_CATALOG_PLAN")

    if review.verdict != "SUPPORTED" or review.reason_code != "NONE":
        return RejectedIntent(RejectionKind.SEMANTIC_CONFLICT, f"CATALOG_REVIEW_REJECTED:{review.reason_code}")
    if plan.action not in ("MISSING_PARAM", "UNSUPPORTED") and not _matches_catalog_request(context.question, plan):
        return RejectedIntent(RejectionKind.SEMANTIC_CONFLICT, "CATALOG_SOURCE_MISMATCH")
    return _build_approved(plan, context, binding)
