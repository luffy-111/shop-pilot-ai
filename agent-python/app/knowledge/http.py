"""J02 与 INDEX P01 客户端，和 CHAT 路径分别绑定授权用途。"""

import asyncio
import json
import os
import re
from collections.abc import AsyncIterator, Callable
from contextlib import AsyncExitStack, asynccontextmanager
from datetime import datetime, timezone
from pathlib import Path
from typing import Literal
from uuid import uuid4

import httpx
from fastapi import FastAPI
from pydantic import ValidationError
from starlette.requests import Request
from starlette.responses import JSONResponse
from starlette.routing import Route

from app.clients.qdrant_store import QdrantSchemaMismatch, QdrantUnavailable, open_qdrant_store
from app.clients.sparse_vectors import LexicalSparseEncoder, SparseEncoder
from app.clients.model_dispatch_client import ModelDispatchClient
from app.core.internal_auth import InternalServiceAuth, ServiceAuthenticationError
from app.core.qdrant_settings import QdrantSettings
from app.core.settings import ConfigurationError, Settings
from app.knowledge.indexing import (
    BATCH, CHUNK_SIZE, DIMENSION, MODEL, OVERLAP, PROVIDER, IndexConfig, IndexContext, IndexFailure,
    IndexRequest, KnowledgeIndexer, QwenEmbedding, remaining,
)
from app.knowledge.retrieval import DenseKnowledgeRetriever, P05Client
from app.knowledge.reranking import QwenReranker, Reranker
from app.schemas import P01ErrorResponse, RequestId, StrictModel, UtcTime, valid_request_id


PATH = "/internal/v1/knowledge/index"
P01_PATH = "/internal/v1/agent/context"


def unique_fields(pairs: list[tuple[str, object]]) -> dict[str, object]:
    result = dict(pairs)
    if len(result) != len(pairs):
        raise ValueError("Duplicate request field")
    return result


class IndexContextResponse(StrictModel):
    code: Literal["OK"]
    message: str
    data: IndexContext
    requestId: RequestId
    timestamp: UtcTime


def internal_response(status: int, code: str, request_id: str, data: object) -> JSONResponse:
    return JSONResponse(status_code=status, headers={"X-Request-ID": request_id}, content={
        "code": code, "message": "Knowledge index request completed" if status == 200 else "Knowledge index request failed",
        "data": data, "requestId": request_id, "timestamp": datetime.now(timezone.utc).isoformat(timespec="milliseconds").replace("+00:00", "Z"),
    })


class IndexEndpoint:
    def __init__(self, client: httpx.AsyncClient, auth: InternalServiceAuth, indexer: KnowledgeIndexer) -> None:
        self.client, self.auth, self.indexer = client, auth, indexer

    async def context(self, body: IndexRequest, grant: str, request_id: str) -> IndexContext:
        try:
            async with asyncio.timeout(3):
                response = await self.client.post(P01_PATH, headers={
                    "X-Service-Key": self.auth.python_to_java_credential(),
                    "X-Execution-Grant": grant, "X-Request-ID": request_id, "X-ShopPilot-Index-Context": "1",
                }, json={"purpose": "INDEX", "document_id": body.document_id, "index_attempt": body.index_attempt})
            if response.headers.get("content-type", "").split(";", 1)[0].strip() != "application/json":
                raise IndexFailure("INDEX_FAILED", 502, stopped=False)
            if response.status_code != 200:
                failure = P01ErrorResponse.model_validate_json(response.content)
                recognized = {
                    "EXECUTION_GRANT_INVALID": 403, "EXECUTION_SCOPE_DENIED": 403, "ACCOUNT_DISABLED": 403,
                    "AUTH_STATE_UNAVAILABLE": 503, "DATA_SERVICE_UNAVAILABLE": 503, "INDEX_CONFIG_UNAVAILABLE": 503,
                }
                if recognized.get(failure.code) == response.status_code and response.headers.get("X-Request-ID") == failure.requestId:
                    raise IndexFailure(failure.code, response.status_code, stopped=False)
                raise IndexFailure("INDEX_FAILED", 502, stopped=False)
            envelope = IndexContextResponse.model_validate_json(response.content)
            context = envelope.data
            if (
                response.headers.get("X-Request-ID") != request_id or envelope.requestId != request_id
                or context.requestId != request_id or context.document_id != body.document_id
                or context.index_attempt != body.index_attempt or context.deadline_at != body.deadline_at
                or remaining(context.deadline_at) <= 0 or remaining(context.grant_expires_at) <= 0
            ):
                raise IndexFailure("EXECUTION_SCOPE_DENIED", 403, stopped=False)
            return context
        except (httpx.HTTPError, TimeoutError, ValidationError):
            raise IndexFailure("INDEX_FAILED", 502, stopped=False) from None

    async def handle(self, request: Request) -> JSONResponse:
        fallback = str(uuid4())
        try:
            keys = request.headers.getlist("x-service-key")
            self.auth.verify_java_to_python(keys[0] if len(keys) == 1 else None)
        except ServiceAuthenticationError:
            return internal_response(401, "SERVICE_AUTH_FAILED", fallback, None)
        if request.query_params or request.headers.get("content-type", "").split(";", 1)[0].strip() != "application/json":
            return internal_response(415 if not request.query_params else 400,
                                     "REQUEST_MEDIA_TYPE_UNSUPPORTED" if not request.query_params else "PARAM_INVALID", fallback, None)
        ids = request.headers.getlist("x-request-id")
        grants = request.headers.getlist("x-execution-grant")
        if len(ids) != 1 or not valid_request_id(ids[0]):
            return internal_response(400, "PARAM_INVALID", fallback, None)
        if len(grants) != 1 or not re.fullmatch(r"[A-Za-z0-9_-]{43}", grants[0]):
            return internal_response(403, "EXECUTION_GRANT_INVALID", fallback, None)
        try:
            data = bytearray()
            async with asyncio.timeout(3):
                async for chunk in request.stream():
                    if len(data) + len(chunk) > 4096:
                        return internal_response(400, "PARAM_INVALID", fallback, None)
                    data.extend(chunk)
            body = IndexRequest.model_validate(json.loads(data, object_pairs_hook=unique_fields))
            request_id = ids[0]
        except (ValueError, TimeoutError):
            return internal_response(400, "PARAM_INVALID", fallback, None)

        identity: dict[str, object] = {"document_id": body.document_id, "index_attempt": body.index_attempt}
        try:
            context = await self.context(body, grants[0], request_id)
            count = await self.indexer.index(context)
        except IndexFailure as error:
            return internal_response(error.status, error.code, request_id, {**identity, "write_stopped": error.stopped})
        except QdrantUnavailable:
            return internal_response(503, "MILVUS_UNAVAILABLE", request_id, {**identity, "write_stopped": False})
        except QdrantSchemaMismatch:
            return internal_response(503, "INDEX_CONFIG_UNAVAILABLE", request_id, {**identity, "write_stopped": False})
        return internal_response(200, "OK", request_id, {
            **identity, "index_status": "READY", "write_stopped": True, "chunk_count": count,
            **context.index_config.model_dump(),
            "chunking_config": {"strategy": "paragraph-v1", "size": CHUNK_SIZE, "overlap": OVERLAP},
        })


def _enabled(name: str) -> bool:
    value = os.getenv(name, "false")
    if value not in {"true", "false"}:
        raise ConfigurationError(f"{name} must be true or false")
    return value == "true"


@asynccontextmanager
async def knowledge_lifespan(
    app: FastAPI, settings: Settings, auth: InternalServiceAuth, *, sparse_encoder: SparseEncoder | None = None,
    reranker_factory: Callable[[httpx.AsyncClient], Reranker] | None = None,
) -> AsyncIterator[None]:
    flag = os.getenv("KNOWLEDGE_INDEX_ENABLED", "false")
    hybrid = _enabled("KNOWLEDGE_HYBRID_ENABLED")
    rerank = _enabled("KNOWLEDGE_RERANK_ENABLED")
    if flag == "false":
        if hybrid or rerank:
            raise ConfigurationError("Hybrid retrieval and reranking require the knowledge service")
        yield
        return
    if flag != "true":
        raise ConfigurationError("KNOWLEDGE_INDEX_ENABLED must be true or false")
    vector = QdrantSettings.from_env()
    root = os.getenv("KNOWLEDGE_STORAGE_ROOT")
    credential = os.getenv("KNOWLEDGE_EMBEDDING_API_KEY")
    if not root or not credential or vector is None or vector.dense_size != DIMENSION or vector.max_batch_size < BATCH:
        raise ConfigurationError("Incomplete or incompatible knowledge indexing configuration")
    if hybrid and sparse_encoder is None and vector.sparse_profile_id == LexicalSparseEncoder.profile_id:
        try:
            sparse_encoder = LexicalSparseEncoder()
        except ValueError as error:
            raise ConfigurationError(str(error)) from None
    rerank_key = os.getenv("KNOWLEDGE_RERANK_API_KEY") if rerank and reranker_factory is None else None
    if (
        hybrid != (vector.sparse_profile_id is not None)
        or (hybrid and (sparse_encoder is None or sparse_encoder.profile_id != vector.sparse_profile_id))
        or (rerank and (vector.source_proof_key is None or (reranker_factory is None and not rerank_key)))
    ):
        raise ConfigurationError("Missing approved hybrid or reranking configuration")
    original_root = Path(root).resolve(strict=True)
    if not original_root.is_dir():
        raise ConfigurationError("Knowledge storage root must be a directory")
    index_config = IndexConfig(
        index_config_id=vector.index_config_id, milvus_collection=vector.collection,
        embedding_provider=PROVIDER, embedding_model=MODEL, embedding_dimension=DIMENSION,
    )
    async with (
        httpx.AsyncClient(base_url=settings.java_internal_base_url, trust_env=False, follow_redirects=False) as java,
        httpx.AsyncClient(trust_env=False, follow_redirects=False) as embed,
        open_qdrant_store(vector) as store,
        AsyncExitStack() as providers,
    ):
        assert store is not None
        await store.prepare_collection()
        embedding = QwenEmbedding(embed, credential)
        encoder = sparse_encoder if hybrid else None
        reranker = None
        if rerank:
            rerank_http = await providers.enter_async_context(httpx.AsyncClient(
                transport=httpx.AsyncHTTPTransport(retries=0, trust_env=False),
                trust_env=False, follow_redirects=False,
            ))
            if reranker_factory is not None:
                reranker = reranker_factory(rerank_http)
            else:
                assert rerank_key is not None
                reranker = QwenReranker(rerank_http, rerank_key, model="qwen3-rerank")
        indexer = KnowledgeIndexer(original_root, index_config, store, embedding, sparse_encoder=encoder)
        endpoint = IndexEndpoint(java, auth, indexer)
        route = Route(PATH, endpoint.handle, methods=["POST"])
        app.router.routes.append(route)
        if vector.source_proof_key is not None:
            app.state.knowledge_retriever = DenseKnowledgeRetriever(
                store, embedding, P05Client(java, auth), sparse_encoder=encoder, reranker=reranker,
                dispatch_guard=ModelDispatchClient(java, auth),
                demo_transport=None,  # 服务进程不授权演示向量请求。
            )
        try:
            yield
        finally:
            if vector.source_proof_key is not None:
                del app.state.knowledge_retriever
            app.router.routes.remove(route)
