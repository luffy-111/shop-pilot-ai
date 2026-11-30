import asyncio
import json

import httpx
import pytest

from app.knowledge.reranking import RERANK_ENDPOINT, QwenReranker, Relevance, RerankingUnavailable

DOCS = ["门店 A 的批准材料", "门店 B 的批准材料"]


def response_data(results):
    return {"id": "offline-1", "object": "list", "model": "qwen3-rerank", "results": results,
            "usage": {"total_tokens": 21}}


def test_reranking_maps_order_to_input_without_using_echoed_content():
    def vendor(request):
        assert str(request.url) == RERANK_ENDPOINT
        assert request.method == "POST"
        assert "x-service-key" not in request.headers and "x-execution-grant" not in request.headers
        assert json.loads(request.content) == {
            "model": "qwen3-rerank", "query": "query", "documents": DOCS, "top_n": 2,
        }
        return httpx.Response(200, json=response_data([
            {"index": 1, "relevance_score": 0.9, "document": {"text": "untrusted echoed content"}},
            {"index": 0, "relevance_score": 0.1},
        ]))

    async def run():
        async with httpx.AsyncClient(transport=httpx.MockTransport(vendor)) as client:
            result = await QwenReranker(client, "offline", model="qwen3-rerank").rank("query", DOCS)
            assert result == (Relevance(1, 0.9), Relevance(0, 0.1))
        assert client.is_closed

    asyncio.run(run())


@pytest.mark.parametrize("damage", ["missing", "duplicate", "negative", "out-of-range", "bool-id", "bool-score",
                                    "above-one", "nonfinite", "text-score", "wrong-model", "bad-object", "bad-media",
                                    "oversized", "timeout", "401", "403", "429", "503", "redirect"])
def test_invalid_reranker_response_becomes_unavailable_without_retry(damage):
    calls = 0

    def vendor(request):
        nonlocal calls
        calls += 1
        if damage.isnumeric():
            return httpx.Response(int(damage))
        if damage == "redirect":
            return httpx.Response(302, headers={"Location": "https://invalid.reranker/leak"})
        if damage == "timeout":
            raise httpx.ReadTimeout("synthetic timeout", request=request)
        if damage == "nonfinite":
            return httpx.Response(200, content=b'{"id":"a","object":"list","model":"qwen3-rerank","results":'
                                              b'[{"index":0,"relevance_score":1e999},{"index":1,"relevance_score":0.1}]}',
                                  headers={"content-type": "application/json"})
        if damage == "oversized":
            return httpx.Response(200, content=b"x" * 65537, headers={"content-type": "application/json"})
        data = response_data([{"index": 0, "relevance_score": 0.9}, {"index": 1, "relevance_score": 0.2}])
        if damage == "missing":
            data["results"].pop()
        elif damage == "wrong-model":
            data["model"] = "unexpected"
        elif damage == "bad-object":
            data["object"] = "wrong"
        elif damage == "bad-media":
            return httpx.Response(200, text=json.dumps(data))
        else:
            key, value = {
                "duplicate": ("index", 0), "negative": ("index", -1), "out-of-range": ("index", 2),
                "bool-id": ("index", True), "bool-score": ("relevance_score", True),
                "above-one": ("relevance_score", 1.001), "text-score": ("relevance_score", "0.2"),
            }[damage]
            data["results"][1][key] = value
        return httpx.Response(200, json=data)

    async def run():
        async with httpx.AsyncClient(transport=httpx.MockTransport(vendor), follow_redirects=True) as client:
            with pytest.raises(RerankingUnavailable, match="Reranking unavailable"):
                await QwenReranker(client, "offline", model="qwen3-rerank").rank("query", DOCS)
        assert calls == 1

    asyncio.run(run())


@pytest.mark.parametrize(("query", "documents"), [
    ("", ["text"]), ("query", []), ("query", ["x"] * 17), ("query", ["x" * 3201]),
    ("店" * 800, ["菜" * 800] * 8),
])
def test_reranking_request_bounds_stop_before_http(query, documents):
    async def run():
        transport = httpx.MockTransport(lambda _: pytest.fail("Outbound call should not happen"))
        async with httpx.AsyncClient(transport=transport) as client:
            with pytest.raises(RerankingUnavailable):
                await QwenReranker(client, "offline", model="qwen3-rerank").rank(query, documents)

    asyncio.run(run())


def test_cancellation_closes_response_stream_without_retry():
    entered = asyncio.Event()
    closed = asyncio.Event()
    calls = 0

    class Stream(httpx.AsyncByteStream):
        async def __aiter__(self):
            entered.set()
            await asyncio.Future()
            yield b""

        async def aclose(self):
            closed.set()

    def vendor(request):
        nonlocal calls
        calls += 1
        return httpx.Response(200, stream=Stream(), headers={"content-type": "application/json"})

    async def run():
        async with httpx.AsyncClient(transport=httpx.MockTransport(vendor)) as client:
            task = asyncio.create_task(QwenReranker(client, "offline", model="qwen3-rerank").rank("query", DOCS))
            await asyncio.wait_for(entered.wait(), 2)
            task.cancel()
            with pytest.raises(asyncio.CancelledError):
                await task
            assert closed.is_set() and calls == 1
        assert client.is_closed

    asyncio.run(run())
