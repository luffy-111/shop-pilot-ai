"""仅返回本次执行获准的知识证据。正文始终是非可信指令数据。"""

import asyncio
import math
import re
from dataclasses import dataclass, field
from typing import Annotated, Literal

import httpx
from pydantic import Field, ValidationError

from app.clients.qdrant_store import DenseHit, QdrantVectorStore, TenantScope
from app.core.internal_auth import InternalServiceAuth
from app.knowledge.indexing import CHUNK_SIZE, INDEX_ATTEMPT, IndexFailure, QwenEmbedding, remaining
from app.schemas import KNOWLEDGE_ACTION, P01Context, PositiveId, RequestId, StrictModel, UtcTime

P05_PATH = "/internal/v1/knowledge/validate-candidates"
ChunkId = Annotated[str, Field(pattern=r"^[0-9a-f]{8}-[0-9a-f]{4}-5[0-9a-f]{3}-[89ab][0-9a-f]{3}-[0-9a-f]{12}$")]
ConfigId = Annotated[str, Field(pattern=r"^[A-Za-z0-9][A-Za-z0-9._-]{0,63}$")]


class KnowledgeRetrievalError(RuntimeError):
    def __init__(self, code: str) -> None:
        super().__init__(code)
        self.code = code


class Candidate(StrictModel):
    document_id: PositiveId
    chunk_id: ChunkId

    @property
    def identifier(self) -> tuple[str, str]:
        return self.document_id, self.chunk_id


class Allowed(Candidate):
    original_filename: Annotated[str, Field(min_length=1, max_length=255)]
    index_attempt: INDEX_ATTEMPT
    index_config_id: ConfigId


class Rejected(Candidate):
    reason: Literal["NOT_AVAILABLE"]


class _Decision(StrictModel):
    allowed: list[Allowed]
    rejected: list[Rejected]


class _Envelope(StrictModel):
    code: Literal["OK"]
    message: str
    data: _Decision
    requestId: RequestId
    timestamp: UtcTime


class P05Client:
    def __init__(self, client: httpx.AsyncClient, auth: InternalServiceAuth) -> None:
        self._client, self._auth = client, auth

    async def validate(
        self, candidates: list[Candidate], *, context: P01Context, grant: str,
    ) -> dict[tuple[str, str], Allowed]:
        requested = {entry.identifier for entry in candidates}
        if len(candidates) > 50 or len(requested) != len(candidates):
            raise ValueError("P05 candidates must be bounded and unique")
        _authorize(context, grant)
        try:
            async with asyncio.timeout(5), self._client.stream(
                "POST", P05_PATH, headers={
                    "X-Service-Key": self._auth.python_to_java_credential(),
                    "X-Execution-Grant": grant, "X-Request-ID": context.requestId,
                }, json={"candidates": [item.model_dump() for item in candidates]}, follow_redirects=False,
            ) as response:
                if response.status_code in {401, 403}:
                    raise KnowledgeRetrievalError("EXECUTION_SCOPE_DENIED")
                if (
                    response.status_code != 200
                    or response.headers.get_list("X-Request-ID") != [context.requestId]
                    or response.headers.get("content-type", "").split(";", 1)[0].strip().lower() != "application/json"
                ):
                    raise KnowledgeRetrievalError("DATA_SERVICE_UNAVAILABLE")
                data = bytearray()
                async for block in response.aiter_bytes():
                    if len(data) + len(block) > 64 * 1024:
                        raise KnowledgeRetrievalError("DATA_SERVICE_UNAVAILABLE")
                    data.extend(block)
            envelope = _Envelope.model_validate_json(data)
        except (httpx.HTTPError, TimeoutError, ValidationError):
            raise KnowledgeRetrievalError("DATA_SERVICE_UNAVAILABLE") from None
        decided = [item.identifier for item in (*envelope.data.allowed, *envelope.data.rejected)]
        if (
            envelope.requestId != context.requestId or len(decided) != len(requested) or set(decided) != requested
            or any(not item.original_filename.strip() or re.search(r"[/\\\x00-\x1f\x7f]", item.original_filename)
                   for item in envelope.data.allowed)
        ):
            raise KnowledgeRetrievalError("DATA_SERVICE_UNAVAILABLE")
        _authorize(context, grant)
        return {item.identifier: item for item in envelope.data.allowed}


def _authorize(context: P01Context, grant: str) -> float:
    if (
        not isinstance(context, P01Context) or KNOWLEDGE_ACTION not in context.allowed_actions
        or not isinstance(grant, str) or re.fullmatch(r"[A-Za-z0-9_-]{43}", grant) is None
    ):
        raise KnowledgeRetrievalError("EXECUTION_SCOPE_DENIED")
    budget = min(remaining(context.deadline_at), remaining(context.grant_expires_at))
    if budget <= 0:
        raise KnowledgeRetrievalError("EXECUTION_GRANT_INVALID")
    return budget


@dataclass(frozen=True)
class SourceEvidence:
    document_id: str
    chunk_id: str
    original_filename: str
    page: int | None
    heading: str | None
    index_attempt: int
    index_config_id: str


@dataclass(frozen=True)
class KnowledgeHit:
    source: SourceEvidence
    text: str = field(repr=False)
    score: float


class DenseKnowledgeRetriever:
    def __init__(self, store: QdrantVectorStore, embedding: QwenEmbedding, authority: P05Client) -> None:
        self._store, self._embedding, self._authority = store, embedding, authority

    async def search(
        self, query: str, *, context: P01Context, grant: str, top_k: int = 5,
    ) -> tuple[KnowledgeHit, ...]:
        if (
            not isinstance(query, str) or not 1 <= len(query) <= CHUNK_SIZE or not query.strip()
            or re.search(r"[\x00-\x08\x0b\x0c\x0e-\x1f\x7f\ud800-\udfff]", query)
            or type(top_k) is not int or not 1 <= top_k <= min(10, self._store.page_limit)
        ):
            raise KnowledgeRetrievalError("PARAM_INVALID")
        budget = _authorize(context, grant)
        tenant = TenantScope(context.merchant_id)
        try:
            async with asyncio.timeout(min(15, budget)):
                try:
                    vector, = await self._embedding.embed([query.strip()])
                except (IndexFailure, ValueError):
                    raise KnowledgeRetrievalError("EMBEDDING_FAILED") from None
                _authorize(context, grant)
                try:
                    hits = await self._store.search(tenant, vector, top_k=top_k)
                except ValueError:
                    raise KnowledgeRetrievalError("EMBEDDING_FAILED") from None
                return await self._verified(hits, tenant, context, grant)
        except TimeoutError:
            raise KnowledgeRetrievalError("TOOL_TIMEOUT") from None

    async def _verified(
        self, hits: tuple[DenseHit, ...], tenant: TenantScope, context: P01Context, grant: str,
    ) -> tuple[KnowledgeHit, ...]:
        ranked: dict[tuple[str, str], DenseHit] = {}
        for hit in sorted(hits, key=lambda item: (-item.score, item.ref.chunk_id)):
            ref = hit.ref
            if (
                ref.scope.tenant != tenant or ref.scope.knowledge_base_id != tenant.merchant_id
                or ref.scope.document_version != 1 or not math.isfinite(hit.score)
            ):
                raise KnowledgeRetrievalError("DATA_SERVICE_UNAVAILABLE")
            ranked.setdefault((ref.scope.document_id, ref.chunk_id), hit)
        _authorize(context, grant)
        if not ranked:
            return ()
        candidates = {key: Candidate(document_id=key[0], chunk_id=key[1]) for key in ranked}
        approved = await self._authority.validate(list(candidates.values()), context=context, grant=grant)
        verified: dict[tuple[str, str], KnowledgeHit] = {}
        for key, found in ranked.items():
            evidence = approved.get(key)
            if (
                evidence is None or evidence.index_attempt != found.ref.scope.index_attempt
                or evidence.index_config_id != self._store.index_config_id
            ):
                continue
            _authorize(context, grant)
            source = await self._store.read_source(found.ref.scope, found.ref.chunk_id)
            if source is None:
                continue
            if source.ref != found.ref or (source.page is not None) != evidence.original_filename.lower().endswith(".pdf"):
                raise KnowledgeRetrievalError("DATA_SERVICE_UNAVAILABLE")
            verified[key] = KnowledgeHit(
                SourceEvidence(*key, evidence.original_filename, source.page, source.heading,
                               evidence.index_attempt, evidence.index_config_id), source.text, found.score,
            )
        if not verified:
            return ()
        final = await self._authority.validate([candidates[key] for key in verified], context=context, grant=grant)
        _authorize(context, grant)
        return tuple(item for key, item in verified.items() if final.get(key) == approved[key])
