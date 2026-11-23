import asyncio
import logging

import httpx
import pytest

from app.execution.execution_registry import ExecutionRegistry, InvalidTransition, SharedPoolState
from app.main import app


def test_lifespan_creates_registry_without_issuing_http_and_closes_admission(configured_environment, monkeypatch):
    monkeypatch.setattr(
        "app.main.httpx.AsyncHTTPTransport",
        lambda **kwargs: httpx.MockTransport(lambda request: pytest.fail("Lifespan must not issue HTTP")),
    )

    async def run():
        async with app.router.lifespan_context(app):
            registry = app.state.execution_registry
            assert isinstance(registry, ExecutionRegistry)
            await registry.reserve("801")
            shared = app.state.p01_client._client
            assert await registry.counts() == (1, 1)
        assert await registry.counts() == (0, 0)
        assert shared.is_closed
        assert not hasattr(app.state, "execution_registry")
        assert not hasattr(app.state, "p01_client")
        with pytest.raises(InvalidTransition):
            await registry.reserve("802")

    asyncio.run(run())


def test_unconfirmed_cleanup_is_reported_and_retained_without_secret_logs(configured_environment, caplog):
    caplog.set_level(logging.WARNING)

    async def run():
        try:
            async with app.router.lifespan_context(app):
                registry = app.state.execution_registry
                reservation = await registry.reserve("801")
                network = await registry.begin_p01(reservation)
                shared = app.state.p01_client._client
            assert app.state.execution_registry is registry
            assert await registry.counts() == (1, 1)
            assert app.state.java_http_client is shared and not shared.is_closed
            report = await registry.shutdown_report()
            assert report.shared_pool_state is SharedPoolState.WAITING
            assert report.unconfirmed_resources == 2 and not report.pending_shared_pool_close
            assert not hasattr(app.state, "p01_client")
            assert "Execution cleanup unconfirmed: slots=1 tasks=0 resources=2 shared_pool=WAITING" in caplog.text
            assert "unit-python-to-java" not in caplog.text
            assert "unit-java-to-python" not in caplog.text
            # 同进程重新启动不能覆盖仍有未确认资源的注册表。
            with pytest.raises(RuntimeError, match="unconfirmed resources"):
                async with app.router.lifespan_context(app):
                    pytest.fail("Unconfirmed resource ownership must not be overwritten")
            await registry.confirm_closed(network)
            assert await registry.return_slot(reservation)
            await registry._java_pool.task
            assert shared.is_closed and (await registry.shutdown_report()).shared_pool_state is SharedPoolState.CLOSED
            assert not hasattr(app.state, "execution_registry") and not hasattr(app.state, "java_http_client")
        finally:
            if hasattr(app.state, "execution_registry"):
                del app.state.execution_registry

    asyncio.run(run())
