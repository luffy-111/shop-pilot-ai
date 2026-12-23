import asyncio
import json
from unittest.mock import AsyncMock

import httpx
import httpx2
import pytest

from app.clients.model_dispatch_client import (
    CLAIM_PATH,
    COMPLETE_PATH,
    DISPATCH_PATH,
    ModelDispatchClient,
    ModelDispatchRejected,
    ModelDispatchUnavailable,
)
from app.clients.qwen_provider import DispatchAuditStatus, ProviderError, QwenProvider, StructuredOutputMode
from app.core.internal_auth import InternalServiceAuth
from app.core.llm_settings import LLMSettings
from app.core.settings import Settings
from app.execution.execution_registry import ExecutionRegistry
from app.schemas import DemoLimits, P01Context
from app.semantics.model_session import ModelCallBudgetExhausted, ProviderSemanticSession
from app.semantics.validator import SemanticValidator
from app.workers.agent_worker import AgentWorker, AgentWorkerError, _Run
from tests.demo_stream import demo_reply
from tests.test_execution_registry import run_async


SETTINGS = LLMSettings(
    api_key="offline", provider="deepseek", model="deepseek-flash",
    base_url="https://api.deepseek.com", enable_thinking=False,
)
AUTH = InternalServiceAuth(Settings("in-cred-0123456789abcdef", "out-cred-0123456789abcdef", "https://java.invalid"))
GRANT = "G" * 43
REQ_ID = "11111111-1111-4111-8111-111111111111"
MESSAGES = [{"role": "system", "content": "规则"}, {"role": "user", "content": "商品"}]


class _InMemoryGuardServer:
    """模拟 Java MySQL 持久化门禁状态机，用于离线单测验证 Python 客户端与 Worker 协议集成。"""

    def __init__(self, *, limit: int = 4) -> None:
        self.limit = limit
        self.rows: dict[tuple[str, int], dict[str, object]] = {}
        self.transport_seq: dict[str, int] = {}
        self.valid_grants: dict[str, str] = {GRANT: "9001"}
        self.token_counter = 0

    def handle(self, request: httpx.Request) -> httpx.Response:
        assert request.headers.get("X-Service-Key") == AUTH.python_to_java_credential()
        req_id = request.headers.get("X-Request-ID")
        grant = request.headers.get("X-Execution-Grant")
        exec_id = self.valid_grants.get(grant or "")
        if exec_id is None:
            return self._reply(403, "EXECUTION_GRANT_INVALID", req_id, None)
        body = json.loads(request.content)
        path = request.url.path
        if path == CLAIM_PATH:
            if any(
                r["dispatch_status"] in ("DISPATCHED", "BILLING_UNKNOWN")
                for (eid, _), r in self.rows.items() if eid == exec_id
            ):
                return self._reply(403, "EXECUTION_SCOPE_DENIED", req_id, None)
            existing_seqs = [seq for (eid, seq) in self.rows if eid == exec_id]
            requested = body.get("call_seq")
            if requested is not None:
                if requested > self.limit:
                    return self._reply(403, "EXECUTION_SCOPE_DENIED", req_id, None)
                if (exec_id, requested) in self.rows:
                    return self._reply(409, "EXECUTION_ALREADY_EXISTS", req_id, None)
                seq = requested
            else:
                seq = max(existing_seqs, default=0) + 1
                if seq > self.limit:
                    return self._reply(403, "EXECUTION_SCOPE_DENIED", req_id, None)
            self.token_counter += 1
            token = f"{self.token_counter:032x}"
            row = {
                "execution_id": exec_id,
                "call_seq": seq,
                "claim_token": token,
                "stage": body["stage"],
                "dispatch_status": "NOT_DISPATCHED",
                "transport_dispatched": False,
                "transport_dispatch_seq": None,
                "usage_verified": False,
                "billing_unknown": False,
                "limit": self.limit,
                "remaining_calls": max(0, self.limit - (len(existing_seqs) + 1)),
            }
            self.rows[(exec_id, seq)] = row
            return self._reply(200, "OK", req_id, row)

        if path == DISPATCH_PATH:
            row = self.rows.get((exec_id, body["call_seq"]))
            if row is None or row["claim_token"] != body["claim_token"]:
                return self._reply(403, "EXECUTION_SCOPE_DENIED", req_id, None)
            if row["dispatch_status"] != "NOT_DISPATCHED":
                return self._reply(409, "EXECUTION_ALREADY_EXISTS", req_id, None)
            if any(
                r["dispatch_status"] in ("DISPATCHED", "BILLING_UNKNOWN")
                for (eid, _), r in self.rows.items() if eid == exec_id
            ):
                return self._reply(403, "EXECUTION_SCOPE_DENIED", req_id, None)
            next_seq = self.transport_seq.get(exec_id, 0) + 1
            self.transport_seq[exec_id] = next_seq
            row["dispatch_status"] = "DISPATCHED"
            row["transport_dispatched"] = True
            row["transport_dispatch_seq"] = next_seq
            return self._reply(200, "OK", req_id, {
                "execution_id": exec_id,
                "call_seq": row["call_seq"],
                "transport_dispatch_seq": next_seq,
                "dispatch_status": "DISPATCHED",
                "transport_dispatched": True,
                "usage_verified": False,
                "billing_unknown": False,
            })

        if path == COMPLETE_PATH:
            row = self.rows.get((exec_id, body["call_seq"]))
            if row is None or row["claim_token"] != body["claim_token"]:
                return self._reply(403, "EXECUTION_SCOPE_DENIED", req_id, None)
            status = body["dispatch_status"]
            row["dispatch_status"] = status
            if status == "USAGE_VERIFIED":
                row["usage_verified"] = True
                row["billing_unknown"] = False
            elif status == "BILLING_UNKNOWN":
                row["usage_verified"] = False
                row["billing_unknown"] = True
            return self._reply(200, "OK", req_id, {
                "execution_id": exec_id,
                "call_seq": row["call_seq"],
                "dispatch_status": status,
                "transport_dispatched": row["transport_dispatched"],
                "transport_dispatch_seq": row["transport_dispatch_seq"],
                "usage_verified": row["usage_verified"],
                "billing_unknown": row["billing_unknown"],
            })
        return self._reply(404, "RESOURCE_NOT_FOUND", req_id, None)

    @staticmethod
    def _reply(status: int, code: str, req_id: str | None, data: object) -> httpx.Response:
        return httpx.Response(
            status,
            headers={"content-type": "application/json", "X-Request-ID": req_id or REQ_ID},
            json={
                "code": code,
                "message": code,
                "data": data,
                "requestId": req_id or REQ_ID,
                "timestamp": "2026-12-23T12:00:00.000Z",
            },
        )


def _demo_context(question: str = "你好", *, execution_id: str = "9001") -> P01Context:
    return P01Context(
        demo_limits=DemoLimits(chats=4, tools=2),
        purpose="CHAT",
        merchant_id="1",
        user_id="1",
        execution_id=execution_id,
        conversation_id="901",
        requestId=REQ_ID,
        question=question,
        allowed_actions=["context.read", "sales.read", "products.top.read", "refunds.read"],
        deadline_at="2099-01-01T00:05:00.000Z",
        grant_expires_at="2099-01-01T00:05:00.000Z",
        server_time="2099-01-01T00:00:00.000Z",
        time_policy=None,
        statistics_policy=None,
    )


@run_async
async def test_worker_with_persistent_guard_lifecycle_and_oversize_preflight():
    guard_server = _InMemoryGuardServer(limit=4)
    vendor_sent = []

    def vendor(request):
        vendor_sent.append(request)
        return demo_reply({"content": "查询完成"})

    async with httpx.AsyncClient(base_url="https://java.invalid", transport=httpx.MockTransport(guard_server.handle)) as java_http:
        guard = ModelDispatchClient(java_http, AUTH)
        # 1. 正常调用：claim -> DISPATCHED -> USAGE_VERIFIED
        ctx = _demo_context("你好")
        reg = ExecutionRegistry()
        res = await reg.reserve("9001")
        await reg.start_task(res, lambda: asyncio.sleep(0))
        net = await reg.begin_p01(res)
        await reg.confirm_closed(net)
        await reg.start_running(res, ctx)
        worker = AgentWorker(
            lambda: QwenProvider(SETTINGS, transport=httpx2.MockTransport(vendor)),
            AsyncMock(), reg, dispatch_guard=guard,
        )
        result = await worker.run(res, ctx, grant=GRANT)
        assert result.logical_call_attempts == 1
        assert result.transport_dispatch_attempts == 1
        assert len(vendor_sent) == 1
        assert guard_server.rows[("9001", 1)]["dispatch_status"] == "USAGE_VERIFIED"

        # 2. 模拟第二个独立 Worker 进程收到超长请求：应拿到 call_seq=2，在传输前拒绝（NOT_DISPATCHED），不触发供应商 HTTP。
        ctx2 = _demo_context("查销售额 " + ("a" * 33000))
        reg2 = ExecutionRegistry()
        res2 = await reg2.reserve("9001")
        await reg2.start_task(res2, lambda: asyncio.sleep(0))
        net2 = await reg2.begin_p01(res2)
        await reg2.confirm_closed(net2)
        await reg2.start_running(res2, ctx2)
        worker2 = AgentWorker(
            lambda: QwenProvider(SETTINGS, transport=httpx2.MockTransport(vendor)),
            AsyncMock(), reg2, semantics=SemanticValidator(), dispatch_guard=guard,
        )
        with pytest.raises(AgentWorkerError) as caught:
            await worker2.run(res2, ctx2, grant=GRANT)
        assert caught.value.transport_dispatch_attempts == 0
        assert len(vendor_sent) == 1
        assert guard_server.rows[("9001", 2)]["dispatch_status"] == "NOT_DISPATCHED"
        assert guard_server.rows[("9001", 2)]["transport_dispatched"] is False


@run_async
async def test_guard_dispatch_rejection_fails_closed_before_vendor_http():
    vendor_sent = []

    def failing_guard(request: httpx.Request) -> httpx.Response:
        if request.url.path == CLAIM_PATH:
            return _InMemoryGuardServer._reply(200, "OK", REQ_ID, {
                "execution_id": "9001",
                "call_seq": 1,
                "claim_token": "a" * 32,
                "stage": "INTERPRET",
                "dispatch_status": "NOT_DISPATCHED",
                "transport_dispatched": False,
                "transport_dispatch_seq": None,
                "usage_verified": False,
                "billing_unknown": False,
                "limit": 4,
                "remaining_calls": 3,
            })
        return _InMemoryGuardServer._reply(403, "EXECUTION_SCOPE_DENIED", REQ_ID, None)

    async with httpx.AsyncClient(base_url="https://java.invalid", transport=httpx.MockTransport(failing_guard)) as java_http:
        guard = ModelDispatchClient(java_http, AUTH)
        state = _Run(
            AsyncMock(remaining_seconds=AsyncMock(return_value=30.0)),
            None,
            asyncio.get_running_loop().time() + 30,
            model_limit=4,
            dispatch_guard=guard,
            dispatch_execution_id="9001",
            dispatch_request_id=REQ_ID,
            dispatch_grant=GRANT,
        )
        limits = DemoLimits(chats=4, tools=2)
        async with QwenProvider(SETTINGS, transport=httpx2.MockTransport(vendor_sent.append)) as provider:
            provider.bind_demo(limits)
            session = ProviderSemanticSession(provider, state, state.record_semantic)
            with pytest.raises(ProviderError):
                await session.complete("INTERPRET", MESSAGES, mode=StructuredOutputMode.JSON_OBJECT)
        # 门禁拒绝派发时必须 fail-closed：0 供应商 HTTP、未标费用未知、状态 NOT_DISPATCHED。
        assert len(vendor_sent) == 0
        assert state.model_usage[0].dispatch_status is DispatchAuditStatus.NOT_DISPATCHED
        assert state.model_usage[0].billing_unknown is False
        assert limits.billing_unknown is False


@run_async
async def test_guard_client_rejects_duplicate_json_and_unreachable_server():
    def bad_json(_request: httpx.Request) -> httpx.Response:
        raw = b'{"code":"OK","code":"OK","requestId":"' + REQ_ID.encode() + b'","data":{}}'
        return httpx.Response(200, content=raw, headers={"content-type": "application/json", "X-Request-ID": REQ_ID})

    async with httpx.AsyncClient(base_url="https://java.invalid", transport=httpx.MockTransport(bad_json)) as java_http:
        guard = ModelDispatchClient(java_http, AUTH)
        with pytest.raises(ModelDispatchUnavailable):
            await guard.claim(execution_id="9001", request_id=REQ_ID, grant=GRANT, stage="AGENT")

    def denied(_request: httpx.Request) -> httpx.Response:
        return _InMemoryGuardServer._reply(403, "EXECUTION_GRANT_INVALID", REQ_ID, None)

    async with httpx.AsyncClient(base_url="https://java.invalid", transport=httpx.MockTransport(denied)) as java_http:
        guard = ModelDispatchClient(java_http, AUTH)
        with pytest.raises(ModelDispatchRejected) as caught:
            await guard.claim(execution_id="9001", request_id=REQ_ID, grant=GRANT, stage="AGENT")
        assert caught.value.code == "EXECUTION_GRANT_INVALID"
