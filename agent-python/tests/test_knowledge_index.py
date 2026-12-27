import asyncio
import hashlib
import json
from dataclasses import replace
from datetime import datetime, timedelta, timezone

import httpx
import pytest
from fastapi import FastAPI
from pydantic import ValidationError
from pypdf import PdfWriter
from pypdf.generic import DecodedStreamObject, NameObject
from starlette.routing import Route

from app.clients.qdrant_store import open_qdrant_store
from app.core.internal_auth import InternalServiceAuth
from app.core.settings import Settings
from app.knowledge.http import PATH, IndexEndpoint
from app.knowledge.indexing import (
    MODEL, IndexConfig, IndexContext, IndexFailure, KnowledgeIndexer, Passage, QwenEmbedding,
    cut_passages, extract_pdf, read_original,
)
from test_qdrant_store import QdrantRestDouble, SETTINGS


REQUEST_ID = "abcdefab-abcd-abcd-abcd-abcdefabcdef"
KEY = "a" * 32 + ".md"
VECTOR = [1.0] + [0.0] * 1023
CONFIG = IndexConfig(
    index_config_id=SETTINGS.index_config_id, milvus_collection=SETTINGS.collection,
    embedding_provider="qwen", embedding_model=MODEL, embedding_dimension=1024,
)


def context(text, *, merchant="101", attempt=1, cleanup=None):
    deadline = (datetime.now(timezone.utc) + timedelta(seconds=30)).isoformat(timespec="milliseconds").replace("+00:00", "Z")
    return IndexContext(
        purpose="INDEX", requestId=REQUEST_ID, merchant_id=merchant, user_id="1", document_id="25",
        index_attempt=attempt, deadline_at=deadline, grant_expires_at=deadline,
        file_type="MARKDOWN", file_size=str(len(text)), storage_key=KEY, content_sha256=hashlib.sha256(text).hexdigest(),
        allowed_actions=("context.read", "knowledge.index"), index_config=CONFIG, cleanup_attempt=cleanup,
    )


def embedding_reply(request):
    assert str(request.url) == "https://maas.qianwenaiapi.com/compatible-mode/v1/embeddings"
    assert set(key for key in request.headers if key.startswith("x-")) == set()
    body = json.loads(request.content)
    assert set(body) == {"model", "dimensions", "input", "encoding_format"}
    assert (body["model"], body["dimensions"], body["encoding_format"]) == (MODEL, 1024, "float")
    return httpx.Response(200, json={
        "model": MODEL,
        "data": [{"index": i, "embedding": VECTOR} for i in reversed(range(len(body["input"])))],
    })


def test_deterministic_cut_with_bounds():
    chunks = cut_passages([Passage("店" * 900, 2)])
    assert [len(item.text) for item in chunks] == [800, 200]
    assert all(item.page == 2 for item in chunks)
    with pytest.raises(IndexFailure, match="DOCUMENT_NO_TEXT"):
        cut_passages([Passage("  ", None)])
    with pytest.raises(IndexFailure, match="DOCUMENT_INVALID"):
        cut_passages([Passage("店" * 100_000, None)])


def test_original_digest_size_and_storage_key(tmp_path):
    raw = "发货规则".encode()
    path = tmp_path / KEY
    path.write_bytes(raw)
    issued = context(raw)
    assert read_original(tmp_path.resolve(), issued) == raw
    path.write_bytes("不同文本".encode())
    with pytest.raises(IndexFailure, match="DOCUMENT_INVALID"):
        read_original(tmp_path.resolve(), issued)
    bad = issued.model_dump()
    bad["storage_key"] = "../other.md"
    with pytest.raises(ValidationError):
        IndexContext.model_validate(bad)


def test_pdf_subprocess_extracts_text_and_rejects_invalid(tmp_path):
    from pypdf.generic import DictionaryObject

    pdf = tmp_path / "source.pdf"
    writer = PdfWriter()
    page = writer.add_blank_page(width=100, height=100)
    font = DictionaryObject({
        NameObject("/Type"): NameObject("/Font"), NameObject("/Subtype"): NameObject("/Type1"),
        NameObject("/BaseFont"): NameObject("/Helvetica"),
    })
    contents = DecodedStreamObject()
    contents.set_data(b"BT /F1 12 Tf 10 30 Td (Test policy) Tj ET")
    page[NameObject("/Resources")] = DictionaryObject({
        NameObject("/Font"): DictionaryObject({NameObject("/F1"): font}),
    })
    page[NameObject("/Contents")] = writer._add_object(contents)
    writer.write(pdf)
    assert asyncio.run(extract_pdf(pdf.read_bytes())) == [Passage("Test policy", 1)]
    with pytest.raises(IndexFailure, match="DOCUMENT_INVALID"):
        asyncio.run(extract_pdf(b"%PDF-1.7\nbroken"))


def test_pdf_cancellation_kills_and_drains_the_child(monkeypatch):
    async def run():
        started = asyncio.Event()

        class Child:
            returncode = None
            killed = False
            drained = False

            async def communicate(self, input=None):
                if input is None:
                    assert self.killed
                    self.drained = True
                    self.returncode = -1
                    return b"", b""
                started.set()
                await asyncio.Future()

            def kill(self):
                self.killed = True

        child = Child()

        async def spawn(*args, **kwargs):
            assert "LLM_API_KEY" not in kwargs["env"]
            return child

        monkeypatch.setattr(asyncio, "create_subprocess_exec", spawn)
        task = asyncio.create_task(extract_pdf(b"file"))
        await started.wait()
        task.cancel()
        with pytest.raises(asyncio.CancelledError):
            await task
        assert child.killed and child.drained

    asyncio.run(run())


@pytest.mark.parametrize("damage", ["duplicate", "short", "zero", "nonfinite", "http", "number_as_string"])
def test_embedding_rejects_invalid_provider_reply(damage):
    def handler(request):
        if damage == "http":
            return httpx.Response(429, text="private details")
        vector = list(VECTOR)
        index = 1 if damage == "duplicate" else 0
        if damage == "short":
            vector = vector[:-1]
        if damage == "zero":
            vector = [0.0] * 1024
        if damage == "number_as_string":
            vector[1] = "3"
        if damage == "nonfinite":
            return httpx.Response(200, content=b'{"model":"text-embedding-v4","data":[{"index":0,"embedding":[1e309]}]}')
        return httpx.Response(200, json={"model": MODEL, "data": [{"index": index, "embedding": vector}]})

    async def run():
        async with httpx.AsyncClient(transport=httpx.MockTransport(handler)) as client:
            with pytest.raises(IndexFailure, match="EMBEDDING_FAILED"):
                await QwenEmbedding(client, "unit-token").embed(["text"])

    asyncio.run(run())


def test_j02_authorizes_and_verifies_visible_points_across_tenants(monkeypatch, tmp_path):
    double = QdrantRestDouble(monkeypatch)
    raw = "两商户均可保存独立副本。".encode()
    (tmp_path / KEY).write_bytes(raw)
    auth = InternalServiceAuth(Settings("python-key", "java-key", "https://java.invalid"))
    issued = context(raw)
    calls = 0

    def java(request):
        nonlocal calls
        calls += 1
        assert request.headers["x-shoppilot-index-context"] == "1"
        assert request.headers["x-service-key"] == "python-key"
        assert json.loads(request.content) == {
            "purpose": "INDEX", "document_id": "25", "index_attempt": issued.index_attempt,
        }
        return httpx.Response(200, headers={"X-Request-ID": REQUEST_ID}, json={
            "code": "OK", "message": "ok", "data": issued.model_dump(mode="json"),
            "requestId": REQUEST_ID, "timestamp": issued.deadline_at,
        })

    async def run():
        nonlocal issued
        async with (
            open_qdrant_store(replace(SETTINGS, dense_size=1024)) as store,
            httpx.AsyncClient(base_url="https://java.invalid", transport=httpx.MockTransport(java)) as p01,
            httpx.AsyncClient(transport=httpx.MockTransport(embedding_reply)) as embeddings,
        ):
            assert store is not None
            await store.prepare_collection(provision=True)
            worker = KnowledgeIndexer(tmp_path.resolve(), CONFIG, store, QwenEmbedding(embeddings, "test-only"))
            endpoint = IndexEndpoint(p01, auth, worker)
            app = FastAPI()
            app.router.routes.append(Route(PATH, endpoint.handle, methods=["POST"]))
            headers = {"X-Service-Key": "java-key", "X-Execution-Grant": "a" * 43, "X-Request-ID": REQUEST_ID}
            async with httpx.AsyncClient(base_url="http://j02", transport=httpx.ASGITransport(app=app)) as client:
                invalid = await client.post(PATH, content=b"do not parse")
                assert invalid.status_code == 401 and calls == 0
                duplicate = await client.post(PATH, headers={**headers, "Content-Type": "application/json"},
                                              content=b'{"document_id":"25","document_id":"99"}')
                assert duplicate.status_code == 400 and calls == 0
                for merchant, attempt, cleanup in (("101", 1, None), ("202", 1, None), ("101", 2, 1)):
                    issued = context(raw, merchant=merchant, attempt=attempt, cleanup=cleanup)
                    result = await client.post(PATH, headers=headers, json={
                        "document_id": "25", "index_attempt": attempt, "deadline_at": issued.deadline_at,
                    })
                    assert result.status_code == 200
                    assert result.json()["data"]["write_stopped"] is True
                    assert result.json()["data"]["chunk_count"] == 1
                assert calls == 3
                payloads = [point["payload"] for point in double.points.values()]
                assert {(p["merchant_id"], p["index_attempt"]) for p in payloads} == {("101", 2), ("202", 1)}
                assert all(p["text"] == raw.decode() for p in payloads)

    asyncio.run(run())


def test_partial_embedding_failure_cleans_current_attempt(monkeypatch, tmp_path):
    double = QdrantRestDouble(monkeypatch)
    raw = ("中" * 6300).encode()
    (tmp_path / KEY).write_bytes(raw)

    def handler(request):
        return embedding_reply(request) if len(json.loads(request.content)["input"]) == 8 else httpx.Response(502)

    async def run():
        async with (
            open_qdrant_store(replace(SETTINGS, dense_size=1024)) as store,
            httpx.AsyncClient(transport=httpx.MockTransport(handler)) as embeddings,
        ):
            assert store is not None
            await store.prepare_collection(provision=True)
            worker = KnowledgeIndexer(tmp_path.resolve(), CONFIG, store, QwenEmbedding(embeddings, "offline"))
            with pytest.raises(IndexFailure, match="EMBEDDING_FAILED") as caught:
                await worker.index(context(raw))
            assert caught.value.stopped is True and not double.points
            assert len([call for call in double.calls if call[1].endswith("/points/delete")]) == 1

    asyncio.run(run())


@pytest.mark.parametrize("first", [True, False])
def test_batch02_policy_and_notice_can_be_disjoint(first):
    rule, notice = "退货规则：签收7天内可退货。", "本文件已废止。"
    parts = [notice, rule] if first else [rule, notice]
    chunks = cut_passages([Passage(("甲" * 900).join(parts), None)])
    assert len(chunks) == 2
    assert parts[0] in chunks[0].text and parts[1] not in chunks[0].text
    assert parts[1] in chunks[1].text and parts[0] not in chunks[1].text
