import asyncio
import json

import pytest

from app.semantics.trusted_context import ContextP01Context, projection_fingerprint
from app.transport.sse_encoder import ContextDoneEvent, SSEEncoder, StatusEvent
from app.transport.sse_transport import _real_result
from app.workers.agent_worker import AgentWorkerError
from test_agent_worker import CONTEXT, java_reply, model_event, model_reply, offline, sales_data, tool_reply, unexpected


GOAL_ID = "ca4cc4eb-b040-4ffc-939e-afe41f23ad91"
ATTEMPT = "2a608bb5-53df-4f34-b06a-507095045030"
PROFILE = "p11-context-v1"
DAY = {"start_time": "2026-10-31T16:00:00.000Z", "end_time": "2026-11-01T16:00:00.000Z",
       "time_zone": "Asia/Shanghai"}


def trusted(question, *, answer):
    cursor = {"user_seq": "11", "previous_execution_id": "80" if answer else None, "eligible_source": None}
    binding = {"version": PROFILE, "action": "ANSWER" if answer else "TURN", "user_message_id": "105",
               "user_seq": "11", "turn_time_anchor": "2026-11-02T15:59:59.000Z", "history_cursor": cursor,
               "clarification_ref": {"id": GOAL_ID, "submitted_version": "1", "claim_version": "2"} if answer else None}
    goal = {"id": GOAL_ID, "version": "2", "origin_execution_id": "80", "origin_user_message_id": "103",
            "asked_by_execution_id": "80", "clarification_message_id": "104", "step_no": 1,
            "claimed_by_execution_id": CONTEXT.execution_id, "missing_slots": ["TIME_RANGE"],
            "confirmed_context": {"metrics": ["GROSS_SALES_AMOUNT"], "interval": None, "basis": "PAID_AT_GROSS"},
            "expires_at": "2026-11-02T16:10:00.000Z"} if answer else None
    context = ContextP01Context.model_validate({**CONTEXT.model_dump(mode="json"), "question": question,
        "server_time": "2026-11-02T16:00:01.000Z", "deadline_at": "2026-11-02T16:03:00.000Z",
        "grant_expires_at": "2026-11-02T16:03:30.000Z", "allowed_actions": ["context.read", "sales.read"],
        "context_binding": binding, "context_projection": {"version": PROFILE, "history_cursor": cursor,
        "eligible_source": None, "snapshots": []}, "clarification_projection": goal, "projection_digest": "0" * 64})
    return context.model_copy(update={"projection_digest": projection_fingerprint(
        context, context.context_binding, context.context_projection, context.clarification_projection)})


def semantic(*, answer, valid=True):
    metrics = [] if answer else [{"metric": "GROSS_SALES_AMOUNT", "evidence": {"quote": "销售额", "occurrence": None}}]
    proposal = {"intent": "BUSINESS_ANALYTICS" if valid else "UNSUPPORTED",
                "relation": "CONTINUE" if answer else "INDEPENDENT", "relation_evidence": None,
                "source_execution_id": None, "metrics": metrics,
                "time": {"kind": "YESTERDAY", "evidence": {"quote": "昨天", "occurrence": None}} if answer and valid else None,
                "has_other_conditions": False}
    return model_reply(model_event({"content": json.dumps(proposal, ensure_ascii=False)}, "stop"))


@pytest.mark.parametrize(("question", "answer", "reason"), [
    ("帮我查一下销售额。", False, "MISSING_TIME"),
    ("麻烦统计销售额", False, "MISSING_TIME"),
    ("还没想好", True, "INVALID_ANSWER"),
])
def test_clarification_and_retry_have_two_model_stages_and_do_not_dispatch(question, answer, reason):
    async def run():
        async with offline(lambda _: semantic(answer=answer, valid=not answer), unexpected,
                           context=trusted(question, answer=answer)) as harness:
            result = await harness.run()
        assert result.context_decision["reason"] == reason
        assert result.context_decision["missing_slots"] == ["TIME_RANGE"]
        assert result.answer == "" and result.tool_references == ()
        assert [item.stage for item in result.model_usage] == ["INTERPRET", "REVIEW"]
        context = trusted(question, answer=answer)
        headers = {"execution_id": context.execution_id, "conversation_id": context.conversation_id,
                   "requestId": context.requestId, "timestamp": context.server_time}
        encoder = SSEEncoder(execution_id=context.execution_id, conversation_id=context.conversation_id,
                             request_id=context.requestId, real_validation=True, context_profile=True)
        encoder.encode(StatusEvent(**headers, seq=1, stage="generating", message="ready"))
        frame = encoder.encode(ContextDoneEvent(**headers, seq=2, status="CLARIFY_REQUIRED",
                context_decision=result.context_decision, execution_result=_real_result(result.model_usage, (), semantic=True)))
        payload = json.loads(frame.splitlines()[1].removeprefix(b"data: "))
        assert payload["status"] == "CLARIFY_REQUIRED" and payload["execution_result"]["tool_calls"] == []

    asyncio.run(run())


@pytest.mark.parametrize("permit_valid", [True, False])
def test_answer_uses_start_anchor_across_midnight_and_requires_matching_permit(permit_valid):
    async def run():
        requests = []
        model_calls = []

        def model(request):
            model_calls.append(request)
            if len(model_calls) <= 2:
                return semantic(answer=True)
            if len(model_calls) == 3:
                return tool_reply(DAY, call_id="sales-1")
            return model_reply(model_event({"content": "不采用模型给出的 99.99"}, "stop"))

        def java(request):
            requests.append(request.url.path)
            assert json.loads(request.content) == {"tool_call_id": "sales-1", **DAY}
            if request.url.path.endswith("/permit"):
                assert "X-ShopPilot-Dispatch-Attempt" not in request.headers
                return java_reply(data={"attempt_id": ATTEMPT if permit_valid else "invalid"})
            assert permit_valid and request.headers["X-ShopPilot-Dispatch-Attempt"] == ATTEMPT
            facts = sales_data("7.25", "1")
            facts["interval"] = {**DAY, "boundary": "[start,end)"}
            facts["daily"] = [{"business_date": "2026-11-01", "sales_amount": "7.25", "paid_order_count": "1"}]
            return java_reply(data=facts)

        async with offline(model, java, context=trusted("昨天", answer=True)) as harness:
            if permit_valid:
                result = await harness.run()
                assert len(result.tool_references) == 1
                assert "7.25 CNY" in result.answer and "99.99" not in result.answer
            else:
                with pytest.raises(AgentWorkerError):
                    await harness.run()
        expected = ["/internal/v1/tools/sales-summary/permit"]
        if permit_valid:
            expected.append("/internal/v1/tools/sales-summary")
        assert requests == expected

    asyncio.run(run())


def test_projection_cannot_reuse_digest_with_another_question_or_execution():
    original = trusted("昨天", answer=True)
    original.verified_turn()
    with pytest.raises(ValueError, match="Projection digest mismatch"):
        original.model_copy(update={"question": "前天"}).verified_turn()
    with pytest.raises(ValueError, match="Clarification is not bound"):
        original.model_copy(update={"execution_id": "42"}).verified_turn()
