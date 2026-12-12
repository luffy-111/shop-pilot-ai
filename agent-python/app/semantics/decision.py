"""应用构造的批准与拒绝决定，不属于模型输入或输出协议。"""

from dataclasses import dataclass
from enum import StrEnum
from typing import Any, Literal

from app.schemas import P01Context
from app.semantics.intent_v2 import UnifiedKind
from app.semantics.temporal_resolver import SalesInterval

ApprovedMetric = Literal["GROSS_SALES_AMOUNT", "PAID_ORDER_COUNT"]


@dataclass(frozen=True, slots=True)
class ExecutionBinding:
    execution_id: str
    conversation_id: str
    request_id: str
    user_id: str
    merchant_id: str

    def matches(self, context: P01Context) -> bool:
        return self == ExecutionBinding(
            context.execution_id, context.conversation_id, context.requestId, context.user_id, context.merchant_id,
        )


@dataclass(frozen=True, slots=True)
class ApprovedSales:
    binding: ExecutionBinding
    metrics: frozenset[ApprovedMetric]
    interval: SalesInterval
    kind: Literal["APPROVED_SALES"] = "APPROVED_SALES"


@dataclass(frozen=True, slots=True)
class ApprovedGreeting:
    binding: ExecutionBinding
    kind: Literal["APPROVED_GREETING"] = "APPROVED_GREETING"


@dataclass(frozen=True, slots=True)
class ApprovedKnowledge:
    binding: ExecutionBinding
    query: str


@dataclass(frozen=True, slots=True)
class ApprovedCatalogTool:
    binding: ExecutionBinding
    tool_name: Literal["list_products", "get_product_detail", "list_orders", "get_order_detail"]
    required_action: Literal["products.read", "orders.read"]
    arguments: dict[str, Any]
    kind: Literal["APPROVED_CATALOG_TOOL"] = "APPROVED_CATALOG_TOOL"


ApprovedIntent = ApprovedSales | ApprovedGreeting | ApprovedKnowledge | ApprovedCatalogTool


class RejectionKind(StrEnum):
    CLARIFICATION_REQUIRED = "CLARIFICATION_REQUIRED"
    UNSUPPORTED = "UNSUPPORTED"
    INVALID_MODEL_OUTPUT = "INVALID_MODEL_OUTPUT"
    SEMANTIC_CONFLICT = "SEMANTIC_CONFLICT"
    SCOPE_DENIED = "SCOPE_DENIED"
    MODEL_FAILURE = "MODEL_FAILURE"
    TIMEOUT = "TIMEOUT"


@dataclass(frozen=True, slots=True)
class RejectedIntent:
    kind: RejectionKind
    reason: str
    objectives: tuple[UnifiedKind, ...] = ()


SemanticDecision = ApprovedIntent | RejectedIntent
