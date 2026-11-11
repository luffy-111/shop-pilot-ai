import pytest


@pytest.fixture
def configured_environment(monkeypatch):
    monkeypatch.setenv("PYTHON_TO_JAVA_SERVICE_KEY", "unit-python-to-java")
    monkeypatch.setenv("JAVA_TO_PYTHON_SERVICE_KEY", "unit-java-to-python")
    monkeypatch.setenv("JAVA_INTERNAL_BASE_URL", "http://java.test")


@pytest.fixture
def context_data():
    return {
        "purpose": "CHAT", "merchant_id": "1", "user_id": "101", "execution_id": "801", "conversation_id": "701",
        "requestId": "abcdefab-abcd-abcd-abcd-abcdefabcdef", "question": "Java 已持久化的当前执行问题😀",
        "allowed_actions": ["context.read", "sales.read", "products.top.read", "refunds.read"],
        "deadline_at": "2026-11-11T02:03:00.123Z", "grant_expires_at": "2026-11-11T02:03:30.123Z",
        "server_time": "2026-11-11T02:00:00.123Z", "time_policy": None, "statistics_policy": None,
    }


@pytest.fixture
def success_response(context_data):
    return {"code": "OK", "message": "成功", "data": context_data,
            "timestamp": "2026-11-11T02:00:00.123Z", "requestId": context_data["requestId"]}
