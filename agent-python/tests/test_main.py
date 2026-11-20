import httpx
import pytest
from fastapi.testclient import TestClient

from app.main import app
from app.core.settings import ConfigurationError

def test_health_check(configured_environment):
    with TestClient(app) as client:
        response = client.get("/health")
        assert response.status_code == 200
        assert response.json() == {"status": "UP"}


@pytest.mark.parametrize("scenario", ["missing-incoming", "missing-outgoing", "empty", "blank", "equal"])
def test_invalid_keys_fail_real_lifespan_startup(configured_environment, monkeypatch, scenario):
    if scenario == "missing-incoming":
        monkeypatch.delenv("JAVA_TO_PYTHON_SERVICE_KEY")
    elif scenario == "missing-outgoing":
        monkeypatch.delenv("PYTHON_TO_JAVA_SERVICE_KEY")
    elif scenario == "equal":
        monkeypatch.setenv("PYTHON_TO_JAVA_SERVICE_KEY", "unit-java-to-python")
    else:
        monkeypatch.setenv("PYTHON_TO_JAVA_SERVICE_KEY", "" if scenario == "empty" else " ")
    with pytest.raises(ConfigurationError):
        with TestClient(app):
            pytest.fail("Startup must fail before requests are accepted")


def test_shared_client_is_initialized_and_closed(configured_environment, monkeypatch):
    calls = []

    def transport(**kwargs):
        calls.append(kwargs)
        return httpx.MockTransport(lambda request: pytest.fail("Health must not call Java"))

    monkeypatch.setattr("app.main.httpx.AsyncHTTPTransport", transport)
    with TestClient(app) as client:
        shared = app.state.p01_client._client
        assert not shared.is_closed
        assert app.state.j01_preflight._authentication is app.state.internal_auth
        assert app.state.j01_preflight._orchestrator is app.state.execution_orchestrator
        app.state.internal_auth.verify_java_to_python("unit-java-to-python")
        assert client.get("/health").status_code == 200
        assert not shared.follow_redirects
    assert shared.is_closed
    assert not hasattr(app.state, "p01_client")
    assert not hasattr(app.state, "internal_auth")
    assert not hasattr(app.state, "j01_preflight")
    assert calls == [{"retries": 0, "trust_env": False}]


def test_only_frozen_j01_internal_route_exists(configured_environment):
    assert {route.path for route in app.routes if route.path.startswith("/internal/")} == {"/internal/v1/agent/stream"}
