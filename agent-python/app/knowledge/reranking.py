"""候选重排协议。千问适配器须由获批调用方显式注入。"""

import asyncio
import json
import math
from collections.abc import Sequence
from dataclasses import dataclass
from typing import Protocol

import httpx
from pydantic import Field, ValidationError

from app.schemas import StrictModel

RERANK_ENDPOINT = "https://maas.qianwenaiapi.com/compatible-api/v1/reranks"
MAX_RERANK_DOCUMENTS = 16
_MAX_TEXT_BYTES = 3200
_MAX_WEIGHTED_TEXT_BYTES = 24_000


class RerankingUnavailable(RuntimeError):
    def __init__(self) -> None:
        super().__init__("Reranking unavailable")


@dataclass(frozen=True)
class Relevance:
    index: int
    score: float


class Reranker(Protocol):
    async def rank(self, query: str, documents: Sequence[str]) -> Sequence[Relevance]: ...


class _Result(StrictModel):
    index: int
    relevance_score: float
    # 此字段即使存在也不参与排序及正文构造。
    document: dict[str, str] | None = None


class _Usage(StrictModel):
    total_tokens: int = Field(ge=0)


class _Response(StrictModel):
    id: str
    object: str
    model: str
    results: list[_Result]
    usage: _Usage | None = None


def validate_ranking(results: Sequence[Relevance], size: int) -> None:
    if (
        len(results) != size
        or any(not isinstance(item, Relevance) or type(item.index) is not int or not 0 <= item.index < size
               or type(item.score) not in {float, int} or not 0 <= item.score <= 1 or not math.isfinite(item.score)
               for item in results)
        or len({item.index for item in results}) != size
    ):
        raise RerankingUnavailable()


class QwenReranker:
    """复用宿主所有的 HTTP 客户端，使用独立专用凭据；不随应用默认创建。"""

    def __init__(self, client: httpx.AsyncClient, credential: str, *, model: str) -> None:
        if model != "qwen3-rerank" or not credential or any(not 33 <= ord(ch) <= 126 for ch in credential):
            raise ValueError("Invalid explicit reranker configuration")
        self._client, self._credential, self._model = client, credential, model

    async def rank(self, query: str, documents: Sequence[str]) -> tuple[Relevance, ...]:
        try:
            if not 1 <= len(documents) <= MAX_RERANK_DOCUMENTS:
                raise RerankingUnavailable()
            sizes = [len(text.encode("utf-8")) for text in (query, *documents)]
            if (any(not 1 <= size <= _MAX_TEXT_BYTES for size in sizes)
                    or sizes[0] * len(documents) + sum(sizes[1:]) > _MAX_WEIGHTED_TEXT_BYTES):
                raise RerankingUnavailable()
            body = json.dumps({"model": self._model, "query": query, "documents": list(documents),
                               "top_n": len(documents)}, ensure_ascii=False, separators=(",", ":")).encode()
            if len(body) > 32 * 1024:
                raise RerankingUnavailable()
            async with asyncio.timeout(5), self._client.stream(
                "POST", RERANK_ENDPOINT,
                headers={"Authorization": f"Bearer {self._credential}", "Content-Type": "application/json"},
                content=body, follow_redirects=False,
            ) as response:
                if (response.status_code != 200
                        or response.headers.get("content-type", "").split(";", 1)[0].strip().lower() != "application/json"):
                    raise RerankingUnavailable()
                data = bytearray()
                async for block in response.aiter_bytes():
                    if len(data) + len(block) > 64 * 1024:
                        raise RerankingUnavailable()
                    data.extend(block)
            decoded = _Response.model_validate_json(data)
            if decoded.model != self._model or decoded.object != "list":
                raise RerankingUnavailable()
            results = tuple(Relevance(result.index, result.relevance_score) for result in decoded.results)
            validate_ranking(results, len(documents))
            return tuple(sorted(results, key=lambda item: (-item.score, item.index)))
        except (httpx.HTTPError, TimeoutError, ValidationError, UnicodeError, AttributeError):
            raise RerankingUnavailable() from None
