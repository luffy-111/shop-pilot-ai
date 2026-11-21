import asyncio
import json
import os
import subprocess
import sys
from pathlib import Path

import httpx
import httpx2
import pytest
from phase08_agent_runner import (
    INTERVAL,
    QUESTION,
    CountedModelTransport,
    Refused,
    RequestBudget,
    RunInput,
    _fixture_model,
    _model_settings,
    run,
)
from test_agent_worker import CONTEXT, GRANT, SERVICE_KEY, TRACE, java_reply, sales_data

from app.core.llm_settings import LLMSettings
from app.core.settings import Settings


ORIGIN = "http://127.0.0.1:12345"
SETTINGS = Settings(SERVICE_KEY, "phase08-synthetic-reverse", ORIGIN)
MODEL = LLMSettings("phase08-synthetic-model-key")
COMMAND = RunInput(grant=GRANT, execution_id=CONTEXT.execution_id, conversation_id=CONTEXT.conversation_id,
                   request_id=TRACE)
MODEL_ENDPOINT = MODEL.base_url + "/chat/completions"
P01 = "/internal/v1/agent/context"
P02 = "/internal/v1/tools/sales-summary"


def context_reply(**changes):
    context = CONTEXT.model_dump() | {"question": QUESTION} | changes
    return java_reply(data=context)


def run_fixture(java, model=None):
    transport = httpx2.MockTransport(model) if model is not None else None
    return asyncio.run(asyncio.wait_for(
        run(COMMAND, SETTINGS, MODEL, java_transport=httpx.MockTransport(java), model_transport=transport), 5,
    ))


def test_complete_fixture_uses_current_execution_and_reports_only_verified_facts():
    calls = []

    def java(request):
        calls.append(request.url.path)
        assert request.headers["x-service-key"] == SERVICE_KEY
        assert request.headers["x-execution-grant"] == GRANT and request.headers["x-request-id"] == TRACE
        assert "authorization" not in request.headers and "cookie" not in request.headers
        if request.url.path == P01:
            assert json.loads(request.content) == {
                "purpose": "CHAT", "execution_id": COMMAND.execution_id, "conversation_id": COMMAND.conversation_id,
            }
            return context_reply()
        assert request.url.path == P02
        assert json.loads(request.content) == {"tool_call_id": "phase08-sales", **INTERVAL}
        return java_reply(data=sales_data("12.50", "1"))

    def model(request):
        assert request.headers["authorization"] == f"Bearer {MODEL.api_key}"
        for value in (GRANT, TRACE, SERVICE_KEY, COMMAND.execution_id, COMMAND.conversation_id):
            assert value.encode() not in request.content
        return _fixture_model(request)

    report = run_fixture(java, model)
    assert calls == [P01, P02]
    assert report["counts"] == {"p01": 1, "qwen": 2, "p02": 1}
    assert report["p01_verified"] is True and report["model_cleanup"] == "closed"
    assert report["java_client_closed"] and report["registry"]["active_slots"] == 0
    assert report["registry"]["unconfirmed_resources"] == 0
    assert report["usage"] == [{"prompt_tokens": None, "completion_tokens": None}] * 2
    assert report["tool"] == "get_sales_summary" and report["sales"] == sales_data("12.50", "1")
    assert "12.50 CNY" in report["answer"] and "支付订单 1 笔" in report["answer"]
    assert not any(private in json.dumps(report) for private in (GRANT, SERVICE_KEY, MODEL.api_key))


@pytest.mark.parametrize("reply,error", [
    (lambda: context_reply(execution_id="6"), "P01_UNCERTAIN"),
    (lambda: context_reply(conversation_id="7"), "P01_UNCERTAIN"),
    (lambda: context_reply(requestId="652b608a-a241-4183-b1aa-41d9e5178501"), "P01_UNCERTAIN"),
    (lambda: context_reply(question="另一条问题"), "UNEXPECTED_FIXTURE_QUESTION"),
    (lambda: java_reply(status=403, code="EXECUTION_GRANT_INVALID"), "P01_REJECTED"),
])
def test_p01_failure_stops_before_model_and_tools(reply, error):
    def java(request):
        assert request.url.path == P01
        return reply()

    def model(_request):
        pytest.fail("Unexpected model request")

    report = run_fixture(java, model)
    assert report["error"] == error and not report["p01_verified"]
    assert report["counts"] == {"p01": 1, "qwen": 0, "p02": 0}
    assert report["java_client_closed"] and report["registry"]["unconfirmed_resources"] == 0
    assert "answer" not in report


def test_p01_deadline_is_bounded_and_never_retries(monkeypatch):
    monkeypatch.setattr("phase08_agent_runner._P01_SECONDS", 0.05)
    closed = False

    async def java(request):
        nonlocal closed
        assert request.url.path == P01
        try:
            await asyncio.Event().wait()
        finally:
            closed = True

    report = run_fixture(java)
    assert closed and report["counts"] == {"p01": 1, "qwen": 0, "p02": 0}
    assert report["error"] == "P01_TIMEOUT" and report["java_client_closed"]
    assert report["registry"]["pending_tasks"] == 0


def test_failed_model_does_not_retry_or_call_p02():
    def java(request):
        assert request.url.path == P01
        return context_reply()

    def model(_request):
        return httpx2.Response(429, json={"error": {"message": f"private fixture {GRANT}", "code": "rate_limit"}})

    report = run_fixture(java, model)
    assert report["counts"] == {"p01": 1, "qwen": 1, "p02": 0}
    assert report["error"] == "MODEL_RATE_LIMIT"
    assert report["model_cleanup"] == "closed" and report["java_client_closed"]
    assert "answer" not in report and GRANT not in json.dumps(report)


def test_worker_second_p02_is_refused_before_transport():
    calls = []
    models = 0

    def java(request):
        calls.append(request.url.path)
        return context_reply() if request.url.path == P01 else java_reply(data=sales_data("12.50", "1"))

    def model(request):
        nonlocal models
        models += 1
        first_turn = json.loads(request.content)["messages"][:2]
        synthetic = httpx2.Request("POST", MODEL_ENDPOINT, json={"messages": first_turn})
        response = _fixture_model(synthetic)
        return httpx2.Response(200, headers=response.headers,
                               content=response.content.replace(b"phase08-sales", f"sales-{models}".encode()))

    report = run_fixture(java, model)
    assert calls == [P01, P02] and models == 2
    assert report["counts"] == {"p01": 1, "qwen": 2, "p02": 1}
    assert report["error"] == "REQUEST_GUARD" and "answer" not in report
    assert report["java_client_closed"] and report["registry"]["unconfirmed_resources"] == 1


def test_third_model_and_second_p01_are_refused_before_network():
    async def exercise():
        budget = RequestBudget(ORIGIN)
        java, qwen = [], []

        def java_sender(request):
            java.append(request)
            return httpx.Response(200)

        def model_sender(request):
            qwen.append(request)
            return httpx2.Response(200)

        async with httpx.AsyncClient(base_url=ORIGIN, transport=httpx.MockTransport(java_sender),
                                     event_hooks={"request": [budget.java]}) as client:
            await client.post(P01)
            async with httpx2.AsyncClient(transport=CountedModelTransport(
                httpx2.MockTransport(model_sender), budget, MODEL_ENDPOINT, (GRANT,),
            )) as model:
                for _ in range(2):
                    await model.post(MODEL_ENDPOINT, json={"messages": []})
                with pytest.raises(Refused, match="REQUEST_GUARD"):
                    await model.post(MODEL_ENDPOINT, json={"messages": []})
            assert len(qwen) == 2
        duplicate = RequestBudget(ORIGIN)
        async with httpx.AsyncClient(base_url=ORIGIN, transport=httpx.MockTransport(java_sender),
                                     event_hooks={"request": [duplicate.java]}) as client:
            await client.post(P01)
            with pytest.raises(Refused, match="REQUEST_GUARD"):
                await client.post(P01)
            assert len(java) == 2 and duplicate.counts["p01"] == 1

    asyncio.run(asyncio.wait_for(exercise(), 5))


@pytest.mark.parametrize("leak", ["body", "header", "redirect"])
def test_model_transport_refuses_private_data_or_unexpected_target(leak):
    async def exercise():
        budget = RequestBudget(ORIGIN)
        await budget.java(httpx.Request("POST", ORIGIN + P01))
        transport = CountedModelTransport(httpx2.MockTransport(lambda _: pytest.fail("Unsafe model dispatch")),
                                          budget, MODEL_ENDPOINT, (GRANT, SERVICE_KEY))
        async with httpx2.AsyncClient(transport=transport) as client:
            with pytest.raises(Refused, match="REQUEST_GUARD"):
                await client.post(
                    "https://unrelated.test/chat/completions" if leak == "redirect" else MODEL_ENDPOINT,
                    json={"text": GRANT if leak == "body" else ""},
                    headers={"test": SERVICE_KEY} if leak == "header" else {},
                )
        assert budget.counts["qwen"] == 0

    asyncio.run(asyncio.wait_for(exercise(), 5))


def test_external_cancellation_stops_p02_wait_and_closes_transports():
    async def exercise():
        entered, exited, java_closed, model_closed = (asyncio.Event() for _ in range(4))
        paths = []

        async def java(request):
            paths.append(request.url.path)
            if request.url.path == P01:
                return context_reply()
            entered.set()
            try:
                await asyncio.Event().wait()
            finally:
                exited.set()

        class JavaTransport(httpx.MockTransport):
            async def aclose(self):
                java_closed.set()

        class ModelTransport(httpx2.MockTransport):
            async def aclose(self):
                model_closed.set()

        task = asyncio.create_task(run(COMMAND, SETTINGS, MODEL, java_transport=JavaTransport(java),
                                       model_transport=ModelTransport(_fixture_model)))
        await asyncio.wait_for(entered.wait(), 2)
        task.cancel()
        with pytest.raises(asyncio.CancelledError):
            await task
        assert task.cancelled() and exited.is_set() and java_closed.is_set() and model_closed.is_set()
        assert paths == [P01, P02]

    asyncio.run(asyncio.wait_for(exercise(), 5))


def test_manual_live_opt_in_and_local_java_gate(monkeypatch):
    monkeypatch.setenv("LLM_PROVIDER", "qwen")
    monkeypatch.setenv("LLM_API_KEY", MODEL.api_key)
    monkeypatch.delenv("SHOPPILOT_PHASE08_ALLOW_LIVE", raising=False)
    assert _model_settings([]).api_key != MODEL.api_key
    with pytest.raises(Refused, match="LIVE_OPT_IN_REQUIRED"):
        _model_settings(["--live"])
    monkeypatch.setenv("SHOPPILOT_PHASE08_ALLOW_LIVE", "1")
    monkeypatch.setenv("CI", "true")
    with pytest.raises(Refused, match="LIVE_OPT_IN_REQUIRED"):
        _model_settings(["--live"])
    with pytest.raises(Refused, match="JAVA_TARGET"):
        asyncio.run(run(COMMAND, Settings(SERVICE_KEY, "fixture-other", "http://java.test:80"), MODEL))


def test_cli_malformed_input_never_prints_secrets():
    env = os.environ | {
        "PYTHONPATH": str(Path(__file__).resolve().parents[1]), "JAVA_INTERNAL_BASE_URL": ORIGIN,
        "PYTHON_TO_JAVA_SERVICE_KEY": SERVICE_KEY, "JAVA_TO_PYTHON_SERVICE_KEY": "fixture-other",
    }
    child = subprocess.run(
        [sys.executable, "-B", str(Path(__file__).with_name("phase08_agent_runner.py"))],
        input=json.dumps({"grant": GRANT, "unknown": SERVICE_KEY}), capture_output=True, text=True, env=env, timeout=8,
    )
    assert child.returncode == 1 and not child.stderr
    assert json.loads(child.stdout) == {"error": "INVALID_CONFIGURATION_OR_INPUT"}
