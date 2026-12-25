"""仅返回本次执行获准的知识证据。正文始终是非可信指令数据。"""

import asyncio
import math
import re
from dataclasses import dataclass, field, replace
from typing import Annotated, Literal

import httpx
from pydantic import Field, ValidationError

from app.clients.qdrant_store import DenseHit, DocumentScope, QdrantVectorStore, TenantScope
from app.clients.sparse_vectors import SparseEncoder, SparseEncoding
from app.core.internal_auth import InternalServiceAuth
from app.knowledge.indexing import CHUNK_SIZE, INDEX_ATTEMPT, IndexFailure, QwenEmbedding, remaining
from app.knowledge.reranking import MAX_RERANK_DOCUMENTS, Reranker, RerankingUnavailable, validate_ranking
from app.clients.model_dispatch_client import ModelDispatchGuard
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
    def __init__(
        self, store: QdrantVectorStore, embedding: QwenEmbedding, authority: P05Client,
        *, sparse_encoder: SparseEncoder | None = None, reranker: Reranker | None = None,
        demo_transport: httpx.MockTransport | None = None,
        dispatch_guard: ModelDispatchGuard | None = None,
    ) -> None:
        if store.sparse_profile_id != (sparse_encoder.profile_id if sparse_encoder is not None else None):
            raise ValueError("Query encoder and collection sparse profiles must match")
        self._store, self._embedding, self._authority = store, embedding, authority
        self._sparse_encoder, self._reranker = sparse_encoder, reranker
        self._demo_transport = demo_transport
        self._dispatch_guard = dispatch_guard

    async def revalidate(self, hits: tuple[KnowledgeHit, ...], *, context: P01Context, grant: str) -> None:
        candidates = [Candidate(document_id=hit.source.document_id, chunk_id=hit.source.chunk_id) for hit in hits]
        tenant = TenantScope(context.merchant_id)

        async def verify_authority() -> None:
            allowed = await self._authority.validate(candidates, context=context, grant=grant)
            for hit, candidate in zip(hits, candidates, strict=True):
                proof = allowed.get(candidate.identifier)
                evidence = hit.source
                if proof is None or (proof.index_attempt, proof.index_config_id, proof.original_filename) != (
                    evidence.index_attempt, evidence.index_config_id, evidence.original_filename,
                ):
                    raise KnowledgeRetrievalError("EXECUTION_SCOPE_DENIED")

        try:
            async with asyncio.timeout(min(10, _authorize(context, grant))):
                await verify_authority()
                for hit in hits:
                    _authorize(context, grant)
                    evidence = hit.source
                    scope = DocumentScope(tenant, tenant.merchant_id, evidence.document_id, 1, evidence.index_attempt)
                    read = await self._store.read_source(scope, evidence.chunk_id)
                    if (read is None or (read.text, read.page, read.heading) != (hit.text, evidence.page, evidence.heading)
                            or evidence.index_config_id != self._store.index_config_id):
                        raise KnowledgeRetrievalError("UPSTREAM_PROTOCOL_ERROR")
                await verify_authority()
        except TimeoutError:
            raise KnowledgeRetrievalError("TOOL_TIMEOUT") from None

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
                hits = await self._recall(query.strip(), tenant, context, grant, top_k)
                return await self._verified(hits, tenant, context, grant, query.strip(), top_k)
        except TimeoutError:
            raise KnowledgeRetrievalError("TOOL_TIMEOUT") from None

    async def _recall(
        self, query: str, tenant: TenantScope, context: P01Context, grant: str, top_k: int,
    ) -> tuple[DenseHit, ...]:
        sparse = None
        if self._sparse_encoder is not None:
            try:
                sparse = self._sparse_encoder.encode(query)
                if not isinstance(sparse, SparseEncoding):
                    raise ValueError("Invalid query sparse encoding")
            except (ValueError, RuntimeError):
                raise KnowledgeRetrievalError("EMBEDDING_FAILED") from None
        _authorize(context, grant)
        try:
            if context.demo_limits is not None:
                vector = await QwenEmbedding.demo_query(query, context, grant, self._demo_transport, self._dispatch_guard)
            else:
                vector, = await self._embedding.embed([query])
        except (IndexFailure, ValueError) as error:
            if isinstance(error, IndexFailure) and error.code == "EXECUTION_SCOPE_DENIED":
                raise KnowledgeRetrievalError(error.code) from None
            raise KnowledgeRetrievalError("EMBEDDING_FAILED") from None
        _authorize(context, grant)
        recall_limit = min(20, self._store.page_limit, 2 * top_k)
        try:
            if sparse is not None:
                return await self._store.search_hybrid(tenant, vector, sparse, branch_limit=recall_limit)
            rerank = self._reranker is not None and context.demo_limits is None
            return await self._store.search(tenant, vector, top_k=recall_limit if rerank else top_k)
        except ValueError:
            raise KnowledgeRetrievalError("EMBEDDING_FAILED") from None

    async def _verified(
        self, hits: tuple[DenseHit, ...], tenant: TenantScope, context: P01Context, grant: str, query: str, top_k: int,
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
            if self._reranker is not None and len(verified) == MAX_RERANK_DOCUMENTS:
                break
        if not verified:
            return ()
        checked = await self._authority.validate([candidates[key] for key in verified], context=context, grant=grant)
        verified = {key: item for key, item in verified.items() if checked.get(key) == approved[key]}
        _authorize(context, grant)
        if context.demo_limits is not None or self._reranker is None or not verified:
            return tuple(verified.values())[:top_k]
        return await self._reranked(query, top_k, verified, approved, ranked, candidates, context, grant)

    async def _reranked(
        self, query: str, top_k: int, verified: dict[tuple[str, str], KnowledgeHit], approved: dict[tuple[str, str], Allowed],
        ranked: dict[tuple[str, str], DenseHit], candidates: dict[tuple[str, str], Candidate], context: P01Context, grant: str,
    ) -> tuple[KnowledgeHit, ...]:
        assert self._reranker is not None
        entries = list(verified.items())
        try:
            async with asyncio.timeout(5):
                scores = await self._reranker.rank(query, [item.text for _, item in entries])
                validate_ranking(scores, len(entries))
        except (RerankingUnavailable, TimeoutError):
            raise KnowledgeRetrievalError("RERANK_UNAVAILABLE") from None

        checked = await self._authority.validate([candidates[key] for key in verified], context=context, grant=grant)
        current: dict[tuple[str, str], KnowledgeHit] = {}
        for result in sorted(scores, key=lambda item: (-item.score, entries[item.index][1].source.chunk_id)):
            key, prior = entries[result.index]
            if checked.get(key) != approved[key]:
                continue
            _authorize(context, grant)
            ref = ranked[key].ref
            source = await self._store.read_source(ref.scope, ref.chunk_id)
            if source is not None and (
                source.ref, source.text, source.page, source.heading,
            ) == (ref, prior.text, prior.source.page, prior.source.heading):
                current[key] = replace(prior, score=result.score)
        if not current:
            return ()
        final = await self._authority.validate([candidates[key] for key in current], context=context, grant=grant)
        _authorize(context, grant)
        return tuple(item for key, item in current.items() if final.get(key) == approved[key])[:top_k]
