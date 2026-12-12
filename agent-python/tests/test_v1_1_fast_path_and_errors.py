"""V1.1 Batch 01 专项测试：简单对话快速路径、商品查询能力限制、错误处理与分阶段性能日志。"""

import asyncio
from dataclasses import replace
import json
import logging
from pathlib import Path
import time
import pytest

from app.clients.p02_client import P02Client
from app.clients.qwen_provider import CleanupStatus, ModelObservation
from app.core.internal_auth import InternalServiceAuth
from app.core.settings import SEMANTIC_SSE_PROFILE, Settings
from app.execution.execution_orchestrator import AgentStreamFailed, ExecutionOrchestrator
from app.execution.execution_registry import ExecutionRegistry
from app.semantics.fast_path import (
    CAPABILITY_ANALYTICS_MESSAGE, CAPABILITY_INVENTORY_MESSAGE, CAPABILITY_ORDER_MESSAGE,
    CAPABILITY_PRODUCT_MESSAGE, MISSING_BUSINESS_PARAM_MESSAGE, SAFE_CAPABILITY_REPLY,
    SAFE_GREETING_REPLY, SAFE_THANKS_REPLY, classify_unsupported_capability, match_fast_path,
)
from app.semantics.validator import SemanticValidator
from app.transport.event_buffer import EventBufferManager
from app.transport.sse_encoder import SemanticDoneEvent
from app.transport.sse_transport import SSETransport
from app.workers.agent_worker import AgentWorker, AgentWorkerError
from tests.test_unified_intent import candidate as semantic_candidate
from tests.test_b3_worker_integration import BODY, CONTEXT, FINAL, HEADERS, P01, ScriptedProvider, incoming, stack
import httpx


@pytest.mark.parametrize(("question", "expected_kind", "expected_reply"), [
    ("你好", "GREETING", SAFE_GREETING_REPLY),
    ("你好？", "GREETING", SAFE_GREETING_REPLY),
    ("您好！", "GREETING", SAFE_GREETING_REPLY),
    ("Hi", "GREETING", SAFE_GREETING_REPLY),
    ("Hello!", "GREETING", SAFE_GREETING_REPLY),
    ("早上好", "GREETING", SAFE_GREETING_REPLY),
    ("你是谁？", "CAPABILITY", SAFE_CAPABILITY_REPLY),
    ("你能做什么？", "CAPABILITY", SAFE_CAPABILITY_REPLY),
    ("你支持哪些功能", "CAPABILITY", SAFE_CAPABILITY_REPLY),
    ("谢谢", "THANKS", SAFE_THANKS_REPLY),
    ("非常感谢！", "THANKS", SAFE_THANKS_REPLY),
    ("thanks!", "THANKS", SAFE_THANKS_REPLY),
])
def test_fast_path_matches_standalone_simple_dialogs(question, expected_kind, expected_reply):
    matched = match_fast_path(question)
    assert matched is not None
    assert matched.kind == expected_kind
    assert matched.reply == expected_reply


@pytest.mark.parametrize("question", [
    "你好，帮我查一下今天销售额",
    "您好，请问昨天卖了多少钱？",
    "Hi, 昨天的付款订单数是多少",
    "你好，我的店铺现在有什么商品？",
    "知识库：你好",
    "知识库：退货规则是什么",
    "帮我查一下昨天的销售额",
    "谢谢，再查一下前天销售额",
    "你好 " + "哈" * 40,
])
def test_fast_path_never_intercepts_mixed_or_business_queries(question):
    assert match_fast_path(question) is None


def test_capability_reply_accurately_lists_six_open_capabilities():
    assert "商品列表" in SAFE_CAPABILITY_REPLY
    assert "订单列表" in SAFE_CAPABILITY_REPLY
    assert "销售额" in SAFE_CAPABILITY_REPLY
    assert "知识库" in SAFE_CAPABILITY_REPLY
    assert "库存" in SAFE_CAPABILITY_REPLY
    assert "暂不支持" in SAFE_CAPABILITY_REPLY


@pytest.mark.parametrize(("question", "expected_message"), [
    ("帮我新增一个商品并修改价格", CAPABILITY_PRODUCT_MESSAGE),
    ("帮我删除商品 SKU-001", CAPABILITY_PRODUCT_MESSAGE),
    ("看看有哪些库存不足的商品", CAPABILITY_INVENTORY_MESSAGE),
    ("帮我自动发货这笔订单", CAPABILITY_ORDER_MESSAGE),
    ("帮我取消订单 ORD-001", CAPABILITY_ORDER_MESSAGE),
    ("排除退款之后昨天赚了多少利润？", CAPABILITY_ANALYTICS_MESSAGE),
])
def test_unsupported_capability_classifier(question, expected_message):
    classified = classify_unsupported_capability(question)
    assert classified == ("CAPABILITY_UNSUPPORTED", expected_message)


def test_supported_product_and_order_queries_are_not_blocked_by_fast_path():
    assert classify_unsupported_capability("我的店铺现在有什么商品？") is None
    assert classify_unsupported_capability("帮我查一下店铺商品列表") is None
    assert classify_unsupported_capability("帮我查一下订单列表") is None
    assert classify_unsupported_capability("昨天有哪些已付款订单？") is None
    assert classify_unsupported_capability("知识库：本店商品的退换货规则是什么？") is None
    assert classify_unsupported_capability("昨天的销售额是多少？") is None


def test_worker_fast_path_zero_provider_calls_and_timings():
    provider_created = []

    def fail_if_created():
        provider_created.append(True)
        raise AssertionError("Fast path must not create or invoke Qwen provider")

    async def run():
        context = CONTEXT.model_copy(update={"question": "你好？"})
        registry = ExecutionRegistry()
        reservation = await registry.reserve(context.execution_id)
        p01_res = await registry.begin_p01(reservation)
        await registry.confirm_closed(p01_res)
        await registry.start_running(reservation, context)
        auth = InternalServiceAuth(Settings(
            python_to_java_service_key="py-to-java-test-key",
            java_to_python_service_key="java-to-py-test-key",
            java_internal_base_url="http://127.0.0.1:8080",
        ))
        async with httpx.AsyncClient(base_url="http://127.0.0.1:8080") as client:
            worker = AgentWorker(
                fail_if_created, P02Client(client, auth), registry,
                semantics=SemanticValidator(version=2), fast_path_enabled=True,
            )
            started = time.perf_counter()
            result = await worker.run(reservation, context, grant="a" * 43)
            elapsed_ms = (time.perf_counter() - started) * 1000
        await registry.abandon(reservation)
        await registry.shutdown()

        assert result.fast_path == "GREETING"
        assert result.answer == SAFE_GREETING_REPLY
        assert result.model_calls == 0
        assert result.model_usage == ()
        assert result.tool_calls == ()
        assert provider_created == []
        assert result.timings is not None
        assert result.timings.semantic_resolution_ms is None
        assert result.timings.provider_total_ms is None
        assert result.timings.provider_first_token_ms is None
        assert result.timings.tool_execution_ms is None
        assert result.timings.knowledge_retrieval_ms is None
        assert result.timings.worker_total_ms is not None and result.timings.worker_total_ms >= 0
        assert elapsed_ms < 500

    asyncio.run(run())


def test_j01_sse_fast_path_and_product_query_end_to_end(caplog):
    async def run_case(question: str):
        context = {**CONTEXT.model_dump(), "question": question}
        provider = ScriptedProvider([FINAL])
        async with stack(context=context, provider=provider, semantics=SemanticValidator(version=2)) as lane:
            lane.orchestrator._agent_worker._fast_path_enabled = True
            buffers = EventBufferManager(lane.registry)
            transport = SSETransport(lane.registry, buffers, lane.preflight, real_validation=True, semantic=True)
            request = incoming(
                body={**BODY, "question": question},
                headers={**HEADERS, "x-shoppilot-internal-sse": SEMANTIC_SSE_PROFILE},
                receive_disconnect=asyncio.Event(),
            )
            messages = []

            async def send(message):
                messages.append(message)

            await asyncio.wait_for(transport(request.scope, request.receive, send), 5)
            await lane.registry.shutdown()
            await transport.reap()
            if transport._reaper is not None:
                await transport._reaper
            assert lane.sent == [P01]
            assert provider.budgets == []
            frames = [m["body"].splitlines() for m in messages[1:] if m["body"].startswith(b"event:")]
            return [(f[0].decode(), json.loads(f[1].removeprefix(b"data: "))) for f in frames]

    with caplog.at_level(logging.INFO, logger="app.transport.sse_transport"):
        greeting_frames = asyncio.run(run_case("你好？"))
        capability_frames = asyncio.run(run_case("你能做什么？"))
        inventory_frames = asyncio.run(run_case("看看有哪些库存不足的商品？"))

    # 1. 简单问候快速路径：SUCCEEDED + fast_path=GREETING + 0 模型调用
    assert [name for name, _ in greeting_frames] == ["event: status", "event: delta", "event: done"]
    assert greeting_frames[1][1]["text"] == SAFE_GREETING_REPLY
    g_done = greeting_frames[2][1]
    assert g_done["status"] == "SUCCEEDED"
    assert g_done["execution_result"]["fast_path"] == "GREETING"
    assert g_done["execution_result"]["model_usage"] == []
    assert g_done["execution_result"]["tool_calls"] == []

    # 2. 能力介绍快速路径：SUCCEEDED + fast_path=CAPABILITY + 0 模型调用
    assert [name for name, _ in capability_frames] == ["event: status", "event: delta", "event: done"]
    assert capability_frames[1][1]["text"] == SAFE_CAPABILITY_REPLY
    assert capability_frames[2][1]["execution_result"]["fast_path"] == "CAPABILITY"

    # 3. 未开放库存能力：FAILED + CAPABILITY_UNSUPPORTED（绝非 PARAM_INVALID，也绝不误标 SUCCEEDED）
    assert [name for name, _ in inventory_frames] == ["event: error", "event: done"]
    p_err = inventory_frames[0][1]
    p_done = inventory_frames[1][1]
    assert p_err["code"] == "CAPABILITY_UNSUPPORTED"
    assert p_err["message"] == CAPABILITY_INVENTORY_MESSAGE
    assert p_done["status"] == "FAILED"
    assert p_done["execution_result"]["error_code"] == "CAPABILITY_UNSUPPORTED"
    assert p_done["execution_result"]["error_message"] == CAPABILITY_INVENTORY_MESSAGE
    assert p_done["execution_result"]["model_usage"] == []

    # 4. 分阶段性能日志存在、按 execution_id 关联、未执行阶段显式标记 unexecuted 且不泄露用户输入
    timing_logs = [rec.getMessage() for rec in caplog.records if "agent_phase_timing" in rec.getMessage()]
    assert len(timing_logs) == 3
    for line in timing_logs:
        assert f"execution_id={BODY['execution_id']}" in line
        assert "provider_total_ms=unexecuted" in line
        assert "tool_execution_ms=unexecuted" in line
        assert "库存不足的商品" not in line


def test_semantic_done_rejects_forged_fast_path():
    base = {
        "requestId": BODY["requestId"] if "requestId" in BODY else "11111111-1111-4111-8111-111111111111",
        "execution_id": "801",
        "conversation_id": "701",
        "seq": 3,
        "timestamp": "2026-12-12T06:00:00.000Z",
        "status": "FAILED",
        "execution_result": {
            "model_provider": None,
            "model_name": None,
            "prompt_tokens": None,
            "completion_tokens": None,
            "model_usage": [],
            "tool_calls": [],
            "resolved_context": None,
            "error_code": "CAPABILITY_UNSUPPORTED",
            "error_message": CAPABILITY_PRODUCT_MESSAGE,
            "fast_path": "GREETING",
        },
    }
    with pytest.raises(ValueError):
        SemanticDoneEvent.model_validate(base)


def test_shared_fast_path_vectors_match_contract():
    contract_path = Path(__file__).resolve().parents[2] / "docs" / "contracts" / "v1_1_fast_path_vectors.json"
    contract = json.loads(contract_path.read_text(encoding="utf-8"))
    replies = contract["canonical_replies"]
    assert replies == {
        "GREETING": SAFE_GREETING_REPLY,
        "CAPABILITY": SAFE_CAPABILITY_REPLY,
        "THANKS": SAFE_THANKS_REPLY,
    }
    vectors = contract["vectors"]
    assert len(vectors) >= 40
    for vector in vectors:
        matched = match_fast_path(vector["input"])
        expected = vector["expected"]
        if expected is None:
            assert matched is None, f"vector {vector['id']} should not match fast path"
        else:
            assert matched is not None, f"vector {vector['id']} should match {expected}"
            assert matched.kind == expected, f"vector {vector['id']} mismatch"
            assert matched.reply == replies[expected]


def test_fast_path_disabled_omits_wire_field_for_mixed_version_safety():
    class _SemanticScriptedProvider(ScriptedProvider):
        async def complete(self, messages, *, remaining_seconds, tools=(), on_observation=None, **_extra):
            completion = await super().complete(
                messages, remaining_seconds=remaining_seconds, tools=tools, on_observation=on_observation,
            )
            if on_observation is not None:
                on_observation(ModelObservation(
                    completion.model, completion.finish_reason, completion.usage, len(completion.tool_calls),
                ))
            return completion

    async def run_disabled():
        context = {**CONTEXT.model_dump(), "question": "你好？"}
        v2_chat = json.dumps({**semantic_candidate("你好？", "GREETING"), "schema_version": 2}, ensure_ascii=False)
        provider = _SemanticScriptedProvider([
            replace(FINAL, text=v2_chat),
            replace(FINAL, text=v2_chat),
            replace(FINAL, text=SAFE_GREETING_REPLY),
        ])
        async with stack(context=context, provider=provider, semantics=SemanticValidator(version=2)) as lane:
            # 默认关闭 fast_path，模拟未升级 Java 与新版 Python 混部
            assert lane.orchestrator._agent_worker._fast_path_enabled is False
            buffers = EventBufferManager(lane.registry)
            transport = SSETransport(lane.registry, buffers, lane.preflight, real_validation=True, semantic=True)
            request = incoming(
                body={**BODY, "question": "你好？"},
                headers={**HEADERS, "x-shoppilot-internal-sse": SEMANTIC_SSE_PROFILE},
                receive_disconnect=asyncio.Event(),
            )
            messages = []

            async def send(message):
                messages.append(message)

            await asyncio.wait_for(transport(request.scope, request.receive, send), 5)
            await lane.registry.shutdown()
            await transport.reap()
            if transport._reaper is not None:
                await transport._reaper
            frames = [m["body"].splitlines() for m in messages[1:] if m["body"].startswith(b"event:")]
            return [(f[0].decode(), json.loads(f[1].removeprefix(b"data: "))) for f in frames]

    frames = asyncio.run(run_disabled())
    done = frames[-1][1]
    assert done["status"] == "SUCCEEDED"
    assert "fast_path" not in done["execution_result"]
    assert len(done["execution_result"]["model_usage"]) == 3


def test_agent_stream_failed_maps_missing_param_and_capability_distinctly():
    cap_err = AgentWorkerError(
        "SEMANTIC_REJECTED",
        user_error_code="CAPABILITY_UNSUPPORTED",
        user_message=CAPABILITY_PRODUCT_MESSAGE,
    )
    mapped_cap = AgentStreamFailed(cap_err)
    assert mapped_cap.code == "CAPABILITY_UNSUPPORTED"
    assert mapped_cap.user_message == CAPABILITY_PRODUCT_MESSAGE

    param_err = AgentWorkerError(
        "SEMANTIC_REJECTED",
        user_error_code="MISSING_BUSINESS_PARAM",
        user_message=MISSING_BUSINESS_PARAM_MESSAGE,
    )
    mapped_param = AgentStreamFailed(param_err)
    assert mapped_param.code == "MISSING_BUSINESS_PARAM"
    assert mapped_param.user_message == MISSING_BUSINESS_PARAM_MESSAGE
