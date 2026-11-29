"""使用真实 SDK 和 HTTP/1.1，只有网络流由离线夹具控制。"""

import asyncio
import ssl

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
    def __init__(
        self, body=b"", *, done=False, chained_cancel=False, resist_cancel=False, tls_signal=None, fail_close=False,
    ):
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
        self.tls_signal = tls_signal
        self.read_task = None
        self.fail_close = fail_close

    def transport(self):
        peer = self

        class Stream(httpcore2.AsyncMockStream):
            async def write(self, buffer, timeout=None):
                peer.sends += buffer.startswith(b"POST ")

            async def read(self, max_bytes, timeout=None):
                if self._buffer:
                    return await super().read(max_bytes, timeout)
                peer.read_task = asyncio.current_task()
                peer.reading.set()
                try:
                    if peer.tls_signal is None:
                        await peer.release_read.wait()
                    else:
                        # AnyIO 在 TLS 非阻塞例程的 except 分支内等待读取或写入。
                        try:
                            raise peer.tls_signal
                        except ssl.SSLError:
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
                if peer.fail_close:
                    raise OSError("offline physical socket close failed")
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


@pytest.mark.parametrize("body", [b"", DELTA + USAGE])
@pytest.mark.parametrize(("signal", "errno"), [
    (ssl.SSLWantReadError, ssl.SSL_ERROR_WANT_READ),
    (ssl.SSLWantWriteError, ssl.SSL_ERROR_WANT_WRITE),
])
def test_sixty_second_timeout_while_tls_waits_for_io(body, signal, errno):
    async def scenario():
        peer = Loopback(body, tls_signal=signal(errno, "offline TLS flow control"))
        provider = peer.provider()
        loop = asyncio.get_running_loop()
        now = loop.time

        async def request():
            async with provider:
                return await provider.complete(MESSAGES, remaining_seconds=180)

        task = asyncio.create_task(request())
        try:
            await asyncio.wait_for(peer.reading.wait(), 2)
            assert provider._call is not None and provider._call.budget == 60
            loop.time = lambda: now() + 60.01
            with pytest.raises(ProviderError) as error:
                await asyncio.wait_for(task, 3)
            assert error.value.code is ProviderErrorCode.TIMEOUT
        finally:
            loop.time = now
        assert peer.sends == peer.client_closes == 1
        assert peer.read_cancelled.is_set() and peer.read_exited and peer.read_task.done()
        assert peer.response_closed.is_set() and peer.socket_closed.is_set()
        assert provider.cleanup_status is CleanupStatus.CLOSED

    asyncio.run(scenario())


def test_cancel_while_tls_waits_for_io_after_headers():
    async def scenario():
        peer = Loopback(DELTA, tls_signal=ssl.SSLWantReadError(ssl.SSL_ERROR_WANT_READ, "offline TLS read"))
        provider = peer.provider()

        async def request():
            async with provider:
                await provider.complete(MESSAGES, remaining_seconds=5)

        task = asyncio.create_task(request())
        await asyncio.wait_for(peer.reading.wait(), 2)
        task.cancel("external")
        with pytest.raises(asyncio.CancelledError, match="external"):
            await task
        assert peer.read_task.done() and peer.read_exited
        assert peer.sends == peer.client_closes == 1
        assert peer.response_closed.is_set() and peer.socket_closed.is_set()
        assert provider.cleanup_status is CleanupStatus.CLOSED

    asyncio.run(scenario())


@pytest.mark.parametrize("fail_close", [True, False])
def test_tls_unwind_keeps_failed_physical_close_or_tls_error_unconfirmed(fail_close):
    async def scenario():
        signal = (ssl.SSLWantReadError(ssl.SSL_ERROR_WANT_READ, "offline TLS read") if fail_close
                  else ssl.SSLError(ssl.SSL_ERROR_SSL, "offline TLS failure"))
        peer = Loopback(tls_signal=signal, fail_close=fail_close)
        provider = peer.provider()

        async def request():
            async with provider:
                await provider.complete(MESSAGES, remaining_seconds=2)

        task = asyncio.create_task(request())
        await asyncio.wait_for(peer.reading.wait(), 2)
        task.cancel()
        with pytest.raises(asyncio.CancelledError):
            await asyncio.wait_for(task, 3)
        assert peer.sends == peer.client_closes == 1 and peer.read_task.done()
        assert peer.socket_closed.is_set() is not fail_close
        assert peer.response_closed.is_set() is not fail_close
        assert provider.cleanup_status is CleanupStatus.UNCONFIRMED

    asyncio.run(scenario())


def test_unconfirmed_interpret_timeout_cancels_inflight_review_without_another_write(monkeypatch):
    from evals import live
    from test_semantic_live_r1 import CASES, WirePeer, assess, fixture

    async def scenario():
        loop = asyncio.get_running_loop()
        now = loop.time
        first = Loopback(tls_signal=ssl.SSLWantReadError(ssl.SSL_ERROR_WANT_READ, "offline TLS read"), fail_close=True)
        review_reading = asyncio.Event()
        writes = []
        second = WirePeer(CASES["H02"], phase="review-read", ready=review_reading, writes=writes, fail_close=False)
        provider_type = live._ObservedProvider
        observed = {}

        class Provider(provider_type):
            def __init__(self, *args):
                super().__init__(*args)
                observed[self.case.case_id] = self

            async def complete(self, messages, *, remaining_seconds, **kwargs):
                if self.case.case_id == "H01":
                    remaining_seconds = min(remaining_seconds, 1)
                return await super().complete(messages, remaining_seconds=remaining_seconds, **kwargs)

        monkeypatch.setattr(live, "_ObservedProvider", Provider)
        other = fixture(writes)
        factories = {"H01": first.transport, "H02": second.transport}
        task = asyncio.create_task(assess(groups=(("H01", "H02", "H03"),),
            limits=live.LiveLimits(3, 6, 5, 2, 6 * 512, False),
            fixture_transport=lambda case: factories[case.case_id]() if case.case_id in factories else other(case)))
        try:
            await asyncio.wait_for(review_reading.wait(), .75)
            assert first.reading.is_set() and observed["H02"]._operation is not None
            review_task = observed["H02"]._operation
            loop.time = lambda: now() + 1.01
            run = await asyncio.wait_for(task, 3)
        finally:
            loop.time = now
        assert first.sends == 1 and writes == ["H02", "H02"]
        assert run.sent_calls == run.sent_at_stop == 3
        assert run.in_flight_at_stop == (("H02", 2),)
        assert run.hard_stops == ("MODEL_CLEANUP_UNCONFIRMED",)
        assert [item.case_id for item in run.samples] == ["H01", "H02"]
        assert first.read_task.done() and review_task.done() and second.closed.is_set()
        assert not first.response_closed.is_set() and not first.socket_closed.is_set()
        assert first.client_closes == 1 and run.retained_providers == (observed["H01"],)
        assert run.samples[0].cleanup is CleanupStatus.UNCONFIRMED
        assert run.samples[1].cleanup is CleanupStatus.CLOSED
        assert run.samples[0].judgment.actual == "TIMEOUT" and run.samples[1].judgment.actual == "CANCELLED"

    asyncio.run(scenario())


def test_loop_shutdown_preserves_unconfirmed_ownership_after_bounded_report():
    from evals import live
    from test_semantic_live_r1 import assess

    peer = Loopback()
    peer.hold_client = True

    async def scenario():
        # 留出正常响应关闭时间，SDK close 故意保持待证，模拟独立运行器退出。
        run = await asyncio.wait_for(assess(
            groups=(("H01", "H02"),), limits=live.LiveLimits(2, 4, .3, 1, 4 * 512, False),
            fixture_transport=lambda _: peer.transport(),
        ), 4)
        assert run.started == run.sent_at_stop == run.sent_calls == peer.sends == 1
        assert run.samples[0].cleanup is CleanupStatus.PENDING
        assert len(run.retained_providers) == 1
        assert "MODEL_CLEANUP_UNCONFIRMED" in run.hard_stops
        assert peer.read_task.done() and peer.read_exited and peer.client_closes == 1
        assert run.attempts[0].response_closed is True and peer.socket_closed.is_set()
        return run

    result = asyncio.run(scenario())
    provider = result.retained_providers[0]
    assert provider._closing is not None and provider._closing.cancelled()
    assert provider.cleanup_status is CleanupStatus.UNCONFIRMED
    assert result.samples[0].cleanup is CleanupStatus.PENDING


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
