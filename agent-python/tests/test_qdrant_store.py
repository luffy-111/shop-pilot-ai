import asyncio
import json
from dataclasses import replace
from typing import cast

import httpx
import pytest
from fastapi.testclient import TestClient
from qdrant_client import AsyncQdrantClient, models

from app.clients.qdrant_store import (
    ChunkVector,
    DocumentScope,
    QdrantSchemaMismatch,
    QdrantUnavailable,
    TenantScope,
    open_qdrant_store,
)
from app.core.qdrant_settings import QdrantSettings
from app.core.settings import ConfigurationError
from app.main import app


SETTINGS = QdrantSettings("https://qdrant.invalid", "batch01_test_v1", "synthetic-v1", 3, api_key="unit-only")
A = DocumentScope(TenantScope("101"), "7", "25", 2, 1)
B = DocumentScope(TenantScope("202"), "7", "25", 2, 1)
CHUNK = ChunkVector(0, [1.0, 0.2, 0.1])


class QdrantRestDouble(httpx.MockTransport):
    def __init__(self, monkeypatch):
        super().__init__(self.handle)
        self.closed = 0
        self.constructions = 0
        self.calls = []
        self.params = None
        self.metadata = None
        self.indexes = {}
        self.points = {}
        self.version = "1.20.2"
        self.update_status = "completed"
        self.ignore_filter = False
        self.failure = None
        self.close_failure = None
        monkeypatch.setattr("app.clients.qdrant_store.AsyncQdrantClient", self.client)

    def client(self, **kwargs):
        self.constructions += 1
        assert kwargs["trust_env"] is False
        assert kwargs["follow_redirects"] is False
        assert kwargs["prefer_grpc"] is False
        assert kwargs["check_compatibility"] is False
        return AsyncQdrantClient(transport=self, **kwargs)

    async def aclose(self):
        self.closed += 1
        if self.close_failure is not None:
            raise self.close_failure
        await super().aclose()

    def handle(self, request):
        assert request.headers["api-key"] == "unit-only"
        path = request.url.path
        method = request.method
        body = json.loads(request.content) if request.content else {}
        self.calls.append((method, path, body, dict(request.url.params)))
        if self.failure is not None:
            return self.failure(request)
        if path == "/":
            return httpx.Response(200, json={"title": "qdrant", "version": self.version})
        root = f"/collections/{SETTINGS.collection}"
        assert path.startswith(root)
        endpoint = path.removeprefix(root)
        if endpoint == "/exists":
            result = {"exists": self.params is not None}
        elif endpoint == "" and method == "PUT":
            assert self.params is None
            self.params = {key: value for key, value in body.items() if key != "metadata"}
            self.metadata = body["metadata"]
            result = True
        elif endpoint == "":
            result = {
                "status": "green", "optimizer_status": "ok", "segments_count": 1,
                "config": {
                    "params": self.params,
                    "metadata": self.metadata,
                    "hnsw_config": {"m": 16, "ef_construct": 100, "full_scan_threshold": 10000},
                    "optimizer_config": {"default_segment_number": 0, "flush_interval_sec": 5},
                },
                "payload_schema": self.indexes,
            }
        elif endpoint == "/index":
            field = body["field_name"]
            assert field not in self.indexes and request.url.params["wait"] == "true"
            schema = body["field_schema"]
            self.indexes[field] = {"data_type": schema if isinstance(schema, str) else schema["type"], "points": 0}
            if isinstance(schema, dict):
                self.indexes[field]["params"] = schema
            result = {"status": self.update_status}
        elif endpoint == "/points":
            assert request.url.params["wait"] == "true"
            self.points.update((point["id"], point) for point in body["points"])
            result = {"status": self.update_status}
        elif endpoint in {"/points/query", "/points/scroll", "/points/delete"}:
            matches = self._filtered(body["filter"])
            if endpoint == "/points/delete":
                assert request.url.params["wait"] == "true"
                for point in matches:
                    del self.points[point["id"]]
                result = {"status": self.update_status}
            else:
                if endpoint == "/points/query":
                    assert body["with_vector"] is False
                else:
                    assert body["with_vector"] in (False, ["dense", "sparse"])
                if endpoint == "/points/query" or "source_proof" not in body["with_payload"]:
                    assert "text" not in body["with_payload"]
                projected = [
                    {"id": point["id"], **({"vector": point["vector"]} if body["with_vector"] else {}), "payload": {
                        key: point["payload"][key] for key in body["with_payload"] if key in point["payload"]
                    }}
                    for point in sorted(matches, key=lambda point: point["id"])
                    if point["id"] >= body.get("offset", "")
                ]
                limit = body["limit"]
                if endpoint == "/points/query":
                    assert body["using"] == "dense"
                    result = {"points": [{**point, "score": 0.99, "version": 0} for point in projected[:limit]]}
                else:
                    result = {
                        "points": projected[:limit],
                        "next_page_offset": projected[limit]["id"] if len(projected) > limit else None,
                    }
        else:
            pytest.fail(f"Unexpected REST request: {method} {path}")
        return httpx.Response(200, json={"result": result, "status": "ok", "time": 0.001})

    def _filtered(self, request_filter):
        assert set(request_filter) <= {"must", "must_not"}
        must = request_filter["must"]
        assert sum(condition.get("key") == "merchant_id" for condition in must) == 1
        if self.ignore_filter:
            return list(self.points.values())
        return [
            point for point in self.points.values()
            if all(
                point["id"] in condition["has_id"] if "has_id" in condition
                else point["payload"][condition["key"]] == condition["match"]["value"]
                for condition in must
            )
            and not any(
                point["payload"][condition["key"]] in condition["match"]["any"]
                for condition in request_filter.get("must_not", ())
            )
        ]


def test_archive_keeps_points_but_excludes_only_the_exact_tenant_document(monkeypatch):
    transport = QdrantRestDouble(monkeypatch)

    async def run():
        settings = replace(SETTINGS, archived_documents=frozenset({"101:25"}), source_proof_key="a" * 43)
        async with open_qdrant_store(settings) as store:
            await store.prepare_collection(provision=True)
            archived, = await store.upsert(A, [replace(CHUNK, text="archived")])
            neighbor, = await store.upsert(B, [CHUNK])
            assert not await store.search(A.tenant, CHUNK.dense, top_k=5)
            assert await store.read_source(A, archived) is None
            assert [hit.ref.chunk_id for hit in await store.search(B.tenant, CHUNK.dense, top_k=5)] == [neighbor]
            assert archived in transport.points
            transport.ignore_filter = True
            del transport.points[neighbor]
            with pytest.raises(QdrantUnavailable, match="archived document"):
                await store.search(A.tenant, CHUNK.dense, top_k=5)

    asyncio.run(run())


def test_settings_enable_and_protect_credentials():
    source = {
        "QDRANT_ENABLED": "true", "QDRANT_URL": "http://127.0.0.1:6333",
        "QDRANT_COLLECTION": "batch01_test_v1", "QDRANT_INDEX_CONFIG_ID": "synthetic-v1",
        "QDRANT_DENSE_SIZE": "3", "QDRANT_API_KEY": "value-hidden-in-repr",
    }
    settings = QdrantSettings.from_env(source)
    assert settings is not None
    assert settings.dense_size == 3 and settings.max_batch_size == 64
    assert settings.api_key == source["QDRANT_API_KEY"]
    assert settings.api_key not in repr(settings)
    assert QdrantSettings.from_env({"QDRANT_URL": "ignored when disabled"}) is None


@pytest.mark.parametrize(("field", "value"), [
    ("url", "http://example.invalid:6333"), ("url", "https://user:secret@example.invalid"),
    ("url", "https://example.invalid/path"), ("url", "https://example.invalid:0"),
    ("url", "https://example.invalid?key=hidden"), ("url", "https://example.invalid\n"),
    ("collection", "../bad"), ("index_config_id", "version/other"),
    ("api_key", "secret\nhidden"), ("timeout_seconds", 0), ("timeout_seconds", 61),
    ("dense_size", True), ("max_batch_size", 257), ("max_top_k", 51),
])
def test_invalid_settings(field, value):
    with pytest.raises(ConfigurationError) as caught:
        replace(SETTINGS, **{field: value})
    assert "secret" not in str(caught.value) and "hidden" not in str(caught.value)


def test_invalid_environment_flag_and_numbers():
    with pytest.raises(ConfigurationError, match="QDRANT_ENABLED"):
        QdrantSettings.from_env({"QDRANT_ENABLED": "yes"})
    for value in ("", "-1", "003", "3.0", "四", "999999", " 3"):
        with pytest.raises(ConfigurationError, match="QDRANT_DENSE_SIZE"):
            QdrantSettings.from_env({"QDRANT_ENABLED": "true", "QDRANT_DENSE_SIZE": value})


def test_disabled_store_and_existing_agent(configured_environment, monkeypatch):
    double = QdrantRestDouble(monkeypatch)
    monkeypatch.setenv("QDRANT_ENABLED", "false")
    monkeypatch.setenv("QDRANT_URL", "invalid-disabled-url")

    async def run():
        async with open_qdrant_store(QdrantSettings.from_env()) as store:
            assert store is None

    asyncio.run(run())
    with TestClient(app) as client:
        assert client.get("/health").json() == {"status": "UP"}
        assert app.state.j01_preflight is not None
        assert {route.path for route in app.routes if route.path.startswith("/internal/")} == {
            "/internal/v1/agent/stream",
        }
    assert double.constructions == double.closed == len(double.calls) == 0


def test_explicit_provisioning_schema_and_client_lifecycle(monkeypatch):
    double = QdrantRestDouble(monkeypatch)

    async def run():
        async with open_qdrant_store(SETTINGS) as store:
            assert store is not None
            assert double.calls == []
            with pytest.raises(QdrantUnavailable):
                await store.search(A.tenant, CHUNK.dense, top_k=1)
            with pytest.raises(QdrantSchemaMismatch, match="missing"):
                await store.prepare_collection()
            await store.prepare_collection(provision=True)
            await store.prepare_collection(provision=True)
            assert double.params["vectors"] == {"dense": {"size": 3, "distance": "Cosine"}}
            assert double.params["sparse_vectors"] == {"sparse": {"modifier": "none"}}
            assert double.params["shard_number"] == double.params["replication_factor"] == 1
            assert double.metadata == {"index_config_id": SETTINGS.index_config_id}
            assert [body["field_name"] for method, path, body, _ in double.calls if path.endswith("/index")] == [
                "merchant_id", "knowledge_base_id", "document_id", "index_config_id", "document_version", "index_attempt",
            ]
            assert double.indexes["merchant_id"]["params"] == {"type": "keyword", "is_tenant": True}
            assert double.indexes["index_attempt"]["data_type"] == "integer"
            assert double.constructions == 1 and double.closed == 0
        assert double.closed == 1
        with pytest.raises(QdrantUnavailable):
            await store.check_health()

    asyncio.run(run())


@pytest.mark.parametrize("mismatch", ["version", "dimension", "distance", "sparse", "config", "index_type", "tenant", "missing_index"])
def test_schema_mismatch_never_changes_existing_collection(monkeypatch, mismatch):
    double = QdrantRestDouble(monkeypatch)

    async def run():
        async with open_qdrant_store(SETTINGS) as store:
            assert store is not None
            await store.prepare_collection(provision=True)
            if mismatch == "version":
                double.version = "1.19.0"
            elif mismatch == "dimension":
                double.params["vectors"]["dense"]["size"] = 4
            elif mismatch == "distance":
                double.params["vectors"]["dense"]["distance"] = "Dot"
            elif mismatch == "sparse":
                double.params["sparse_vectors"]["sparse"]["modifier"] = "idf"
            elif mismatch == "config":
                double.metadata["index_config_id"] = "other"
            elif mismatch == "index_type":
                double.indexes["index_attempt"]["data_type"] = "keyword"
            elif mismatch == "tenant":
                double.indexes["merchant_id"]["params"]["is_tenant"] = False
            else:
                del double.indexes["document_id"]
            double.calls.clear()
            with pytest.raises(QdrantSchemaMismatch) as caught:
                await store.prepare_collection(provision=mismatch != "missing_index")
            assert caught.value.code == "INDEX_CONFIG_UNAVAILABLE"
            with pytest.raises(QdrantUnavailable):
                await store.upsert(A, [CHUNK])
            assert all(method == "GET" for method, _, _, _ in double.calls)

    asyncio.run(run())


def test_tenant_and_attempt_boundaries_on_sdk_rest_requests(monkeypatch):
    double = QdrantRestDouble(monkeypatch)

    async def run():
        async with open_qdrant_store(SETTINGS) as store:
            assert store is not None
            await store.prepare_collection(provision=True)
            a_id, a_second = await store.upsert(A, [CHUNK, replace(CHUNK, ordinal=1)])
            b_id, = await store.upsert(B, [CHUNK])
            next_attempt = replace(A, index_attempt=2)
            later_id, = await store.upsert(next_attempt, [CHUNK])
            assert len({a_id, a_second, b_id, later_id}) == 4
            assert await store.upsert(A, [replace(CHUNK, dense=[0.9, 0.2, 0.1])]) == (a_id,)
            assert double.points[b_id]["vector"] == {"dense": CHUNK.dense}
            assert double.points[a_id]["payload"]["merchant_id"] == "101"
            assert double.points[b_id]["payload"]["merchant_id"] == "202"

            assert await store.read_chunk(A, b_id) is None
            assert await store.read_chunk(B, a_id) is None
            assert await store.read_chunk(next_attempt, a_id) is None
            assert (await store.read_chunk(A, a_id)).chunk_id == a_id
            page, offset = await store.list_chunks(A, limit=1)
            assert offset is not None
            page2, offset2 = await store.list_chunks(A, limit=1, offset=offset)
            assert offset2 is None
            assert {ref.chunk_id for ref in page + page2} == {a_id, a_second}
            assert {hit.ref.chunk_id for hit in await store.search(A.tenant, CHUNK.dense, top_k=8)} == {
                a_id, a_second, later_id,
            }
            assert [hit.ref.chunk_id for hit in await store.search(B.tenant, CHUNK.dense, top_k=8)] == [b_id]

            await store.delete_attempt(replace(A, document_version=1))
            assert len(double.points) == 4
            await store.delete_attempt(A)
            assert set(double.points) == {b_id, later_id}
            assert (await store.read_chunk(B, b_id)).chunk_id == b_id
            assert (await store.read_chunk(next_attempt, later_id)).chunk_id == later_id

            expected = {
                "merchant_id": "101", "knowledge_base_id": "7", "document_id": "25",
                "document_version": 2, "index_attempt": 1, "index_config_id": "synthetic-v1",
            }
            delete_body = [body for _, path, body, _ in double.calls if path.endswith("/points/delete")][-1]
            assert {rule["key"]: rule["match"]["value"] for rule in delete_body["filter"]["must"]} == expected
            lookup_body = next(body for _, path, body, _ in double.calls if path.endswith("/scroll"))
            assert {"has_id": [b_id]} in lookup_body["filter"]["must"]
            query_body = next(body for _, path, body, _ in double.calls if path.endswith("/query"))
            assert query_body["query"] == {"nearest": CHUNK.dense} and query_body["limit"] == 8
            assert query_body["filter"]["must"] == [
                {"key": "merchant_id", "match": {"value": "101"}},
                {"key": "index_config_id", "match": {"value": "synthetic-v1"}},
            ]

    asyncio.run(run())


@pytest.mark.parametrize("value", ["", "0", "007", " 7", "7 OR 1=1", "７", "9223372036854775808", 7, None])
def test_invalid_tenant_identity(value):
    with pytest.raises(ValueError):
        TenantScope(value)


def test_invalid_scope_limits_and_untrusted_filter_never_hit_sdk(monkeypatch):
    double = QdrantRestDouble(monkeypatch)

    async def run():
        async with open_qdrant_store(SETTINGS) as store:
            assert store is not None
            await store.prepare_collection(provision=True)
            double.calls.clear()
            injected = models.Filter(should=[models.FieldCondition(key="merchant_id", match=models.MatchValue(value="202"))])
            with pytest.raises(ValueError):
                await store.search(cast(TenantScope, injected), CHUNK.dense, top_k=1)
            for operation in (
                store.delete_attempt(cast(DocumentScope, injected)),
                store.upsert(cast(DocumentScope, B.tenant), [CHUNK]),
                store.upsert(A, [CHUNK, CHUNK]),
                store.upsert(A, [CHUNK] * 65),
                store.upsert(A, [replace(CHUNK, ordinal=-1)]),
                store.upsert(A, [replace(CHUNK, dense=[1.0, float("nan"), 0.0])]),
                store.upsert(A, [replace(CHUNK, dense=[1.0, 10**500, 0.0])]),
                store.search(A.tenant, [1.0, 2.0], top_k=1),
                store.search(A.tenant, [0.0, 0.0, 0.0], top_k=1),
                store.search(A.tenant, CHUNK.dense, top_k=21),
                store.list_chunks(A, limit=1, offset="bad cursor"),
                store.read_chunk(A, "bad chunk id"),
            ):
                with pytest.raises(ValueError):
                    await operation
            assert double.calls == []

    asyncio.run(run())


@pytest.mark.parametrize("damage", ["wrong_merchant", "point_id", "config", "ordinal", "missing_field"])
def test_invalid_payload_from_server_is_never_returned(monkeypatch, damage):
    double = QdrantRestDouble(monkeypatch)

    async def run():
        async with open_qdrant_store(SETTINGS) as store:
            assert store is not None
            ident, = await _prepare_point(store)
            double.ignore_filter = True
            point = double.points[ident]
            if damage == "wrong_merchant":
                point["payload"]["merchant_id"] = "202"
            elif damage == "point_id":
                point["id"] = "1"
            elif damage == "config":
                point["payload"]["index_config_id"] = "fake-config"
            elif damage == "ordinal":
                point["payload"]["chunk_ordinal"] = -1
            else:
                point["payload"]["knowledge_base_id"] = None
            with pytest.raises(QdrantUnavailable):
                await store.search(A.tenant, CHUNK.dense, top_k=1)

    asyncio.run(run())


async def _prepare_point(store):
    await store.prepare_collection(provision=True)
    return await store.upsert(A, [CHUNK])


@pytest.mark.parametrize("failure", ["response", "malformed", "network", "timeout", "rate_limit"])
def test_storage_errors_are_mapped_and_redacted(monkeypatch, failure):
    double = QdrantRestDouble(monkeypatch)

    def fail(request):
        if failure == "response":
            return httpx.Response(401, json={"error": "private-response"})
        if failure == "malformed":
            return httpx.Response(200, content=b"private-response")
        if failure == "rate_limit":
            return httpx.Response(429, headers={"Retry-After": "5"}, json={"status": {"error": "private-response"}})
        if failure == "network":
            raise httpx.ConnectError("private-response", request=request)
        raise httpx.ReadTimeout("private-response", request=request)

    async def run():
        async with open_qdrant_store(SETTINGS) as store:
            assert store is not None
            double.failure = fail
            with pytest.raises(QdrantUnavailable) as caught:
                await store.check_health()
            assert caught.value.code == "MILVUS_UNAVAILABLE"
            assert "private-response" not in str(caught.value)
            assert "unit-only" not in str(caught.value)
            assert len(double.calls) == 1
        assert double.closed == 1

    asyncio.run(run())


@pytest.mark.parametrize("status", ["acknowledged", "wait_timeout"])
def test_only_completed_mutations_report_success(monkeypatch, status):
    double = QdrantRestDouble(monkeypatch)

    async def run():
        async with open_qdrant_store(SETTINGS) as store:
            assert store is not None
            await store.prepare_collection(provision=True)
            double.update_status = status
            with pytest.raises(QdrantUnavailable, match="confirm"):
                await store.upsert(A, [CHUNK])
            with pytest.raises(QdrantUnavailable, match="confirm"):
                await store.delete_attempt(A)

    asyncio.run(run())


@pytest.mark.parametrize("cancel", [False, True])
def test_wall_clock_deadline_and_cancel_close_transport(monkeypatch, cancel):
    entered = asyncio.Event()
    released = asyncio.Event()
    double = QdrantRestDouble(monkeypatch)

    async def stall(request):
        entered.set()
        try:
            await asyncio.Future()
        finally:
            released.set()
        pytest.fail("An unreleased request must never return")

    async def run():
        monkeypatch.setattr(double, "handler", stall)

        async def owned_request():
            async with open_qdrant_store(replace(SETTINGS, timeout_seconds=1)) as store:
                assert store is not None
                await store.check_health()

        task = asyncio.create_task(owned_request())
        await asyncio.wait_for(entered.wait(), timeout=2)
        if cancel:
            task.cancel()
            with pytest.raises(asyncio.CancelledError):
                await task
        else:
            with pytest.raises(QdrantUnavailable):
                await asyncio.wait_for(task, timeout=3)
        assert released.is_set()
        assert double.constructions == double.closed == 1

    asyncio.run(run())


@pytest.mark.parametrize("body_cancelled", [False, True])
def test_close_failure_is_explicit(monkeypatch, body_cancelled):
    double = QdrantRestDouble(monkeypatch)
    double.close_failure = httpx.CloseError("private-response")

    async def run():
        expected = asyncio.CancelledError if body_cancelled else QdrantUnavailable
        with pytest.raises(expected) as caught:
            async with open_qdrant_store(SETTINGS):
                if body_cancelled:
                    raise asyncio.CancelledError
        messages = [str(caught.value), *getattr(caught.value, "__notes__", ())]
        assert any("close was not confirmed" in message for message in messages)
        assert all("private-response" not in message for message in messages)
        assert double.closed == 1

    asyncio.run(run())
