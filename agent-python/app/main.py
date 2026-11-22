from contextlib import asynccontextmanager
import logging
import os

import httpx
from fastapi import FastAPI
from starlette.routing import Route

from app.transport.event_buffer import EventBufferManager
from app.execution.execution_registry import ExecutionRegistry
from app.execution.execution_orchestrator import ExecutionOrchestrator
from app.core.internal_auth import InternalServiceAuth
from app.api.j01 import J01Endpoint, J01Preflight
from app.clients.p01_client import P01Client
from app.core.settings import Settings
from app.transport.sse_transport import SSETransport


logger = logging.getLogger(__name__)


@asynccontextmanager
async def lifespan(app: FastAPI):
    if os.getenv("J01_WORKER_MODE", "mock") != "mock":
        raise RuntimeError("J01 supports only production mock mode")
    settings = Settings.from_env()
    authentication = InternalServiceAuth(settings)
    if hasattr(app.state, "execution_registry"):
        raise RuntimeError("A previous execution registry has unconfirmed resources")
    async with httpx.AsyncClient(
        base_url=settings.java_internal_base_url,
        transport=httpx.AsyncHTTPTransport(retries=0, trust_env=False),
        trust_env=False,
        follow_redirects=False,
    ) as client:
        app.state.p01_client = P01Client(client, authentication)
        app.state.internal_auth = authentication
        registry = ExecutionRegistry()
        app.state.execution_registry = registry
        buffers = EventBufferManager(registry)
        app.state.event_buffers = buffers
        app.state.execution_orchestrator = ExecutionOrchestrator(registry, app.state.p01_client)
        app.state.j01_preflight = J01Preflight(authentication, app.state.execution_orchestrator)
        app.state.sse_transport = SSETransport(registry, buffers, app.state.j01_preflight)
        try:
            yield
        finally:
            app.state.sse_transport.stopping = True
            try:
                try:
                    await buffers.shutdown()
                finally:
                    try:
                        await registry.shutdown()
                    finally:
                        try:
                            await app.state.sse_transport.reap()
                        finally:
                            await buffers.reap()
                report = await registry.shutdown_report()
                if (await buffers.snapshot()).buffers == 0:
                    del app.state.event_buffers
                if report.active_slots:
                    logger.warning(
                        "Execution cleanup unconfirmed: slots=%d tasks=%d resources=%d",
                        report.active_slots, report.pending_tasks, report.unconfirmed_resources,
                    )
                else:
                    del app.state.execution_registry
                    del app.state.sse_transport
            finally:
                del app.state.j01_preflight
                del app.state.execution_orchestrator
                del app.state.p01_client
                del app.state.internal_auth


app = FastAPI(
    title="ShopPilot AI Agent Service",
    description="AI Agent service for ShopPilot AI",
    version="0.1.0",
    lifespan=lifespan,
)


@app.get("/health", tags=["Health"])
async def health_check():
    return {"status": "UP"}


app.router.routes.append(Route("/internal/v1/agent/stream", J01Endpoint(), name="j01_stream"))
