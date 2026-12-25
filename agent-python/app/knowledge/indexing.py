"""只处理来自 Java INDEX 授权的不可变原件。"""

import asyncio
import hashlib
import json
import logging
import math
import os
import re
import sys
from collections.abc import Sequence
from dataclasses import dataclass
from datetime import datetime, timezone
from pathlib import Path
from typing import Annotated, Literal

import httpx
from pydantic import Field

from app.clients.qdrant_store import ChunkVector, DocumentScope, QdrantVectorStore, TenantScope
from app.clients.sparse_vectors import SparseEncoder, SparseEncoding
from app.core.strict_json import parse_strict_json_object
from app.clients.model_dispatch_client import ModelDispatchGuard, ModelDispatchRejected, ModelDispatchUnavailable
from app.schemas import KNOWLEDGE_ACTION, P01Context, PositiveId, RequestId, StrictModel, UtcTime


INDEX_ATTEMPT = Annotated[int, Field(ge=1, le=4294967295)]
MAX_BYTES = 10 * 1024 * 1024
MAX_TEXT = 1_000_000
MAX_CHUNKS = 128
DIMENSION: Literal[1024] = 1024
MODEL: Literal["text-embedding-v4"] = "text-embedding-v4"
PROVIDER: Literal["qwen"] = "qwen"
BATCH = 8
CHUNK_SIZE = 800
OVERLAP = 100
EMBEDDING_URL = "https://maas.qianwenaiapi.com/compatible-mode/v1/embeddings"


class IndexFailure(RuntimeError):
    def __init__(self, code: str, status: int = 422, *, stopped: bool = True) -> None:
        super().__init__(code)
        self.code, self.status, self.stopped = code, status, stopped


class IndexRequest(StrictModel):
    document_id: PositiveId
    index_attempt: INDEX_ATTEMPT
    deadline_at: UtcTime


class IndexConfig(StrictModel):
    index_config_id: Annotated[str, Field(pattern=r"^[A-Za-z0-9][A-Za-z0-9._-]{0,63}$")]
    milvus_collection: Annotated[str, Field(pattern=r"^[a-z0-9][a-z0-9_-]{0,62}$")]
    embedding_provider: Literal["qwen"]
    embedding_model: Literal["text-embedding-v4"]
    embedding_dimension: Literal[1024]


class IndexContext(IndexRequest):
    purpose: Literal["INDEX"]
    requestId: RequestId
    merchant_id: PositiveId
    user_id: PositiveId
    file_type: Literal["PDF", "MARKDOWN"]
    storage_key: Annotated[str, Field(pattern=r"^[0-9a-f]{32}\.(pdf|md)$")]
    content_sha256: Annotated[str, Field(pattern=r"^[0-9a-f]{64}$")]
    file_size: Annotated[str, Field(pattern=r"^[1-9][0-9]{0,7}$")]
    grant_expires_at: UtcTime
    allowed_actions: tuple[Literal["context.read"], Literal["knowledge.index"]]
    index_config: IndexConfig
    cleanup_attempt: INDEX_ATTEMPT | None


def remaining(value: str) -> float:
    return (datetime.fromisoformat(value) - datetime.now(timezone.utc)).total_seconds()


@dataclass(frozen=True)
class Passage:
    text: str
    page: int | None


def read_original(root: Path, context: IndexContext) -> bytes:
    path = root / context.storage_key
    try:
        if path.is_symlink() or path.resolve(strict=True).parent != root or not path.is_file():
            raise IndexFailure("DOCUMENT_INVALID")
        expected = ".pdf" if context.file_type == "PDF" else ".md"
        if path.suffix != expected or int(context.file_size) > MAX_BYTES:
            raise IndexFailure("DOCUMENT_INVALID")
        with path.open("rb") as original:
            content = original.read(MAX_BYTES + 1)
    except OSError:
        raise IndexFailure("DOCUMENT_INVALID") from None
    if len(content) != int(context.file_size) or hashlib.sha256(content).hexdigest() != context.content_sha256:
        raise IndexFailure("DOCUMENT_INVALID")
    return content


async def extract_pdf(content: bytes) -> list[Passage]:
    # 子进程只接收原件字节，避免继承业务凭据。取消后回收实际解析进程。
    environment = {k: v for k, v in os.environ.items() if k.upper() in {"SYSTEMROOT", "WINDIR"}}
    worker = Path(__file__).with_name("pdf_text.py")
    process = await asyncio.create_subprocess_exec(
        sys.executable, "-I", str(worker), env=environment,
        stdin=asyncio.subprocess.PIPE, stdout=asyncio.subprocess.PIPE, stderr=asyncio.subprocess.DEVNULL,
    )
    try:
        output, _ = await process.communicate(input=content)
    finally:
        if process.returncode is None:
            try:
                process.kill()
            except ProcessLookupError:
                pass
            # stdout 使用管道，杀掉子进程后仍需排空管道再结束等待。
            await process.communicate()
    if process.returncode != 0 or len(output) > 4_500_000:
        raise IndexFailure("DOCUMENT_INVALID")
    try:
        return [Passage(text, page) for page, text in json.loads(output)]
    except (ValueError, TypeError):
        raise IndexFailure("DOCUMENT_INVALID") from None


def cut_passages(sections: Sequence[Passage]) -> list[Passage]:
    if sum(len(section.text) for section in sections) > MAX_TEXT:
        raise IndexFailure("DOCUMENT_INVALID")
    chunks: list[Passage] = []
    for section in sections:
        text = re.sub(r"\r\n?", "\n", section.text).strip()
        start = 0
        while start < len(text):
            end = min(len(text), start + CHUNK_SIZE)
            if end < len(text):
                boundary = text.rfind("\n", start + CHUNK_SIZE // 2, end)
                if boundary != -1:
                    end = boundary + 1
            segment = text[start:end].strip()
            if segment:
                chunks.append(Passage(segment, section.page))
                if len(chunks) > MAX_CHUNKS:
                    raise IndexFailure("DOCUMENT_INVALID")
            if end == len(text):
                break
            start = end - OVERLAP
    if not chunks:
        raise IndexFailure("DOCUMENT_NO_TEXT")
    return chunks


class QwenEmbedding:
    def __init__(self, client: httpx.AsyncClient, credential: str) -> None:
        if not credential or any(not 33 <= ord(ch) <= 126 for ch in credential):
            raise ValueError("Invalid embedding credential")
        self._client = client
        self._credential = credential

    async def embed(self, texts: list[str]) -> list[list[float]]:
        vectors, _ = await self._request(self._client, texts, {"Authorization": f"Bearer {self._credential}"})
        return vectors

    @staticmethod
    async def demo_query(
        query: str, context: P01Context, grant: str, transport: httpx.MockTransport | None,
        guard: ModelDispatchGuard | None,
    ) -> list[float]:
        limits = context.demo_limits
        if not isinstance(query, str) or not query.strip() or len(query) > CHUNK_SIZE:
            raise IndexFailure("DOCUMENT_INVALID")
        query.encode("utf-8")
        if limits is None or KNOWLEDGE_ACTION not in context.allowed_actions or not limits.claim_embedding():
            raise IndexFailure("EXECUTION_SCOPE_DENIED", 403)
        if (type(transport) is not httpx.MockTransport or guard is None
                or not all(callable(getattr(guard, name, None)) for name in ("claim", "mark_dispatched", "complete"))):
            raise IndexFailure("EMBEDDING_FAILED", 502)

        def check_scope() -> None:
            if limits.billing_unknown or min(remaining(context.deadline_at), remaining(context.grant_expires_at)) <= 0:
                raise IndexFailure("EXECUTION_SCOPE_DENIED", 403)

        identity = dict(execution_id=context.execution_id, request_id=context.requestId, grant=grant)
        async with httpx.AsyncClient(transport=transport, trust_env=False) as client:
            check_scope()
            try:
                claim = await guard.claim(**identity, stage="EMBEDDING", requested_call_seq=0)
            except (ModelDispatchRejected, ModelDispatchUnavailable):
                raise IndexFailure("EMBEDDING_FAILED", 502) from None
            if claim.stage != "EMBEDDING" or claim.execution_id != context.execution_id or claim.call_seq != 0:
                raise IndexFailure("EMBEDDING_FAILED", 502)
            check_scope()
            key = dict(**identity, call_seq=0, claim_token=claim.claim_token)
            try:
                lease = await guard.mark_dispatched(**key)
                if lease.execution_id != context.execution_id or lease.call_seq != 0 or lease.transport_dispatch_seq != 0:
                    raise ModelDispatchUnavailable("Invalid embedding lease")
            except asyncio.CancelledError:
                limits.mark_billing_unknown()
                raise
            except ModelDispatchUnavailable:
                limits.mark_billing_unknown()
                raise IndexFailure("EMBEDDING_FAILED", 502) from None
            except ModelDispatchRejected:
                raise IndexFailure("EMBEDDING_FAILED", 502) from None

            # 派发已提交。响应或向量不可信时保留未知状态，不能使用估计值补齐用量。
            try:
                check_scope()
                vectors, tokens = await QwenEmbedding._request(client, [query], {}, demo=True)
            except (Exception, asyncio.CancelledError):
                limits.mark_billing_unknown()
                logging.getLogger(__name__).warning("BILLING_UNKNOWN demo embedding dispatch=1")
                try:
                    await guard.complete(**key, dispatch_status="BILLING_UNKNOWN", error_code="EMBEDDING_FAILED")
                except (ModelDispatchRejected, ModelDispatchUnavailable):
                    logging.getLogger(__name__).warning("演示向量费用未知状态未确认")
                raise
            try:
                await guard.complete(**key, dispatch_status="USAGE_VERIFIED", prompt_tokens=tokens, completion_tokens=0)
            except (ModelDispatchRejected, ModelDispatchUnavailable, asyncio.CancelledError) as error:
                limits.mark_billing_unknown()
                if isinstance(error, asyncio.CancelledError):
                    raise
                raise IndexFailure("EMBEDDING_FAILED", 502) from None
            logging.getLogger(__name__).info("demo embedding dispatch=1 total_tokens=%d", tokens)
            return vectors[0]

    @staticmethod
    async def _request(client: httpx.AsyncClient, texts: list[str], headers: dict[str, str],
                       *, demo: bool = False) -> tuple[list[list[float]], int | None]:
        if not 1 <= len(texts) <= BATCH or any(not text.strip() or len(text) > CHUNK_SIZE for text in texts):
            raise IndexFailure("DOCUMENT_INVALID")
        tokens = None
        try:
            async with asyncio.timeout(10):
                async with client.stream(
                    "POST", EMBEDDING_URL, headers=headers,
                    json={"model": MODEL, "dimensions": DIMENSION, "input": texts, "encoding_format": "float"},
                    follow_redirects=False,
                ) as response:
                    response.raise_for_status()
                    raw = bytearray()
                    async for block in response.aiter_bytes():
                        if len(raw) + len(block) > 524288:
                            raise ValueError("Embedding response exceeds limit")
                        raw.extend(block)
            raw_bytes = bytes(raw)
            if demo:
                # 演示路径保留原始字节并按严格 UTF-8 与整树去重策略解析，拒绝重复键与非标准数值。
                result = parse_strict_json_object(raw_bytes.decode("utf-8"))
            else:
                result = json.loads(raw_bytes)
            if result["model"] != MODEL or not isinstance(result["data"], list) or len(result["data"]) != len(texts):
                raise ValueError("Unexpected embedding result")
            if demo:
                usage = result.get("usage")
                tokens = usage.get("total_tokens") if isinstance(usage, dict) else None
                if type(tokens) is not int or not 0 <= tokens <= 8192:
                    raise ValueError("Invalid embedding usage")
            indexed = {}
            for item in result["data"]:
                if not isinstance(item, dict):
                    raise ValueError("Invalid embedding item")
                index, vector = item["index"], item["embedding"]
                if (
                    type(index) is not int or not 0 <= index < len(texts) or index in indexed
                    or not isinstance(vector, list) or len(vector) != DIMENSION or not any(vector)
                    or any(type(x) not in {int, float} or not -3.402823466e38 <= x <= 3.402823466e38 for x in vector)
                ):
                    raise ValueError("Invalid embedding vector")
                indexed[index] = [float(x) for x in vector]
            return [indexed[i] for i in range(len(texts))], tokens
        except (ValueError, TypeError, KeyError, RecursionError, httpx.HTTPError, TimeoutError):
            raise IndexFailure("EMBEDDING_FAILED", 502) from None


class KnowledgeIndexer:
    def __init__(
        self, root: Path, configuration: IndexConfig, store: QdrantVectorStore, embedding: QwenEmbedding,
        *, sparse_encoder: SparseEncoder | None = None,
    ) -> None:
        if store.sparse_profile_id != (sparse_encoder.profile_id if sparse_encoder is not None else None):
            raise ValueError("Index encoder and collection sparse profiles must match")
        self.root, self.configuration, self.store, self.embedding = root, configuration, store, embedding
        self._sparse_encoder = sparse_encoder
        self._lock = asyncio.Lock()

    async def index(self, context: IndexContext) -> int:
        if self.configuration != context.index_config:
            raise IndexFailure("INDEX_CONFIG_UNAVAILABLE", 503, stopped=context.cleanup_attempt is None)
        scope = DocumentScope(TenantScope(context.merchant_id), context.merchant_id, context.document_id, 1, context.index_attempt)
        if context.cleanup_attempt is not None and context.cleanup_attempt + 1 != context.index_attempt:
            raise IndexFailure("INDEX_ATTEMPT_CONFLICT", 409, stopped=False)
        try:
            async with asyncio.timeout(min(120.0, remaining(context.deadline_at), remaining(context.grant_expires_at))):
                async with self._lock:
                    return await self._index(context, scope)
        except TimeoutError:
            # 超时时 Qdrant 可能已经受理写入，禁止声明可重试。
            raise IndexFailure("INDEX_TIMEOUT", 504, stopped=False) from None

    async def _index(self, context: IndexContext, scope: DocumentScope) -> int:
        if context.cleanup_attempt is not None:
            old = DocumentScope(scope.tenant, scope.knowledge_base_id, scope.document_id, 1, context.cleanup_attempt)
            await self.store.delete_attempt(old)
            previous, _ = await self.store.list_chunks(old, limit=1)
            if previous:
                raise IndexFailure("INDEX_FAILED", 502, stopped=False)
        content = await asyncio.to_thread(read_original, self.root, context)
        if context.file_type == "PDF":
            sections = await extract_pdf(content)
        else:
            try:
                sections = [Passage(content.decode("utf-8-sig"), None)]
            except UnicodeError:
                raise IndexFailure("DOCUMENT_INVALID") from None
            if "\x00" in sections[0].text:
                raise IndexFailure("DOCUMENT_INVALID")
        passages = cut_passages(sections)
        expected: set[str] = set()
        sample: list[float] | None = None
        try:
            for start in range(0, len(passages), BATCH):
                group = passages[start:start + BATCH]
                sparse = [self._encode_sparse(passage.text) for passage in group]
                vectors = await self.embedding.embed([passage.text for passage in group])
                if sample is None:
                    sample = vectors[0]
                chunks = [ChunkVector(start + i, vector, passage.text, passage.page, encoding)
                          for i, (passage, vector, encoding) in enumerate(zip(group, vectors, sparse, strict=True))]
                expected.update(await self.store.upsert(scope, chunks))
        except IndexFailure:
            if expected:
                await self.store.delete_attempt(scope)
                remaining_points, _ = await self.store.list_chunks(scope, limit=1)
                if remaining_points:
                    raise IndexFailure("INDEX_FAILED", 502, stopped=False) from None
            raise

        actual: set[str] = set()
        cursor = None
        for _ in range(MAX_CHUNKS):
            refs, cursor = await self.store.list_chunks(scope, limit=self.store.page_limit, offset=cursor,
                                                        verify_vectors=self._sparse_encoder is not None)
            if any(ref.chunk_id in actual for ref in refs):
                break
            actual.update(ref.chunk_id for ref in refs)
            if cursor is None:
                break
        if cursor is not None or actual != expected or len(actual) != len(passages) or sample is None:
            raise IndexFailure("INDEX_FAILED", 502)
        hits = await self.store.search(scope.tenant, sample, top_k=1, scope=scope)
        if not hits or hits[0].ref.chunk_id not in expected or not math.isfinite(hits[0].score):
            raise IndexFailure("INDEX_FAILED", 502)
        return len(passages)

    def _encode_sparse(self, text: str) -> SparseEncoding | None:
        if self._sparse_encoder is None:
            return None
        try:
            result = self._sparse_encoder.encode(text)
            if not isinstance(result, SparseEncoding) or not result.indices:
                raise ValueError("Missing document sparse terms")
            return result
        except (ValueError, RuntimeError):
            raise IndexFailure("EMBEDDING_FAILED", 502) from None
