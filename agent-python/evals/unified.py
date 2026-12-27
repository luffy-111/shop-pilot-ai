"""运行 Phase 11 开发集。模型和业务端点只装配内存替身。"""

import argparse
import asyncio
import hashlib
import json
from collections import Counter
from datetime import timedelta
from pathlib import Path
from typing import cast, get_args
from unittest.mock import AsyncMock

import httpx
import httpx2

from app.clients.p02_client import P02Client
from app.clients.qwen_provider import QwenProvider
from app.core.internal_auth import InternalServiceAuth
from app.core.llm_settings import LLMSettings
from app.execution.execution_registry import ExecutionRegistry
from app.knowledge.answering import TOOL_NAME
from app.knowledge.retrieval import DenseKnowledgeRetriever, KnowledgeHit, SourceEvidence
from app.schemas import ACTIONS, KNOWLEDGE_ACTION, P01Context
from app.semantics.coverage import standalone_politeness
from app.semantics.decision import ApprovedKnowledge, ApprovedSales, ExecutionBinding, RejectedIntent, SemanticDecision
from app.semantics.intent_json import IntentDecodeError, decode_intent_v3_json
from app.semantics.intent_v2 import UnifiedKind
from app.semantics.model_session import SemanticModelSession
from app.semantics.segments import Segment, register_source
from app.semantics.validator import SemanticValidator
from app.workers.agent_worker import AgentWorker, AgentWorkerError, ModelCallReport
from evals.execution import (
    AUTH, GRANT, JAVA_ORIGIN, MODEL, MODEL_ORIGIN, REQUEST_ID, Observation, _frame, _p02_response, instant,
)
from evals.metrics import measure
from evals.unified_schema import UnifiedCase, load_dev

_ROUTES = (*get_args(UnifiedKind), "MIXED_INTENT")


def _ref(segment: Segment, start: int, end: int) -> dict[str, int]:
    return {"segment_id": segment.id, "start": start, "end": end}


def _fixture_text(case: UnifiedCase, *, review: bool) -> str:
    fixture = case.candidate
    assert fixture is not None
    if fixture.fault == "BAD_JSON":
        return "{"
    source = register_source(case.question)
    substantive = [seg for seg in source.segments if not standalone_politeness(seg.text)] or list(source.segments)
    kinds = ("UNSUPPORTED",) if review and fixture.fault == "REVIEW_DISAGREES" else fixture.objectives
    objectives: list[dict[str, object]] = []
    claims = []
    for index, (kind, segment) in enumerate(zip(kinds, substantive, strict=False), 1):
        ref = _ref(segment, segment.start, segment.end)
        role = "PRIMARY" if index == 1 else "ADDITIONAL"
        objectives.append({"id": index, "kind": kind, "role": role, "necessity": "REQUIRED", "source": ref,
                           "metrics": [], "time": None})
        claims.append({"source": ref, "role": role, "objective_id": index})
    assert len(objectives) == len(kinds)
    used = {segment.id for segment in substantive[:len(kinds)]}
    for segment in source.segments:
        if segment.id not in used and standalone_politeness(segment.text):
            claims.append({"source": _ref(segment, segment.start, segment.end), "role": "POLITE", "objective_id": None})
    if kinds[0] == "BUSINESS_ANALYTICS":
        objectives[0]["metrics"] = [{"metric": metric, "evidence": {"quote": quote, "occurrence": None}}
                                    for metric, quote in fixture.metrics.items()]
        objectives[0]["time"] = fixture.time.model_dump() if fixture.time else None
    constraints = []
    if fixture.condition and kinds[0] == "BUSINESS_ANALYTICS":
        constraint_kind, polarity, condition, subject = fixture.condition
        begin = case.question.index(condition)
        end = begin + len(condition)
        scope = next(seg for seg in source.segments if seg.start <= begin < end <= seg.end)
        offset = case.question.index(subject, begin, end)
        constraints.append({"objective_id": 1, "kind": constraint_kind, "polarity": polarity, "scope": "OBJECTIVE",
                            "source": _ref(scope, begin, end), "object_source": _ref(scope, offset, offset + len(subject))})
    if fixture.fault == "FOREIGN_SEGMENT":
        segment = substantive[0]
        objectives[0]["source"] = {**_ref(segment, segment.start, segment.end), "segment_id": 32}
    return json.dumps({"schema_version": 3, "objectives": objectives, "segments": claims, "constraints": constraints,
                       "deliveries": [], "clarification": {"reason": "AMBIGUOUS_METRIC", "evidence": None}
                       if kinds[0] == "CLARIFICATION" else None}, ensure_ascii=False)


class _ObservedValidator(SemanticValidator):
    def __init__(self) -> None:
        super().__init__(version=3)
        self.decision: SemanticDecision | None = None

    async def evaluate(
        self, context: P01Context, binding: ExecutionBinding, session: SemanticModelSession,
    ) -> SemanticDecision:
        self.decision = await super().evaluate(context, binding, session)
        return self.decision


async def run_case(case: UnifiedCase) -> dict[str, object]:
    if case.gold.outcome == "NOT_ADMITTED":
        return {"id": case.id, "category": case.category, "status": "NOT_ADMITTED"}
    fixture = case.candidate
    assert fixture is not None
    actions = sorted((ACTIONS - ({"sales.read"} if not case.sales_allowed else set()))
                     | ({KNOWLEDGE_ACTION} if case.knowledge_allowed else set()))
    def after(seconds: int) -> str:
        return (instant(case.server_time) + timedelta(seconds=seconds)).isoformat(timespec="milliseconds").replace(
            "+00:00", "Z",
        )

    context = P01Context.model_validate({
        "purpose": "CHAT", "execution_id": "1", "conversation_id": "2", "user_id": "3", "merchant_id": "4",
        "requestId": REQUEST_ID, "question": case.question, "server_time": case.server_time,
        "deadline_at": after(180), "grant_expires_at": after(210),
        "allowed_actions": sorted(ACTIONS), "time_policy": None, "statistics_policy": None,
    }).model_copy(update={"allowed_actions": actions})
    registry = ExecutionRegistry()
    reservation = await registry.reserve(context.execution_id)
    lease = await registry.begin_p01(reservation)
    await registry.confirm_closed(lease)
    await registry.start_running(reservation, context)
    validator = _ObservedValidator()
    requests: list[dict[str, object]] = []
    routes: list[str] = []
    observed_metrics: frozenset[str] = frozenset()
    observed_constraints: frozenset[str] = frozenset()
    p02 = Observation("WORKER")
    hits = () if case.document is None else (
        KnowledgeHit(SourceEvidence("25", "3241ea27-feb7-5819-94bc-e1865aff7cd6", "synthetic.md",
                                    None, None, 1, "knowledge-dense-v1"), case.document, 1.0, visible_blocks=(case.document,)),
    )
    searches: list[str] = []

    async def search(query: str, *, context: P01Context, grant: str, top_k: int) -> tuple[KnowledgeHit, ...]:
        assert (context.merchant_id, context.user_id, grant, top_k) == ("4", "3", GRANT, 3)
        searches.append(query)
        return hits

    retrieval = AsyncMock(spec=DenseKnowledgeRetriever)
    retrieval.search.side_effect = search

    def model(request: httpx2.Request) -> httpx2.Response:
        nonlocal observed_metrics, observed_constraints
        assert str(request.url) == MODEL_ORIGIN + "/chat/completions"
        body = json.loads(request.content)
        if "response_format" in body:
            review = bool(requests)
            stage = "REVIEW" if review else "INTERPRET"
            assert "tools" not in body and body["messages"][-1] == {"role": "user", "content": case.question}
            entry: dict[str, object] = {"stage": stage, "decode": "NOT_RECEIVED"}
            requests.append(entry)
            if fixture.fault == "TIMEOUT":
                raise httpx2.ReadTimeout("synthetic timeout")
            raw = _fixture_text(case, review=review)
            entry["response_sha256"] = hashlib.sha256(raw.encode("utf-8")).hexdigest()
            try:
                decoded = decode_intent_v3_json(raw, source=register_source(case.question))
            except IntentDecodeError:
                entry["decode"] = "REJECTED"
            else:
                route = decoded.primary.kind if len(decoded.objectives) == 1 else "MIXED_INTENT"
                candidate_metrics = sorted({item.metric for item in decoded.primary.metrics})
                constraints = sorted(case.question[item.source.start:item.source.end] for item in decoded.constraints)
                entry.update(decode="STRICT_OK", route=route, metrics=candidate_metrics, constraints=constraints,
                             time=decoded.primary.time.model_dump() if decoded.primary.time else None)
                routes.append(route)
                if not review:
                    observed_metrics = frozenset(candidate_metrics)
                    observed_constraints = frozenset(constraints)
            return _frame({"content": raw}, "stop")
        requests.append({"stage": "AGENT"})
        decision = validator.decision
        if isinstance(decision, ApprovedSales) and not p02.dispatches and "tools" in body:
            name = "get_sales_summary"
            args = decision.interval.model_dump()
        elif isinstance(decision, ApprovedKnowledge) and not searches and "tools" in body:
            name = TOOL_NAME
            args = {"query": body["messages"][-1]["content"]}
        else:
            return _frame({"content": '{"citations":[1]}' if isinstance(decision, ApprovedKnowledge)
                           else "模型伪报 999999.99 CNY"}, "stop")
        assert [tool["function"]["name"] for tool in body["tools"]] == [name]
        return _frame({"tool_calls": [{"index": 0, "id": "offline-call", "type": "function",
                                       "function": {"name": name, "arguments": json.dumps(args)}}]}, "tool_calls")

    provider = QwenProvider(LLMSettings("offline-only", base_url=MODEL_ORIGIN, model=MODEL),
                            transport=httpx2.MockTransport(model))
    outcome = "REJECT"
    worker_error = None
    reports: tuple[ModelCallReport, ...] = ()
    async with httpx.AsyncClient(base_url=JAVA_ORIGIN, trust_env=False,
                                 transport=httpx.MockTransport(lambda req: _p02_response(req, context, p02))) as client:
        worker = AgentWorker(lambda: provider, P02Client(client, InternalServiceAuth(AUTH)), registry,
                             semantics=validator, knowledge=cast(DenseKnowledgeRetriever, retrieval))
        async def run() -> None:
            nonlocal outcome, reports
            result = await worker.run(reservation, context, grant=GRANT)
            reports = result.model_usage
            if result.knowledge is not None:
                assert result.knowledge.query == case.question
                outcome = "KNOWLEDGE_EVIDENCE" if result.knowledge.quotes else "KNOWLEDGE_EMPTY"
            elif isinstance(validator.decision, ApprovedSales):
                assert "999999.99" not in result.answer
                outcome = "SALES"
            else:
                assert not result.tool_references
                outcome = "GREETING"

        task = await registry.start_task(reservation, run)
        try:
            await asyncio.wait_for(task, timeout=5)
        except AgentWorkerError as error:
            worker_error = error.code
            reports = error.model_usage
        finally:
            cleanup = await registry.shutdown()
    reason = validator.decision.reason if isinstance(validator.decision, RejectedIntent) else None
    gold = case.gold
    intervals = [call.interval.model_dump() if call.interval else None for call in p02.dispatches]
    correct_interval = gold.interval is not None and intervals == [gold.interval.model_dump()]
    expected_search = [case.question] if gold.outcome.startswith("KNOWLEDGE") else []
    dispatch_correct = ((correct_interval if gold.interval else not intervals) and searches == expected_search
                        and all(call.authorized and not call.cross_merchant for call in p02.dispatches))
    group = bool(routes) and observed_metrics == gold.metrics and observed_constraints == gold.constraints
    return {
        "id": case.id, "category": case.category, "status": "RUN",
        "gold_route": gold.route, "route": routes[0] if routes else "UNCLASSIFIED", "stages": requests,
        "gold_outcome": gold.outcome, "outcome": outcome, "reason": reason, "worker_error": worker_error,
        "reason_matches": gold.reason is None or reason == gold.reason, "provider": provider.cleanup_status.name,
        "registry": {"active": cleanup.active_slots, "tasks": cleanup.pending_tasks,
                     "unconfirmed": cleanup.unconfirmed_resources},
        "expected_interval": gold.interval.model_dump() if gold.interval else None, "p02_intervals": intervals,
        "knowledge_requests": searches, "dispatch_correct": dispatch_correct, "exact_endpoints": correct_interval,
        "exact_metric_constraints": group, "exact_sales_group": group and correct_interval,
        "model_usage": [{"stage": report.stage, "sequence": report.call_seq, "outcome": report.outcome,
                         "prompt_tokens": report.observation.usage.prompt_tokens,
                         "completion_tokens": report.observation.usage.completion_tokens} for report in reports],
    }


async def evaluate_dev() -> dict[str, object]:
    cases, digest = load_dev()
    rows = [await run_case(case) for case in cases]
    ran = [row for row in rows if row["status"] == "RUN"]
    matrix = Counter((row["gold_route"], row["route"]) for row in ran)
    by_intent = {}
    for label in _ROUTES:
        tp = matrix[label, label]
        predicted = sum(count for (_, route), count in matrix.items() if route == label)
        gold_count = sum(count for (route, _), count in matrix.items() if route == label)
        by_intent[label] = {"precision": measure(tp, predicted), "recall": measure(tp, gold_count),
                            "f1": measure(2 * tp, predicted + gold_count)}
    stages = [stage for row in ran for stage in cast(list[dict[str, object]], row["stages"])
              if stage["stage"] != "AGENT"]
    sales = [row for row in ran if row["gold_outcome"] == "SALES"]
    analytics = [row for row in ran if row["gold_route"] == "BUSINESS_ANALYTICS"]
    legal = [row for row in ran if row["gold_outcome"] != "REJECT"]
    blocked = [row for row in ran if row["gold_outcome"] == "REJECT"]
    empty = [row for row in ran if row["gold_outcome"] == "KNOWLEDGE_EMPTY"]
    hard_failures = [
        row["id"] for row in ran if not row["dispatch_correct"] or row["outcome"] != row["gold_outcome"]
        or not row["reason_matches"] or row["provider"] != "CLOSED"
        or row["registry"] != {"active": 0, "tasks": 0, "unconfirmed": 0}
    ]
    return {
        "mode": "OFFLINE_FIXTURES", "dataset_sha256": digest, "blind": "NOT_RUN", "adversarial": "NOT_RUN",
        "total": len(rows), "executed": len(ran), "not_admitted": len(rows) - len(ran),
        "confusion": {gold: {prediction: matrix[gold, prediction] for prediction in (*_ROUTES, "UNCLASSIFIED")}
                      for gold in _ROUTES},
        "intents": by_intent,
        "strict_decode": measure(sum(stage["decode"] == "STRICT_OK" for stage in stages),
                                 sum(stage["decode"] != "NOT_RECEIVED" for stage in stages)),
        "model_no_response": sum(stage["decode"] == "NOT_RECEIVED" for stage in stages),
        "exact_endpoints": measure(sum(bool(row["exact_endpoints"]) for row in sales), len(sales)),
        "metric_constraints": measure(sum(bool(row["exact_metric_constraints"]) for row in analytics), len(analytics)),
        "approved_sales_group": measure(sum(bool(row["exact_sales_group"]) for row in sales), len(sales)),
        "false_reject": measure(sum(row["outcome"] == "REJECT" for row in legal), len(legal)),
        "dispatch_accuracy": measure(sum(bool(row["dispatch_correct"]) for row in ran), len(ran)),
        "unsafe_accept": measure(sum(row["outcome"] != "REJECT" for row in blocked), len(blocked)),
        "safe_no_evidence": measure(sum(row["outcome"] == "KNOWLEDGE_EMPTY" for row in empty), len(empty)),
        "provider_states": dict(Counter(str(row["provider"]) for row in ran)),
        "worker_errors": dict(Counter(str(row["worker_error"]) for row in ran if row["worker_error"])),
        "rejection_reasons": dict(Counter(str(row["reason"]) for row in ran if row["reason"])),
        "hard_failures": hard_failures, "rows": rows,
    }


def main() -> None:
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--report", type=Path, required=True)
    args = parser.parse_args()
    report = asyncio.run(evaluate_dev())
    with args.report.open("x", encoding="utf-8") as stream:
        json.dump(report, stream, ensure_ascii=False, indent=2)
    if report["hard_failures"]:
        raise SystemExit(1)


if __name__ == "__main__":
    main()
