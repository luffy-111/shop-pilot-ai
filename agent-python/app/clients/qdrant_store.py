"""带租户范围的 Qdrant 基础设施。授权范围由服务端调用方提供。"""

import asyncio
import hmac
import json
import math
import re
from collections.abc import AsyncIterator, Awaitable, Sequence
from contextlib import asynccontextmanager
from dataclasses import dataclass, field
from json import JSONDecodeError
from typing import TypeVar, cast
from uuid import UUID, uuid5

import httpx
from pydantic import BaseModel, ConfigDict, ValidationError
from qdrant_client import AsyncQdrantClient, models
from qdrant_client.common.client_exceptions import ResourceExhaustedResponse
from qdrant_client.http.exceptions import ApiException

from app.clients.sparse_vectors import SparseEncoding
from app.core.qdrant_settings import QdrantSettings


_SERVER_VERSION = "1.20.2"
_POINT_NAMESPACE = UUID("b3df92ec-1056-41f4-86a1-626fb818935e")
_JAVA_LONG_MAX = 2**63 - 1
_ATTEMPT_MAX = 2**32 - 1
_RRF_K = 60
_T = TypeVar("_T")


class QdrantUnavailable(RuntimeError):
    code = "MILVUS_UNAVAILABLE"


class QdrantSchemaMismatch(RuntimeError):
    code = "INDEX_CONFIG_UNAVAILABLE"


def _valid_id(value: str) -> bool:
    return isinstance(value, str) and bool(re.fullmatch(r"[1-9][0-9]{0,18}", value)) and int(value) <= _JAVA_LONG_MAX


@dataclass(frozen=True)
class TenantScope:
    merchant_id: str

    def __post_init__(self) -> None:
        if not _valid_id(self.merchant_id):
            raise ValueError("A trusted merchant identifier is required")


@dataclass(frozen=True)
class DocumentScope:
    tenant: TenantScope
    knowledge_base_id: str
    document_id: str
    document_version: int
    index_attempt: int

    def __post_init__(self) -> None:
        if not isinstance(self.tenant, TenantScope):
            raise ValueError("A trusted tenant scope is required")
        if not _valid_id(self.knowledge_base_id) or not _valid_id(self.document_id):
            raise ValueError("Trusted knowledge base and document identifiers are required")
        if type(self.document_version) is not int or not 1 <= self.document_version <= _JAVA_LONG_MAX:
            raise ValueError("Invalid document version")
        if type(self.index_attempt) is not int or not 1 <= self.index_attempt <= _ATTEMPT_MAX:
            raise ValueError("Invalid index attempt")


@dataclass(frozen=True)
class ChunkVector:
    ordinal: int
    dense: Sequence[float]
    text: str | None = None
    page: int | None = None
    sparse: SparseEncoding | None = None


@dataclass(frozen=True)
class ChunkRef:
    scope: DocumentScope
    chunk_id: str
    ordinal: int


@dataclass(frozen=True)
class DenseHit:
    ref: ChunkRef
    score: float


@dataclass(frozen=True)
class ChunkSource:
    ref: ChunkRef
    text: str = field(repr=False)
    page: int | None
    heading: str | None


class _Payload(BaseModel):
    model_config = ConfigDict(strict=True, extra="forbid")

    merchant_id: str
    knowledge_base_id: str
    document_id: str
    document_version: int
    index_attempt: int
    index_config_id: str
    chunk_id: str
    chunk_ordinal: int


class _SourcePayload(_Payload):
    text: str
    page: int | None = None
    heading: str | None = None
    source_proof: str


def _point_id(scope: DocumentScope, config_id: str, ordinal: int) -> str:
    if type(ordinal) is not int or not 0 <= ordinal <= _ATTEMPT_MAX:
        raise ValueError("Invalid chunk ordinal")
    parts = (
        scope.tenant.merchant_id, scope.knowledge_base_id, scope.document_id,
        str(scope.document_version), str(scope.index_attempt), config_id, str(ordinal),
    )
    return str(uuid5(_POINT_NAMESPACE, "/".join(parts)))


def _canonical_point_id(point_id: str) -> str:
    if not isinstance(point_id, str) or len(point_id) != 36:
        raise ValueError("Invalid chunk identifier")
    parsed = UUID(point_id)
    if str(parsed) != point_id or parsed.version != 5:
        raise ValueError("Invalid chunk identifier")
    return point_id


def _match(key: str, value: str | int) -> models.FieldCondition:
    return models.FieldCondition(key=key, match=models.MatchValue(value=value))


def _completed(result: models.UpdateResult | None) -> None:
    if result is None or result.status != models.UpdateStatus.COMPLETED:
        raise QdrantUnavailable("Vector storage did not confirm the update")


class QdrantVectorStore:
    def __init__(self, client: AsyncQdrantClient, settings: QdrantSettings) -> None:
        self._client = client
        self._settings = settings
        self._ready = False
        self._closed = False

    @property
    def page_limit(self) -> int:
        return self._settings.max_top_k

    @property
    def index_config_id(self) -> str:
        return self._settings.index_config_id

    @property
    def sparse_profile_id(self) -> str | None:
        return self._settings.sparse_profile_id

    def _source_proof(self, chunk_id: str, text: str, page: int | None, heading: str | None) -> str:
        key = self._settings.source_proof_key
        if key is None:
            raise QdrantSchemaMismatch("Knowledge source proof is not configured")
        record = json.dumps(["knowledge-source-v1", self._settings.collection, chunk_id, text, page, heading],
                            separators=(",", ":")).encode("ascii")
        return hmac.digest(key.encode("ascii"), record, "sha256").hex()

    async def _request(self, operation: Awaitable[_T]) -> _T:
        try:
            async with asyncio.timeout(self._settings.timeout_seconds):
                return await operation
        except (
            TimeoutError, httpx.HTTPError, ApiException, ResourceExhaustedResponse, ValidationError,
            JSONDecodeError, UnicodeDecodeError, AssertionError,
        ):
            raise QdrantUnavailable("Vector storage request failed") from None

    async def _close(self) -> None:
        self._closed = True
        self._ready = False
        try:
            # 固定 SDK 的顶层 close 会将 REST 关闭失败转成警告。此处直接关闭唯一使用的 REST 客户端。
            async with asyncio.timeout(self._settings.timeout_seconds):
                await self._client.http.aclose()
        except (TimeoutError, httpx.HTTPError, RuntimeError):
            raise QdrantUnavailable("Vector storage close was not confirmed") from None

    async def check_health(self) -> None:
        if self._closed:
            raise QdrantUnavailable("Vector storage client has closed")
        version = await self._request(self._client.info())
        if version.version != _SERVER_VERSION:
            raise QdrantSchemaMismatch("Qdrant server version does not match the deployment contract")

    def _check_vectors(self, info: models.CollectionInfo) -> None:
        if info.status is models.CollectionStatus.RED:
            raise QdrantUnavailable("Vector collection is unavailable")
        params = info.config.params
        dense = params.vectors
        sparse = params.sparse_vectors
        if (
            not isinstance(dense, dict) or set(dense) != {"dense"}
            or dense["dense"].size != self._settings.dense_size
            or dense["dense"].distance != models.Distance.COSINE
            or sparse is None or set(sparse) != {"sparse"}
            or sparse["sparse"].modifier not in {None, models.Modifier.NONE}
            or (info.config.metadata or {}).get("index_config_id") != self._settings.index_config_id
            or (info.config.metadata or {}).get("sparse_profile_id") != self.sparse_profile_id
            or params.shard_number != 1 or params.replication_factor != 1
        ):
            raise QdrantSchemaMismatch("Vector collection does not match the configured schema")

    @staticmethod
    def _missing_indexes(info: models.CollectionInfo) -> list[models.CreateFieldIndex]:
        indexes = {
            "merchant_id": models.PayloadSchemaType.KEYWORD,
            "knowledge_base_id": models.PayloadSchemaType.KEYWORD,
            "document_id": models.PayloadSchemaType.KEYWORD,
            "index_config_id": models.PayloadSchemaType.KEYWORD,
            "document_version": models.PayloadSchemaType.INTEGER,
            "index_attempt": models.PayloadSchemaType.INTEGER,
        }
        missing = []
        for name, kind in indexes.items():
            current = info.payload_schema.get(name)
            if current is None:
                schema: models.PayloadFieldSchema = kind
                if name == "merchant_id":
                    schema = models.KeywordIndexParams(type=models.KeywordIndexType.KEYWORD, is_tenant=True)
                missing.append(models.CreateFieldIndex(field_name=name, field_schema=schema))
            elif current.data_type != kind or (
                name == "merchant_id"
                and (not isinstance(current.params, models.KeywordIndexParams) or current.params.is_tenant is not True)
            ):
                raise QdrantSchemaMismatch("Vector payload index does not match the configured schema")
        return missing

    async def prepare_collection(self, *, provision: bool = False) -> None:
        """仅在显式初始化阶段调用。业务方法只使用已核验的集合。"""
        self._ready = False
        await self.check_health()
        collection = self._settings.collection
        if not await self._request(self._client.collection_exists(collection)):
            if not provision:
                raise QdrantSchemaMismatch("Configured vector collection is missing")
            metadata = {"index_config_id": self._settings.index_config_id}
            if self.sparse_profile_id is not None:
                metadata["sparse_profile_id"] = self.sparse_profile_id
            created = await self._request(self._client.create_collection(
                collection_name=collection,
                vectors_config={"dense": models.VectorParams(size=self._settings.dense_size, distance=models.Distance.COSINE)},
                sparse_vectors_config={"sparse": models.SparseVectorParams(modifier=models.Modifier.NONE)},
                shard_number=1,
                replication_factor=1,
                metadata=metadata,
            ))
            if not created:
                raise QdrantUnavailable("Vector storage did not confirm collection creation")
        info = await self._request(self._client.get_collection(collection))
        self._check_vectors(info)
        missing = self._missing_indexes(info)
        if missing and not provision:
            raise QdrantSchemaMismatch("Configured vector payload indexes are missing")
        for index in missing:
            # 通过 SDK 的类型化 REST API 传递带 is_tenant 的索引参数。
            response = await self._request(self._client.http.indexes_api.create_field_index(
                collection_name=collection, create_field_index=index, wait=True,
            ))
            _completed(response.result)
        if missing:
            info = await self._request(self._client.get_collection(collection))
            self._check_vectors(info)
            if self._missing_indexes(info):
                raise QdrantSchemaMismatch("Vector payload indexes are not visible")
        self._ready = not self._closed

    def _require_ready(self) -> None:
        if not self._ready:
            raise QdrantUnavailable("Vector collection is not ready")

    def _dense(self, vector: Sequence[float]) -> list[float]:
        if (
            len(vector) != self._settings.dense_size
            or any(type(value) not in {int, float} or not -3.402823466e38 <= value <= 3.402823466e38 for value in vector)
            or not any(vector)
        ):
            raise ValueError("Dense vector has an invalid dimension or value")
        return list(vector)

    def _conditions(
        self, tenant: TenantScope, scope: DocumentScope | None = None,
    ) -> list[models.Condition]:
        if not isinstance(tenant, TenantScope):
            raise ValueError("A trusted tenant scope is required")
        conditions: list[models.Condition] = [
            _match("merchant_id", tenant.merchant_id),
            _match("index_config_id", self._settings.index_config_id),
        ]
        if scope is not None:
            conditions.extend((
                _match("knowledge_base_id", scope.knowledge_base_id),
                _match("document_id", scope.document_id),
                _match("document_version", scope.document_version),
                _match("index_attempt", scope.index_attempt),
            ))
        return conditions

    def _search_filter(self, tenant: TenantScope, scope: DocumentScope | None = None) -> models.Filter:
        conditions = self._conditions(tenant, scope)
        prefix = f"{tenant.merchant_id}:"
        archived = sorted(entry.removeprefix(prefix) for entry in self._settings.archived_documents
                          if entry.startswith(prefix))
        disallowed = [models.FieldCondition(key="document_id", match=models.MatchAny(any=archived))] if archived else None
        return models.Filter(must=conditions, must_not=disallowed)

    def _ref(
        self, point: models.Record | models.ScoredPoint, tenant: TenantScope, document: DocumentScope | None = None,
    ) -> ChunkRef:
        try:
            payload = _Payload.model_validate(point.payload)
            scope = DocumentScope(
                TenantScope(payload.merchant_id), payload.knowledge_base_id,
                payload.document_id, payload.document_version, payload.index_attempt,
            )
            canonical_id = _point_id(scope, self._settings.index_config_id, payload.chunk_ordinal)
        except ValueError:
            raise QdrantUnavailable("Vector storage returned invalid point metadata") from None
        if (
            scope.tenant != tenant or (document is not None and document != scope)
            or payload.index_config_id != self._settings.index_config_id
            or payload.chunk_id != canonical_id or point.id != canonical_id
        ):
            raise QdrantUnavailable("Vector storage returned an out-of-scope point")
        return ChunkRef(scope, canonical_id, payload.chunk_ordinal)

    async def upsert(self, scope: DocumentScope, chunks: Sequence[ChunkVector]) -> tuple[str, ...]:
        self._require_ready()
        if not isinstance(scope, DocumentScope) or not 1 <= len(chunks) <= self._settings.max_batch_size:
            raise ValueError("A scoped write within the batch limit is required")
        config = self._settings.index_config_id
        points = []
        ids = set()
        for chunk in chunks:
            point_id = _point_id(scope, config, chunk.ordinal)
            if point_id in ids:
                raise ValueError("Duplicate chunk ordinal")
            ids.add(point_id)
            payload = _Payload(
                merchant_id=scope.tenant.merchant_id, knowledge_base_id=scope.knowledge_base_id,
                document_id=scope.document_id, document_version=scope.document_version,
                index_attempt=scope.index_attempt, index_config_id=config, chunk_id=point_id,
                chunk_ordinal=chunk.ordinal,
            )
            data = payload.model_dump()
            if chunk.text is not None:
                if not chunk.text.strip() or len(chunk.text.encode("utf-8")) > 3200:
                    raise ValueError("Invalid indexed text")
                data["text"] = chunk.text
            if chunk.page is not None:
                if chunk.text is None or type(chunk.page) is not int or not 1 <= chunk.page <= 100:
                    raise ValueError("Invalid source page")
                data["page"] = chunk.page
            if chunk.text is not None and self._settings.source_proof_key is not None:
                data["source_proof"] = self._source_proof(point_id, chunk.text, chunk.page, None)
            vector: dict[str, models.Vector] = {"dense": self._dense(chunk.dense)}
            if self.sparse_profile_id is not None:
                if not isinstance(chunk.sparse, SparseEncoding) or not chunk.sparse.indices or chunk.text is None:
                    raise ValueError("A hybrid point requires dense and sparse vectors and source text")
                vector["sparse"] = models.SparseVector(indices=list(chunk.sparse.indices), values=list(chunk.sparse.values))
            elif chunk.sparse is not None:
                raise ValueError("Sparse vectors require a hybrid collection")
            points.append(models.PointStruct(id=point_id, vector=vector, payload=data))
        result = await self._request(self._client.upsert(self._settings.collection, points=points, wait=True))
        _completed(result)
        return tuple(str(point.id) for point in points)

    async def search(
        self, tenant: TenantScope, vector: Sequence[float], *, top_k: int, scope: DocumentScope | None = None,
    ) -> tuple[DenseHit, ...]:
        self._require_ready()
        if type(top_k) is not int or not 1 <= top_k <= self._settings.max_top_k:
            raise ValueError("Search limit is outside the configured range")
        if scope is not None and (not isinstance(scope, DocumentScope) or tenant != scope.tenant):
            raise ValueError("Document scope does not match the tenant")
        response = await self._request(self._client.query_points(
            self._settings.collection, query=self._dense(vector), using="dense", limit=top_k,
            query_filter=self._search_filter(tenant, scope),
            with_payload=list(_Payload.model_fields), with_vectors=False,
        ))
        return self._hits(response, tenant, scope, top_k)

    async def search_hybrid(
        self, tenant: TenantScope, dense: Sequence[float], sparse: SparseEncoding, *, branch_limit: int,
    ) -> tuple[DenseHit, ...]:
        self._require_ready()
        if self.sparse_profile_id is None or not isinstance(sparse, SparseEncoding):
            raise QdrantSchemaMismatch("Hybrid search requires a configured sparse profile")
        if type(branch_limit) is not int or not 1 <= branch_limit <= min(20, self.page_limit):
            raise ValueError("Hybrid branch limit is outside the configured range")
        trusted = self._search_filter(tenant)
        prefetch = [models.Prefetch(query=self._dense(dense), using="dense", filter=trusted, limit=branch_limit)]
        if sparse.indices:
            prefetch.append(models.Prefetch(
                query=models.SparseVector(indices=list(sparse.indices), values=list(sparse.values)),
                using="sparse", filter=trusted, limit=branch_limit,
            ))
        # 取完整的有界候选并集，让本地同分排序不依赖服务端截断顺序。
        limit = branch_limit * len(prefetch)
        response = await self._request(self._client.query_points(
            self._settings.collection, prefetch=prefetch, query=models.RrfQuery(rrf=models.Rrf(k=_RRF_K)),
            limit=limit, query_filter=trusted, with_payload=list(_Payload.model_fields), with_vectors=False,
        ))
        return self._hits(response, tenant, None, limit)

    def _hits(
        self, response: models.QueryResponse, tenant: TenantScope, scope: DocumentScope | None, limit: int,
    ) -> tuple[DenseHit, ...]:
        if len(response.points) > limit or any(not math.isfinite(point.score) for point in response.points):
            raise QdrantUnavailable("Vector storage returned invalid search results")
        hits = tuple(DenseHit(self._ref(point, tenant, scope), point.score) for point in response.points)
        if any(f"{tenant.merchant_id}:{hit.ref.scope.document_id}" in self._settings.archived_documents for hit in hits):
            raise QdrantUnavailable("Vector storage returned an archived document")
        return hits

    def _verify_hybrid_vectors(self, point: models.Record) -> None:
        try:
            vectors = point.vector
            if not isinstance(vectors, dict) or set(vectors) != {"dense", "sparse"}:
                raise ValueError("Missing hybrid vector")
            dense, sparse = vectors["dense"], vectors["sparse"]
            if not isinstance(dense, list) or not isinstance(sparse, models.SparseVector) or not sparse.indices:
                raise ValueError("Invalid hybrid vector")
            # SDK 也允许多向量列表，单向量的实际元素类型由 _dense 校验。
            self._dense(cast(list[float], dense))
            SparseEncoding(tuple(sparse.indices), tuple(sparse.values))
        except (ValueError, TypeError):
            raise QdrantUnavailable("Vector storage returned incomplete hybrid point evidence") from None

    async def _scroll(
        self, scope: DocumentScope, limit: int, *, point_id: str | None = None, offset: str | None = None,
        source: bool = False, verify_vectors: bool = False,
    ) -> tuple[list[models.Record], str | None]:
        match = self._conditions(scope.tenant, scope)
        if point_id is not None:
            match.append(models.HasIdCondition(has_id=[point_id]))
        points, next_offset = await self._request(self._client.scroll(
            self._settings.collection, scroll_filter=models.Filter(must=match),
            limit=limit, offset=offset, with_payload=list((_SourcePayload if source else _Payload).model_fields),
            with_vectors=["dense", "sparse"] if verify_vectors else False,
        ))
        if len(points) > limit or (point_id is not None and (next_offset is not None or any(p.id != point_id for p in points))):
            raise QdrantUnavailable("Vector storage returned invalid page results")
        try:
            if next_offset is not None:
                if not isinstance(next_offset, str):
                    raise ValueError("Invalid next page cursor")
                _canonical_point_id(next_offset)
        except ValueError:
            raise QdrantUnavailable("Vector storage returned an invalid page cursor") from None
        if verify_vectors:
            for point in points:
                self._verify_hybrid_vectors(point)
        return points, next_offset

    async def read_chunk(self, scope: DocumentScope, chunk_id: str) -> ChunkRef | None:
        self._require_ready()
        if not isinstance(scope, DocumentScope):
            raise ValueError("A trusted document scope is required")
        points, _ = await self._scroll(scope, 1, point_id=_canonical_point_id(chunk_id))
        return self._ref(points[0], scope.tenant, scope) if points else None

    async def read_source(self, scope: DocumentScope, chunk_id: str) -> ChunkSource | None:
        self._require_ready()
        if not isinstance(scope, DocumentScope) or self._settings.source_proof_key is None:
            raise QdrantSchemaMismatch("Knowledge source proof is not configured")
        if f"{scope.tenant.merchant_id}:{scope.document_id}" in self._settings.archived_documents:
            return None
        points, _ = await self._scroll(scope, 1, point_id=_canonical_point_id(chunk_id), source=True,
                                       verify_vectors=self.sparse_profile_id is not None)
        if not points:
            return None
        point = points[0]
        try:
            payload = _SourcePayload.model_validate(point.payload)
            if (
                not payload.text.strip() or len(payload.text.encode("utf-8")) > 3200 or "\x00" in payload.text
                or (payload.page is not None and not 1 <= payload.page <= 100)
                or (payload.heading is not None and len(payload.heading.encode("utf-8")) > 1024)
                or not re.fullmatch(r"[0-9a-f]{64}", payload.source_proof)
                or not hmac.compare_digest(payload.source_proof, self._source_proof(
                    chunk_id, payload.text, payload.page, payload.heading,
                ))
            ):
                raise ValueError("Invalid knowledge source")
        except ValueError:
            raise QdrantUnavailable("Vector storage returned unverifiable source evidence") from None
        point.payload = payload.model_dump(include=set(_Payload.model_fields))
        return ChunkSource(self._ref(point, scope.tenant, scope), payload.text, payload.page, payload.heading)

    async def list_chunks(
        self, scope: DocumentScope, *, limit: int, offset: str | None = None, verify_vectors: bool = False,
    ) -> tuple[tuple[ChunkRef, ...], str | None]:
        self._require_ready()
        if not isinstance(scope, DocumentScope) or type(limit) is not int or not 1 <= limit <= self._settings.max_top_k:
            raise ValueError("A scoped read within the page limit is required")
        points, cursor = await self._scroll(scope, limit, offset=None if offset is None else _canonical_point_id(offset),
                                            verify_vectors=verify_vectors)
        return tuple(self._ref(point, scope.tenant, scope) for point in points), cursor

    async def delete_attempt(self, scope: DocumentScope) -> None:
        self._require_ready()
        if not isinstance(scope, DocumentScope):
            raise ValueError("A trusted document scope is required")
        result = await self._request(self._client.delete(
            self._settings.collection, points_selector=models.Filter(must=self._conditions(scope.tenant, scope)),
            wait=True,
        ))
        _completed(result)


@asynccontextmanager
async def open_qdrant_store(settings: QdrantSettings | None) -> AsyncIterator[QdrantVectorStore | None]:
    if settings is None:
        yield None
        return
    client = AsyncQdrantClient(
        url=settings.url, api_key=settings.api_key, timeout=settings.timeout_seconds,
        prefer_grpc=False, check_compatibility=False, trust_env=False, follow_redirects=False,
    )
    store = QdrantVectorStore(client, settings)
    try:
        yield store
    except BaseException as error:
        try:
            await store._close()
        except QdrantUnavailable as close_error:
            error.add_note(str(close_error))
        raise
    else:
        await store._close()
