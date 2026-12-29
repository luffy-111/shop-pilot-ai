"""隔离 HTTP 验收的 Python 服务，使用真实入库路径和离线 Embedding HTTP 替身。"""

import asyncio
from contextlib import asynccontextmanager
from dataclasses import asdict, replace
from hashlib import sha256
import json
import math
import os
import socket
import sys
from time import perf_counter
from unittest.mock import patch
from uuid import uuid4

import httpx
import uvicorn
from batch05_chat_peer import Batch05Chat
from qdrant_client import AsyncQdrantClient, models

from app import main
from app.clients.qdrant_store import (
    ChunkVector, DocumentScope, QdrantSchemaMismatch, QdrantUnavailable, QdrantVectorStore, TenantScope, _Payload,
    _point_id, open_qdrant_store,
)
from app.clients.sparse_vectors import LexicalSparseEncoder
from app.core.qdrant_settings import QdrantSettings
from app.knowledge import http as knowledge_http
from app.knowledge.indexing import BATCH, DIMENSION, EMBEDDING_URL, MODEL, KnowledgeIndexer, QwenEmbedding
from app.knowledge.retrieval import KnowledgeRetrievalError
from app.knowledge.reranking import QwenReranker
from app.schemas import KNOWLEDGE_ACTION, P01Request
from app.transport.sse_transport import _StreamSession


QUALITY_CASES = {
    "退款规则": "returns.md",
    "ＳＫＵ－Ａ００７": "a-number.md",
    "P-208": "p-number.md",
    "缺货怎么补进库存": "inventory.md",
    "换货该怎么操作": "returns.md",
    "冷链温度追溯": "cold.md",
    "如何申报新能源汽车补贴": None,
}


def fixture_vector(text: str) -> list[float]:
    labels = ("退款", "a007", "p-208", "缺货", "冷链", "开票")
    groups = (("退换", "换货"), (), (), ("补货", "补进"), ("温度追溯",), ("发票",))
    normalized = text.casefold()
    group = next((i for i, (label, synonyms) in enumerate(zip(labels, groups, strict=True), 1)
                  if any(term in normalized for term in (label, *synonyms))), 0)
    return [float(i == group) for i in range(DIMENSION)]


@asynccontextmanager
async def qdrant_admin(settings: QdrantSettings):
    client = AsyncQdrantClient(url=settings.url, api_key=settings.api_key, check_compatibility=False,
                               trust_env=False, follow_redirects=False)
    try:
        yield client
    finally:
        await asyncio.wait_for(client.http.aclose(), timeout=settings.timeout_seconds)


async def verify_shared_document_id(store: QdrantVectorStore) -> None:
    first = TenantScope("9223372036854775805")
    second = TenantScope("9223372036854775806")
    doc = "9223372036854775807"
    a = DocumentScope(first, first.merchant_id, doc, 1, 1)
    b = DocumentScope(second, second.merchant_id, doc, 1, 1)
    vector = [1.0] + [0.0] * (DIMENSION - 1)
    text = "验收 SKU-431"
    sparse = LexicalSparseEncoder().encode(text) if store.sparse_profile_id else None
    id_a, = await store.upsert(a, [ChunkVector(0, vector, text, sparse=sparse)])
    id_b, = await store.upsert(b, [ChunkVector(0, vector, text, sparse=sparse)])
    assert id_a != id_b
    assert [hit.ref.chunk_id for hit in await store.search(first, vector, top_k=2)] == [id_a]
    assert [hit.ref.chunk_id for hit in await store.search(second, vector, top_k=2)] == [id_b]
    if sparse is not None:
        for tenant, expected in ((first, id_a), (second, id_b)):
            hit, = await store.search_hybrid(tenant, vector, sparse, branch_limit=2)
            assert hit.ref.chunk_id == expected and abs(hit.score - 2 / 60) < 1e-7
            dense_only, = await store.search_hybrid(tenant, vector, LexicalSparseEncoder().encode("?!"), branch_limit=2)
            assert dense_only.ref.chunk_id == expected and abs(dense_only.score - 1 / 60) < 1e-7
    assert await store.read_chunk(a, id_b) is None
    assert await store.read_chunk(b, id_a) is None
    await store.delete_attempt(a)
    assert await store.read_chunk(a, id_a) is None
    assert await store.read_chunk(b, id_b) is not None
    await store.delete_attempt(b)
    assert await store.read_chunk(b, id_b) is None


async def retrieve(command, admin, settings):
    state = main.app.state
    ctx = await state.p01_client.fetch_context(
        P01Request(purpose="CHAT", execution_id=command["execution"], conversation_id=command["conversation"]),
        grant=command["grant"], request_id=command["trace"],
    )
    retriever = state.knowledge_retriever
    scenario = command["case"]
    authority, store = retriever._authority, retriever._store
    reads = p05_calls = 0
    rerank_calls = 0
    changed_source = None
    request_sizes = []
    entered = asyncio.Event()
    validate, read_source = authority.validate, store.read_source

    async def observed_p05(candidates, **options):
        nonlocal p05_calls
        p05_calls += 1
        request_sizes.append(len(candidates))
        return await validate(candidates, **options)

    async def observed_source(*args):
        nonlocal reads
        source = await read_source(*args)
        reads += 1
        if scenario == "barrier":
            print("source-read", flush=True)
            assert (await asyncio.to_thread(sys.stdin.readline)).strip() == "resume-evidence"
        if scenario == "cancel":
            entered.set()
            await asyncio.Future()
        return source

    def p05_error(request):
        if scenario == "p05-timeout":
            raise httpx.ReadTimeout("synthetic P05 timeout", request=request)
        if scenario == "p05-503":
            return httpx.Response(503)
        return httpx.Response(200, json={"code": "OK", "data": {"allowed": []}},
                              headers={"X-Request-ID": ctx.requestId})

    async def disconnected(*_args, **_kwargs):
        raise httpx.ConnectError("synthetic Qdrant disconnect")

    original_rank = retriever._reranker.rank if retriever._reranker else None

    async def observed_rank(query, texts):
        nonlocal rerank_calls, changed_source
        rerank_calls += 1
        assert original_rank and p05_calls == 2 and reads == len(texts)
        if scenario in {"rerank-duplicate", "rerank-range", "rerank-missing", "rerank-score", "rerank-timeout"}:
            query = scenario
        result = await original_rank(query, texts)
        if scenario.startswith("rerank-barrier"):
            print("rerank-scored", flush=True)
            message = (await asyncio.to_thread(sys.stdin.readline)).strip().split()
            assert message[0] == "resume-rerank"
            if scenario == "rerank-barrier-source":
                changed_source, = await admin.retrieve(settings.collection, [message[1]], with_payload=True)
                await admin.set_payload(settings.collection, {"text": "tampered during rerank"}, [message[1]], wait=True)
        return result

    async with _p05_fault_client(scenario, authority, p05_error):
        with (
            patch.object(authority, "validate", observed_p05),
            patch.object(store, "read_source", observed_source),
            patch.object(store._client, "query_points",
                         disconnected if scenario == "storage-failure" else store._client.query_points),
            patch.object(retriever._reranker, "rank", observed_rank) if original_rank else patch.object(retriever, "_reranker", None),
        ):
            try:
                query = "illegal-query-vector" if scenario == "illegal-vector" else (
                    "synthetic retrieval SKU-431" if settings.sparse_profile_id else "synthetic retrieval"
                )
                call = retriever.search(query, context=ctx, grant=command["grant"])
                if scenario == "cancel":
                    task = asyncio.create_task(call)
                    try:
                        await asyncio.wait_for(entered.wait(), 8)
                    finally:
                        task.cancel()
                    await task
                    raise AssertionError("Expected cancellation")
                hits = await call
                result = {"status": "OK", "hits": [
                    {**asdict(hit.source), "score": hit.score,
                     "text_sha256": sha256(hit.text.encode()).hexdigest()} for hit in hits
                ]}
            except asyncio.CancelledError:
                if scenario != "cancel":
                    raise
                result = {"status": "CANCELLED"}
            except KnowledgeRetrievalError as failure:
                result = {"status": failure.code}
            except QdrantUnavailable:
                result = {"status": "MILVUS_UNAVAILABLE"}
            finally:
                if changed_source is not None:
                    await admin.overwrite_payload(settings.collection, changed_source.payload, [changed_source.id], wait=True)
    print(json.dumps({**result, "merchant_id": ctx.merchant_id,
                      "knowledge_action": KNOWLEDGE_ACTION in ctx.allowed_actions, "p05_calls": p05_calls,
                      "p05_request_sizes": request_sizes, "source_reads": reads, "rerank_calls": rerank_calls}), flush=True)


@asynccontextmanager
async def _p05_fault_client(scenario, authority, handler):
    if not scenario.startswith("p05-"):
        yield
        return
    async with httpx.AsyncClient(base_url="http://127.0.0.1", transport=httpx.MockTransport(handler)) as client:
        with patch.object(authority, "_client", client):
            yield
    assert client.is_closed


async def quality(command):
    state = main.app.state
    ctx = await state.p01_client.fetch_context(
        P01Request(purpose="CHAT", execution_id=command["execution"], conversation_id=command["conversation"]),
        grant=command["grant"], request_id=command["trace"],
    )
    lookup = state.knowledge_retriever
    store = lookup._store
    encoder = LexicalSparseEncoder()

    async def dense_only(tenant, dense, _sparse, *, branch_limit):
        return await store.search(tenant, dense, top_k=branch_limit)

    async def sparse_only(tenant, _dense, sparse, *, branch_limit):
        if not sparse.indices:
            return ()
        response = await store._request(store._client.query_points(
            store._settings.collection, using="sparse", limit=branch_limit,
            query=models.SparseVector(indices=list(sparse.indices), values=list(sparse.values)),
            query_filter=models.Filter(must=store._conditions(tenant)),
            with_payload=list(_Payload.model_fields), with_vectors=False,
        ))
        return store._hits(response, tenant, None, branch_limit)

    report = {}
    for name, recall in (("dense", dense_only), ("sparse", sparse_only),
                         ("rrf", store.search_hybrid), ("rerank", store.search_hybrid)):
        if name != command["variant"]:
            continue
        rows = []
        returned = evidence_ok = 0
        with (patch.object(store, "search_hybrid", recall),
              patch.object(lookup, "_reranker", lookup._reranker if name == "rerank" else None)):
            for query, expected in QUALITY_CASES.items():
                start = perf_counter()
                hits = await lookup.search(query, context=ctx, grant=command["grant"], top_k=3)
                elapsed_ms = (perf_counter() - start) * 1000
                names = [item.source.original_filename for item in hits]
                for item in hits:
                    returned += 1
                    proof = command["documents"].get(item.source.original_filename)
                    evidence_ok += int(proof == sha256(item.text.encode()).hexdigest()
                                       and item.source.index_config_id == store.index_config_id
                                       and item.source.index_attempt == 1 and item.source.page is None)
                rows.append({"query": query, "gold": expected, "hits": names, "ms": elapsed_ms,
                             "rank": names.index(expected) + 1 if expected in names else None})
                print(f"{name}:{len(rows)}", flush=True)
        positives = [row for row in rows if row["gold"] is not None]
        assert returned == evidence_ok and returned > 0
        report[name] = {"recall_at_3": sum(row["rank"] is not None for row in positives) / len(positives),
                        "mrr_at_3": sum(1 / (row["rank"] or math.inf) for row in positives) / len(positives),
                        "top_1": sum(row["rank"] == 1 for row in positives) / len(positives),
                        "source_valid": evidence_ok, "returned": returned,
                        "p95_ms": sorted(row["ms"] for row in rows)[math.ceil(.95 * len(rows)) - 1],
                        "no_relevant_returned": len(rows[-1]["hits"]), "samples": rows}
    assert encoder.encode("ＳＫＵ－Ａ００７") == encoder.encode("sku-a007")
    print(json.dumps(report), flush=True)


async def run():
    settings = QdrantSettings.from_env()
    assert settings and settings.api_key and settings.url == "http://127.0.0.1:6333"
    assert settings.collection.startswith(("shoppilot_b02_it_", "shoppilot_b03_it_", "shoppilot_b04_it_", "shoppilot_b05_it_"))
    rag_mode = os.getenv("BATCH05_RAG_MODE")
    assert bool(rag_mode) == settings.collection.startswith("shoppilot_b05_it_")
    chat = Batch05Chat(rag_mode) if rag_mode else None
    hybrid = settings.sparse_profile_id is not None
    assert settings.index_config_id == ("knowledge-hybrid-v1" if hybrid else settings.collection)
    release = asyncio.Event()
    batches: list[int] = []
    embedding_failure_served = False
    original_upsert = QdrantVectorStore.upsert
    original_index = KnowledgeIndexer._index
    registry = None
    p05_http = None
    rerank_http = None

    async def reply(request):
        nonlocal embedding_failure_served
        assert str(request.url) == EMBEDDING_URL and request.method == "POST"
        body = json.loads(request.content)
        assert body["model"] == MODEL and body["dimensions"] == DIMENSION
        assert body["encoding_format"] == "float" and 1 <= len(body["input"]) <= BATCH
        batches.append(len(body["input"]))
        if body["input"] == ["illegal-query-vector"]:
            return httpx.Response(200, json={"model": MODEL, "data": [{"index": 0, "embedding": [1.0]}]})
        if body["input"][0].startswith("observe-processing") and not release.is_set():
            print("processing", flush=True)
            await asyncio.wait_for(release.wait(), timeout=12)
        if body["input"][0].startswith("embedding-failure") and not embedding_failure_served:
            embedding_failure_served = True
            return httpx.Response(503)
        return httpx.Response(200, json={
            "model": MODEL,
            "data": [{"index": i, "embedding": fixture_vector(body["input"][i]) if hybrid else
                       [1.0] + [0.0] * (DIMENSION - 1)}
                     for i in reversed(range(len(body["input"])))],
        })

    async def upsert(store, scope, chunks):
        if chunks[0].text.startswith("qdrant-failure"):
            raise QdrantUnavailable("验收注入写入不可用")
        if chunks[0].text.startswith("partial-points") and scope.index_attempt == 1:
            assert len(chunks) > 1
            await original_upsert(store, scope, chunks[:1])
            return tuple(_point_id(scope, settings.index_config_id, i) for i in range(len(chunks)))
        ids = await original_upsert(store, scope, chunks)
        if hybrid and chunks[0].text.startswith("partial-sparse"):
            await admin.delete_vectors(settings.collection, ["sparse"], [ids[0]], wait=True)
        return ids

    def rerank_response(request):
        body = json.loads(request.content)
        assert body["model"] == "qwen3-rerank" and body["top_n"] == len(body["documents"])
        assert body["documents"] and all("private tenants only" not in text for text in body["documents"])
        results = [{"index": index, "relevance_score": 0.98} for index, _ in enumerate(body["documents"])]
        if body["query"] in QUALITY_CASES:
            terms = set(LexicalSparseEncoder().encode(body["query"]).indices)
            for result, text in zip(results, body["documents"], strict=True):
                overlap = terms.intersection(LexicalSparseEncoder().encode(text).indices)
                result["relevance_score"] = min(1.0, 0.1 * len(overlap) + 0.4 * (fixture_vector(text) == fixture_vector(body["query"])))
        match body["query"]:
            case "rerank-duplicate":
                results.append(results[0])
            case "rerank-range":
                results[0]["index"] = len(results)
            case "rerank-missing":
                results.pop()
            case "rerank-score":
                results[0]["relevance_score"] = 1.1
            case "rerank-timeout":
                raise httpx.ReadTimeout("synthetic reranker timeout", request=request)
        return httpx.Response(200, json={"id": "synthetic-ranking", "object": "list", "model": "qwen3-rerank",
                                         "results": results})

    async def index(indexer, context, scope):
        path = indexer.root / context.storage_key
        raw = path.read_bytes()
        if not raw.startswith(b"digest-mismatch"):
            return await original_index(indexer, context, scope)
        path.write_bytes(b"D" + raw[1:])
        try:
            return await original_index(indexer, context, scope)
        finally:
            path.write_bytes(raw)

    class Server(uvicorn.Server):
        async def startup(self, sockets=None):
            nonlocal registry, p05_http, rerank_http
            await super().startup(sockets)
            if self.started:
                registry = main.app.state.execution_registry
                if settings.source_proof_key is not None:
                    p05_http = main.app.state.knowledge_retriever._authority._client
                    reranker = main.app.state.knowledge_retriever._reranker
                    rerank_http = reranker._client if reranker else None
                print("ready", flush=True)

    async def control(server, store, admin):
        snapshots = {}
        try:
            while command := (await asyncio.to_thread(sys.stdin.readline)).strip():
                if command == "release":
                    release.set()
                elif command == "batches":
                    print(",".join(map(str, batches)), flush=True)
                elif command == "rag-usage":
                    assert chat is not None
                    print(json.dumps(chat.usage()), flush=True)
                elif command == "release-rag":
                    assert chat is not None and not chat.live
                    chat.release.set()
                elif command.startswith("retrieve "):
                    await retrieve(json.loads(command.removeprefix("retrieve ")), admin, settings)
                elif command.startswith("quality "):
                    assert hybrid
                    await quality(json.loads(command.removeprefix("quality ")))
                elif command.startswith("tamper "):
                    _, ident, field = command.split()
                    assert settings.collection.startswith(("shoppilot_b03_it_", "shoppilot_b04_it_", "shoppilot_b05_it_"))
                    point, = await admin.retrieve(settings.collection, [ident], with_payload=True, with_vectors=True)
                    assert point.id == ident and point.payload is not None
                    if field == "restore":
                        await admin.overwrite_payload(settings.collection, snapshots.pop(ident), [ident], wait=True)
                    elif field == "bad-id":
                        new_id = str(uuid4())
                        await admin.upsert(settings.collection, [models.PointStruct(
                            id=new_id, vector=point.vector, payload=point.payload,
                        )], wait=True)
                        print(new_id, flush=True)
                        continue
                    else:
                        assert field in {"text", "page", "source_proof"}
                        snapshots[ident] = point.payload
                        if field == "source_proof":
                            await admin.delete_payload(settings.collection, [field], [ident], wait=True)
                        else:
                            await admin.set_payload(settings.collection, {field: 99 if field == "page" else "forged"},
                                                    [ident], wait=True)
                    print("ok", flush=True)
                elif command.startswith("delete-point "):
                    assert settings.collection.startswith(("shoppilot_b03_it_", "shoppilot_b04_it_", "shoppilot_b05_it_"))
                    await admin.delete(settings.collection,
                                       models.PointIdsList(points=[command.split()[1]]), wait=True)
                    print("ok", flush=True)
                elif command.startswith("historical "):
                    _, merchant, document = command.split()
                    assert settings.collection.startswith(("shoppilot_b03_it_", "shoppilot_b04_it_"))
                    scope = DocumentScope(TenantScope(merchant), merchant, document, 1, 1)
                    signed_new, = await store.upsert(replace(scope, index_attempt=2), [
                        ChunkVector(0, [1.0] + [0.0] * (DIMENSION - 1), "future attempt",
                                    sparse=LexicalSparseEncoder().encode("future attempt") if hybrid else None),
                    ])
                    print(signed_new, flush=True)
                else:
                    operation, merchant, document, attempt = command.split()
                    assert operation == "points"
                    scope = DocumentScope(TenantScope(merchant), merchant, document, 1, int(attempt))
                    points, cursor = await store.list_chunks(scope, limit=store.page_limit)
                    assert cursor is None
                    for point in points:
                        assert await store.read_chunk(scope, point.chunk_id) == point
                    expected = {_point_id(scope, settings.index_config_id, ordinal) for ordinal in range(len(points))}
                    assert {point.chunk_id for point in points} == expected
                    print(",".join(sorted(point.chunk_id for point in points)), flush=True)
        finally:
            server.should_exit = True

    async with qdrant_admin(settings) as admin:
        assert (await admin.info()).version == "1.20.2"
        assert not await admin.collection_exists(settings.collection)
        try:
            with socket.socket() as listener:
                listener.bind(("127.0.0.1", 0))
                listener.listen()
                print(listener.getsockname()[1], flush=True)
                origin = (await asyncio.to_thread(sys.stdin.readline)).strip()
                assert origin.startswith("http://127.0.0.1:")
                os.environ["JAVA_INTERNAL_BASE_URL"] = origin
                async with (
                    open_qdrant_store(settings) as store,
                    httpx.AsyncClient(transport=httpx.MockTransport(reply)) as embedding,
                    httpx.AsyncClient(transport=httpx.MockTransport(rerank_response)) as ranking,
                ):
                    assert store is not None
                    await store.prepare_collection(provision=True)
                    await verify_shared_document_id(store)
                    if hybrid:
                        async with open_qdrant_store(replace(settings, sparse_profile_id="wrong-profile")) as mismatched:
                            assert mismatched is not None
                            try:
                                await mismatched.prepare_collection()
                            except QdrantSchemaMismatch:
                                pass
                            else:
                                raise AssertionError("Accepted a mismatched sparse profile")
                    server = Server(uvicorn.Config(main.app, lifespan="on", access_log=False, log_level="error"))
                    original_output = _StreamSession.output_real

                    async def gated_output(session, computed):
                        knowledge = computed.result.knowledge
                        if chat is not None and not chat.live and knowledge is not None and knowledge.query == "提交前失效":
                            await chat.pause("finish-wait")
                        await original_output(session, computed)

                    with (
                        patch.object(knowledge_http, "QwenEmbedding", lambda _client, key: QwenEmbedding(embedding, key)),
                        patch.object(knowledge_http, "QwenReranker",
                                     lambda _client, key, *, model: QwenReranker(ranking, key, model=model)),
                        patch.object(QdrantVectorStore, "upsert", upsert),
                        patch.object(KnowledgeIndexer, "_index", index),
                        patch.object(main, "QwenProvider", chat.provider if chat is not None else main.QwenProvider),
                        patch.object(_StreamSession, "output_real", gated_output),
                    ):
                        commands = asyncio.create_task(control(server, store, admin))
                        await server.serve(sockets=[listener])
                        await commands
                    assert registry is not None and not server.server_state.connections and not server.server_state.tasks
                    report = await registry.shutdown_report()
                    assert report.active_slots == report.pending_tasks == report.unconfirmed_resources == 0
                    if p05_http is not None:
                        assert p05_http.is_closed and not hasattr(main.app.state, "knowledge_retriever")
                assert embedding.is_closed and ranking.is_closed
                if os.getenv("KNOWLEDGE_RERANK_ENABLED") == "true":
                    assert rerank_http is ranking and rerank_http.is_closed
                else:
                    assert rerank_http is None
        finally:
            if await admin.collection_exists(settings.collection):
                assert await admin.delete_collection(settings.collection)
            assert not await admin.collection_exists(settings.collection)
    print("closed registry=0/0/0 qdrant_collection_deleted=true shared_document_id_isolated=true", flush=True)


if __name__ == "__main__":
    asyncio.run(run())
