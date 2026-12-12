import asyncio
import json
from dataclasses import replace

import httpx
import pytest
from fastapi import FastAPI
from qdrant_client import models
from qdrant_client.hybrid.fusion import reciprocal_rank_fusion
from starlette.routing import Route
from test_knowledge_index import KEY, REQUEST_ID
from test_knowledge_index import context as index_context
from test_knowledge_index import embedding_reply as index_embedding
from test_knowledge_retrieval import AUTH, GRANT, VECTOR, context, decision, embedding_reply, reply
from test_qdrant_store import SETTINGS, QdrantRestDouble

from app.clients.qdrant_store import ChunkVector, DocumentScope, QdrantSchemaMismatch, QdrantUnavailable, TenantScope, open_qdrant_store
from app.clients.sparse_vectors import SparseEncoding
from app.core.internal_auth import InternalServiceAuth
from app.core.settings import ConfigurationError, Settings
from app.knowledge.http import PATH, IndexEndpoint, knowledge_lifespan
from app.knowledge.indexing import KnowledgeIndexer, QwenEmbedding
from app.knowledge.reranking import QwenReranker, Relevance, RerankingUnavailable
from app.knowledge.retrieval import DenseKnowledgeRetriever, KnowledgeRetrievalError, P05Client

HYBRID = replace(SETTINGS, dense_size=1024, index_config_id="hybrid-test-v1",
                 sparse_profile_id="test-terms-v1", source_proof_key="a" * 43)
EMPTY = SparseEncoding((), ())
TERMS = SparseEncoding((2, 7), (1., 2.))
A = DocumentScope(TenantScope("101"), "101", "25", 1, 2)
B = DocumentScope(TenantScope("202"), "202", "25", 1, 2)


class FixtureEncoder:
    profile_id = "test-terms-v1"

    def encode(self, text):
        return EMPTY if text == "no lexical terms" else TERMS


class HybridRestDouble(QdrantRestDouble):
    def __init__(self, monkeypatch):
        super().__init__(monkeypatch)
        self.branches = []
        self.abort = False
        self.forged = None

    def handle(self, request):
        body = json.loads(request.content) if request.content else {}
        if not body.get("prefetch"):
            return super().handle(request)
        path = request.url.path
        self.calls.append((request.method, path, body, dict(request.url.params)))
        assert path.endswith("/points/query")
        assert request.headers["api-key"] == "unit-only"
        assert body["query"] == {"rrf": {"k": 60}}
        assert body["with_vector"] is False and "text" not in body["with_payload"]
        if self.abort:
            return httpx.Response(503)
        result = []
        for branch, prefetch in zip(self.branches, body["prefetch"], strict=True):
            assert prefetch["filter"] == body["filter"]
            scoped = {point["id"] for point in self._filtered(prefetch["filter"])}
            result.append([
                models.ScoredPoint(id=ident, version=0, score=raw,
                                   payload={key: self.points[ident]["payload"][key] for key in body["with_payload"]})
                for ident, raw in branch if ident in scoped
            ][:prefetch["limit"]])
        merged = reciprocal_rank_fusion(result, limit=body["limit"], ranking_constant_k=body["query"]["rrf"]["k"])
        if self.forged:
            merged[0].payload = self.points[self.forged]["payload"]
        return httpx.Response(200, json={"result": {"points": [hit.model_dump(mode="json") for hit in merged]},
                                         "status": "ok", "time": 0.001})


@pytest.mark.parametrize(("indices", "values"), [
    ((True,), (1.,)), ((-1,), (1.,)), ((2**32,), (1.,)), ((3, 2), (1., 2.)),
    ((2, 2), (1., 2.)), ((2,), ()), ((2,), (float("nan"),)), ((2,), (float("inf"),)),
    ((2,), (0.,)), ((2,), (10**1000,)), (tuple(range(257)), (1.,) * 257),
])
def test_sparse_encoding_rejects_unbounded_or_invalid_vectors(indices, values):
    with pytest.raises(ValueError, match="Invalid sparse encoding"):
        SparseEncoding(indices, values)


@pytest.mark.parametrize("scenario", ["joint", "disjoint", "empty", "dense-only", "sparse-empty", "storage", "foreign", "duplicate", "archived"])
def test_native_rrf_wire_filters_math_and_limits(monkeypatch, scenario):
    qdrant = HybridRestDouble(monkeypatch)

    async def run():
        settings = replace(HYBRID, archived_documents=frozenset({"101:25"})) if scenario == "archived" else HYBRID
        async with open_qdrant_store(settings) as store:
            await store.prepare_collection(provision=True)
            chunks = [ChunkVector(i, VECTOR, f"合成 SKU-{i}", sparse=TERMS) for i in range(3)]
            point_a, point_b, point_c = await store.upsert(A, chunks)
            foreign, *_ = await store.upsert(B, chunks)
            assert qdrant.metadata["sparse_profile_id"] == FixtureEncoder.profile_id
            assert qdrant.points[point_a]["vector"]["sparse"] == {"indices": [2, 7], "values": [1.0, 2.0]}
            dense = [(foreign, 1000), (point_a, 0.9), (point_b, 0.7)]
            sparse = [(foreign, 8e5), (point_b, 130), (point_c, 3)]
            expected = {point_b: 1 / 60 + 1 / 61, point_a: 1 / 60, point_c: 1 / 61}
            if scenario == "disjoint":
                sparse = [(foreign, 8e5), (point_c, 999)]
                expected = {point_a: 1 / 60, point_b: 1 / 61, point_c: 1 / 60}
            if scenario == "empty":
                dense = sparse = []
                expected = {}
            if scenario == "archived":
                expected = {}
            if scenario in {"dense-only", "sparse-empty"}:
                sparse = []
                expected = {point_a: 1 / 60, point_b: 1 / 61}
            qdrant.branches = [dense] if scenario == "dense-only" else [dense, sparse]
            if scenario == "storage":
                qdrant.abort = True
            if scenario == "foreign":
                qdrant.forged = foreign
            if scenario == "duplicate":
                # 依赖反常重复项仍不扩大 P05 或返回范围，检索层再做稳定去重。
                qdrant.branches[0] = [*dense[:2], dense[1]]
                expected = {point_a: 1 / 60 + 1 / 61, point_b: 1 / 60, point_c: 1 / 61}
            with pytest.raises(ValueError):
                await store.search_hybrid(A.tenant, VECTOR, TERMS, branch_limit=21)
            if scenario in {"storage", "foreign"}:
                with pytest.raises(QdrantUnavailable):
                    await store.search_hybrid(A.tenant, VECTOR, TERMS, branch_limit=2)
            else:
                result = await store.search_hybrid(A.tenant, VECTOR, EMPTY if scenario == "dense-only" else TERMS, branch_limit=2)
                assert {hit.ref.chunk_id: hit.score for hit in result} == pytest.approx(expected)
            body = next(body for _, path, body, _ in qdrant.calls if path.endswith("/query"))
            assert body["limit"] == (2 if scenario == "dense-only" else 4)
            assert body["filter"]["must"] == [
                {"key": "merchant_id", "match": {"value": "101"}},
                {"key": "index_config_id", "match": {"value": HYBRID.index_config_id}},
            ]
            if scenario == "archived":
                blocked = [{"key": "document_id", "match": {"any": ["25"]}}]
                assert body["filter"]["must_not"] == blocked
                assert all(branch["filter"]["must_not"] == blocked for branch in body["prefetch"])
            assert [branch["using"] for branch in body["prefetch"]] == (
                ["dense"] if scenario == "dense-only" else ["dense", "sparse"]
            )
        assert qdrant.closed == 1

    asyncio.run(run())


def test_hybrid_refuses_dense_collection_before_schema_mutations(monkeypatch):
    qdrant = HybridRestDouble(monkeypatch)

    async def run():
        async with open_qdrant_store(replace(HYBRID, sparse_profile_id=None)) as dense:
            await dense.prepare_collection(provision=True)
        original_calls = len(qdrant.calls)
        async with open_qdrant_store(HYBRID) as hybrid:
            with pytest.raises(QdrantSchemaMismatch):
                await hybrid.prepare_collection(provision=True)
        assert all(entry[0] == "GET" for entry in qdrant.calls[original_calls:])

    asyncio.run(run())


@pytest.mark.parametrize("error", [None, "sparse", "empty", "partial", "late-encoder"])
def test_j02_hybrid_ready_requires_both_vectors_and_current_attempt(monkeypatch, tmp_path, error):
    class IndexDouble(HybridRestDouble):
        def handle(self, request):
            response = super().handle(request)
            if error == "partial" and request.url.path.endswith("/points"):
                for point in self.points.values():
                    point["vector"].pop("sparse")
            return response

    qdrant = IndexDouble(monkeypatch)
    raw = ("中" * 6300 if error == "late-encoder" else "同一合成文档包含 SKU-734。").encode()
    (tmp_path / KEY).write_bytes(raw)
    legacy_context = index_context(raw, attempt=2, cleanup=1)
    profile = legacy_context.index_config.model_copy(update={"index_config_id": HYBRID.index_config_id})
    ctx = legacy_context.model_copy(update={"index_config": profile})
    auth = InternalServiceAuth(Settings("python-key", "java-key", "https://java.invalid"))

    class Encoder(FixtureEncoder):
        counts = 0

        def encode(self, text):
            self.counts += 1
            if error == "sparse" or (error == "late-encoder" and self.counts > 8):
                raise ValueError("fixture encoding rejected")
            return EMPTY if error == "empty" else super().encode(text)

    def java(request):
        return httpx.Response(200, headers={"X-Request-ID": REQUEST_ID}, json={
            "code": "OK", "message": "ok", "data": ctx.model_dump(mode="json"),
            "requestId": REQUEST_ID, "timestamp": ctx.deadline_at,
        })

    async def run():
        async with (
            open_qdrant_store(HYBRID) as store,
            httpx.AsyncClient(base_url="https://java.invalid", transport=httpx.MockTransport(java)) as p01,
            httpx.AsyncClient(transport=httpx.MockTransport(index_embedding)) as vendor,
        ):
            await store.prepare_collection(provision=True)
            if error != "partial":
                await store.upsert(replace(A, index_attempt=1), [ChunkVector(0, VECTOR, "old", sparse=TERMS)])
                await store.upsert(replace(B, index_attempt=1), [ChunkVector(0, VECTOR, "other", sparse=TERMS)])
            indexer = KnowledgeIndexer(tmp_path.resolve(), profile, store, QwenEmbedding(vendor, "offline"),
                                       sparse_encoder=Encoder())
            app = FastAPI()
            app.router.routes.append(Route(PATH, IndexEndpoint(p01, auth, indexer).handle, methods=["POST"]))
            async with httpx.AsyncClient(base_url="http://j02", transport=httpx.ASGITransport(app=app)) as client:
                result = await client.post(PATH, headers={
                    "X-Service-Key": "java-key", "X-Execution-Grant": "a" * 43, "X-Request-ID": REQUEST_ID,
                }, json={"document_id": "25", "index_attempt": 2, "deadline_at": ctx.deadline_at})
            if error is None:
                assert result.status_code == 200 and result.json()["data"]["index_status"] == "READY"
                assert all(set(point["vector"]) == {"dense", "sparse"} for point in qdrant.points.values())
            else:
                assert result.json()["code"] == ("MILVUS_UNAVAILABLE" if error == "partial" else "EMBEDDING_FAILED")
                assert "index_status" not in result.json()["data"]
                assert result.json()["data"]["write_stopped"] is (error != "partial")
                if error == "late-encoder":
                    assert all(p["payload"]["merchant_id"] != "101" for p in qdrant.points.values())
                    assert sum(path.endswith("/points/delete") for _, path, _, _ in qdrant.calls) == 2
            assert all((p["payload"]["merchant_id"], p["payload"]["index_attempt"]) != ("101", 1)
                       for p in qdrant.points.values())
            if error != "partial":
                assert any(p["payload"]["merchant_id"] == "202" for p in qdrant.points.values())

    asyncio.run(run())


@pytest.mark.parametrize("scenario", ["stable", "intersection", "rrf", "revoked", "attempt", "config", "source", "forged-source",
                                      "last-p05", "provider-error", "bad-ranking", "cancel", "legacy-point"])
def test_hybrid_rerank_checks_p05_and_source_before_and_after_provider(monkeypatch, scenario):
    qdrant = HybridRestDouble(monkeypatch)
    calls = []
    presentations = []
    entered = asyncio.Event()
    provider_closed = False

    async def run():
        nonlocal provider_closed
        async with open_qdrant_store(HYBRID) as store:
            await store.prepare_collection(provision=True)
            pending, authorized = await store.upsert(A, [
                ChunkVector(0, VECTOR, "approved evidence A", sparse=TERMS),
                ChunkVector(1, VECTOR, "approved evidence B", sparse=TERMS),
            ])
            old, = await store.upsert(replace(A, index_attempt=1), [ChunkVector(0, VECTOR, "old evidence", sparse=TERMS)])
            foreign, = await store.upsert(B, [ChunkVector(0, VECTOR, "private tenant evidence", sparse=TERMS)])
            qdrant.branches = [
                [(foreign, 0.99), (pending, 0.9), (old, 0.8), (authorized, 0.2)],
                [(authorized, 1000), (pending, 33)],
            ]
            if scenario == "legacy-point":
                del qdrant.points[pending]["vector"]["sparse"]

            def p05(request):
                candidates = json.loads(request.content)["candidates"]
                invocation = len(calls) + 1
                ids = {item["chunk_id"] for item in candidates}
                calls.append(ids)
                admitted = {pending, authorized}
                if invocation >= 3 and scenario == "revoked" or invocation == 4 and scenario == "last-p05":
                    admitted.remove(pending)
                response = decision(request, admitted, config=HYBRID.index_config_id)
                if invocation >= 3 and scenario in {"attempt", "config"}:
                    for item in response["data"]["allowed"]:
                        if item["chunk_id"] == pending:
                            item["index_attempt" if scenario == "attempt" else "index_config_id"] = (
                                3 if scenario == "attempt" else "next-profile"
                            )
                return reply(response)

            class RerankerDouble:
                async def rank(self, query, documents):
                    nonlocal provider_closed
                    presentations.append(list(documents))
                    assert query == "query" and len(calls) == 2
                    assert set(documents) == {"approved evidence A", "approved evidence B"}
                    if scenario == "cancel":
                        entered.set()
                        try:
                            await asyncio.Future()
                        finally:
                            provider_closed = True
                    if scenario == "source":
                        await store.upsert(A, [ChunkVector(0, VECTOR, "new valid source", sparse=TERMS)])
                    if scenario == "forged-source":
                        qdrant.points[pending]["payload"]["text"] = "forged after P05"
                    if scenario == "provider-error":
                        raise RerankingUnavailable()
                    if scenario == "bad-ranking":
                        return [Relevance(0, 0.8), Relevance(0, 0.1)]
                    return [Relevance(i, 0.8 if scenario == "stable" or text.endswith("A") else 0.4)
                            for i, text in enumerate(documents)]

            async with (
                httpx.AsyncClient(transport=httpx.MockTransport(embedding_reply)) as vendor,
                httpx.AsyncClient(base_url="https://java.invalid", transport=httpx.MockTransport(p05)) as java,
            ):
                lookup = DenseKnowledgeRetriever(store, QwenEmbedding(vendor, "offline"), P05Client(java, AUTH),
                                                 sparse_encoder=FixtureEncoder(),
                                                 reranker=None if scenario == "rrf" else RerankerDouble())
                params = {"context": context(), "grant": GRANT, "top_k": 2}
                if scenario == "rrf":
                    params["top_k"] = 1
                    hits = await lookup.search("query", **params)
                    assert [hit.source.chunk_id for hit in hits] == [pending]
                    assert hits[0].score == pytest.approx(1 / 60 + 1 / 61)
                    assert len(calls) == 2 and presentations == []
                elif scenario == "cancel":
                    task = asyncio.create_task(lookup.search("query", **params))
                    await asyncio.wait_for(entered.wait(), 2)
                    task.cancel()
                    with pytest.raises(asyncio.CancelledError):
                        await task
                    assert len(calls) == 2 and provider_closed
                elif scenario in {"provider-error", "bad-ranking"}:
                    with pytest.raises(KnowledgeRetrievalError, match="RERANK_UNAVAILABLE"):
                        await lookup.search("query", **params)
                    assert len(calls) == 2
                elif scenario in {"legacy-point", "forged-source"}:
                    with pytest.raises(QdrantUnavailable):
                        await lookup.search("query", **params)
                    assert (len(calls), len(presentations)) == ((1, 0) if scenario == "legacy-point" else (3, 1))
                else:
                    hits = await lookup.search("query", **params)
                    assert len(calls) == 4
                    expected = ([pending, authorized] if scenario == "intersection" else
                                sorted([pending, authorized]) if scenario == "stable" else [authorized])
                    assert [hit.source.chunk_id for hit in hits] == expected
                    assert {hit.text for hit in hits} <= {"approved evidence A", "approved evidence B"}
                assert all(foreign not in approved for approved in calls)
                assert old in calls[0] and all(old not in approved for approved in calls[1:])
        assert qdrant.closed == 1

    asyncio.run(run())


def test_enabled_unapproved_provider_fails_before_creating_clients(monkeypatch, tmp_path):
    for key, value in {
        "KNOWLEDGE_INDEX_ENABLED": "true", "KNOWLEDGE_STORAGE_ROOT": str(tmp_path),
        "KNOWLEDGE_EMBEDDING_API_KEY": "offline", "KNOWLEDGE_RERANK_ENABLED": "true",
        "QDRANT_ENABLED": "true", "QDRANT_URL": "https://qdrant.invalid",
        "QDRANT_COLLECTION": SETTINGS.collection, "QDRANT_INDEX_CONFIG_ID": HYBRID.index_config_id,
        "QDRANT_DENSE_SIZE": "1024", "KNOWLEDGE_SOURCE_PROOF_KEY": "a" * 43,
    }.items():
        monkeypatch.setenv(key, value)
    qdrant = HybridRestDouble(monkeypatch)
    app = FastAPI()
    config = Settings("p", "j", "https://java.invalid")

    async def run():
        with pytest.raises(ConfigurationError, match="approved hybrid or reranking"):
            async with knowledge_lifespan(app, config, AUTH):
                pytest.fail("unexpected ready state")
        assert not qdrant.calls

    asyncio.run(run())


def test_hybrid_and_reranker_share_application_lifespan(monkeypatch, tmp_path):
    for key, value in {
        "KNOWLEDGE_INDEX_ENABLED": "true", "KNOWLEDGE_STORAGE_ROOT": str(tmp_path),
        "KNOWLEDGE_EMBEDDING_API_KEY": "offline", "KNOWLEDGE_RERANK_ENABLED": "true",
        "KNOWLEDGE_HYBRID_ENABLED": "true", "QDRANT_SPARSE_PROFILE_ID": FixtureEncoder.profile_id,
        "QDRANT_ENABLED": "true", "QDRANT_URL": HYBRID.url, "QDRANT_API_KEY": "unit-only",
        "QDRANT_COLLECTION": HYBRID.collection, "QDRANT_INDEX_CONFIG_ID": HYBRID.index_config_id,
        "QDRANT_DENSE_SIZE": "1024", "KNOWLEDGE_SOURCE_PROOF_KEY": "a" * 43,
    }.items():
        monkeypatch.setenv(key, value)
    qdrant = HybridRestDouble(monkeypatch)
    app = FastAPI()
    config = Settings("p", "j", "https://java.invalid")
    clients = []

    def create_reranker(client):
        clients.append(client)
        return QwenReranker(client, "offline", model="qwen3-rerank")

    async def run():
        async with open_qdrant_store(HYBRID) as store:
            await store.prepare_collection(provision=True)
        async with knowledge_lifespan(app, config, AUTH, sparse_encoder=FixtureEncoder(),
                                     reranker_factory=create_reranker):
            assert isinstance(app.state.knowledge_retriever, DenseKnowledgeRetriever)
            assert any(route.path == PATH for route in app.routes)
            assert len(clients) == 1 and not clients[0].is_closed
        assert not hasattr(app.state, "knowledge_retriever")
        assert all(route.path != PATH for route in app.routes)
        assert clients[0].is_closed and qdrant.closed == 2

    asyncio.run(run())
