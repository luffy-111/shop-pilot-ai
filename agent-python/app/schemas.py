import re
from datetime import datetime
from typing import Annotated, Literal

from pydantic import AfterValidator, BaseModel, ConfigDict, Field, model_validator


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
Action = Literal["context.read", "sales.read", "products.top.read", "refunds.read"]
ACTIONS = {"context.read", "sales.read", "products.top.read", "refunds.read"}


class StrictModel(BaseModel):
    model_config = ConfigDict(extra="forbid", strict=True, frozen=True, hide_input_in_errors=True)


class P01Request(StrictModel):
    purpose: Literal["CHAT"]
    execution_id: PositiveId
    conversation_id: PositiveId


class P01Context(StrictModel):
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
        if len(self.allowed_actions) != len(ACTIONS) or set(self.allowed_actions) != ACTIONS:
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

