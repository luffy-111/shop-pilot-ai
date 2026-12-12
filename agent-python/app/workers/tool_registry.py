"""ShopPilot AI 统一 Python Tool Registry。

集中维护全部 6 项 Agent 工具能力（5 项 P02 业务只读工具 + 1 项知识库检索能力元数据），
统一工具名称、JSON Schema、权限动作、Java 内部路径、参数校验、结果校验与确定性中文渲染。
"""

from collections.abc import Callable
from dataclasses import dataclass
from datetime import datetime, timedelta, timezone
import re
from typing import Any, Literal

from openai.types.chat import ChatCompletionToolParam

from app.schemas import KNOWLEDGE_ACTION, valid_p02_interval
from app.workers.sales_summary_tool import SALES_TOOL, SALES_TOOL_NAME


LIST_PRODUCTS_TOOL_NAME = "list_products"
GET_PRODUCT_DETAIL_TOOL_NAME = "get_product_detail"
LIST_ORDERS_TOOL_NAME = "list_orders"
GET_ORDER_DETAIL_TOOL_NAME = "get_order_detail"
KNOWLEDGE_TOOL_NAME = "search_store_knowledge"

BUSINESS_CATALOG_TOOL_NAMES = frozenset({
    LIST_PRODUCTS_TOOL_NAME,
    GET_PRODUCT_DETAIL_TOOL_NAME,
    LIST_ORDERS_TOOL_NAME,
    GET_ORDER_DETAIL_TOOL_NAME,
})

ALL_P02_TOOL_NAMES = frozenset({SALES_TOOL_NAME, *BUSINESS_CATALOG_TOOL_NAMES})

MAX_PAGE = 1000
MAX_SIZE = 20
DEFAULT_PAGE = 1
DEFAULT_SIZE = 10

_POSITIVE_ID_RE = re.compile(r"^[1-9][0-9]{0,18}$")
_UTC_MILLIS_RE = re.compile(r"^[0-9]{4}-[0-9]{2}-[0-9]{2}T[0-9]{2}:[0-9]{2}:[0-9]{2}\.[0-9]{3}Z$")
_PRODUCT_STATUSES = frozenset({"ON_SALE", "OFF_SHELF"})
_ORDER_STATUSES = frozenset({"CREATED", "PAID", "COMPLETED", "CANCELLED"})
_SHOP_TZ = timezone(timedelta(hours=8))


@dataclass(frozen=True)
class ToolSpec:
    name: str
    display_name: str
    capability_group: Literal["sales", "product", "order", "knowledge"]
    required_action: str
    java_path: str | None
    description: str
    enabled: bool
    openai_tool: ChatCompletionToolParam | None
    validate_arguments: Callable[[dict[str, Any]], dict[str, Any]] | None = None
    validate_result: Callable[[dict[str, Any]], dict[str, Any]] | None = None
    format_answer: Callable[[dict[str, Any], dict[str, Any]], str] | None = None


def _check_positive_id(raw: Any) -> str:
    if type(raw) is not str or not _POSITIVE_ID_RE.fullmatch(raw) or int(raw) > 9223372036854775807:
        raise ValueError("Invalid positive id")
    return raw


def _check_ascii_token(raw: Any, max_len: int = 64) -> str:
    if type(raw) is not str:
        raise ValueError("Invalid ascii token")
    trimmed = raw.strip()
    if not trimmed or len(trimmed) > max_len or any(ord(ch) < 33 or ord(ch) > 126 for ch in trimmed):
        raise ValueError("Invalid ascii token")
    return trimmed


def _check_bounded_int(raw: Any, default: int, maximum: int) -> int:
    if raw is None:
        return default
    if type(raw) is not int or raw < 1 or raw > maximum:
        raise ValueError("Out of bounds integer")
    return raw


def _validate_list_products_args(raw: dict[str, Any]) -> dict[str, Any]:
    if type(raw) is not dict or not set(raw.keys()) <= {"keyword", "status", "page", "size"}:
        raise ValueError("Unexpected list_products arguments")
    canonical: dict[str, Any] = {}
    if "keyword" in raw and raw["keyword"] is not None:
        kw = raw["keyword"]
        if type(kw) is not str:
            raise ValueError("Invalid keyword")
        kw = kw.strip()
        if not kw or len(kw) > 64 or any(ord(c) < 32 or ord(c) == 127 for c in kw):
            raise ValueError("Invalid keyword")
        canonical["keyword"] = kw
    if "status" in raw and raw["status"] is not None:
        status = raw["status"]
        if type(status) is not str or status not in _PRODUCT_STATUSES:
            raise ValueError("Invalid product status")
        canonical["status"] = status
    canonical["page"] = _check_bounded_int(raw.get("page"), DEFAULT_PAGE, MAX_PAGE)
    canonical["size"] = _check_bounded_int(raw.get("size"), DEFAULT_SIZE, MAX_SIZE)
    return canonical


def _validate_get_product_detail_args(raw: dict[str, Any]) -> dict[str, Any]:
    if type(raw) is not dict or not set(raw.keys()) <= {"product_id", "sku"}:
        raise ValueError("Unexpected get_product_detail arguments")
    pid = raw.get("product_id")
    sku = raw.get("sku")
    if (pid is not None) == (sku is not None):
        raise ValueError("Exactly one of product_id or sku is required")
    if pid is not None:
        return {"product_id": _check_positive_id(pid)}
    return {"sku": _check_ascii_token(sku, 64)}


def _validate_list_orders_args(raw: dict[str, Any]) -> dict[str, Any]:
    allowed = {"status", "start_time", "end_time", "time_zone", "page", "size"}
    if type(raw) is not dict or not set(raw.keys()) <= allowed:
        raise ValueError("Unexpected list_orders arguments")
    canonical: dict[str, Any] = {}
    if "status" in raw and raw["status"] is not None:
        status = raw["status"]
        if type(status) is not str or status not in _ORDER_STATUSES:
            raise ValueError("Invalid order status")
        canonical["status"] = status
    start = raw.get("start_time")
    end = raw.get("end_time")
    tz = raw.get("time_zone")
    if (start is not None) != (end is not None):
        raise ValueError("start_time and end_time must be provided together")
    if start is not None:
        if (type(start) is not str or type(end) is not str
                or not _UTC_MILLIS_RE.fullmatch(start) or not _UTC_MILLIS_RE.fullmatch(end)
                or not valid_p02_interval(start, end)):
            raise ValueError("Invalid order time range")
        if tz is not None and tz != "Asia/Shanghai":
            raise ValueError("Unsupported time zone")
        canonical["start_time"] = start
        canonical["end_time"] = end
        canonical["time_zone"] = "Asia/Shanghai"
    elif tz is not None and tz != "Asia/Shanghai":
        raise ValueError("Unsupported time zone")
    canonical["page"] = _check_bounded_int(raw.get("page"), DEFAULT_PAGE, MAX_PAGE)
    canonical["size"] = _check_bounded_int(raw.get("size"), DEFAULT_SIZE, MAX_SIZE)
    return canonical


def _validate_get_order_detail_args(raw: dict[str, Any]) -> dict[str, Any]:
    if type(raw) is not dict or not set(raw.keys()) <= {"order_id", "order_no"}:
        raise ValueError("Unexpected get_order_detail arguments")
    oid = raw.get("order_id")
    order_no = raw.get("order_no")
    if (oid is not None) == (order_no is not None):
        raise ValueError("Exactly one of order_id or order_no is required")
    if oid is not None:
        return {"order_id": _check_positive_id(oid)}
    return {"order_no": _check_ascii_token(order_no, 64)}


def _validate_product_list_result(data: dict[str, Any]) -> dict[str, Any]:
    if (type(data) is not dict or set(data.keys()) != {"items", "page", "size", "total", "has_data"}
            or type(data["items"]) is not list or len(data["items"]) > MAX_SIZE
            or type(data["has_data"]) is not bool or type(data["total"]) is not str):
        raise ValueError("Invalid list_products result")
    return data


def _validate_product_detail_result(data: dict[str, Any]) -> dict[str, Any]:
    if (type(data) is not dict or set(data.keys()) != {"found", "product"}
            or type(data["found"]) is not bool
            or (data["found"] and type(data["product"]) is not dict)
            or (not data["found"] and data["product"] is not None)):
        raise ValueError("Invalid get_product_detail result")
    return data


def _validate_order_list_result(data: dict[str, Any]) -> dict[str, Any]:
    if (type(data) is not dict or set(data.keys()) != {"items", "page", "size", "total", "has_data"}
            or type(data["items"]) is not list or len(data["items"]) > MAX_SIZE
            or type(data["has_data"]) is not bool or type(data["total"]) is not str):
        raise ValueError("Invalid list_orders result")
    return data


def _validate_order_detail_result(data: dict[str, Any]) -> dict[str, Any]:
    expected = {"found", "order", "items", "items_total", "items_truncated", "refunds"}
    if (type(data) is not dict or set(data.keys()) != expected
            or type(data["found"]) is not bool
            or type(data["items"]) is not list or type(data["refunds"]) is not list
            or (data["found"] and type(data["order"]) is not dict)
            or (not data["found"] and data["order"] is not None)):
        raise ValueError("Invalid get_order_detail result")
    return data


def _fmt_time(utc_iso: str) -> str:
    dt = datetime.fromisoformat(utc_iso.replace("Z", "+00:00")).astimezone(_SHOP_TZ)
    return dt.strftime("%Y-%m-%d %H:%M:%S") + "（北京时间）"


def _product_status(status: str) -> str:
    return {"ON_SALE": "在售", "OFF_SHELF": "已下架"}.get(status, status)


def _order_status(status: str) -> str:
    return {"CREATED": "待支付", "PAID": "已支付", "COMPLETED": "已完成", "CANCELLED": "已取消"}.get(status, status)


def _refund_status(status: str) -> str:
    return {"PROCESSING": "处理中", "SUCCEEDED": "已退款", "FAILED": "退款失败"}.get(status, status)


def _format_product_list(args: dict[str, Any], result: dict[str, Any]) -> str:
    items = result["items"]
    total = result["total"]
    total_count = int(total)
    page = result["page"]
    size = result["size"]
    filtered = bool(args.get("keyword") or args.get("status"))
    if not result["has_data"] or total_count == 0:
        return "当前筛选条件下没有找到匹配的商品。" if filtered else "你的店铺目前还没有商品。"
    if not items:
        return f"共查询到 {total} 个商品，第 {page} 页没有更多数据，请查看更早的页码。"
    start_idx = (page - 1) * size + 1
    end_idx = start_idx + len(items) - 1
    lines = [f"共查询到 {total} 个商品（第 {page} 页，当前展示第 {start_idx}-{end_idx} 个）："]
    for idx, item in enumerate(items, 1):
        lines.append(
            f"{idx}. {item['name']}（SKU：{item['sku']}，价格：¥{item['price']} CNY，状态：{_product_status(item['status'])}）"
        )
    if total_count > page * size:
        lines.append(f"还有更多商品，可继续查看第 {page + 1} 页或补充名称/状态筛选条件。")
    elif page > 1:
        lines.append("当前已是最后一页。")
    else:
        lines.append("已展示全部结果。")
    return "\n".join(lines)


def _format_product_detail(_args: dict[str, Any], result: dict[str, Any]) -> str:
    if not result["found"] or result["product"] is None:
        return "未找到对应商品，请确认商品编号或 SKU 后重试。"
    p = result["product"]
    return "\n".join([
        "商品详情如下：",
        f"- 名称：{p['name']}",
        f"- 商品编号：{p['id']}",
        f"- SKU：{p['sku']}",
        f"- 价格：¥{p['price']} CNY",
        f"- 销售状态：{_product_status(p['status'])}",
        f"- 更新时间：{_fmt_time(p['updated_at'])}",
    ])


def _format_order_list(args: dict[str, Any], result: dict[str, Any]) -> str:
    items = result["items"]
    total = result["total"]
    total_count = int(total)
    page = result["page"]
    size = result["size"]
    filtered = bool(args.get("status") or args.get("start_time"))
    if not result["has_data"] or total_count == 0:
        return "当前筛选条件下没有查询到订单记录。" if filtered else "你的店铺目前还没有订单记录。"
    if not items:
        return f"共查询到 {total} 笔订单，第 {page} 页没有更多数据，请查看更早的页码。"
    start_idx = (page - 1) * size + 1
    end_idx = start_idx + len(items) - 1
    lines = [f"共查询到 {total} 笔订单（第 {page} 页，当前展示第 {start_idx}-{end_idx} 笔）："]
    for idx, item in enumerate(items, 1):
        lines.append(
            f"{idx}. 订单号 {item['order_no']} | 状态：{_order_status(item['status'])} "
            f"| 订单金额：¥{item['order_amount']} CNY | 实付：¥{item['paid_amount']} CNY "
            f"| 下单时间：{_fmt_time(item['ordered_at'])}"
        )
    if total_count > page * size:
        lines.append(f"还有更多订单，可继续查看第 {page + 1} 页或补充状态/日期筛选条件。")
    elif page > 1:
        lines.append("当前已是最后一页。")
    else:
        lines.append("已展示全部结果。")
    return "\n".join(lines)


def _format_order_detail(_args: dict[str, Any], result: dict[str, Any]) -> str:
    if not result["found"] or result["order"] is None:
        return "未找到对应订单，请确认订单编号或订单号后重试。"
    o = result["order"]
    lines = [
        "订单详情如下：",
        f"- 订单号：{o['order_no']}（编号：{o['id']}）",
        f"- 状态：{_order_status(o['status'])}",
        f"- 订单金额：¥{o['order_amount']} CNY",
        f"- 实付金额：¥{o['paid_amount']} CNY",
        f"- 下单时间：{_fmt_time(o['ordered_at'])}",
    ]
    if o.get("paid_at"):
        lines.append(f"- 支付时间：{_fmt_time(o['paid_at'])}")
    if o.get("completed_at"):
        lines.append(f"- 完成时间：{_fmt_time(o['completed_at'])}")
    if o.get("cancelled_at"):
        lines.append(f"- 取消时间：{_fmt_time(o['cancelled_at'])}")
    items = result["items"]
    if not items:
        lines.append("- 商品明细：暂无明细记录")
    else:
        header = f"- 商品明细（共 {result['items_total']} 项"
        if result["items_truncated"]:
            header += f"，当前展示前 {len(items)} 项"
        header += "）："
        lines.append(header)
        for line in items:
            lines.append(
                f"  {line['line_no']}. {line['product_name']} × {line['quantity']}"
                f"（单价 ¥{line['unit_price']}，小计 ¥{line['line_amount']} CNY）"
            )
    refunds = result["refunds"]
    if refunds:
        lines.append(f"- 退款记录（{len(refunds)} 笔）：")
        for refund in refunds:
            lines.append(
                f"  · {refund['refund_no']} | 状态：{_refund_status(refund['status'])} | 金额：¥{refund['amount']} CNY"
            )
    return "\n".join(lines)


LIST_PRODUCTS_TOOL: ChatCompletionToolParam = {
    "type": "function",
    "function": {
        "name": LIST_PRODUCTS_TOOL_NAME,
        "description": "分页查询当前商家的商品列表，支持按名称关键词和在售/下架状态筛选，单页最多 20 条。",
        "parameters": {
            "type": "object",
            "properties": {
                "keyword": {"type": "string", "minLength": 1, "maxLength": 64},
                "status": {"type": "string", "enum": ["ON_SALE", "OFF_SHELF"]},
                "page": {"type": "integer", "minimum": 1, "maximum": MAX_PAGE},
                "size": {"type": "integer", "minimum": 1, "maximum": MAX_SIZE},
            },
            "additionalProperties": False,
        },
    },
}

GET_PRODUCT_DETAIL_TOOL: ChatCompletionToolParam = {
    "type": "function",
    "function": {
        "name": GET_PRODUCT_DETAIL_TOOL_NAME,
        "description": "按商品 ID 或 SKU 查询当前商家单个商品的详情（product_id 与 sku 严格二选一）。",
        "parameters": {
            "type": "object",
            "properties": {
                "product_id": {"type": "string", "pattern": r"^[1-9][0-9]{0,18}$"},
                "sku": {"type": "string", "minLength": 1, "maxLength": 64},
            },
            "additionalProperties": False,
        },
    },
}

LIST_ORDERS_TOOL: ChatCompletionToolParam = {
    "type": "function",
    "function": {
        "name": LIST_ORDERS_TOOL_NAME,
        "description": "分页查询当前商家的订单列表，支持按订单状态与 UTC 时间区间筛选，单页最多 20 条。",
        "parameters": {
            "type": "object",
            "properties": {
                "status": {"type": "string", "enum": ["CREATED", "PAID", "COMPLETED", "CANCELLED"]},
                "start_time": {"type": "string"},
                "end_time": {"type": "string"},
                "time_zone": {"type": "string", "enum": ["Asia/Shanghai"]},
                "page": {"type": "integer", "minimum": 1, "maximum": MAX_PAGE},
                "size": {"type": "integer", "minimum": 1, "maximum": MAX_SIZE},
            },
            "additionalProperties": False,
        },
    },
}

GET_ORDER_DETAIL_TOOL: ChatCompletionToolParam = {
    "type": "function",
    "function": {
        "name": GET_ORDER_DETAIL_TOOL_NAME,
        "description": "按订单 ID 或订单号查询当前商家单个订单详情与明细（order_id 与 order_no 严格二选一）。",
        "parameters": {
            "type": "object",
            "properties": {
                "order_id": {"type": "string", "pattern": r"^[1-9][0-9]{0,18}$"},
                "order_no": {"type": "string", "minLength": 1, "maxLength": 64},
            },
            "additionalProperties": False,
        },
    },
}


class ToolRegistry:
    """统一管理工具元数据、权限边界、参数与结果契约。"""

    def __init__(self, specs: tuple[ToolSpec, ...]) -> None:
        self._specs = {spec.name: spec for spec in specs}

    def get(self, name: str) -> ToolSpec | None:
        spec = self._specs.get(name)
        return spec if spec is not None and spec.enabled else None

    def all_enabled(self) -> tuple[ToolSpec, ...]:
        return tuple(spec for spec in self._specs.values() if spec.enabled)

    def validate_arguments(self, tool_name: str, raw: dict[str, Any]) -> dict[str, Any]:
        spec = self.get(tool_name)
        if spec is None or spec.validate_arguments is None:
            raise ValueError(f"Unsupported business tool: {tool_name}")
        return spec.validate_arguments(raw)

    def validate_result(self, tool_name: str, data: dict[str, Any]) -> dict[str, Any]:
        spec = self.get(tool_name)
        if spec is None or spec.validate_result is None:
            raise ValueError(f"Unsupported business tool: {tool_name}")
        return spec.validate_result(data)

    def format_answer(self, tool_name: str, arguments: dict[str, Any], result: dict[str, Any]) -> str:
        spec = self.get(tool_name)
        if spec is None or spec.format_answer is None:
            raise ValueError(f"Unsupported business tool: {tool_name}")
        return spec.format_answer(arguments, result)


DEFAULT_TOOL_REGISTRY = ToolRegistry((
    ToolSpec(
        name=SALES_TOOL_NAME,
        display_name="经营销售额统计",
        capability_group="sales",
        required_action="sales.read",
        java_path="/internal/v1/tools/sales-summary",
        description="查询指定时间区间的实付销售额与已支付订单数汇总",
        enabled=True,
        openai_tool=SALES_TOOL,
    ),
    ToolSpec(
        name=LIST_PRODUCTS_TOOL_NAME,
        display_name="商品列表查询",
        capability_group="product",
        required_action="products.read",
        java_path="/internal/v1/tools/products/list",
        description="按关键词、状态与分页查询当前商家商品列表（单页上限 20）",
        enabled=True,
        openai_tool=LIST_PRODUCTS_TOOL,
        validate_arguments=_validate_list_products_args,
        validate_result=_validate_product_list_result,
        format_answer=_format_product_list,
    ),
    ToolSpec(
        name=GET_PRODUCT_DETAIL_TOOL_NAME,
        display_name="商品详情查询",
        capability_group="product",
        required_action="products.read",
        java_path="/internal/v1/tools/products/detail",
        description="按商品 ID 或 SKU 查询当前商家单个商品详情",
        enabled=True,
        openai_tool=GET_PRODUCT_DETAIL_TOOL,
        validate_arguments=_validate_get_product_detail_args,
        validate_result=_validate_product_detail_result,
        format_answer=_format_product_detail,
    ),
    ToolSpec(
        name=LIST_ORDERS_TOOL_NAME,
        display_name="订单列表查询",
        capability_group="order",
        required_action="orders.read",
        java_path="/internal/v1/tools/orders/list",
        description="按状态、下单日期区间与分页查询当前商家订单列表（单页上限 20）",
        enabled=True,
        openai_tool=LIST_ORDERS_TOOL,
        validate_arguments=_validate_list_orders_args,
        validate_result=_validate_order_list_result,
        format_answer=_format_order_list,
    ),
    ToolSpec(
        name=GET_ORDER_DETAIL_TOOL_NAME,
        display_name="订单详情查询",
        capability_group="order",
        required_action="orders.read",
        java_path="/internal/v1/tools/orders/detail",
        description="按订单 ID 或订单号查询当前商家单个订单详情与明细",
        enabled=True,
        openai_tool=GET_ORDER_DETAIL_TOOL,
        validate_arguments=_validate_get_order_detail_args,
        validate_result=_validate_order_detail_result,
        format_answer=_format_order_detail,
    ),
    ToolSpec(
        name=KNOWLEDGE_TOOL_NAME,
        display_name="店铺知识库问答",
        capability_group="knowledge",
        required_action=KNOWLEDGE_ACTION,
        java_path=None,
        description="检索当前商家已上传并就绪的知识库文档并基于核验原文作答",
        enabled=True,
        openai_tool=None,
    ),
))
