"""离线矩阵入口。模型与 Java HTTP 均为进程内替身，Java 评分读取同一批证据。"""

import argparse
import asyncio
import hashlib
import json
import tempfile
from datetime import datetime, timedelta, timezone
from decimal import Decimal
from pathlib import Path
from unittest.mock import patch
from uuid import uuid4

import httpx
import httpx2

from app.clients.p02_client import P02Client
from app.core.llm_settings import LLMSettings
from app.semantics.trusted_context import ContextP01Context
from app.transport.sse_encoder import ContextDoneEvent, SSEEncoder, StatusEvent
from app.transport.sse_transport import _real_result
from app.workers import agent_worker
from evals.phase11_stage3_budget import BATCH02_ID, AuthorizedBatchLedger
from phase11_context_peer import SUPPORTED_REVIEW
from phase11_qwen_eval_peer import Evaluation, ObservedProvider
from test_agent_worker import AUTH, ORIGIN, model_event, model_reply, reserve, tool_reply
from test_context_sales import _context, _evidence, _proposal, _sign, _snapshot
from test_context_turn import GOAL_ID, trusted
from test_phase11_stage3_matrix import MATRIX


ANCHOR = "2026-11-04T08:15:20.123Z"
TZ = timezone(timedelta(hours=8))
PREVIOUS = {"A2": "A1", "A3": "A2", "A4": "A3", "C2": "C1", "C3": "C2", "D3": "D2", "F3": "F2"}


def query_sales(orders, interval):
    start, end = (datetime.fromisoformat(interval[k]) for k in ("start_time", "end_time"))
    selected = [(at, value) for at, value in orders if start <= at < end]
    daily = []
    day = start.astimezone(TZ).date()
    last = (end - timedelta(milliseconds=1)).astimezone(TZ).date()
    while day <= last:
        amounts = [value for at, value in selected if at.astimezone(TZ).date() == day]
        daily.append({"business_date": day.isoformat(), "sales_amount": f"{sum(amounts):.2f}",
                      "paid_order_count": str(len(amounts))})
        day += timedelta(days=1)
    return {"interval": {**interval, "boundary": "[start,end)"}, "currency": "CNY", "basis": "PAID_AT_GROSS",
            "sales_amount": f"{sum(value for _, value in selected):.2f}", "paid_order_count": str(len(selected)),
            "has_data": bool(selected), "daily": daily}


def context_for(question, action, execution, scope, prior, active_goals):
    snapshot = None
    if prior is not None and action == "TURN":
        source = prior["binding"]
        snapshot = _snapshot(str(prior["execution"]), interval=source["approved_context"]["interval"],
                             metric=source["approved_context"]["metrics"][0])
        snapshot["ref"]["topic_root_execution_id"] = str(source["root"])
    context = trusted(question, answer=True) if action == "ANSWER" else _context(question, snapshot=snapshot)
    data = context.model_dump(mode="json")
    data.update(execution_id=str(execution), conversation_id=scope, requestId=str(uuid4()), server_time=ANCHOR,
                deadline_at="2026-11-04T08:18:20.123Z", grant_expires_at="2026-11-04T08:18:50.123Z")
    binding = data["context_binding"]
    binding.update(action=action, turn_time_anchor=ANCHOR)
    if action == "ANSWER":
        clarification = active_goals[scope]
        assert clarification["id"] == GOAL_ID and clarification["origin"] == prior["execution"]
        data["clarification_projection"].update(
            origin_execution_id=str(clarification["origin"]), asked_by_execution_id=str(clarification["origin"]),
            claimed_by_execution_id=str(execution), confirmed_context=clarification["confirmed"],
            expires_at="2026-11-04T08:30:20.123Z")
        for cursor in (binding["history_cursor"], data["context_projection"]["history_cursor"]):
            cursor["previous_execution_id"] = str(clarification["origin"])
    return _sign(ContextP01Context.model_validate(data))


async def execute_matrix(root, *, replay_a1=None):
    with (root / "mock-provider-attempts.jsonl").open("w+", encoding="utf-8") as journal:
        return await _execute_matrix(root, journal, replay_a1)


async def _execute_matrix(root, journal, replay_a1):
    settings = LLMSettings("synthetic-offline-matrix", base_url="https://qwen.test/v1", thinking_budget=96)
    run_id = str(uuid4())
    grant_file = root / "authorization.json"
    grant_file.write_text(json.dumps({"batch_id": BATCH02_ID, "max_requests": 60, "approval_ref": "offline-fixture"}),
                         encoding="utf-8")
    ledger = AuthorizedBatchLedger(grant_file, hashlib.sha256(grant_file.read_bytes()).hexdigest(),
                               path=root / "offline.sqlite3", archive_root=root / "reports",
                               initialize=True, run_id=run_id)
    ledger.register_run()
    identity = {"batch_id": BATCH02_ID, "batch_limit": 60, "run_id": run_id}
    evaluation = Evaluation(settings, journal, ledger=ledger, identity=identity)
    original = agent_worker.evaluate_turn

    async def evaluate(current, turn, session, **options):
        return await evaluation.evaluate(original, current, turn, session, **options)

    orders = [(datetime.fromisoformat(day), Decimal("7.25")) for day in
              ("2026-11-01T16:00:00+00:00", "2026-11-02T16:00:00+00:00")]
    rows, active_goals = {}, {}
    scopes = {}
    with patch.object(agent_worker, "evaluate_turn", evaluate):
        for index, case in enumerate(MATRIX, 1):
            case_id, question, action, _, metric_quote, time_quote, cue, expected, _, _ = case
            group = "C" if case_id.startswith("F") else case_id[:1] if case_id[0] in "ACD" else case_id
            scope = scopes.setdefault(group, str(10000 + index))
            prior = rows.get(PREVIOUS.get(case_id))
            execution = 9000 + index
            maximum = 0 if action == "ABANDON" else 4 if expected == "SALES" else 2
            request = {"id": case_id, "question": question, "max_requests": maximum}
            assert evaluation.control("begin " + json.dumps(request)) == request
            if case_id == "A4":
                orders.append((datetime.fromisoformat("2026-11-01T16:01:00+00:00"), Decimal("3.50")))
            row = {"id": case_id, "execution": execution, "binding": {}, "receipts": [], "http": [],
                   "conversation_id": scope}
            if action == "ABANDON":
                goal = active_goals.pop(scope)
                assert goal["origin"] == prior["execution"]
                status = "CLARIFY_CLOSED"
            else:
                current = context_for(question, action, execution, scope, prior, active_goals)
                if case_id == "F4":
                    assert scope not in active_goals and current.context_binding.eligible_source is None
                proposal = _proposal(prefix="前天" if case_id == "A2" else cue, quote=metric_quote,
                                     time=_evidence(time_quote) if time_quote else None)
                if action == "ANSWER":
                    proposal["relation"] = "CONTINUE"
                if case_id == "D1":
                    proposal["relation"] = "AMBIGUOUS"
                if case_id.startswith("E"):
                    proposal["intent"] = "UNSUPPORTED"
                    proposal["has_other_conditions"] = case_id == "E2"
                responses = replay_a1 if case_id == "A1" else None
                status = await worker_turn(current, proposal, evaluation, orders, prior, row, responses)
                if status == "CLARIFY_REQUIRED":
                    decision = evaluation.active["merge"]
                    assert decision["missing_slots"] == ["TIME_RANGE"]
                    active_goals[scope] = {"id": GOAL_ID, "origin": execution, "confirmed": decision["context"]}
                    row["clarification"] = {"id": GOAL_ID, "version": "1"}
                if action == "ANSWER":
                    assert status == "SUCCEEDED"
                    active_goals.pop(scope)
            row["terminal"] = {"status": status, "persisted": True,
                               "assistant_message_id": row["binding"].get("assistant"),
                               "clarification": row.get("clarification")}
            row["execution_status"] = status
            row["provider"] = evaluation.control("end")["turn"]
            assert len(row["provider"]["calls"]) == maximum
            rows[case_id] = row
    assert not active_goals
    assert ledger.total() == evaluation.requests == 60
    directory = ledger.archive_root / run_id
    directory.mkdir(parents=True)
    journal.seek(0)
    archived = journal.read()
    (directory / "provider-attempts.jsonl").write_text(archived, encoding="utf-8")
    attempts = [json.loads(line) for line in archived.splitlines()]
    (directory / "summary.json").write_text(
        json.dumps({**identity, "provider_requests": 60, "provider_attempts": attempts}), encoding="utf-8")
    assert ledger.audit()["remaining"] == 0
    return {"mode": "OFFLINE_MOCK_TRANSPORT", "budget": evaluation.budget, "mock_requests": evaluation.requests,
            "real_provider_requests": 0, "rows": list(rows.values())}


async def worker_turn(current, proposal, evaluation, orders, prior, row, semantic_responses):
    grant = hashlib.sha256(current.execution_id.encode()).hexdigest()[:43]
    grant_digest = hashlib.sha256(grant.encode()).hexdigest()
    attempt = str(uuid4())
    reference = "stage3-offline-sale"
    probe = evaluation.active
    row["http"].append({"kind": "p01", "grant": grant_digest})

    async def model(request):
        assert request.url.host == "qwen.test"
        await request.extensions["trace"]("http11.send_request_headers.started", {})
        stage = probe["calls"][-1]["stage"]
        usage = {"prompt_tokens": 164, "completion_tokens": 30}
        if semantic_responses is not None and stage in semantic_responses:
            recorded = semantic_responses[stage]
            frame = model_event({"content": recorded["text"]}, "stop")
            usage = recorded["usage"]
        elif stage in ("INTERPRET", "REVIEW"):
            value = proposal if stage == "INTERPRET" else SUPPORTED_REVIEW
            frame = model_event({"content": json.dumps(value, ensure_ascii=False)}, "stop")
        elif not row["receipts"]:
            assert probe["merge"]["outcome"] == "SALES"
            interval = probe["merge"]["context"]["interval"]
            frame = model_event({"tool_calls": [{"index": 0, "id": reference, "type": "function",
                                                  "function": {"name": "get_sales_summary", "arguments": json.dumps(interval)}}]},
                                "tool_calls")
        else:
            frame = model_event({"content": "fixture answer"}, "stop")
        return model_reply(frame, f'data: {json.dumps({"choices": [], "usage": usage})}\n\n'.encode("ascii"))

    def java(request):
        assert request.headers["X-Execution-Grant"] == grant
        assert request.headers["X-Request-ID"] == current.requestId
        payload = json.loads(request.content)
        assert payload.pop("tool_call_id") == reference
        assert payload == probe["merge"]["context"]["interval"]
        if request.url.path.endswith("/permit"):
            assert len(row["http"]) == 1
            row["http"].append({"kind": "permit", "grant": grant_digest})
            value = {"attempt_id": attempt}
        else:
            assert len(row["http"]) == 2 and request.url.path.endswith("/sales-summary")
            assert request.headers["X-ShopPilot-Dispatch-Attempt"] == attempt
            value = query_sales(orders, payload)
            row["http"].append({"kind": "p02", "grant": grant_digest, "attempt": attempt})
            row["receipts"].append({"id": row["execution"] + 2000, "status": "SUCCEEDED",
                                    "arguments": payload, "result": value})
        return httpx.Response(200, json={"code": "OK", "message": "fixture", "data": value,
                                        "timestamp": ANCHOR, "requestId": current.requestId},
                              headers={"X-Request-ID": current.requestId})

    registry, reservation = await reserve(current, asyncio.get_running_loop().time)
    provider = lambda: ObservedProvider(evaluation.settings, evaluation, probe, transport=httpx2.MockTransport(model))
    async with httpx.AsyncClient(base_url=ORIGIN, transport=httpx.MockTransport(java), trust_env=False) as client:
        worker = agent_worker.AgentWorker(provider, P02Client(client, AUTH), registry)
        try:
            result = await worker.run(reservation, current, grant=grant)
        except agent_worker.AgentWorkerError:
            observed = [{key: call.get(key) for key in ("stage", "error", "attempt_state", "http_status")}
                        for call in probe["calls"]]
            assert (probe["merge"] or {}).get("outcome") == "REJECT" and not row["receipts"], (row["id"], observed)
            return "FAILED"
    if result.context_decision is not None:
        assert not row["receipts"] and result.context_decision["missing_slots"] == ["TIME_RANGE"]
        return "CLARIFY_REQUIRED"
    assert result.sales_verified and len(row["receipts"]) == 1
    header = {"execution_id": current.execution_id, "conversation_id": current.conversation_id,
              "requestId": current.requestId, "timestamp": current.server_time}
    encoder = SSEEncoder(execution_id=current.execution_id, conversation_id=current.conversation_id,
                         request_id=current.requestId, real_validation=True, context_profile=True)
    opening = encoder.encode(StatusEvent(**header, seq=1, stage="generating", message="ready"))
    done = encoder.encode(ContextDoneEvent(**header, seq=2, status="SUCCEEDED", context_decision=result.sales_evidence,
                                           execution_result=_real_result(result.model_usage, result.tool_references, semantic=True)))
    row["internal_status"] = json.loads(opening.splitlines()[1].removeprefix(b"data: "))
    row["internal_done"] = json.loads(done.splitlines()[1].removeprefix(b"data: "))
    context = probe["merge"]["context"]
    if probe["action"] == "ANSWER":
        assert result.sales_evidence is None and current.clarification_projection.origin_execution_id == str(prior["execution"])
        source = None
    else:
        evidence = result.sales_evidence.model_dump(mode="json")
        source = int(evidence["source_execution_id"]) if evidence["source_execution_id"] else None
        assert context["metrics"] == [evidence["metric"]]
    root = prior["binding"]["root"] if source is not None else prior["execution"] if prior else row["execution"]
    row["binding"] = {"source": source, "root": root, "attempt": attempt, "snapshot": row["execution"],
                      "assistant": row["execution"] + 1000, "approved_context": context,
                      "snapshot_source": source, "snapshot_root": root}
    return "SUCCEEDED"


if __name__ == "__main__":
    parser = argparse.ArgumentParser()
    parser.add_argument("--replay-batch02-a1", action="store_true")
    args = parser.parse_args()
    replay = None
    if args.replay_batch02_a1:
        recorded = json.loads(Path(__file__).with_name("phase11_stage3_batch02_a1.json").read_text(encoding="utf-8"))
        assert recorded["question"] == MATRIX[0][1] and recorded["anchor"] == ANCHOR
        replay = recorded["responses"]
    with tempfile.TemporaryDirectory(prefix="stage3-offline-") as directory:
        print(json.dumps(asyncio.run(execute_matrix(Path(directory), replay_a1=replay)), ensure_ascii=True))
