import asyncio
import json
from datetime import datetime, timedelta, timezone
from types import SimpleNamespace

import pytest
from pydantic import ValidationError

from app.semantics.trusted_context import ContextP01Context, ContextProjection, evaluate_turn, projection_fingerprint
from app.transport.sse_encoder import ContextDoneEvent, SSEEncoder, StatusEvent
from app.transport.sse_transport import _real_result
from app.workers.agent_worker import AgentWorkerError
from phase11_context_peer import CLARIFY, RECENT, RECHECK, SWITCH, HistoryModel
from test_agent_worker import GRANT, java_reply, model_event, model_reply, offline, sales_data, tool_reply, unexpected
from test_context_turn import ATTEMPT, DAY, trusted


GROSS = "GROSS_SALES_AMOUNT"
COUNT = "PAID_ORDER_COUNT"
OLD_INTERVAL = {"start_time": "2026-10-10T04:00:00.000Z", "end_time": "2026-10-10T05:00:00.000Z",
                "time_zone": "Asia/Shanghai"}
EARLIER_DAY = {"start_time": "2026-10-30T16:00:00.000Z", "end_time": DAY["start_time"], "time_zone": "Asia/Shanghai"}


def _sign(context):
    return context.model_copy(update={"projection_digest": projection_fingerprint(
        context, context.context_binding, context.context_projection, context.clarification_projection)})


def _snapshot(execution="80", seq="9", interval=OLD_INTERVAL, metric=GROSS):
    return {"ref": {"execution_id": execution, "user_message_id": "103", "user_seq": seq,
                    "topic_root_execution_id": "77", "schema_version": 1, "policy_version": "paid-at-gross-v1",
                    "digest": "a" * 64},
            "approved_context": {"metrics": [metric], "interval": interval, "basis": "PAID_AT_GROSS"}}


def _context(question, *, snapshot=None, newer_invalid=False, execution=None):
    data = trusted(question, answer=False).model_dump(mode="json")
    if execution is not None:
        data["execution_id"] = execution
    if snapshot is not None:
        ref = snapshot["ref"]
        cursor = data["context_binding"]["history_cursor"]
        cursor.update(previous_execution_id=ref["execution_id"], eligible_source=ref)
        snapshots = [snapshot]
        if newer_invalid:
            blocked = _snapshot("81", "10")
            blocked["approved_context"] = None
            snapshots.insert(0, blocked)
        data["context_projection"].update(history_cursor=cursor, eligible_source=ref, snapshots=snapshots)
    return _sign(ContextP01Context.model_validate(data))


def _evidence(quote, occurrence=None):
    return {"quote": quote, "occurrence": occurrence}


def _proposal(*, prefix=None, source="80", metric=None, quote=None, time=None, negated=None):
    return {"intent": "BUSINESS_ANALYTICS", "relation": "CONTINUE" if prefix else "INDEPENDENT",
            "relation_evidence": _evidence(prefix) if prefix else None, "source_execution_id": source if prefix else None,
            "metrics": [{"metric": metric, "evidence": _evidence(quote)}] if metric else [],
            "time": time, "negated_time": _evidence(negated) if negated else None, "has_other_conditions": False,
            "metric_op": "REPLACE" if metric else "KEEP", "time_op": "REPLACE" if time else "CLEAR" if negated else "KEEP"}


def _time(quote, kind, **fields):
    return {"kind": kind, "evidence": _evidence(quote), **fields}


def _semantic(proposal, tokens=300):
    usage = () if tokens is None else (
        b'data: ' + json.dumps({"choices": [], "usage": {"prompt_tokens": tokens, "completion_tokens": 30}}).encode() + b'\n\n',
    )
    return model_reply(model_event({"content": json.dumps(proposal, ensure_ascii=False)}, "stop"), *usage)


async def _sales(context, proposal, interval, metric, expected_source, *, fixture=None):
    calls, requests = [], []
    call_id = "sales-1" if fixture is None else "p11-history"

    async def model(request):
        calls.append(json.loads(request.content))
        if fixture is not None:
            return await fixture.complete(calls[-1])
        if len(calls) <= 2:
            return _semantic(proposal)
        if len(calls) == 3:
            return tool_reply(interval, call_id=call_id)
        assert len(calls) == 4
        return model_reply(model_event({"content": "99.99 CNY"}, "stop"))

    def java(request):
        requests.append(request.url.path)
        assert request.headers["X-Execution-Grant"] == GRANT
        assert json.loads(request.content) == {"tool_call_id": call_id, **interval}
        if len(requests) == 1:
            assert request.url.path.endswith("/permit")
            return java_reply(data={"attempt_id": ATTEMPT})
        assert request.headers["X-ShopPilot-Dispatch-Attempt"] == ATTEMPT
        facts = sales_data("0.00", "0")
        shanghai = timezone(timedelta(hours=8))
        first = datetime.fromisoformat(interval["start_time"]).astimezone(shanghai).date()
        last = (datetime.fromisoformat(interval["end_time"]) - timedelta(milliseconds=1)).astimezone(shanghai).date()
        days = [{"business_date": (first + timedelta(days=i)).isoformat(), "sales_amount": "0.00", "paid_order_count": "0"}
                for i in range((last - first).days + 1)]
        facts.update(interval={**interval, "boundary": "[start,end)"}, daily=days)
        return java_reply(data=facts)

    async with offline(model, java, context=context) as harness:
        result = await harness.run()
    assert len(requests) == 2 and result.sales_verified and "99.99" not in result.answer
    assert calls[0]["messages"][1] == calls[1]["messages"][1]
    projection = json.loads(calls[0]["messages"][1]["content"])["trusted"]
    assert projection["anchor"] == context.context_binding.turn_time_anchor
    if expected_source:
        assert projection["source"] == context.context_projection.snapshots[0].model_dump(mode="json")
    assert calls[0]["messages"][0]["content"].startswith("INTERPRET ")
    assert calls[1]["messages"][0]["content"].startswith("REVIEW ")
    assert [entry.stage for entry in result.model_usage] == ["INTERPRET", "REVIEW", "AGENT", "AGENT"]
    assert result.context_decision is None
    assert result.sales_evidence.model_dump(mode="json") == {
        "version": "p11-sales-evidence-v1", "projection_digest": context.projection_digest,
        "relation": "CONTINUE" if expected_source else "INDEPENDENT", "source_execution_id": expected_source,
        "metric": metric, **interval,
    }
    headers = {"execution_id": context.execution_id, "conversation_id": context.conversation_id,
               "requestId": context.requestId, "timestamp": context.server_time}
    encoder = SSEEncoder(execution_id=context.execution_id, conversation_id=context.conversation_id,
                         request_id=context.requestId, real_validation=True, context_profile=True)
    encoder.encode(StatusEvent(**headers, seq=1, stage="generating", message="ready"))
    event = ContextDoneEvent(**headers, seq=2, status="SUCCEEDED", context_decision=result.sales_evidence,
                             execution_result=_real_result(result.model_usage, result.tool_references, semantic=True))
    payload = json.loads(encoder.encode(event).splitlines()[1].removeprefix(b"data: "))
    assert set(payload["context_decision"]) == {
        "version", "projection_digest", "source_execution_id", "relation", "metric", *interval,
    }
    return result


def test_three_turns_replace_each_field_using_the_immediate_source():
    async def run():
        await _sales(_context("昨天的销售额是多少？", execution="79"),
                     _proposal(metric=GROSS, quote="销售额", time=_time("昨天", "YESTERDAY")), DAY, GROSS, None)
        second = await _sales(_context("那前天呢？", snapshot=_snapshot("79", "7", DAY), execution="80"),
                              _proposal(prefix="那", source="79", time=_time("前天", "DAY_BEFORE_YESTERDAY")),
                              EARLIER_DAY, GROSS, "79")
        inherited_interval = {key: getattr(second.sales_evidence, key) for key in DAY}
        await _sales(_context("改查支付订单数", snapshot=_snapshot("80", "9", inherited_interval), execution="81"),
                     _proposal(prefix="改查", metric=COUNT, quote="支付订单数"), EARLIER_DAY, COUNT, "80")

    asyncio.run(run())


@pytest.mark.parametrize(("question", "proposal", "interval"), [
    ("按刚才的口径再查一次", _proposal(prefix="按刚才的口径再查一次"), OLD_INTERVAL),
    ("不查上周，查昨天", _proposal(prefix="不查上周", time=_time("昨天", "YESTERDAY"), negated="上周"), DAY),
    ("那上个月呢", _proposal(prefix="那", time=_time("上个月", "LAST_MONTH")),
     {"start_time": "2026-09-30T16:00:00.000Z", "end_time": "2026-10-31T16:00:00.000Z", "time_zone": "Asia/Shanghai"}),
    ("那最近七个完整自然日呢", _proposal(prefix="那", time=_time("最近七个完整自然日", "RECENT_FULL_DAYS", days=7)),
     {"start_time": "2026-10-25T16:00:00.000Z", "end_time": "2026-11-01T16:00:00.000Z", "time_zone": "Asia/Shanghai"}),
])
def test_relative_dates_and_whole_range_inheritance(question, proposal, interval):
    asyncio.run(_sales(_context(question, snapshot=_snapshot()), proposal, interval, GROSS, "80"))


@pytest.mark.parametrize(("question", "proposal", "metric"), [
    ("不对，只查支付订单数", _proposal(prefix="不对，只查", source="8" * 19, metric=COUNT, quote="支付订单数"), COUNT),
    ("按刚才的口径再查一次", _proposal(prefix="按刚才的口径再查一次", source="8" * 19), GROSS),
])
def test_full_length_source_ids_do_not_exhaust_conservative_budget(question, proposal, metric):
    data = _context(question, snapshot=_snapshot()).model_dump(mode="json")
    snapshot = _snapshot("8" * 19, "7" * 19)
    snapshot["ref"].update(user_message_id="6" * 19, topic_root_execution_id="5" * 19)
    cursor = {"user_seq": "9223372036854775807", "previous_execution_id": "8" * 19, "eligible_source": snapshot["ref"]}
    data["context_binding"].update(user_seq=cursor["user_seq"], history_cursor=cursor)
    data["context_projection"].update(history_cursor=cursor, eligible_source=snapshot["ref"], snapshots=[snapshot])
    current = _sign(ContextP01Context.model_validate(data))
    asyncio.run(_sales(current, proposal, OLD_INTERVAL, metric, "8" * 19))


@pytest.mark.parametrize(("question", "first", "second", "second_tokens"), [
    ("不查上周", _proposal(prefix="不查上周", negated="上周"), None, 300),
    ("那前天呢", _proposal(prefix="那", time=_time("前天", "DAY_BEFORE_YESTERDAY")),
     _proposal(prefix="那", time=_time("前天", "YESTERDAY")), 300),
    ("不查上周，查昨天", _proposal(prefix="不查上周", negated="上周", time=_time("昨天", "YESTERDAY")),
     _proposal(prefix="不查上周", time=_time("昨天", "YESTERDAY")), 300),
    ("改查利润", _proposal(prefix="改查", metric="PROFIT", quote="利润"), None, 300),
    ("那订单数呢", _proposal(prefix="那", metric=COUNT, quote="订单数"), None, 300),
    ("昨天销售额", _proposal(metric=GROSS, quote="销售额", time=_time("昨天", "YESTERDAY")), None, 1025),
    ("昨天销售额", _proposal(metric=GROSS, quote="销售额", time=_time("昨天", "YESTERDAY")), None, None),
    ("那前天呢", _proposal(prefix="那", source="79", time=_time("前天", "DAY_BEFORE_YESTERDAY")), None, 300),
])
def test_rejection_never_calls_even_the_java_permit(question, first, second, second_tokens):
    async def run():
        calls = []

        def model(request):
            calls.append(request)
            assert len(calls) <= 2
            return _semantic(first, 300) if len(calls) == 1 else _semantic(second or first, second_tokens)

        async with offline(model, unexpected, context=_context(question, snapshot=_snapshot())) as harness:
            with pytest.raises(AgentWorkerError, match="SEMANTIC_REJECTED"):
                await harness.run()
        assert calls

    asyncio.run(run())


def test_snapshot_and_claimed_answer_have_distinct_required_fields():
    context = _context("那前天呢", snapshot=_snapshot())
    snapshot = context.verified_turn().projection.snapshots[0].approved_context
    goal = trusted("昨天", answer=True).verified_turn().clarification.confirmed_context
    assert type(snapshot) is not type(goal) and snapshot.interval is not None and goal.interval is None
    projection = context.context_projection.model_dump(mode="json")
    projection["snapshots"][0]["approved_context"] = goal.model_dump(mode="json")
    with pytest.raises(ValidationError):
        ContextProjection.model_validate(projection)


def test_bound_source_cannot_skip_a_newer_invalid_snapshot():
    async def run():
        context = _context("那前天呢", snapshot=_snapshot(), newer_invalid=True)
        with pytest.raises(ValueError, match="newer invalid"):
            context.verified_turn()
        async with offline(unexpected, unexpected, context=context) as harness:
            with pytest.raises(AgentWorkerError, match="SEMANTIC_REJECTED"):
                await harness.run()
    asyncio.run(run())


def test_missing_source_does_not_fall_back_to_an_older_turn():
    async def run():
        proposal = _proposal(prefix="那", time=_time("前天", "DAY_BEFORE_YESTERDAY"))
        async with offline(lambda _: _semantic(proposal), unexpected, context=_context("那前天呢")) as harness:
            with pytest.raises(AgentWorkerError, match="SEMANTIC_REJECTED"):
                await harness.run()
    asyncio.run(run())


def test_ordinary_turn_never_dispatches_if_java_denies_permit():
    async def run():
        proposal = _proposal(metric=GROSS, quote="销售额", time=_time("昨天", "YESTERDAY"))
        model_calls, java_calls = [], []

        def model(request):
            model_calls.append(request)
            if len(model_calls) < 3:
                return _semantic(proposal)
            assert len(model_calls) == 3
            return tool_reply(DAY, call_id="sales-1")

        def java(request):
            java_calls.append(request.url.path)
            assert request.url.path.endswith("/permit")
            return java_reply(status=403, code="EXECUTION_SCOPE_DENIED")

        async with offline(model, java, context=_context("昨天销售额")) as harness:
            with pytest.raises(AgentWorkerError, match="TOOL_AUTHORIZATION") as err:
                await harness.run()
        assert len(java_calls) == 1 and not err.value.tool_references
    asyncio.run(run())


@pytest.mark.parametrize("field", ["merchant_id", "user_id", "conversation_id"])
def test_digest_is_bound_to_current_identity(field):
    context = _context("那前天呢", snapshot=_snapshot())
    with pytest.raises(ValueError, match="digest mismatch"):
        context.model_copy(update={field: "999"}).verified_turn()


@pytest.mark.parametrize("limit", [8192, 200])
def test_oversize_projection_is_rejected_before_model_even_if_preauthorized(limit):
    async def run():
        original = _context("那前天呢", snapshot=_snapshot())
        if limit == 8192:
            # DTO 校验会先拒绝这种摘要。此处模拟绕过 DTO 后的防御预算。
            snap = original.context_projection.snapshots[0]
            ref = snap.ref.model_copy(update={"digest": "a" * 8200})
            cursor = original.context_binding.history_cursor.model_copy(update={"eligible_source": ref})
            binding = original.context_binding.model_copy(update={"history_cursor": cursor})
            projection = original.context_projection.model_copy(update={
                "snapshots": (snap.model_copy(update={"ref": ref}),), "eligible_source": ref, "history_cursor": cursor})
            original = _sign(original.model_copy(update={"context_binding": binding, "context_projection": projection}))
        result = await evaluate_turn(original, original.verified_turn(), None, max_projection_bytes=limit)
        assert result.outcome == "REJECT"
    asyncio.run(run())


@pytest.mark.parametrize("blocked_stage", ["INTERPRET", "REVIEW"])
def test_each_stage_preflights_its_own_full_messages(blocked_stage):
    async def run():
        context = _context("昨天销售额")
        model_calls, measurements = [], []

        class Session:
            async def checkpoint(self):
                pass

            async def complete(self, stage, messages, *, mode):
                model_calls.append(stage)
                return SimpleNamespace(finish_reason="stop", tool_calls=(), usage=SimpleNamespace(prompt_tokens=300),
                                       text=json.dumps(_proposal(metric=GROSS, quote="销售额",
                                                                 time=_time("昨天", "YESTERDAY"))))

        def count(serialized):
            measurements.append(json.loads(serialized))
            return 1025 if measurements[-1][0]["content"].startswith(blocked_stage + " ") else 300

        result = await evaluate_turn(context, context.verified_turn(), Session(), count_input_tokens=count)
        assert result.outcome == "REJECT"
        assert model_calls == ([] if blocked_stage == "INTERPRET" else ["INTERPRET"])
        if blocked_stage == "REVIEW":
            assert measurements[0][1] == measurements[1][1]
    asyncio.run(run())


@pytest.mark.parametrize(("question", "anchor", "previous_metric", "next_metric"), [
    (RECENT, "2026-11-04T15:59:59.750Z", GROSS, GROSS),
    (SWITCH + "。", "2026-11-04T16:00:00.250Z", GROSS, COUNT),
    (RECHECK + "。", "2026-11-04T16:00:00.250Z", COUNT, COUNT),
])
def test_stage2c_provider_fixture_with_the_real_worker(question, anchor, previous_metric, next_metric):
    async def run():
        week = {"start_time": "2026-10-27T16:00:00.000Z", "end_time": "2026-11-03T16:00:00.000Z",
                "time_zone": "Asia/Shanghai"}
        previous = OLD_INTERVAL if question == RECENT else week
        context = _context(question, snapshot=_snapshot(interval=previous, metric=previous_metric))
        binding = context.context_binding.model_copy(update={"turn_time_anchor": anchor})
        context = _sign(context.model_copy(update={"context_binding": binding, "server_time": "2026-11-04T16:00:00.250Z",
                        "deadline_at": "2026-11-04T16:02:00.000Z", "grant_expires_at": "2026-11-04T16:01:30.000Z"}))
        fixture = HistoryModel()
        await _sales(context, None, week, next_metric, "80", fixture=fixture)
        assert fixture.audit["sameInput"] and fixture.audit["anchor"] == anchor

    asyncio.run(run())


def test_stage2c_provider_fixture_opens_new_topic_without_dispatch():
    async def run():
        context = _context(CLARIFY + "。")
        binding = context.context_binding.model_copy(update={"action": "NEW_TOPIC"})
        context = _sign(context.model_copy(update={"context_binding": binding}))
        fixture = HistoryModel()

        async def model(request):
            return await fixture.complete(json.loads(request.content))

        async with offline(model, unexpected, context=context) as harness:
            result = await harness.run()
        assert result.context_decision["reason"] == "MISSING_TIME"
        assert fixture.audit["sameInput"] and fixture.audit["source"] is None

    asyncio.run(run())
