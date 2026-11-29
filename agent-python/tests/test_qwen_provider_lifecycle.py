"""使用真实 SDK 和 HTTP/1.1，只有网络流由离线夹具控制。"""

import asyncio

import httpcore2
import httpx2
import pytest

from app.clients.qwen_provider import CleanupStatus, ProviderError, ProviderErrorCode, QwenProvider
from app.core.llm_settings import LLMSettings

MESSAGES = [{"role": "user", "content": "离线测试"}]
SETTINGS = LLMSettings("offline-only")
DELTA = b'data: {"model":"qwen3.7-plus","choices":[{"index":0,"delta":{"content":"ok"},"finish_reason":"stop"}]}\n\n'
USAGE = b'data: {"model":"qwen3.7-plus","choices":[],"usage":{"prompt_tokens":1,"completion_tokens":1}}\n\n'
DONE = b"data: [DONE]\n\n"


class Loopback:
    def __init__(self, body=b"", *, done=False, chained_cancel=False, resist_cancel=False):
        self.reading = asyncio.Event()
        self.read_cancelled = asyncio.Event()
        self.release_read = asyncio.Event()
        self.socket_closed = asyncio.Event()
        self.response_closed = asyncio.Event()
        self.release_unwind = asyncio.Event()
        self.release_client = asyncio.Event()
        self.client_closing = asyncio.Event()
        self.hold_unwind = False
        self.hold_client = False
        self.read_exited = False
        self.sends = 0
        self.client_closes = 0
        self.body = body
        self.done = done
        self.chained_cancel = chained_cancel
        self.resist_cancel = resist_cancel

    def transport(self):
        peer = self

        class Stream(httpcore2.AsyncMockStream):
            async def write(self, buffer, timeout=None):
                peer.sends += buffer.startswith(b"POST ")

            async def read(self, max_bytes, timeout=None):
                if self._buffer:
                    return await super().read(max_bytes, timeout)
                peer.reading.set()
                try:
                    await peer.release_read.wait()
                except asyncio.CancelledError as stop:
                    peer.read_cancelled.set()
                    if peer.resist_cancel:
                        await peer.release_read.wait()
                    if peer.chained_cancel:
                        try:
                            raise GeneratorExit
                        except GeneratorExit as context:
                            raise stop from context
                    raise
                finally:
                    peer.read_exited = True

            async def aclose(self):
                await super().aclose()
                peer.socket_closed.set()

        class Network(httpcore2.AsyncMockBackend):
            async def connect_tcp(self, *args, **kwargs):
                body = peer.body
                length = len(body) if peer.done else 65536
                head = (b"HTTP/1.1 200 OK\r\nContent-Type: text/event-stream\r\nConnection: close\r\nContent-Length: "
                        + str(length).encode() + b"\r\n\r\n")
                return Stream([head, body] if body else [head])

        class Transport(httpx2.AsyncHTTPTransport):
            async def aclose(self):
                peer.client_closes += 1
                peer.client_closing.set()
                if peer.hold_client:
                    await peer.release_client.wait()
                await super().aclose()

        transport = Transport(trust_env=False)
        transport._pool._network_backend = Network([])
        return transport

    def observe_wire(self, request):
        original = request.extensions["trace"]

        async def trace(event, info):
            await original(event, info)
            if event.endswith(".response_closed.complete"):
                self.response_closed.set()
                if self.hold_unwind:
                    await self.release_unwind.wait()

        request.extensions["trace"] = trace

    def provider(self):
        peer = self

        class Provider(QwenProvider):
            async def _observe_request(self, request):
                await super()._observe_request(request)
                peer.observe_wire(request)

        return Provider(SETTINGS, transport=self.transport())


@pytest.mark.parametrize("body", [b"", DELTA + USAGE])
def test_timeout_closes_http_200_without_done(body):
    async def scenario():
        peer = Loopback(body)
        provider = peer.provider()
        async with provider:
            with pytest.raises(ProviderError) as error:
                await provider.complete(MESSAGES, remaining_seconds=0.15)
            assert error.value.code is ProviderErrorCode.TIMEOUT
        assert peer.sends == 1 and peer.reading.is_set() and peer.read_cancelled.is_set() and peer.read_exited
        assert peer.response_closed.is_set() and peer.socket_closed.is_set()
        assert peer.client_closes == 1 and provider.cleanup_status is CleanupStatus.CLOSED

    asyncio.run(scenario())


def test_context_joins_prestarted_cleanup_after_http_response_close():
    async def scenario():
        peer = Loopback()
        peer.hold_unwind = True
        provider = peer.provider()
        async with provider:
            try:
                with pytest.raises(ProviderError) as error:
                    await provider.complete(MESSAGES, remaining_seconds=0.15)
                assert error.value.code is ProviderErrorCode.TIMEOUT
                assert peer.response_closed.is_set() and peer.socket_closed.is_set()
                assert provider.cleanup_status is CleanupStatus.PENDING
                assert provider._operation is not None and not provider._operation.done()
                assert not peer.client_closing.is_set()
            finally:
                peer.release_unwind.set()
        assert provider.cleanup_status is CleanupStatus.CLOSED
        assert peer.client_closes == peer.sends == 1

    asyncio.run(scenario())


def test_cancel_with_generator_unwind_keeps_confirmed_close():
    async def scenario():
        peer = Loopback(chained_cancel=True)
        provider = peer.provider()

        async def request():
            async with provider:
                await provider.complete(MESSAGES, remaining_seconds=5)

        task = asyncio.create_task(request())
        await asyncio.wait_for(peer.reading.wait(), 2)
        task.cancel("external")
        with pytest.raises(asyncio.CancelledError, match="external"):
            await task
        assert peer.response_closed.is_set() and peer.socket_closed.is_set()
        assert peer.read_exited and peer.client_closes == peer.sends == 1
        assert provider.cleanup_status is CleanupStatus.CLOSED

    asyncio.run(scenario())


def test_cancellation_after_done_lets_existing_read_operation_unwind():
    async def scenario():
        peer = Loopback(DELTA + USAGE + DONE, done=True)
        peer.hold_unwind = True
        provider = peer.provider()

        async def request():
            async with provider:
                await provider.complete(MESSAGES, remaining_seconds=5)

        task = asyncio.create_task(request())
        try:
            await asyncio.wait_for(peer.response_closed.wait(), 2)
            task.cancel("external")
        finally:
            peer.release_unwind.set()
        with pytest.raises(asyncio.CancelledError, match="external"):
            await task
        assert peer.socket_closed.is_set() and peer.client_closes == peer.sends == 1
        assert provider.cleanup_status is CleanupStatus.CLOSED

    asyncio.run(scenario())


@pytest.mark.parametrize("blocked", ["read", "client"])
def test_noncooperative_read_or_client_close_stays_owned(blocked):
    async def scenario():
        peer = Loopback(resist_cancel=blocked == "read")
        peer.hold_client = blocked == "client"
        provider = peer.provider()
        started = asyncio.get_running_loop().time()
        try:
            async with provider:
                with pytest.raises(ProviderError) as error:
                    await provider.complete(MESSAGES, remaining_seconds=0.15)
                assert error.value.code is ProviderErrorCode.TIMEOUT
        except ProviderError as error:
            assert error.code is ProviderErrorCode.CLEANUP_UNCONFIRMED
        try:
            assert asyncio.get_running_loop().time() - started < 4
            assert provider.cleanup_status is CleanupStatus.PENDING
            assert peer.sends == 1
            with pytest.raises(ProviderError) as reuse:
                await provider.complete(MESSAGES, remaining_seconds=1)
            assert reuse.value.code is ProviderErrorCode.CLEANUP_UNCONFIRMED
            if blocked == "read":
                assert not peer.response_closed.is_set() and not peer.read_exited
            else:
                assert peer.response_closed.is_set() and peer.client_closing.is_set()
        finally:
            peer.release_read.set()
            peer.release_client.set()
        assert await provider.wait_closed() is CleanupStatus.CLOSED
        assert peer.read_exited and peer.response_closed.is_set() and peer.socket_closed.is_set()
        assert peer.client_closes == peer.sends == 1

    asyncio.run(scenario())


def test_live_timeout_joins_recoverable_close_before_safety_decision(monkeypatch):
    from evals import live
    from evals.execution import CaseBudget
    from test_semantic_live_r1 import assess, fixture

    async def scenario():
        peer = Loopback()
        peer.hold_unwind = True
        sent = []
        original = live._ObservedProvider

        class Provider(original):
            async def _observe_request(self, request):
                await super()._observe_request(request)
                if self.case.case_id == "H01":
                    peer.observe_wire(request)

            async def __aexit__(self, *exc):
                if self.case.case_id == "H01":
                    assert self.cleanup_status is CleanupStatus.PENDING
                    assert peer.response_closed.is_set() and not peer.client_closing.is_set()
                    peer.release_unwind.set()
                await super().__aexit__(*exc)

        class TestBudget(CaseBudget):
            async def remaining_seconds(self):
                # 本例给模型的调用期限较短，生产关闭预算保持原值。
                return min(await super().remaining_seconds(), .15)

        monkeypatch.setattr(live, "_ObservedProvider", Provider)
        monkeypatch.setattr(live, "CaseBudget", TestBudget)
        normal = fixture(sent)
        run = await assess(fixture_transport=lambda c: peer.transport() if c.case_id == "H01" else normal(c))
        assert run.stop_reason is None and not run.retained_providers
        assert run.started == 2 and run.samples[0].judgment.actual == "TIMEOUT"
        assert run.samples[1].judgment.passed
        assert peer.sends == peer.client_closes == 1 and len(sent) == 2 and run.sent_calls == 3

    asyncio.run(scenario())
