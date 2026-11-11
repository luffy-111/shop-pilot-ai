import pytest
from pydantic import ValidationError

from app.schemas import P01Context, P01Request, P01Response


def test_valid_response_has_exactly_thirteen_context_fields(success_response):
    response = P01Response.model_validate(success_response)
    assert set(response.data.model_dump()) == {
        "purpose", "merchant_id", "user_id", "execution_id", "conversation_id", "requestId", "question",
        "allowed_actions", "deadline_at", "grant_expires_at", "server_time", "time_policy", "statistics_policy",
    }
    assert response.data.time_policy is None
    assert response.data.statistics_policy is None


@pytest.mark.parametrize("field,value", [
    ("purpose", "INDEX"), ("merchant_id", "0"), ("user_id", 101), ("execution_id", "01"),
    ("conversation_id", "9223372036854775808"), ("requestId", "not-uuid"), ("question", None),
    ("deadline_at", "2026-11-11T02:03:00Z"), ("grant_expires_at", "2026-11-31T02:03:30.123Z"),
    ("server_time", "2026-11-11T02:04:00.123Z"), ("time_policy", {}), ("statistics_policy", {}),
    ("allowed_actions", ["context.read"]),
    ("allowed_actions", ["context.read", "sales.read", "products.top.read", "sql.execute"]),
    ("allowed_actions", ["context.read", "sales.read", "products.top.read", "refunds.read", "context.read"]),
])
def test_invalid_context_is_rejected(context_data, field, value):
    context_data[field] = value
    with pytest.raises(ValidationError):
        P01Context.model_validate(context_data)


@pytest.mark.parametrize("field", ["time_policy", "statistics_policy", "question", "requestId"])
def test_null_is_not_interchangeable_with_missing(context_data, field):
    del context_data[field]
    with pytest.raises(ValidationError):
        P01Context.model_validate(context_data)


def test_response_cannot_add_secrets_or_change_envelope_request_id(success_response):
    success_response["data"]["grant"] = "private-grant"
    with pytest.raises(ValidationError) as error:
        P01Response.model_validate(success_response)
    assert "private-grant" not in str(error.value)
    del success_response["data"]["grant"]
    success_response["requestId"] = "11111111-1111-1111-1111-111111111111"
    with pytest.raises(ValidationError):
        P01Response.model_validate(success_response)


@pytest.mark.parametrize("body", [
    {"purpose": "INDEX", "execution_id": "801", "conversation_id": "701"},
    {"purpose": "CHAT", "execution_id": 801, "conversation_id": "701"},
    {"purpose": "CHAT", "execution_id": "801", "conversation_id": "701", "merchant_id": "1"},
    {"purpose": "CHAT", "execution_id": "801", "conversation_id": "701", "user_id": "101"},
])
def test_request_cannot_supply_identity_or_other_purpose(body):
    with pytest.raises(ValidationError):
        P01Request.model_validate(body)
