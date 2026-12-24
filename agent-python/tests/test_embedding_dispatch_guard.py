import asyncio
import json

import httpx
import pytest

from app.clients.model_dispatch_client import ModelDispatchClient
from app.knowledge.indexing import DIMENSION, MODEL, IndexFailure, QwenEmbedding
from app.schemas import DemoLimits
from test_knowledge_retrieval import AUTH, GRANT, context


@pytest.mark.parametrize("case", [
    "zero", "max", "over", "bool", "duplicate", "timeout", "cancel", "missing", "oversize", "closed", "partial",
    "bad_claim", "bad_dispatch", "bad_ack", "lost_ack", "unknown_ack",
])
def test_embedding_dispatch_boundary(case):
    ctx = context().model_copy(update={"demo_limits": DemoLimits(chats=4, tools=2)})
    events = []
    invalid = case in {"over", "bool", "duplicate", "timeout", "cancel", "unknown_ack"}
    tokens = {"zero": 0, "over": 8193, "bool": True}.get(case, 8192)

    def java(request):
        step = request.url.path.split("/")[-1]
        events.append(step)
        assert request.headers["X-Execution-Grant"] == GRANT
        assert request.headers["X-Request-ID"] == ctx.requestId
        body = json.loads(request.content)
        assert body["call_seq"] == 0
        data = dict(execution_id=ctx.execution_id, call_seq=0, usage_verified=False, billing_unknown=False,
                    transport_dispatched=True, transport_dispatch_seq=0, dispatch_status="DISPATCHED")
        if step == "claim":
            assert body == {"call_seq": 0, "stage": "EMBEDDING"}
            data.update(stage="EMBEDDING", limit=1, remaining_calls=0, claim_token="a" * 32,
                        transport_dispatched=False, transport_dispatch_seq=None, dispatch_status="NOT_DISPATCHED")
            if case == "bad_claim":
                data["call_seq"] = 1
        else:
            assert body["claim_token"] == "a" * 32
            if step == "dispatch" and case == "bad_dispatch":
                data["transport_dispatch_seq"] = False
            if step == "complete":
                status = "BILLING_UNKNOWN" if invalid else "USAGE_VERIFIED"
                assert body["dispatch_status"] == status
                if invalid:
                    assert "prompt_tokens" not in body and "completion_tokens" not in body
                else:
                    assert (body["prompt_tokens"], body["completion_tokens"]) == (tokens, 0)
                if case in {"lost_ack", "unknown_ack"}:
                    raise httpx.ReadTimeout("offline")
                data.update(dispatch_status=status, usage_verified=not invalid, billing_unknown=invalid)
                if case == "bad_ack":
                    data["usage_verified"] = False
        return httpx.Response(200, headers={"X-Request-ID": ctx.requestId},
                              json={"code": "OK", "requestId": ctx.requestId, "data": data})

    def vendor(request):
        events.append("http")
        assert json.loads(request.content)["input"] == ["商品"]
        if case in {"timeout", "unknown_ack"}:
            raise httpx.ReadTimeout("offline")
        if case == "cancel":
            raise asyncio.CancelledError()
        payload = json.dumps({"model": MODEL, "usage": {"total_tokens": tokens},
                              "data": [{"index": 0, "embedding": [1] * DIMENSION}]})
        if case == "duplicate":
            payload = payload.replace('"total_tokens":', '"total_tokens": 1, "total_tokens":')
        return httpx.Response(200, content=payload)

    async def run():
        async with httpx.AsyncClient(base_url="https://java.invalid", transport=httpx.MockTransport(java)) as client:
            guard = None if case == "missing" else ModelDispatchClient(client, AUTH)
            if case == "partial":
                guard.complete = None
            transport = None if case == "closed" else httpx.MockTransport(vendor)
            args = (ctx, GRANT, transport, guard)
            if case in ("zero", "max"):
                assert await QwenEmbedding.demo_query("商品", *args) == [1] * DIMENSION
            else:
                with pytest.raises(asyncio.CancelledError if case == "cancel" else IndexFailure):
                    await QwenEmbedding.demo_query("商" * 801 if case == "oversize" else "商品", *args)
            if case != "oversize":
                with pytest.raises(IndexFailure):
                    await QwenEmbedding.demo_query("商品", *args)
            if case in ("missing", "oversize", "closed", "partial"):
                assert not events
            elif case in ("bad_claim", "bad_dispatch"):
                assert events == (["claim"] if case == "bad_claim" else ["claim", "dispatch"])
            else:
                assert events == ["claim", "dispatch", "http", "complete"]
                assert ctx.demo_limits.billing_unknown == (invalid or case in {"lost_ack", "bad_ack"})

    asyncio.run(run())
