import asyncio
import json
import logging
import math
import ssl
import sys

import httpcore2
import httpx2
import pytest
from fastapi.testclient import TestClient
from httpcore2._backends.anyio import AnyIOStream

from app.clients import qwen_provider, qwen_smoke
from app.clients.qwen_provider import CleanupStatus, ProviderError, ProviderErrorCode, QwenProvider, Usage
from app.core.llm_settings import LLMSettings
from app.core.settings import ConfigurationError
from app.main import app


KEY = "synthetic-credential-never-use-in-production"
PROMPT = "synthetic-private-prompt"
MODEL = "qwen3.7-plus-test-snapshot"
MESSAGES = [{"role": "user", "content": PROMPT}]
TOOLS = [{"type": "function", "function": {"name": "echo", "parameters": {"type": "object"}}}]
DONE = b"data: [DONE]\n\n"


def event(value):
    return b"data: " + json.dumps(value, ensure_ascii=False).encode() + b"\r\n\r\n"


def choice(delta=None, reason=None, **extra):
    return event({"object": "chat.completion.chunk", "model": MODEL,
                  "choices": [{"index": 0, "delta": delta or {}, "finish_reason": reason}], **extra})


def usage(**counts):
    return event({"model": MODEL, "choices": [], "usage": counts})


class Body(httpx2.AsyncByteStream):
    def __init__(self, chunks, *, wait=None):
        self.chunks = chunks
        self.wait = wait
        self.closed = False
        self.reads = 0

    async def __aiter__(self):
        for chunk in self.chunks:
            self.reads += 1
            yield chunk
        if self.wait is not None:
            await self.wait()

    async def aclose(self):
        self.closed = True


def reply(stream, status=200, media="text/event-stream"):
    return httpx2.Response(status, headers={"content-type": media}, stream=stream)


def complete(handler, *, settings=None, **kwargs):
    async def run():
        async with QwenProvider(settings or LLMSettings(KEY), transport=httpx2.MockTransport(handler)) as provider:
            return await provider.complete(MESSAGES, **({"remaining_seconds": 5} | kwargs))
    return asyncio.run(run())


def test_text_utf8_fragments_final_model_and_usage_are_safely_streamed(caplog, monkeypatch):
    content = b"".join([
        b": heartbeat\r\n\r\n", choice({"role": "assistant", "content": None}), choice({"content": ""}),
        choice({"reasoning_content": "synthetic-hidden-thinking"}), choice({"content": "上海"}),
        choice({"content": "🙂", "tool_calls": []}), choice(reason="stop", usage={"prompt_tokens": 1}),
        usage(prompt_tokens=3, completion_tokens=2, completion_tokens_details={"reasoning_tokens": 1}), DONE,
    ])
    stream = Body(bytes([byte]) for byte in content)
    seen = []
    caplog.set_level(logging.DEBUG)
    monkeypatch.setenv("OPENAI_ADMIN_KEY", "unrelated-admin-fixture")
    monkeypatch.setenv("OPENAI_ORG_ID", "unrelated-org-fixture")
    monkeypatch.setenv("OPENAI_PROJECT_ID", "unrelated-project-fixture")

    async def on_text(text):
        assert not stream.closed
        seen.append(text)

    def handler(request):
        assert str(request.url) == "https://maas.qianwenaiapi.com/compatible-mode/v1/chat/completions"
        assert request.headers["authorization"] == "Bearer " + KEY
        assert request.headers["accept-encoding"] == "identity"
        assert "openai-organization" not in request.headers and "openai-project" not in request.headers
        assert not any(value.startswith("unrelated-") for value in request.headers.values())
        assert json.loads(request.content) == {
            "model": "qwen3.7-plus", "messages": MESSAGES, "stream": True,
            "stream_options": {"include_usage": True}, "max_completion_tokens": 512,
        }
        return reply(stream)

    result = complete(handler, on_text=on_text)
    assert result.text == "上海🙂" and seen == ["上海", "🙂"]
    assert result.model == MODEL and result.finish_reason == "stop"
    assert result.usage == Usage(3, 2)
    assert 0 <= result.first_token_seconds <= result.elapsed_seconds
    assert stream.closed
    with pytest.raises(ValueError):
        result.tool_followup_message()
    for value in (PROMPT, KEY, "synthetic-hidden-thinking", "上海"):
        assert value not in caplog.text
        assert value not in repr(result)


@pytest.mark.parametrize("counts,expected", [
    (None, Usage()), ({}, Usage()), ({"prompt_tokens": 0}, Usage(0, None)),
    ({"prompt_tokens": 0, "completion_tokens": 0}, Usage(0, 0)),
])
def test_missing_and_zero_usage(counts, expected):
    chunks = [choice({"content": "OK"}, "stop")]
    if counts is not None:
        chunks.append(usage(**counts))
    result = complete(lambda _: reply(Body([*chunks, DONE])))
    assert result.usage == expected


def test_indexed_tool_fragments_and_ephemeral_reasoning_round_trip():
    stream = Body([
        choice({"reasoning_content": "synthetic reasoning"}),
        choice({"tool_calls": [
            {"index": 1, "id": "call-", "type": "function", "function": {"name": "ec", "arguments": '{"n":'}},
            {"index": 0, "id": "call-zero", "type": "function", "function": {"name": "echo", "arguments": '{"n":0'}},
        ]}),
        choice({"tool_calls": [
            {"index": 0, "function": {"arguments": "}"}},
            {"index": 1, "id": "one", "function": {"name": "ho", "arguments": "1}"}},
        ]}, "tool_calls"),
        usage(prompt_tokens=1, completion_tokens=0), DONE,
    ])
    requests = []

    def handler(request):
        body = json.loads(request.content)
        requests.append(body)
        assert body["enable_thinking"] is True
        return reply(stream if len(requests) == 1 else Body([choice({"content": "followup"}, "stop"), DONE]))

    async def run():
        async with QwenProvider(LLMSettings(KEY, enable_thinking=True), transport=httpx2.MockTransport(handler)) as p:
            messages = [{"role": "system", "content": "Use only synthetic data."}, *MESSAGES]
            result = await p.complete(messages, tools=TOOLS, remaining_seconds=5)
            assert result.text == "" and result.finish_reason == "tool_calls" and result.usage == Usage(1, 0)
            assert [(t.id, t.name, json.loads(t.arguments)) for t in result.tool_calls] == [
                ("call-zero", "echo", {"n": 0}), ("call-one", "echo", {"n": 1}),
            ]
            assert "synthetic reasoning" not in repr(result)
            messages += [result.tool_followup_message(), {"role": "tool", "tool_call_id": "call-zero", "content": "0"},
                         {"role": "tool", "tool_call_id": "call-one", "content": "1"}]
            assert (await p.complete(messages, remaining_seconds=5)).text == "followup"
    asyncio.run(run())
    assert [message["role"] for message in requests[1]["messages"]] == ["system", "user", "assistant", "tool", "tool"]
    assert requests[1]["messages"][2]["reasoning_content"] == "synthetic reasoning"
    assert requests[0]["tools"] == TOOLS
    assert stream.closed


@pytest.mark.parametrize("argument", ['{"x":', '[]', '{"x":NaN}', '{"x": 0, "x": 1}'])
def test_invalid_tool_arguments_are_not_delivered(argument):
    stream = Body([choice({"tool_calls": [
        {"index": 0, "id": "call-1", "function": {"name": "echo", "arguments": argument}},
    ]}, "tool_calls"), DONE])
    with pytest.raises(ProviderError) as failure:
        complete(lambda _: reply(stream), tools=TOOLS)
    assert failure.value.code is ProviderErrorCode.PROTOCOL
    assert stream.closed


@pytest.mark.parametrize("chunks,code,reason", [
    ([choice({"content": "OK"}), DONE], "protocol", None),
    ([choice({"content": "OK"}, "stop")], "protocol", None),
    ([choice({"content": "OK"}, "stop"), b"data: [DONE]"], "protocol", None),
    ([choice({"content": "OK"}, "unknown"), DONE], "protocol", None),
    ([choice({"content": "OK"}, "stop"), choice({"content": "late"}), DONE], "protocol", None),
    ([b"data: {illegal}\n\n", DONE], "protocol", None),
    ([event({"unknown": "shape"}), DONE], "protocol", None),
    ([event({"model": MODEL, "choices": [{"index": False, "delta": {"content": "OK"}}]}), DONE], "protocol", None),
    ([choice({"content": "OK"}, "stop"), usage(prompt_tokens=True), DONE], "protocol", None),
    ([choice({"content": "cut"}, "length"), usage(completion_tokens=3), DONE], "incomplete", "length"),
    ([choice(reason="content_filter"), DONE], "incomplete", "content_filter"),
    ([choice({"reasoning_content": "hidden-only"}, "stop"), DONE], "protocol", None),
    ([event({"error": {"code": "insufficient_quota", "message": "private"}}), DONE], "quota", None),
])
def test_invalid_and_non_successful_stream_endings(chunks, code, reason):
    stream = Body(chunks)
    with pytest.raises(ProviderError) as failure:
        complete(lambda _: reply(stream))
    assert failure.value.code == code
    assert failure.value.finish_reason == reason
    if reason == "length":
        assert failure.value.usage == Usage(None, 3)
    assert stream.closed


def test_failed_call_retains_sanitized_observed_model_reason_and_zero_usage():
    reports = []
    stream = Body([choice({"content": "private-answer"}, "stop"), usage(prompt_tokens=0)])
    with pytest.raises(ProviderError) as failed:
        complete(lambda _: reply(stream), on_observation=reports.append)
    assert failed.value.code == "protocol"
    report, = reports
    assert failed.value.observation == report
    assert (report.model, report.finish_reason, report.usage.prompt_tokens, report.usage.completion_tokens) == (
        MODEL, "stop", 0, None,
    )
    assert report.proposed_tool_count is None
    assert "private-answer" not in repr(report)
    assert stream.closed


@pytest.mark.parametrize(("reason", "completion_tokens", "reasoning_tokens"), [("stop", 144, 96), ("length", 512, 96)])
def test_bounded_thinking_uses_the_existing_output_cap_and_reports_usage(reason, completion_tokens, reasoning_tokens):
    reports = []
    seen = []
    content = '{"intent":"BUSINESS_ANALYTICS"}'
    stream = Body([choice({"reasoning_content": "private-reasoning"}), choice({"content": content}, reason),
                   usage(prompt_tokens=164, completion_tokens=completion_tokens,
                         completion_tokens_details={"reasoning_tokens": reasoning_tokens}), DONE])
    settings = LLMSettings.from_env({"LLM_PROVIDER": "qwen", "LLM_API_KEY": KEY, "LLM_THINKING_BUDGET": "96"})

    def handler(request):
        body = json.loads(request.content)
        seen.append(body)
        assert body["thinking_budget"] == 96 and body["max_completion_tokens"] == 512
        assert "enable_thinking" not in body
        return reply(stream)

    if reason == "stop":
        assert complete(handler, settings=settings, on_observation=reports.append).text == content
    else:
        with pytest.raises(ProviderError, match="incomplete") as failure:
            complete(handler, settings=settings, on_observation=reports.append)
        assert failure.value.finish_reason == "length"
    assert len(seen) == 1
    report, = reports
    assert (report.finish_reason, report.usage, report.reasoning_tokens) == (
        reason, Usage(164, completion_tokens), reasoning_tokens,
    )
    assert report.first_token_seconds is not None
    assert "private-reasoning" not in repr(report)


@pytest.mark.parametrize("status,service_code,expected", [
    (401, "invalid_api_key", "authentication"), (403, "access_denied", "model_unavailable"),
    (404, "model_not_found", "model_unavailable"), (403, "Arrearage", "quota"),
    (429, "insufficient_quota", "quota"), (429, "Throttling.RateQuota", "rate_limit"),
    (500, "", "upstream"), (503, "", "upstream"), (504, "", "timeout"),
    (400, "InvalidParameter.NotSupportEnableThinking", "invalid_parameters"),
])
def test_http_errors_redact_secrets_and_never_retry(status, service_code, expected, caplog):
    count = 0
    caplog.set_level(logging.DEBUG)
    stream = Body([json.dumps({"error": {"code": service_code, "message": KEY + PROMPT}}).encode()])

    def handler(request):
        nonlocal count
        count += 1
        assert json.loads(request.content)["enable_thinking"] is False
        return reply(stream, status=status, media="application/json")
    with pytest.raises(ProviderError) as failure:
        complete(handler, settings=LLMSettings(KEY, enable_thinking=False))
    assert failure.value.code == expected and failure.value.__context__ is None
    assert KEY not in caplog.text + str(failure.value)
    assert PROMPT not in caplog.text + str(failure.value)
    assert count == 1 and stream.closed


@pytest.mark.parametrize("kind", ["dns", "connection", "tls"])
def test_transport_failures_are_sanitized_and_sent_once(kind):
    count = 0

    def handler(_request):
        nonlocal count
        count += 1
        if kind == "tls":
            raise httpx2.ConnectError(KEY) from ssl.SSLError(PROMPT)
        raise httpx2.ConnectError(kind + KEY)

    with pytest.raises(ProviderError) as failure:
        complete(handler)
    assert failure.value.code is ProviderErrorCode.NETWORK
    assert failure.value.__context__ is None and count == 1


@pytest.mark.parametrize("phase", ["headers", "first-token", "between-deltas", "consumer"])
def test_single_deadline_covers_the_entire_call(phase, monkeypatch):
    monkeypatch.setattr(qwen_provider, "MAX_CALL_SECONDS", 0.08)

    async def stalled():
        await asyncio.Event().wait()

    body = Body([choice({"content": "some text"})] if phase in {"between-deltas", "consumer"} else [],
                wait=stalled)
    calls = []

    async def handler(request):
        calls.append(request.extensions["timeout"])
        if phase == "headers":
            await stalled()
        return reply(body)

    async def consumer(_text):
        if phase == "consumer":
            await stalled()

    with pytest.raises(ProviderError) as failure:
        complete(handler, on_text=consumer, remaining_seconds=10)
    assert failure.value.code is ProviderErrorCode.TIMEOUT
    assert len(calls) == 1 and calls[0]["read"] == pytest.approx(0.08)
    assert body.closed is (phase != "headers")


@pytest.mark.parametrize("phase", ["headers", "read", "consumer"])
def test_external_cancel_remains_cancelled_and_closes_an_acquired_stream(phase):
    async def run():
        entered = asyncio.Event()

        async def stall():
            entered.set()
            await asyncio.Event().wait()

        body = Body([choice({"content": "some text"})] if phase == "consumer" else [], wait=stall)

        async def handler(_request):
            if phase == "headers":
                await stall()
            return reply(body)

        async def on_text(_text):
            await stall()

        async with QwenProvider(LLMSettings(KEY), transport=httpx2.MockTransport(handler)) as provider:
            task = asyncio.create_task(provider.complete(MESSAGES, remaining_seconds=5, on_text=on_text))
            await asyncio.wait_for(entered.wait(), timeout=1)
            task.cancel()
            with pytest.raises(asyncio.CancelledError):
                await task
            assert body.closed is (phase != "headers")
    asyncio.run(run())


class CloseProbe:
    def __init__(self, *, block=False, fail=False, cancel=False):
        self.started = asyncio.Event()
        self.release = asyncio.Event()
        self.finished = asyncio.Event()
        self.calls = 0
        self.block = block
        self.fail = fail
        self.cancel = cancel

    async def close(self):
        self.calls += 1
        self.started.set()
        if self.block:
            await asyncio.wait_for(self.release.wait(), timeout=3)
        if self.cancel:
            raise asyncio.CancelledError(KEY + PROMPT)
        if self.fail:
            raise httpx2.CloseError(KEY + PROMPT)
        self.finished.set()


class CloseBody(Body):
    def __init__(self, chunks, close, *, wait=None):
        super().__init__(chunks, wait=wait)
        self.close = close

    async def aclose(self):
        await self.close.close()
        await super().aclose()


class CloseTransport(httpx2.MockTransport):
    def __init__(self, handler, close):
        super().__init__(handler)
        self.close = close

    async def aclose(self):
        await self.close.close()


@pytest.mark.parametrize("cause", ["timeout", "cancel", "second-cancel", "success"])
def test_response_close_budget_and_ownership(cause, monkeypatch, caplog):
    cleanup_budget = 0.10
    monkeypatch.setattr(qwen_provider, "CLEANUP_WAIT_SECONDS", cleanup_budget)

    async def run():
        reading = asyncio.Event()
        close, client = CloseProbe(block=True), CloseProbe()
        original_tasks = asyncio.all_tasks()

        async def wait_read():
            reading.set()
            await asyncio.Event().wait()

        body = CloseBody([choice({"content": "OK"}, "stop"), DONE], close) if cause == "success" else \
            CloseBody([], close, wait=wait_read)
        requests = []

        def handler(request):
            requests.append(request)
            return reply(body)

        provider = QwenProvider(LLMSettings(KEY), transport=CloseTransport(handler, client))

        async def request():
            async with provider:
                return await provider.complete(MESSAGES, remaining_seconds=0.10 if cause == "timeout" else 2)

        task = asyncio.create_task(request())
        try:
            if cause in {"cancel", "second-cancel"}:
                await asyncio.wait_for(reading.wait(), 1)
                task.cancel("external cancellation")
            await asyncio.wait_for(close.started.wait(), 1)
            loop = asyncio.get_running_loop()
            observed_cleanup = loop.time()
            if cause == "second-cancel":
                task.cancel("interrupt waiting for cleanup")
            done, _ = await asyncio.wait((task,), timeout=0.65)
            assert task in done
            elapsed = loop.time() - observed_cleanup
            assert elapsed < 0.65
            if cause != "second-cancel":
                assert elapsed >= cleanup_budget - 0.03
            if cause in {"cancel", "second-cancel"}:
                with pytest.raises(asyncio.CancelledError):
                    task.result()
                assert task.cancelled()
            else:
                with pytest.raises(ProviderError) as failure:
                    task.result()
                assert failure.value.code is (ProviderErrorCode.TIMEOUT if cause == "timeout"
                                              else ProviderErrorCode.CLEANUP_UNCONFIRMED)
            assert provider.cleanup_status is CleanupStatus.PENDING
            assert not body.closed and not client.started.is_set()
            assert {work.get_name() for work in asyncio.all_tasks() - original_tasks} >= {
                "qwen-model-call", "qwen-client-close",
            }
            assert provider._closing in qwen_provider._pending_client_closes
            with pytest.raises(ProviderError) as reuse:
                await provider.complete(MESSAGES, remaining_seconds=2)
            assert reuse.value.code is ProviderErrorCode.CLEANUP_UNCONFIRMED
            assert len(requests) == 1
        finally:
            close.release.set()
            await asyncio.wait((task,), timeout=1)
        assert await provider.wait_closed() is CleanupStatus.CLOSED
        assert body.closed and close.calls == client.calls == 1 and client.finished.is_set()
        assert asyncio.all_tasks() == original_tasks and not qwen_provider._pending_client_closes

    asyncio.run(run())
    assert "Qwen response cleanup still pending" in caplog.text
    assert KEY not in caplog.text and PROMPT not in caplog.text


@pytest.mark.parametrize("cause,expected", [
    ("timeout", ProviderErrorCode.TIMEOUT),
    ("cancel", None),
    ("network", ProviderErrorCode.NETWORK),
    ("protocol", ProviderErrorCode.PROTOCOL),
    ("http-error", ProviderErrorCode.AUTHENTICATION),
    ("success", ProviderErrorCode.CLEANUP_UNCONFIRMED),
])
@pytest.mark.parametrize("close_failure", ["error", "cancelled"])
def test_response_close_error_keeps_the_primary_outcome(cause, expected, close_failure, caplog):
    async def run():
        reading = asyncio.Event()

        async def wait_read():
            if cause == "network":
                raise httpx2.ReadError(PROMPT)
            reading.set()
            await asyncio.Event().wait()

        chunks = {
            "protocol": [b"data: {invalid}\n\n"],
            "success": [choice({"content": "OK"}, "stop"), DONE],
            "http-error": [b'{"error":{"code":"invalid_api_key"}}'],
        }.get(cause, [])
        close = CloseProbe(fail=close_failure == "error", cancel=close_failure == "cancelled")
        client = CloseProbe()
        body = CloseBody(chunks, close, wait=None if chunks else wait_read)

        def handler(_request):
            return reply(body, status=401, media="application/json") if cause == "http-error" else reply(body)

        provider = QwenProvider(LLMSettings(KEY), transport=CloseTransport(handler, client))

        async def request():
            async with provider:
                return await provider.complete(MESSAGES, remaining_seconds=0.1 if cause == "timeout" else 2)

        task = asyncio.create_task(request())
        if cause == "cancel":
            await asyncio.wait_for(reading.wait(), 1)
            task.cancel()
        if expected is None:
            with pytest.raises(asyncio.CancelledError):
                await asyncio.wait_for(task, 1)
            assert task.cancelled()
        else:
            with pytest.raises(ProviderError) as failure:
                await asyncio.wait_for(task, 1)
            assert failure.value.code is expected and failure.value.__context__ is None
            assert KEY not in str(failure.value)
        assert await provider.wait_closed() is CleanupStatus.UNCONFIRMED
        assert close.calls == client.calls == 1 and not body.closed
        assert not qwen_provider._pending_client_closes

    asyncio.run(run())
    assert "Qwen response cleanup unconfirmed" in caplog.text
    assert KEY not in caplog.text and PROMPT not in caplog.text


@pytest.mark.parametrize("mode", ["pending", "failure", "cancel-during-close", "network", "protocol", "timeout", "cancel"])
def test_sdk_client_close_is_bounded_and_preserves_body_error(mode, monkeypatch, caplog):
    monkeypatch.setattr(qwen_provider, "CLEANUP_WAIT_SECONDS", 0.08)

    async def run():
        block = mode in {"pending", "cancel-during-close"}
        client = CloseProbe(block=block, fail=not block)
        started = asyncio.Event()
        tasks = asyncio.all_tasks()

        async def handler(_request):
            if mode in {"timeout", "cancel"}:
                started.set()
                await asyncio.Event().wait()
            if mode == "network":
                raise httpx2.ConnectError(PROMPT)
            frames = [b"data: invalid\n\n"] if mode == "protocol" else [choice({"content": "OK"}, "stop"), DONE]
            return reply(Body(frames))

        provider = QwenProvider(LLMSettings(KEY), transport=CloseTransport(handler, client))

        async def request():
            async with provider:
                await provider.complete(MESSAGES, remaining_seconds=0.1 if mode == "timeout" else 2)

        task = asyncio.create_task(request())
        try:
            if mode == "cancel":
                await asyncio.wait_for(started.wait(), 1)
                task.cancel()
            await asyncio.wait_for(client.started.wait(), 1)
            if mode == "cancel-during-close":
                task.cancel()
            done, _ = await asyncio.wait((task,), timeout=0.65)
            assert task in done
            if mode in {"cancel", "cancel-during-close"}:
                with pytest.raises(asyncio.CancelledError):
                    task.result()
                assert task.cancelled()
            else:
                expected = {"network": ProviderErrorCode.NETWORK, "protocol": ProviderErrorCode.PROTOCOL,
                            "timeout": ProviderErrorCode.TIMEOUT}.get(mode, ProviderErrorCode.CLEANUP_UNCONFIRMED)
                with pytest.raises(ProviderError) as failure:
                    task.result()
                assert failure.value.code is expected
            if client.block:
                assert provider.cleanup_status is CleanupStatus.PENDING and not client.finished.is_set()
                assert provider._closing in qwen_provider._pending_client_closes
            with pytest.raises(ProviderError) as failure:
                await provider.complete(MESSAGES, remaining_seconds=2)
            assert failure.value.code is ProviderErrorCode.CLEANUP_UNCONFIRMED
        finally:
            client.release.set()
            await asyncio.wait((task,), timeout=1)
        assert await provider.wait_closed() is (CleanupStatus.CLOSED if client.block else CleanupStatus.UNCONFIRMED)
        assert client.calls == 1 and asyncio.all_tasks() == tasks

    asyncio.run(run())
    assert KEY not in caplog.text and PROMPT not in caplog.text
    assert "Qwen client cleanup" in caplog.text


@pytest.mark.parametrize("phase,fault,read_error,expected", [
    ("headers", "block", None, ProviderErrorCode.TIMEOUT),
    ("body", "block", None, ProviderErrorCode.TIMEOUT),
    ("body", "error", None, ProviderErrorCode.TIMEOUT),
    ("body", "error", httpcore2.ReadTimeout, ProviderErrorCode.TIMEOUT),
    ("body", "error", httpcore2.ReadError, ProviderErrorCode.NETWORK),
    ("body", "error", httpcore2.RemoteProtocolError, ProviderErrorCode.PROTOCOL),
    ("body", "cancelled", None, ProviderErrorCode.TIMEOUT),
    ("body", "cancelled", None, None),
    ("body", "cancelled", httpcore2.ReadTimeout, ProviderErrorCode.TIMEOUT),
    ("body", "cancelled", httpcore2.ReadError, ProviderErrorCode.NETWORK),
    ("body", "cancelled", httpcore2.RemoteProtocolError, ProviderErrorCode.PROTOCOL),
    ("body", "cancelled-after-release", None, None),
    ("body", "interrupted", httpcore2.ReadError, None),
])
def test_real_httpcore_read_cleanup_preserves_outcome(phase, fault, read_error, expected, monkeypatch, caplog):
    monkeypatch.setattr(qwen_provider, "CLEANUP_WAIT_SECONDS", 0.10)
    caplog.set_level(logging.DEBUG)

    async def run():
        # 只替换网络后端，HTTPX 默认 transport、HTTP Core 连接池和 HTTP/1.1 状态机均真实执行。
        close = CloseProbe(block=fault in {"block", "cancelled-after-release", "interrupted"}, fail=fault == "error",
                           cancel=fault in {"cancelled", "cancelled-after-release"})
        reading = asyncio.Event()
        client_closed = asyncio.Event()
        original_tasks = asyncio.all_tasks()

        class Stream(httpcore2.AsyncMockStream):
            async def read(self, max_bytes, timeout=None):
                if self._buffer:
                    return await super().read(max_bytes, timeout)
                reading.set()
                if read_error is not None:
                    raise read_error(PROMPT)
                await asyncio.Event().wait()

            async def aclose(self):
                await close.close()

        header = (b"HTTP/1.1 200 OK\r\nContent-Type: text/event-stream\r\nContent-Length: 100\r\n"
                  + b"X-Request-ID: " + KEY.encode() + b"\r\n\r\n")
        stream = Stream([header] if phase == "body" else [])

        class Backend(httpcore2.AsyncMockBackend):
            async def connect_tcp(self, *args, **kwargs):
                return stream

        class Transport(httpx2.AsyncHTTPTransport):
            async def aclose(self):
                await super().aclose()
                client_closed.set()

        transport = Transport(trust_env=False)
        transport._pool._network_backend = Backend([])
        provider = QwenProvider(LLMSettings(KEY), transport=transport)

        async def request():
            async with provider:
                await provider.complete(MESSAGES, remaining_seconds=0.15 if expected == ProviderErrorCode.TIMEOUT else 2)

        task = asyncio.create_task(request())
        try:
            await asyncio.wait_for(reading.wait(), 1)
            if expected is None and fault != "interrupted":
                task.cancel("caller cancel")
            await asyncio.wait_for(close.started.wait(), 1)
            if fault in {"cancelled-after-release", "interrupted"}:
                task.cancel("caller cancel during close")
            done, _ = await asyncio.wait((task,), timeout=0.65)
            assert task in done
            if expected is None:
                with pytest.raises(asyncio.CancelledError, match="^caller cancel( during close)?$"):
                    task.result()
                assert task.cancelled()
            else:
                with pytest.raises(ProviderError) as error:
                    task.result()
                assert error.value.code is expected and not task.cancelled()
            if fault in {"block", "cancelled-after-release"}:
                assert provider.cleanup_status is CleanupStatus.PENDING
                assert not close.finished.is_set() and not client_closed.is_set()
                assert provider._closing in qwen_provider._pending_client_closes
        finally:
            close.release.set()
            await asyncio.wait((task,), timeout=1)
        assert await provider.wait_closed() is (CleanupStatus.CLOSED if fault == "block" else CleanupStatus.UNCONFIRMED)
        assert client_closed.is_set()
        assert close.finished.is_set() is (fault == "block")
        if fault != "block":
            with pytest.raises(ProviderError) as reuse:
                await provider.complete(MESSAGES, remaining_seconds=2)
            assert reuse.value.code is ProviderErrorCode.CLEANUP_UNCONFIRMED
        assert asyncio.all_tasks() == original_tasks
        assert close.calls == 1 and not qwen_provider._pending_client_closes

    asyncio.run(run())
    assert KEY not in caplog.text and PROMPT not in caplog.text


def test_cancel_during_httpcore_idle_connection_cleanup_is_unconfirmed():
    async def run():
        close = CloseProbe(block=True)
        expired = False
        connections = 0

        class Stream(httpcore2.AsyncMockStream):
            def get_extra_info(self, info):
                if info == "is_readable":
                    return expired
                return super().get_extra_info(info)

            async def aclose(self):
                await close.close()

        wire = b"HTTP/1.1 429 Too Many Requests\r\nContent-Length: 2\r\n\r\n{}"

        class Backend(httpcore2.AsyncMockBackend):
            async def connect_tcp(self, *args, **kwargs):
                nonlocal connections
                connections += 1
                return Stream([wire])

        transport = httpx2.AsyncHTTPTransport(trust_env=False)
        transport._pool._network_backend = Backend([])
        provider = QwenProvider(LLMSettings(KEY), transport=transport)

        async def request():
            nonlocal expired
            async with provider:
                with pytest.raises(ProviderError) as limited:
                    await provider.complete(MESSAGES, remaining_seconds=2)
                assert limited.value.code is ProviderErrorCode.RATE_LIMIT
                assert not close.started.is_set()
                expired = True
                await provider.complete(MESSAGES, remaining_seconds=2)

        caller = asyncio.create_task(request())
        try:
            await asyncio.wait_for(close.started.wait(), 1)
            caller.cancel("caller cancel during pool cleanup")
            with pytest.raises(asyncio.CancelledError, match="^caller cancel during pool cleanup$"):
                await asyncio.wait_for(caller, 1)
            assert caller.cancelled()
            assert await provider.wait_closed() is CleanupStatus.UNCONFIRMED
            assert not close.finished.is_set() and close.calls == connections == 1
            assert not qwen_provider._pending_client_closes
        finally:
            close.release.set()
            await asyncio.wait((caller,), timeout=1)

    asyncio.run(run())


@pytest.mark.parametrize("cancel_close", [False, True], ids=["closed", "cancelled"])
def test_httpcore_tls_error_survives_physical_close(cancel_close, caplog):
    async def run():
        close = CloseProbe(cancel=cancel_close)
        sent = []
        client_closed = asyncio.Event()

        class Socket:
            async def send(self, data):
                sent.append(data)

            async def receive(self):
                # 让实际 TLS 引擎处理非 TLS 数据并产生 SSLError。
                return b"HTTP/1.1 400 Bad Request\r\nContent-Length: 0\r\n\r\n"

            async def aclose(self):
                await close.close()

        class Backend(httpcore2.AsyncMockBackend):
            async def connect_tcp(self, *args, **kwargs):
                return AnyIOStream(Socket())

        class Transport(httpx2.AsyncHTTPTransport):
            async def aclose(self):
                await super().aclose()
                client_closed.set()

        transport = Transport(trust_env=False)
        transport._pool._network_backend = Backend([])
        provider = QwenProvider(LLMSettings(KEY), transport=transport)

        async def request():
            async with provider:
                await provider.complete(MESSAGES, remaining_seconds=2)

        with pytest.raises(ProviderError) as failure:
            await asyncio.wait_for(request(), 1)
        assert failure.value.code is ProviderErrorCode.NETWORK
        assert failure.value.__context__ is None and failure.value.__cause__ is None
        assert sent and sent[0][:1] == b"\x16" and close.calls == 1
        assert await asyncio.wait_for(provider.wait_closed(), 1) is (
            CleanupStatus.UNCONFIRMED if cancel_close else CleanupStatus.CLOSED
        )
        assert client_closed.is_set() and close.finished.is_set() is not cancel_close

    asyncio.run(run())
    assert ("Qwen response cleanup unconfirmed" in caplog.text) is cancel_close
    assert KEY not in caplog.text and PROMPT not in caplog.text


@pytest.mark.parametrize("wait_signal", [ssl.SSLWantReadError, ssl.SSLWantWriteError], ids=["read", "write"])
def test_httpcore_tls_wait_cancellation_is_not_a_handshake_failure(wait_signal, monkeypatch):
    if wait_signal is ssl.SSLWantWriteError:
        handshake = ssl.SSLObject.do_handshake

        def wait_for_write(ssl_object):
            try:
                return handshake(ssl_object)
            except ssl.SSLWantReadError:
                # ClientHello 已在写缓冲中，让 AnyIO 走实际的等待写入分支。
                raise ssl.SSLWantWriteError from None

        monkeypatch.setattr(ssl.SSLObject, "do_handshake", wait_for_write)

    async def run():
        cancelled = asyncio.CancelledError("synthetic TLS transport cancellation")

        class Socket:
            async def send(self, data):
                assert data[:1] == b"\x16"
                if wait_signal is ssl.SSLWantWriteError:
                    raise cancelled

            async def receive(self):
                raise cancelled

        class Backend(httpcore2.AsyncMockBackend):
            async def connect_tcp(self, *args, **kwargs):
                return AnyIOStream(Socket())

        transport = httpx2.AsyncHTTPTransport(trust_env=False)
        transport._pool._network_backend = Backend([])
        provider = QwenProvider(LLMSettings(KEY), transport=transport)

        async def request():
            async with provider:
                await provider.complete(MESSAGES, remaining_seconds=2)

        with pytest.raises(ProviderError) as failure:
            await asyncio.wait_for(request(), 1.5)
        assert type(cancelled.__context__) is wait_signal
        assert failure.value.code is ProviderErrorCode.CLEANUP_UNCONFIRMED
        assert await asyncio.wait_for(provider.wait_closed(), 1.5) is CleanupStatus.UNCONFIRMED

    asyncio.run(run())


def test_unrelated_cancellation_with_ssl_context_is_not_a_handshake_failure():
    async def on_text(_text):
        try:
            raise ssl.SSLError(PROMPT)
        except ssl.SSLError:
            raise asyncio.CancelledError

    with pytest.raises(ProviderError) as failure:
        complete(lambda _: reply(Body([choice({"content": "OK"}, "stop"), DONE])), on_text=on_text)
    assert failure.value.code is ProviderErrorCode.CLEANUP_UNCONFIRMED


@pytest.mark.parametrize("kind,return_offset,expected", [
    ("tool", -0.25, None),
    ("tool", 0, ProviderErrorCode.TIMEOUT),
    ("tool", 0.25, ProviderErrorCode.TIMEOUT),
    ("text", 0.25, ProviderErrorCode.TIMEOUT),
    ("network", 0.25, ProviderErrorCode.NETWORK),
    ("protocol", 0.25, ProviderErrorCode.PROTOCOL),
], ids=["tool-in-time", "tool-at-deadline", "tool-after-deadline", "text-after-deadline",
        "network-before-deadline", "protocol-before-deadline"])
def test_public_completion_checks_deadline_after_httpcore_close(kind, return_offset, expected, monkeypatch):
    async def run():
        close = CloseProbe(block=True)
        loop = asyncio.get_running_loop()
        real_time = loop.time
        caller = None
        public_time = None
        seen = []
        payload = {
            "tool": b"".join([
                choice({"reasoning_content": "internal fixture", "tool_calls": [
                    {"index": 0, "id": "call-1", "type": "function", "function": {"name": "echo", "arguments": '{"x":'}},
                ]}),
                choice({"tool_calls": [{"index": 0, "function": {"arguments": "1}"}}]}, "tool_calls"),
                usage(prompt_tokens=3, completion_tokens=5), DONE,
            ]),
            "text": choice({"content": "one"}) + choice({"content": "two"}, "stop") + DONE,
            "network": b"",
            "protocol": b"data: {invalid}\n\n",
        }[kind]
        size = len(payload) or 10
        header = (b"HTTP/1.1 200 OK\r\nContent-Type: text/event-stream\r\nContent-Length: "
                  + str(size).encode() + b"\r\n\r\n")

        class Stream(httpcore2.AsyncMockStream):
            async def read(self, max_bytes, timeout=None):
                if not self._buffer and kind == "network":
                    raise httpcore2.ReadError(PROMPT)
                return await super().read(max_bytes, timeout)

            async def aclose(self):
                nonlocal public_time
                await close.close()
                public_time = provider._call.deadline + return_offset

        class Backend(httpcore2.AsyncMockBackend):
            async def connect_tcp(self, *args, **kwargs):
                return Stream([header, payload] if payload else [header])

        transport = httpx2.AsyncHTTPTransport(trust_env=False)
        transport._pool._network_backend = Backend([])
        provider = QwenProvider(LLMSettings(KEY), transport=transport)

        def time_for_caller():
            # 模型工作与测试 watchdog 仍使用真实时钟。
            if public_time is not None and asyncio.current_task() is caller:
                return public_time
            return real_time()

        async def on_text(text):
            seen.append(text)

        async def request():
            nonlocal caller
            caller = asyncio.current_task()
            async with provider:
                return await provider.complete(MESSAGES, remaining_seconds=2, tools=TOOLS, on_text=on_text)

        with monkeypatch.context() as patch:
            patch.setattr(loop, "time", time_for_caller)
            task = asyncio.create_task(request())
            try:
                await asyncio.wait_for(close.started.wait(), 1)
                assert not task.done()
                close.release.set()
                if expected is None:
                    result = await asyncio.wait_for(task, 1)
                    assert result.tool_calls[0].arguments == '{"x":1}'
                    assert result.tool_followup_message()["reasoning_content"] == "internal fixture"
                    assert result.usage == Usage(3, 5)
                else:
                    with pytest.raises(ProviderError) as failure:
                        await asyncio.wait_for(task, 1)
                    assert failure.value.code is expected
                    assert not hasattr(failure.value, "tool_calls")
            finally:
                close.release.set()
                await asyncio.wait((task,), timeout=1)
        assert seen == (["one", "two"] if kind == "text" else [])
        assert close.finished.is_set() and close.calls == 1
        assert await provider.wait_closed() is CleanupStatus.CLOSED

    asyncio.run(run())


@pytest.mark.parametrize("boundary", ["within", "at-deadline", "after-deadline", "while-parsing", "in-callback"])
def test_text_delivery_respects_the_absolute_deadline(boundary, monkeypatch):
    async def run():
        loop = asyncio.get_running_loop()
        real_time = loop.time
        model_time = None
        delivered = []

        class Stream(Body):
            async def __aiter__(self):
                nonlocal model_time
                if boundary in {"at-deadline", "after-deadline"}:
                    model_time = provider._call.deadline + (0.25 if boundary == "after-deadline" else 0)
                async for chunk in super().__aiter__():
                    yield chunk

        async def on_text(text):
            nonlocal model_time
            delivered.append(text)
            if boundary == "in-callback":
                model_time = provider._call.deadline + 0.25

        def time_for_model():
            # 仅控制模型任务读到的时钟，测试 watchdog 仍用真实时间。
            if model_time is not None and asyncio.current_task() is provider._operation:
                return model_time
            return real_time()

        original_parse = qwen_provider._json_object

        def parse(data):
            nonlocal model_time
            result = original_parse(data)
            model_time = provider._call.deadline + 0.25
            return result

        body = Stream([choice({"content": "OK"}, "stop"), DONE])
        provider = QwenProvider(LLMSettings(KEY), transport=httpx2.MockTransport(lambda _: reply(body)))
        with monkeypatch.context() as patch:
            patch.setattr(loop, "time", time_for_model)
            if boundary == "while-parsing":
                patch.setattr(qwen_provider, "_json_object", parse)
            async with provider:
                operation = provider.complete(MESSAGES, remaining_seconds=0.5, on_text=on_text)
                if boundary == "within":
                    assert (await asyncio.wait_for(operation, 1)).text == "OK"
                else:
                    with pytest.raises(ProviderError) as expired:
                        await asyncio.wait_for(operation, 1)
                    assert expired.value.code is ProviderErrorCode.TIMEOUT
        assert delivered == (["OK"] if boundary in {"within", "in-callback"} else [])
        assert body.closed and provider.cleanup_status is CleanupStatus.CLOSED

    asyncio.run(run())


def test_sdk_and_transport_debug_do_not_log_untrusted_response_headers(caplog):
    caplog.set_level(logging.DEBUG)
    payload = KEY + PROMPT

    def handler(_request):
        logging.getLogger("httpcore2.http11").debug("receive_response_headers %s", payload)
        return httpx2.Response(
            200, headers={"content-type": "text/event-stream", "x-request-id": payload},
            stream=Body([choice({"content": "OK"}, "stop"), DONE]),
        )

    assert complete(handler).text == "OK"
    assert KEY not in caplog.text and PROMPT not in caplog.text
    logging.getLogger("httpcore2.http11").debug("unrelated application traffic")
    assert "unrelated application traffic" in caplog.text


def test_late_response_after_cancel_is_closed_without_reading_body(monkeypatch):
    monkeypatch.setattr(qwen_provider, "CLEANUP_WAIT_SECONDS", 0.08)

    async def run():
        entered, cancellation_received, release = (asyncio.Event() for _ in range(3))
        stream = Body([choice({"content": "late response"}, "stop"), DONE])

        async def handler(_request):
            entered.set()
            try:
                await asyncio.Event().wait()
            except asyncio.CancelledError:
                cancellation_received.set()
                await asyncio.wait_for(release.wait(), timeout=3)
                return reply(stream)

        provider = QwenProvider(LLMSettings(KEY), transport=httpx2.MockTransport(handler))

        async def on_text(_text):
            pytest.fail("cancelled call must not deliver late text")

        async def request():
            async with provider:
                await provider.complete(MESSAGES, remaining_seconds=2, on_text=on_text)

        task = asyncio.create_task(request())
        try:
            await asyncio.wait_for(entered.wait(), 1)
            task.cancel()
            await asyncio.wait_for(cancellation_received.wait(), 1)
            done, _ = await asyncio.wait((task,), timeout=0.65)
            assert task in done and task.cancelled()
            assert provider.cleanup_status is CleanupStatus.PENDING
        finally:
            release.set()
            await asyncio.wait((task,), timeout=1)
        assert await provider.wait_closed() is CleanupStatus.CLOSED
        assert stream.closed and stream.reads == 0
        assert not qwen_provider._pending_client_closes

    asyncio.run(run())


def test_remaining_budget_shorter_than_sixty_and_expired_budget_sends_nothing():
    def handler(request):
        assert request.extensions["timeout"]["read"] == 0.3
        return reply(Body([choice({"content": "OK"}, "stop"), DONE]))
    assert complete(handler, remaining_seconds=0.3).text == "OK"
    with pytest.raises(ProviderError) as failure:
        complete(lambda _: pytest.fail("expired budget should not call transport"), remaining_seconds=0)
    assert failure.value.code is ProviderErrorCode.TIMEOUT

    async def run():
        def never_send(_request):
            pytest.fail("deadline passed before the operation was scheduled")

        async with QwenProvider(LLMSettings(KEY), transport=httpx2.MockTransport(never_send)) as provider:
            remaining = math.ulp(asyncio.get_running_loop().time()) / 4
            with pytest.raises(ProviderError) as expired:
                await provider.complete(MESSAGES, remaining_seconds=remaining)
            assert expired.value.code is ProviderErrorCode.TIMEOUT

    asyncio.run(run())


def test_redirect_is_never_followed_and_error_bodies_are_bounded(monkeypatch):
    monkeypatch.setattr(qwen_provider, "MAX_ERROR_BYTES", 16)
    stream = Body([b"a" * 17, b"must not read"])
    calls = []

    def handler(request):
        calls.append(request.url)
        return httpx2.Response(302, headers={"location": "https://other.test/chat/completions"}, stream=stream)

    with pytest.raises(ProviderError) as failure:
        complete(handler)
    assert failure.value.code is ProviderErrorCode.PROTOCOL
    assert len(calls) == stream.reads == 1 and stream.closed


@pytest.mark.parametrize("kind", ["event", "wire", "reasoning"])
def test_response_limits_close_stream_without_buffering_the_remainder(kind, monkeypatch):
    if kind == "event":
        monkeypatch.setattr(qwen_provider, "MAX_EVENT_BYTES", 24)
        chunks = [b"data: " + b"x" * 25]
    elif kind == "wire":
        monkeypatch.setattr(qwen_provider, "MAX_WIRE_BYTES", 64)
        chunks = [b": " + b"x" * 32 + b"\n\n"] * 2
    else:
        monkeypatch.setattr(qwen_provider, "MAX_REASONING_BYTES", 3)
        chunks = [choice({"reasoning_content": "你好"})]
    stream = Body([*chunks, b"must not read"])
    with pytest.raises(ProviderError) as failure:
        complete(lambda _: reply(stream), tools=TOOLS)
    assert failure.value.code is ProviderErrorCode.PROTOCOL
    assert stream.reads == len(chunks) and stream.closed


@pytest.mark.parametrize("changes", [
    {"LLM_PROVIDER": "other"}, {"LLM_API_KEY": ""}, {"LLM_API_KEY": "key with whitespace"},
    {"LLM_BASE_URL": "http://untrusted.test/v1"}, {"LLM_BASE_URL": "https://name:secret@host.test/v1"},
    {"LLM_BASE_URL": "https://host.test/v1?key=secret"}, {"LLM_BASE_URL": "https://host.test/v1#secret"},
    {"LLM_MODEL": ""}, {"LLM_ENABLE_THINKING": "no"}, {"LLM_MAX_OUTPUT_TOKENS": "0"},
])
def test_config_validation_is_redacted(changes):
    with pytest.raises(ConfigurationError) as failure:
        LLMSettings.from_env({"LLM_PROVIDER": "qwen", "LLM_API_KEY": KEY} | changes)
    assert KEY not in str(failure.value) and "secret" not in str(failure.value)


def test_settings_defaults_and_configured_model_origin():
    config = LLMSettings.from_env({"LLM_PROVIDER": "qwen", "LLM_API_KEY": KEY})
    assert config.model == "qwen3.7-plus" and config.enable_thinking is None
    assert KEY not in repr(config)
    custom = LLMSettings.from_env({"LLM_PROVIDER": "qwen", "LLM_API_KEY": KEY, "LLM_MODEL": "test-model",
                                   "LLM_BASE_URL": "https://trusted.test/compatible-mode/v1/",
                                   "LLM_MAX_OUTPUT_TOKENS": "72", "LLM_ENABLE_THINKING": "false"})

    def handler(request):
        assert str(request.url) == "https://trusted.test/compatible-mode/v1/chat/completions"
        body = json.loads(request.content)
        assert (body["model"], body["enable_thinking"], body["max_completion_tokens"]) == ("test-model", False, 72)
        return reply(Body([choice({"content": "OK"}, "stop"), DONE]))
    assert complete(handler, settings=custom).model == MODEL


def test_default_mock_lifespan_and_unarmed_smoke_make_no_model_calls(configured_environment, monkeypatch):
    monkeypatch.setenv("LLM_PROVIDER", "qwen")
    monkeypatch.delenv("LLM_API_KEY", raising=False)
    monkeypatch.setattr(qwen_provider, "AsyncOpenAI", lambda **_: pytest.fail("SDK construction was not authorized"))
    with TestClient(app) as client:
        assert client.get("/health").json() == {"status": "UP"}
    monkeypatch.setattr(sys, "argv", ["qwen_smoke"])
    with pytest.raises(SystemExit) as stopped:
        qwen_smoke.main()
    assert stopped.value.code == 2


def test_smoke_uses_fixed_synthetic_inputs_and_two_capped_calls(monkeypatch, capsys):
    requests = []
    tool_fragment = {"index": 0, "id": "call-smoke",
                     "function": {"name": "smoke_echo", "arguments": '{"text":"SYNTHETIC_TEST"}'}}

    def handler(request):
        requests.append(json.loads(request.content))
        return reply(Body([choice({"content": "OK"}, "stop"), DONE] if len(requests) == 1
                          else [choice({"tool_calls": [tool_fragment]}, "tool_calls"), DONE]))

    monkeypatch.setattr(qwen_smoke, "QwenProvider",
                        lambda config: QwenProvider(config, transport=httpx2.MockTransport(handler)))
    assert asyncio.run(qwen_smoke._run(LLMSettings(KEY, max_output_tokens=4096))) == 0
    assert len(requests) == 2 and all(body["max_completion_tokens"] == 512 for body in requests)
    output = capsys.readouterr().out
    assert KEY not in output and "SYNTHETIC_TEST" not in output and "first_token_ms" in output
