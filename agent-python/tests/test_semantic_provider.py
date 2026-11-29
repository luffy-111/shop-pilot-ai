import asyncio
import json

import httpx2
import pytest

from app.clients.qwen_provider import CleanupStatus, ProviderError, ProviderErrorCode, QwenProvider, Usage
from app.core.llm_settings import LLMSettings
from app.schemas import P01Context
from app.semantics.decision import ApprovedSales, ExecutionBinding
from app.semantics.intent_json import IntentDecodeError
from app.semantics.interpreter import SemanticInterpreter
from app.semantics.model_session import ModelCallBudgetExhausted, ProviderSemanticSession
from app.semantics.output_format import StructuredOutputMode
from app.semantics.reviewer import SemanticReviewer
from app.semantics.validator import SemanticValidator

KEY = "synthetic-offline-only"
QUESTION = "你好，早安"
JSON_TEXT = json.dumps({
    "schema_version": 1, "intent_type": "GREETING", "requested_metrics": [],
    "time_expression": None, "constraints": [], "clarification": None,
    "intent_evidence": [{"quote": QUESTION, "occurrence": None}],
}, ensure_ascii=False)
MESSAGES = [{"role": "user", "content": QUESTION}]


def event(text, reason=None, **extra):
    delta = {"content": text} if isinstance(text, str) else text
    return _frame({"model": "qwen-offline", "choices": [{"index": 0, "delta": delta, "finish_reason": reason}], **extra})


def _frame(body):
    return b"data: " + json.dumps(body, ensure_ascii=False).encode() + b"\n\n"


def completed(text, *, reason="stop", done=True, usage=None):
    frames = [event(text, reason)]
    if usage is not None:
        frames.append(_frame({"choices": [], "usage": usage}))
    if done:
        frames.append(b"data: [DONE]\n\n")
    return b"".join(frames)


def response(content=None, *, stream=None):
    return httpx2.Response(200, headers={"Content-Type": "text/event-stream"}, content=content, stream=stream)


class Budget:
    def __init__(self, remaining=1, calls=0):
        self.remaining = remaining
        self.calls = calls
        self.stages = []

    async def remaining_seconds(self):
        return self.remaining

    async def claim_model_call(self, stage):
        if self.calls == 6:
            raise ModelCallBudgetExhausted
        self.calls += 1
        self.stages.append(stage)
        return self.calls


def run_with_provider(handler, exercise, *, budget=None):
    budget = budget or Budget()
    reports = []

    async def run():
        async with QwenProvider(LLMSettings(KEY), transport=httpx2.MockTransport(handler)) as provider:
            session = ProviderSemanticSession(provider, budget, reports.append)
            result = await exercise(provider, session)
        assert provider.cleanup_status is CleanupStatus.CLOSED
        return result

    return asyncio.run(run()), reports, budget


class Fragments(httpx2.AsyncByteStream):
    def __init__(self, parts):
        self.parts = parts
        self.closed = False

    async def __aiter__(self):
        for part in self.parts:
            yield part

    async def aclose(self):
        self.closed = True


@pytest.mark.parametrize("mode", list(StructuredOutputMode))
def test_actual_sdk_structured_body_split_json_unicode_done_and_usage(mode):
    first, second = JSON_TEXT.split("早", maxsplit=1)
    wire = event(first) + event("早" + second, "stop") + _frame(
        {"choices": [], "usage": {"prompt_tokens": 31, "completion_tokens": 12}}
    ) + b"data: [DONE]\n\n"
    cut = wire.index("早".encode()) + 1
    stream = Fragments([wire[:cut], wire[cut:cut + 1], wire[cut + 1:]])
    requests = []

    def handler(request):
        requests.append(request)
        data = json.loads(request.content)
        assert "tools" not in data and "tool_choice" not in data
        assert data["stream"] is True and data["stream_options"] == {"include_usage": True}
        fmt = data["response_format"]
        assert fmt["type"] == mode
        if mode is StructuredOutputMode.JSON_OBJECT:
            assert fmt == {"type": "json_object"}
            assert "JSON" in data["messages"][0]["content"]
        else:
            config = fmt["json_schema"]
            assert config["name"] == "structured_intent_v1" and config["strict"] is True
            schema = config["schema"]
            assert schema["additionalProperties"] is False
            assert set(schema["required"]) == set(schema["properties"]) == set(json.loads(JSON_TEXT))
            assert schema["properties"]["schema_version"]["enum"] == [1]
            assert schema["properties"]["time_expression"]["anyOf"]
            for removed in ("$ref", "$defs", "discriminator", '"oneOf"'):
                assert removed not in json.dumps(schema)
        assert data["messages"][1] == {"role": "user", "content": QUESTION}
        return response(stream=stream)

    async def exercise(_provider, session):
        return await SemanticInterpreter(mode).interpret(QUESTION, session)

    result, reports, budget = run_with_provider(handler, exercise)
    assert result.intent_type == "GREETING" and stream.closed and len(requests) == 1
    assert budget.stages == ["INTERPRET"]
    assert reports[0].observation.model == "qwen-offline"
    assert reports[0].observation.finish_reason == "stop"
    assert reports[0].observation.usage == Usage(31, 12)
    assert reports[0].elapsed_seconds >= 0


def test_ordinary_call_omits_structured_fields():
    def handler(request):
        body = json.loads(request.content)
        assert "response_format" not in body
        return response(completed("普通模型正文"))

    async def exercise(provider, _session):
        return await provider.complete(MESSAGES, remaining_seconds=1)

    result, reports, budget = run_with_provider(handler, exercise)
    assert result.text == "普通模型正文" and reports == [] and budget.calls == 0


@pytest.mark.parametrize(("payload", "error", "reason"), [
    (completed(JSON_TEXT, done=False), ProviderErrorCode.PROTOCOL, "stop"),
    (completed(JSON_TEXT, reason="tool_calls"), ProviderErrorCode.PROTOCOL, "tool_calls"),
    (completed(JSON_TEXT, reason="length"), ProviderErrorCode.INCOMPLETE, "length"),
    (completed(JSON_TEXT, reason="content_filter"), ProviderErrorCode.INCOMPLETE, "content_filter"),
    (completed(""), ProviderErrorCode.PROTOCOL, "stop"),
    (event({"tool_calls": [{"index": 0}]}, "tool_calls") + b"data: [DONE]\n\n", ProviderErrorCode.PROTOCOL, "tool_calls"),
    (event("你" * 2000) + completed("你" * 1000), ProviderErrorCode.PROTOCOL, "stop"),
])
def test_bad_sse_keeps_real_finish_reason_closes_and_never_retries(payload, error, reason):
    stream = Fragments([payload])
    requests = []

    def handler(request):
        requests.append(request)
        return response(stream=stream)

    async def exercise(_provider, session):
        with pytest.raises(ProviderError) as raised:
            await SemanticInterpreter().interpret(QUESTION, session)
        assert raised.value.code is error

    _, reports, budget = run_with_provider(handler, exercise)
    assert stream.closed and budget.calls == len(requests) == 1
    assert reports[0].outcome == "FAILED"
    assert reports[0].observation.finish_reason == reason
    assert reports[0].error is error


@pytest.mark.parametrize("bad", ["not-json", JSON_TEXT + "done", " " * 5])
def test_model_stop_does_not_authorize_invalid_json(bad):
    async def exercise(_provider, session):
        with pytest.raises((IntentDecodeError, ProviderError)):
            await SemanticInterpreter().interpret(QUESTION, session)

    _, reports, budget = run_with_provider(lambda request: response(completed(bad)), exercise)
    assert reports[0].observation.finish_reason == "stop"
    assert reports[0].observation.usage == Usage()
    assert budget.calls == 1
    if bad.strip():
        assert reports[0].outcome == "SUCCEEDED"


def test_provider_error_does_not_fallback_and_diagnostics_are_redacted(caplog):
    requests = []

    def handler(request):
        requests.append(json.loads(request.content)["response_format"])
        return httpx2.Response(400, json={"error": {"code": "invalid_parameter", "message": KEY}})

    async def exercise(_provider, session):
        with pytest.raises(ProviderError) as raised:
            await SemanticInterpreter().interpret(QUESTION, session)
        assert raised.value.code is ProviderErrorCode.INVALID_PARAMETERS
        assert KEY not in str(raised.value)

    _, reports, budget = run_with_provider(handler, exercise)
    assert budget.calls == len(requests) == 1 and requests[0]["type"] == "json_schema"
    assert reports[0].error is ProviderErrorCode.INVALID_PARAMETERS
    assert KEY not in caplog.text


def test_shared_budget_sequences_both_stages_and_denies_exhausted_call():
    calls = []

    def handler(request):
        calls.append(request)
        return response(completed(JSON_TEXT))

    async def exercise(_provider, session):
        await SemanticInterpreter().interpret(QUESTION, session)
        await SemanticReviewer().review(QUESTION, session)
        with pytest.raises(ModelCallBudgetExhausted):
            await SemanticReviewer().review(QUESTION, session)

    _, reports, budget = run_with_provider(handler, exercise, budget=Budget(calls=4))
    assert budget.calls == 6 and len(calls) == 2
    assert [(report.stage, report.call_seq) for report in reports] == [("INTERPRET", 5), ("REVIEW", 6)]
    assert all(report.observation.finish_reason == "stop" for report in reports)


def test_complete_semantic_pipeline_runs_two_offline_http_requests_and_returns_bound_decision():
    question = "昨儿个卖了多少？"
    binding = ExecutionBinding("1", "2", "613fa74d-2256-4c55-bc08-c9a00d6c8e54", "3", "4")
    context = P01Context(
        purpose="CHAT", merchant_id="4", user_id="3", execution_id="1", conversation_id="2",
        requestId=binding.request_id, question=question,
        allowed_actions=["context.read", "sales.read", "products.top.read", "refunds.read"],
        deadline_at="2026-11-04T08:18:20.123Z", grant_expires_at="2026-11-04T08:19:20.123Z",
        server_time="2026-11-04T08:15:20.123Z", time_policy=None, statistics_policy=None,
    )
    output = json.dumps({
        "schema_version": 1, "intent_type": "SALES_ANALYSIS", "constraints": [], "clarification": None,
        "requested_metrics": [{"metric": "GROSS_SALES_AMOUNT", "evidence": {"quote": "卖了多少", "occurrence": None}}],
        "time_expression": {"kind": "YESTERDAY", "evidence": {"quote": "昨儿个", "occurrence": None}},
        "intent_evidence": [{"quote": question, "occurrence": None}],
    }, ensure_ascii=False)
    messages = []

    def handler(request):
        data = json.loads(request.content)
        assert "tools" not in data and data["response_format"] == {"type": "json_object"}
        assert binding.request_id not in request.content.decode()
        messages.append(data["messages"])
        return response(completed(output, usage={"prompt_tokens": 8, "completion_tokens": 4}))

    async def exercise(_provider, session):
        return await SemanticValidator(StructuredOutputMode.JSON_OBJECT).evaluate(context, binding, session)

    result, reports, budget = run_with_provider(handler, exercise)
    assert isinstance(result, ApprovedSales) and result.binding is binding
    assert result.interval.start_time == "2026-11-02T16:00:00.000Z"
    assert result.interval.end_time == "2026-11-03T16:00:00.000Z"
    assert len(messages) == budget.calls == 2
    assert messages[0][1:] == messages[1][1:] == [{"role": "user", "content": question}]
    assert messages[0][0] != messages[1][0]
    assert [report.stage for report in reports] == ["INTERPRET", "REVIEW"]
    assert all(report.observation.usage == Usage(8, 4) for report in reports)


def test_structured_provider_rejects_unknown_mode_tools_and_partial_callback_before_network():
    async def exercise(provider, _session):
        for extras in (
            {"structured_output": {"type": "json_object"}},
            {"structured_output": "json_object"},
            {"structured_output": StructuredOutputMode.JSON_SCHEMA, "tools": [{"type": "function"}]},
            {"structured_output": StructuredOutputMode.JSON_SCHEMA, "on_text": lambda text: None},
        ):
            with pytest.raises(ValueError):
                await provider.complete(MESSAGES, remaining_seconds=1, **extras)

    run_with_provider(lambda request: pytest.fail("unexpected network call"), exercise)


@pytest.mark.parametrize("cancel", [False, True])
def test_semantic_stream_is_physically_closed_on_timeout_or_cancel(cancel):
    async def run():
        read_started = asyncio.Event()
        close_ack = asyncio.Event()
        outbound = []

        class WaitingStream(httpx2.AsyncByteStream):
            async def __aiter__(self):
                yield event("{")
                read_started.set()
                await asyncio.Event().wait()

            async def aclose(self):
                close_ack.set()

        def handler(request):
            outbound.append(request)
            return response(stream=WaitingStream())

        budget = Budget(remaining=1 if cancel else 0.05)
        reports = []
        async with QwenProvider(LLMSettings(KEY), transport=httpx2.MockTransport(handler)) as provider:
            session = ProviderSemanticSession(provider, budget, reports.append)
            task = asyncio.create_task(SemanticInterpreter().interpret(QUESTION, session))
            await asyncio.wait_for(read_started.wait(), timeout=1)
            if cancel:
                task.cancel()
                with pytest.raises(asyncio.CancelledError):
                    await task
                assert task.cancelled() and reports[0].outcome == "INTERRUPTED"
            else:
                with pytest.raises(ProviderError) as raised:
                    await task
                assert raised.value.code is ProviderErrorCode.TIMEOUT
            assert close_ack.is_set() and len(outbound) == 1 and budget.stages == ["INTERPRET"]
        assert provider.cleanup_status is CleanupStatus.CLOSED

    asyncio.run(asyncio.wait_for(run(), 3))
