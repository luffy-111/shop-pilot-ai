import asyncio
import json

import httpx
import pytest
from fastapi.testclient import TestClient

from app.main import app
from test_execution_orchestrator import run_async
from test_j01 import body
from test_j01_http import HEADERS, INCOMING_KEY, OUTGOING_KEY, assert_error


@pytest.mark.parametrize("method,update,content,status,code", [
    ("POST", {"x-service-key": "wrong"}, b"private malformed body", 401, "SERVICE_AUTH_FAILED"),
    ("POST", {"x-service-key": None}, b"private malformed body", 401, "SERVICE_AUTH_FAILED"),
    ("POST", {"x-service-key": OUTGOING_KEY}, b"private malformed body", 401, "SERVICE_AUTH_FAILED"),
    ("POST", {"content-type": "text/plain"}, b"private", 415, "REQUEST_MEDIA_TYPE_UNSUPPORTED"),
    ("POST", {"accept": "application/json"}, b"private", 406, "NOT_ACCEPTABLE"),
    ("POST", {}, b"private malformed body", 400, "PARAM_INVALID"),
    ("POST", {}, b'{"unknown":"private"}', 400, "PARAM_INVALID"),
    ("GET", {}, b"", 405, "METHOD_NOT_ALLOWED"),
    ("PUT", {}, b"", 405, "METHOD_NOT_ALLOWED"),
])
def test_frozen_route_validates_before_p01(configured_environment, monkeypatch, method, update, content, status, code):
    monkeypatch.setenv("JAVA_TO_PYTHON_SERVICE_KEY", INCOMING_KEY)
    monkeypatch.setenv("PYTHON_TO_JAVA_SERVICE_KEY", OUTGOING_KEY)
    monkeypatch.setattr("app.main.httpx.AsyncHTTPTransport", lambda **kwargs: httpx.MockTransport(
        lambda _: pytest.fail("Rejected requests must not reach P01"),
    ))
    headers = {key: value for key, value in (HEADERS | update).items() if value is not None}
    with TestClient(app) as client:
        response = client.request(method, "/internal/v1/agent/stream", headers=headers, content=content)
        assert_error(response, status, code)
        assert client.get("/health").json() == {"status": "UP"}


@pytest.mark.parametrize("name", list(HEADERS))
def test_real_route_rejects_duplicate_headers(configured_environment, monkeypatch, name):
    monkeypatch.setenv("JAVA_TO_PYTHON_SERVICE_KEY", INCOMING_KEY)
    monkeypatch.setenv("PYTHON_TO_JAVA_SERVICE_KEY", OUTGOING_KEY)
    monkeypatch.setattr("app.main.httpx.AsyncHTTPTransport", lambda **kwargs: httpx.MockTransport(
        lambda _: pytest.fail("Duplicate headers must not reach P01"),
    ))
    with TestClient(app) as client:
        response = client.post("/internal/v1/agent/stream", headers=list(HEADERS.items()) + [(name, HEADERS[name])], content=b"bad")
        assert_error(response, 400, "PARAM_INVALID")


@run_async
async def test_five_actual_routes_hold_slots_and_sixth_or_duplicate_do_not_call_p01(
    context_data, success_response, configured_environment, monkeypatch,
):
    started, calls = asyncio.Queue(), []

    def java(request):
        incoming = json.loads(request.content)
        calls.append(incoming)
        return httpx.Response(200, headers={"x-request-id": HEADERS["x-request-id"]}, json=success_response | {
            "data": context_data | {"execution_id": incoming["execution_id"], "conversation_id": incoming["conversation_id"]},
        })

    class WaitingWorker:
        async def run(self, context):
            started.put_nowait(context.execution_id)
            await asyncio.Event().wait()

    monkeypatch.setenv("JAVA_TO_PYTHON_SERVICE_KEY", INCOMING_KEY)
    monkeypatch.setenv("PYTHON_TO_JAVA_SERVICE_KEY", OUTGOING_KEY)
    monkeypatch.setattr("app.main.httpx.AsyncHTTPTransport", lambda **kwargs: httpx.MockTransport(java))
    async with app.router.lifespan_context(app):
        app.state.execution_orchestrator._worker = WaitingWorker()
        async with httpx.AsyncClient(base_url="http://python.test", transport=httpx.ASGITransport(app=app)) as client:
            tasks = [asyncio.create_task(client.post("/internal/v1/agent/stream", headers=HEADERS, json=body(context_data) | {
                "execution_id": str(execution_id), "conversation_id": str(execution_id + 1000),
            })) for execution_id in range(801, 806)]
            try:
                for _ in range(5):
                    await started.get()
                assert await app.state.execution_registry.counts() == (5, 5)
                duplicate = await client.post("/internal/v1/agent/stream", headers=HEADERS, json=body(context_data))
                assert_error(duplicate, 409, "EXECUTION_ALREADY_RUNNING")
                sixth = await client.post("/internal/v1/agent/stream", headers=HEADERS, json=body(context_data) | {"execution_id": "806"})
                assert_error(sixth, 429, "RATE_LIMITED")
                assert len(calls) == 5
            finally:
                for task in tasks:
                    task.cancel()
                await asyncio.gather(*tasks, return_exceptions=True)
                await app.state.sse_transport.reap()
            assert await app.state.execution_registry.counts() == (0, 5)
            assert (await app.state.event_buffers.snapshot()).buffers == 0


@run_async
async def test_full_registry_uses_http_429_without_new_resources(context_data, configured_environment, monkeypatch):
    monkeypatch.setenv("JAVA_TO_PYTHON_SERVICE_KEY", INCOMING_KEY)
    monkeypatch.setenv("PYTHON_TO_JAVA_SERVICE_KEY", OUTGOING_KEY)
    monkeypatch.setattr("app.main.httpx.AsyncHTTPTransport", lambda **kwargs: httpx.MockTransport(
        lambda _: pytest.fail("Full registry must reject before P01"),
    ))
    async with app.router.lifespan_context(app):
        registry = app.state.execution_registry
        for execution_id in range(1, 513):
            reservation = await registry.reserve(str(execution_id))
            lease = await registry.begin_p01(reservation)
            await registry.p01_uncertain(reservation)
            await registry.confirm_closed(lease)
            await registry.return_slot(reservation)
        async with httpx.AsyncClient(base_url="http://python.test", transport=httpx.ASGITransport(app=app)) as client:
            result = await client.post("/internal/v1/agent/stream", headers=HEADERS, json=body(context_data))
            assert_error(result, 429, "RATE_LIMITED")
        assert await registry.counts() == (0, 512)
        assert not app.state.sse_transport._sessions
