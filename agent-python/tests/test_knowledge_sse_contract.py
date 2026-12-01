import asyncio
from pathlib import Path
from types import SimpleNamespace

import pytest

from app.clients.qwen_provider import ModelObservation, Usage
from app.clients.qdrant_store import DocumentScope, TenantScope, _point_id
from app.knowledge.answering import KnowledgeAnswer
from app.knowledge.retrieval import KnowledgeHit, SourceEvidence
from app.semantics.decision import ExecutionBinding
from app.transport.sse_encoder import SSEEncoder, UnifiedDoneEvent
from app.transport.sse_transport import _StreamSession
from app.workers.agent_worker import AgentResult, ModelCallReport


TRACE = "abcdefab-abcd-abcd-abcd-abcdefabcdef"
KEY = "offline-knowledge-cross-language-key"
FIXTURE = Path(__file__).resolve().parents[2] / "backend-java/src/test/resources/batch05/knowledge.sse"
EMPTY_FIXTURE = FIXTURE.with_name("knowledge-empty.sse")
UNIFIED_FIXTURE = FIXTURE.with_name("knowledge-unified.sse")


async def knowledge_frames(*, semantic=True, quotes=True, unified=False):
    reports = (
        ModelCallReport("1a2b3c4d-1234-4222-8222-123456789abc", 1, "SUCCEEDED",
                        ModelObservation("offline-model", "tool_calls", Usage(8, 2), 1)),
        ModelCallReport("1a2b3c4d-1234-4222-8222-123456789abd", 2, "SUCCEEDED",
                        ModelObservation("offline-model", "stop", Usage(9, 1), 0)),
    )
    chunk_id = _point_id(DocumentScope(TenantScope("1"), "1", "25", 1, 2), "knowledge-dense-v1", 0)
    hit = KnowledgeHit(SourceEvidence("25", chunk_id, "policy.md", None, None,
                                      2, "knowledge-dense-v1"), "退货规则：七天内退款。", 0.5)
    reports = reports if quotes else reports[:1]
    binding = None
    if unified:
        reports = (
            ModelCallReport("1a2b3c4d-1234-4222-8222-123456789abe", 1, "SUCCEEDED",
                            ModelObservation("offline-model", "stop", Usage(30, 10), 0), stage="INTERPRET"),
            ModelCallReport("1a2b3c4d-1234-4222-8222-123456789abf", 2, "SUCCEEDED",
                            ModelObservation("offline-model", "stop", Usage(30, 10), 0), stage="REVIEW"),
        ) + tuple(ModelCallReport(call.model_call_id, call.call_seq + 2, call.outcome, call.observation)
                  for call in reports)
        binding = ExecutionBinding("801", "701", TRACE, "101", "1")
    result = AgentResult("", len(reports), (), reports, knowledge=KnowledgeAnswer(
        "knowledge-1", "退货规则是什么？" if unified else "退货规则", ((hit, hit.text),) if quotes else (), binding,
    ))
    from app.transport.sse_encoder import RealDoneEvent, SemanticDoneEvent
    transport = SimpleNamespace(semantic=semantic, _knowledge_key=KEY,
                                real_done_type=UnifiedDoneEvent if unified else SemanticDoneEvent if semantic else RealDoneEvent)
    session = _StreamSession(transport, None)
    frames = []
    encoder = SSEEncoder(execution_id="801", conversation_id="701", request_id=TRACE,
                         real_validation=True, semantic=semantic, unified=unified)

    async def emit(event, **fields):
        frame = encoder.encode(event(execution_id="801", conversation_id="701", requestId=TRACE,
                                     seq=encoder.next_seq, timestamp="2026-11-30T09:00:00.000Z", **fields))
        frames.append(frame)

    session.emit = emit
    session.finished.set()
    await session.output_real(SimpleNamespace(result=result, request_id=TRACE, conversation_id="701",
                                              reservation=SimpleNamespace(execution_id="801")))
    return b"".join(frames)


def test_python_real_terminal_matches_java_contract_fixture():
    assert asyncio.run(knowledge_frames()) == FIXTURE.read_bytes().replace(b"\r\n", b"\n")


def test_unified_python_terminal_matches_java_contract_fixture():
    assert asyncio.run(knowledge_frames(unified=True)) == UNIFIED_FIXTURE.read_bytes().replace(b"\r\n", b"\n")
    assert b'"proof_version":2' in asyncio.run(knowledge_frames(unified=True, quotes=False))


@pytest.mark.parametrize("semantic", [True, False])
def test_no_evidence_is_bound_to_a_real_search_without_public_or_internal_delta(semantic):
    stream = asyncio.run(knowledge_frames(semantic=semantic, quotes=False))
    assert b'"tool_call_id":"knowledge-1"' in stream and b'"quotes":[]' in stream
    assert b'"proof":' in stream and b"event: delta" not in stream and b"event: sources" not in stream
    assert b'"status":"SUCCEEDED"' in stream
    if semantic:
        assert stream == EMPTY_FIXTURE.read_bytes().replace(b"\r\n", b"\n")
