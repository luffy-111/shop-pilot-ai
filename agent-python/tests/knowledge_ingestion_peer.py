"""隔离 HTTP 验收的 Python 服务，使用真实入库路径和离线 Embedding HTTP 替身。"""

import asyncio
from contextlib import asynccontextmanager
import json
import os
import socket
import sys
from unittest.mock import patch

import httpx
import uvicorn
from qdrant_client import AsyncQdrantClient

from app import main
from app.clients.qdrant_store import (
    ChunkVector, DocumentScope, QdrantUnavailable, QdrantVectorStore, TenantScope, _point_id, open_qdrant_store,
)
from app.core.qdrant_settings import QdrantSettings
from app.knowledge import http as knowledge_http
from app.knowledge.indexing import BATCH, DIMENSION, EMBEDDING_URL, MODEL, KnowledgeIndexer, QwenEmbedding


@asynccontextmanager
async def qdrant_admin(settings: QdrantSettings):
    client = AsyncQdrantClient(url=settings.url, api_key=settings.api_key, check_compatibility=False)
    try:
        yield client
    finally:
        await client.close()


async def verify_shared_document_id(store: QdrantVectorStore) -> None:
    first = TenantScope("9223372036854775805")
    second = TenantScope("9223372036854775806")
    doc = "9223372036854775807"
    a = DocumentScope(first, first.merchant_id, doc, 1, 1)
    b = DocumentScope(second, second.merchant_id, doc, 1, 1)
    vector = [1.0] + [0.0] * (DIMENSION - 1)
    id_a, = await store.upsert(a, [ChunkVector(0, vector, "synthetic tenant A")])
    id_b, = await store.upsert(b, [ChunkVector(0, vector, "synthetic tenant B")])
    assert id_a != id_b
    assert [hit.ref.chunk_id for hit in await store.search(first, vector, top_k=2)] == [id_a]
    assert [hit.ref.chunk_id for hit in await store.search(second, vector, top_k=2)] == [id_b]
    assert await store.read_chunk(a, id_b) is None
    assert await store.read_chunk(b, id_a) is None
    await store.delete_attempt(a)
    assert await store.read_chunk(a, id_a) is None
    assert await store.read_chunk(b, id_b) is not None
    await store.delete_attempt(b)
    assert await store.read_chunk(b, id_b) is None


async def run():
    settings = QdrantSettings.from_env()
    assert settings and settings.api_key and settings.url == "http://127.0.0.1:6333"
    assert settings.collection.startswith("shoppilot_b02_it_")
    assert settings.collection == settings.index_config_id
    release = asyncio.Event()
    batches: list[int] = []
    embedding_failure_served = False
    original_upsert = QdrantVectorStore.upsert
    original_index = KnowledgeIndexer._index
    registry = None

    async def reply(request):
        nonlocal embedding_failure_served
        assert str(request.url) == EMBEDDING_URL and request.method == "POST"
        body = json.loads(request.content)
        assert body["model"] == MODEL and body["dimensions"] == DIMENSION
        assert body["encoding_format"] == "float" and 1 <= len(body["input"]) <= BATCH
        batches.append(len(body["input"]))
        if body["input"][0].startswith("observe-processing") and not release.is_set():
            print("processing", flush=True)
            await asyncio.wait_for(release.wait(), timeout=12)
        if body["input"][0].startswith("embedding-failure") and not embedding_failure_served:
            embedding_failure_served = True
            return httpx.Response(503)
        return httpx.Response(200, json={
            "model": MODEL,
            "data": [{"index": i, "embedding": [1.0] + [0.0] * (DIMENSION - 1)}
                     for i in reversed(range(len(body["input"])))],
        })

    async def upsert(store, scope, chunks):
        if chunks[0].text.startswith("qdrant-failure"):
            raise QdrantUnavailable("验收注入写入不可用")
        if chunks[0].text.startswith("partial-points") and scope.index_attempt == 1:
            assert len(chunks) > 1
            await original_upsert(store, scope, chunks[:1])
            return tuple(_point_id(scope, settings.index_config_id, i) for i in range(len(chunks)))
        return await original_upsert(store, scope, chunks)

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
            nonlocal registry
            await super().startup(sockets)
            if self.started:
                registry = main.app.state.execution_registry
                print("ready", flush=True)

    async def control(server, store):
        try:
            while command := (await asyncio.to_thread(sys.stdin.readline)).strip():
                if command == "release":
                    release.set()
                elif command == "batches":
                    print(",".join(map(str, batches)), flush=True)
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
                ):
                    assert store is not None
                    await store.prepare_collection(provision=True)
                    await verify_shared_document_id(store)
                    server = Server(uvicorn.Config(main.app, lifespan="on", access_log=False, log_level="error"))
                    with (
                        patch.object(knowledge_http, "QwenEmbedding", lambda _client, key: QwenEmbedding(embedding, key)),
                        patch.object(QdrantVectorStore, "upsert", upsert),
                        patch.object(KnowledgeIndexer, "_index", index),
                    ):
                        commands = asyncio.create_task(control(server, store))
                        await server.serve(sockets=[listener])
                        await commands
                    assert registry is not None and not server.server_state.connections and not server.server_state.tasks
                    report = await registry.shutdown_report()
                    assert report.active_slots == report.pending_tasks == report.unconfirmed_resources == 0
        finally:
            if await admin.collection_exists(settings.collection):
                assert await admin.delete_collection(settings.collection)
            assert not await admin.collection_exists(settings.collection)
    print("closed registry=0/0/0 qdrant_collection_deleted=true shared_document_id_isolated=true", flush=True)


if __name__ == "__main__":
    asyncio.run(run())
