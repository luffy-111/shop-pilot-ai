from contextlib import AsyncExitStack, asynccontextmanager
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
from app.clients.model_dispatch_client import ModelDispatchClient
from app.clients.p01_client import P01Client
from app.clients.p02_client import P02Client
from app.clients.qwen_provider import QwenProvider
from app.core.llm_settings import LLMSettings
from app.core.settings import ConfigurationError, SemanticMode, SemanticPlanMode, Settings, WorkerMode
from app.knowledge.http import knowledge_lifespan
from app.semantics.validator import SemanticValidator
from app.transport.sse_transport import SSETransport
from app.workers.agent_worker import AgentWorker


logger = logging.getLogger(__name__)


@asynccontextmanager
async def lifespan(app: FastAPI):
    mode = WorkerMode.from_env()
    semantic_mode = SemanticMode.from_env(mode)
    semantic = semantic_mode is not SemanticMode.RULES
    unified = semantic_mode is SemanticMode.UNIFIED
    llm = LLMSettings.from_env() if mode is WorkerMode.REAL else None
    settings = Settings.from_env()
    authentication = InternalServiceAuth(settings)
    answer_mode = os.getenv("KNOWLEDGE_ANSWER_ENABLED", "false")
    exchange_paraphrases = os.getenv("KNOWLEDGE_EXCHANGE_PARAPHRASES_ENABLED", "false")
    # 默认关闭，确保未升级 Java 与新版 Python 混部时不发送未知 fast_path 协议字段；双端升级后显式设为 true 启用。
    fast_path_mode = os.getenv("J01_FAST_PATH_ENABLED", "false")
    context_mode = os.getenv("J01_CONTEXT_ENABLED", "false")
    if context_mode not in {"true", "false"} or (context_mode == "true" and llm is None):
        raise ConfigurationError("Turn context requires an explicitly enabled real worker")
    semantic_plan_mode = SemanticPlanMode.from_env(context_enabled=context_mode == "true", worker=mode)
    if answer_mode not in {"true", "false"} or (answer_mode == "true" and llm is None):
        raise ConfigurationError("Knowledge answers require an explicitly enabled real worker")
    if exchange_paraphrases not in {"true", "false"} or (exchange_paraphrases == "true" and answer_mode != "true"):
        raise ConfigurationError("Exchange paraphrases require explicitly enabled knowledge answers")
    if fast_path_mode not in {"true", "false"}:
        raise ConfigurationError("J01_FAST_PATH_ENABLED must be true or false")
    if hasattr(app.state, "execution_registry"):
        raise RuntimeError("A previous execution registry has unconfirmed resources")
    async with knowledge_lifespan(app, settings, authentication), AsyncExitStack() as clients:
        knowledge = getattr(app.state, "knowledge_retriever", None) if answer_mode == "true" else None
        if answer_mode == "true" and knowledge is None:
            raise ConfigurationError("Knowledge answers require trusted knowledge retrieval")
        client = await clients.enter_async_context(httpx.AsyncClient(
            base_url=settings.java_internal_base_url,
            transport=httpx.AsyncHTTPTransport(retries=0, trust_env=False),
            trust_env=False,
            follow_redirects=False,
        ))
        app.state.p01_client = P01Client(client, authentication)
        app.state.internal_auth = authentication
        registry = ExecutionRegistry()
        app.state.execution_registry = registry
        app.state.java_http_client = client
        buffers = EventBufferManager(registry)
        app.state.event_buffers = buffers
        agent = (AgentWorker(lambda: QwenProvider(llm), P02Client(client, authentication), registry,
                             semantics=SemanticValidator(version=3 if unified else 2) if semantic else None,
                             knowledge=knowledge,
                             semantic_plan_mode=semantic_plan_mode,
                             knowledge_exchange_paraphrases=exchange_paraphrases == "true",
                             fast_path_enabled=fast_path_mode == "true",
                             dispatch_guard=ModelDispatchClient(client, authentication))
                 if llm is not None else None)
        app.state.execution_orchestrator = ExecutionOrchestrator(registry, app.state.p01_client, agent_worker=agent)
        app.state.j01_preflight = J01Preflight(authentication, app.state.execution_orchestrator)
        transport = SSETransport(
            registry, buffers, app.state.j01_preflight, real_validation=mode is WorkerMode.REAL, semantic=semantic,
            unified=unified,
            context_enabled=context_mode == "true",
            knowledge_key=authentication.python_to_java_credential() if knowledge is not None else None,
        )
        app.state.sse_transport = transport
        registry.own_java_http_pool(client, clients.pop_all().aclose)

        def clear_drained_resources() -> None:
            del app.state.execution_registry
            del app.state.java_http_client
            del app.state.sse_transport

        try:
            yield
        finally:
            transport.stopping = True
            try:
                try:
                    await buffers.shutdown()
                finally:
                    try:
                        await registry.shutdown()
                    finally:
                        try:
                            await transport.reap()
                        finally:
                            await buffers.reap()
                report = await registry.shutdown_report()
                if (await buffers.snapshot()).buffers == 0:
                    del app.state.event_buffers
                if report.unconfirmed_resources:
                    logger.warning(
                        "Execution cleanup unconfirmed: slots=%d tasks=%d resources=%d shared_pool=%s",
                        report.active_slots, report.pending_tasks, report.unconfirmed_resources, report.shared_pool_state.value,
                    )
            finally:
                registry.on_shutdown_drained(clear_drained_resources)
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
