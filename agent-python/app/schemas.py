import re
from datetime import datetime, timedelta
from typing import Annotated, ClassVar, Literal

from pydantic import AfterValidator, BaseModel, ConfigDict, Field, PrivateAttr, field_validator, model_validator


def _positive_id(value: str) -> str:
    if int(value) > 9223372036854775807:
        raise ValueError("ID exceeds the supported range")
    return value


def _utc_time(value: str) -> str:
    datetime.strptime(value, "%Y-%m-%dT%H:%M:%S.%fZ")
    return value


PositiveId = Annotated[str, Field(pattern=r"^[1-9][0-9]{0,18}$"), AfterValidator(_positive_id)]
RequestId = Annotated[str, Field(pattern=r"^[0-9a-f]{8}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{12}$")]
UtcTime = Annotated[
    str, Field(pattern=r"^[0-9]{4}-[0-9]{2}-[0-9]{2}T[0-9]{2}:[0-9]{2}:[0-9]{2}\.[0-9]{3}Z$"), AfterValidator(_utc_time)
]
Action = Literal[
    "context.read", "sales.read", "products.top.read", "refunds.read",
    "products.read", "orders.read", "knowledge.candidates.validate",
]
ACTIONS = {"context.read", "sales.read", "products.top.read", "refunds.read"}
CATALOG_ACTIONS = {"products.read", "orders.read"}
KNOWLEDGE_ACTION = "knowledge.candidates.validate"


def valid_p02_interval(start_time: str, end_time: str) -> bool:
    """验证已规范化的 UTC 毫秒端点是否符合 P02 查询范围。"""
    return (
        "1970-01-01T00:00:01.000Z" <= start_time < end_time <= "3001-01-19T00:00:00.000Z"
        and datetime.fromisoformat(end_time) - datetime.fromisoformat(start_time) <= timedelta(days=366)
    )


class StrictModel(BaseModel):
    model_config = ConfigDict(extra="forbid", strict=True, frozen=True, hide_input_in_errors=True)


class P01Request(StrictModel):
    purpose: Literal["CHAT"]
    execution_id: PositiveId
    conversation_id: PositiveId


class HistoryMessage(StrictModel):
    role: Literal["USER", "ASSISTANT"]
    content: str


class ResolvedContext(StrictModel):
    start_time: UtcTime
    end_time: UtcTime
    time_zone: Literal["Asia/Shanghai"]
    sales_basis: str | None = Field(default=None, min_length=1)
    product_basis: str | None = Field(default=None, min_length=1)
    refund_basis: str | None = Field(default=None, min_length=1)

    @field_validator("sales_basis", "product_basis", "refund_basis", mode="before")
    @classmethod
    def reject_null_basis(cls, value):
        if value is None:
            raise ValueError("Unknown basis must be omitted")
        return value

    @model_validator(mode="after")
    def validate_interval(self) -> "ResolvedContext":
        if self.end_time <= self.start_time:
            raise ValueError("Context interval must be increasing")
        return self


class J01Base(StrictModel):
    execution_id: PositiveId
    conversation_id: PositiveId
    user_id: PositiveId
    merchant_id: PositiveId
    question: str
    deadline_at: UtcTime


class J01Request(J01Base):
    history: list[HistoryMessage]
    resolved_context: ResolvedContext | None


class DemoLimits(StrictModel):
    chats: Annotated[int, Field(ge=1, le=4)]
    tools: Annotated[int, Field(ge=1, le=2)]
    _embedding_claimed: bool = PrivateAttr(default=False)

    _chat_dispatches: int = PrivateAttr(default=0)
    _response_ids: set[str] = PrivateAttr(default_factory=set)
    _billing_unknown: bool = PrivateAttr(default=False)

    @property
    def billing_unknown(self) -> bool:
        """本次执行是否已进入费用未知封锁态。"""
        return self._billing_unknown

    @property
    def chat_dispatches(self) -> int:
        """本次执行实际进入 HTTP 传输层的 Chat 派发尝试次数。"""
        return self._chat_dispatches

    @property
    def embedding_claimed(self) -> bool:
        """本次执行是否已认领唯一的 Embedding 名额（不因失败返还）。"""
        return self._embedding_claimed

    def mark_billing_unknown(self) -> None:
        self._billing_unknown = True

    def can_chat(self) -> bool:
        return not self._billing_unknown and self._chat_dispatches < self.chats

    def claim_chat(self) -> int:
        if not self.can_chat():
            return 0
        self._chat_dispatches += 1
        return self._chat_dispatches

    def accept_response(self, response_id: str) -> bool:
        if response_id in self._response_ids:
            return False
        self._response_ids.add(response_id)
        return True

    def claim_embedding(self) -> bool:
        # 同步占用当前 P01 的本地名额，失败不返还。跨进程唯一性由 Java 门禁保证。
        if self._billing_unknown or self._embedding_claimed:
            return False
        self._embedding_claimed = True
        return True


class P01Context(StrictModel):
    demo_limits: DemoLimits | None = Field(default=None, exclude_if=lambda value: value is None)
    context_bound: ClassVar[bool] = False
    purpose: Literal["CHAT"]
    merchant_id: PositiveId
    user_id: PositiveId
    execution_id: PositiveId
    conversation_id: PositiveId
    requestId: RequestId
    question: str
    allowed_actions: list[Action]
    deadline_at: UtcTime
    grant_expires_at: UtcTime
    server_time: UtcTime
    time_policy: None
    statistics_policy: None

    @model_validator(mode="after")
    def validate_authorized_context(self) -> "P01Context":
        actions = set(self.allowed_actions)
        if self.context_bound:
            permitted = ({"context.read", "sales.read"},)
        else:
            expanded = ACTIONS | CATALOG_ACTIONS
            permitted = (ACTIONS, ACTIONS | {KNOWLEDGE_ACTION}, expanded, expanded | {KNOWLEDGE_ACTION})
        if len(self.allowed_actions) != len(actions) or actions not in permitted:
            raise ValueError("Invalid CHAT action scope")
        if self.server_time >= self.deadline_at or self.server_time >= self.grant_expires_at:
            raise ValueError("Inactive execution context")
        return self


class P01Response(StrictModel):
    code: Literal["OK"]
    message: str
    data: P01Context
    timestamp: UtcTime
    requestId: RequestId

    @model_validator(mode="after")
    def validate_request_binding(self) -> "P01Response":
        if self.requestId != self.data.requestId:
            raise ValueError("Response requestId mismatch")
        return self


class P01ErrorResponse(StrictModel):
    code: Annotated[str, Field(pattern=r"^[A-Z][A-Z0-9_]{0,63}$")]
    message: str
    data: dict | None
    timestamp: UtcTime
    requestId: RequestId

    @model_validator(mode="after")
    def validate_failure(self) -> "P01ErrorResponse":
        if self.code == "OK":
            raise ValueError("Error response cannot indicate success")
        return self


def valid_request_id(value: str) -> bool:
    return isinstance(value, str) and re.fullmatch(
        r"[0-9a-f]{8}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{12}", value
    ) is not None

