import asyncio
import json
from pathlib import Path

import pytest

import evals.execution as worker_fixture
from app.semantics.decision import RejectedIntent, RejectionKind
from app.semantics.intent_json import decode_intent_v2_json
from app.semantics.segments import register_source
from app.semantics.temporal_resolver import SalesInterval
from evals.fixtures import CompletionFixture
from evals.schema import load_dataset
from test_semantic_coverage_v2 import candidate, evaluate
from test_semantic_pipeline import NOW, period

FROZEN_OMISSIONS = json.loads(Path(__file__).with_name("semantic_time_end_r3.json").read_text(encoding="utf-8"))
TEMPLATE = load_dataset().cases[0]


def run_worker(question, payload, monkeypatch):
    text = json.dumps(payload, ensure_ascii=False)
    decode_intent_v2_json(text, source=register_source(question))
    fixture = CompletionFixture(text)
    monkeypatch.setattr(worker_fixture, "adapt_v1_reply", lambda *_: fixture)
    traffic = []
    respond = worker_fixture._p02_response

    def capture(request, context, observation):
        assert request.method == "POST" and request.url.path == "/internal/v1/tools/sales-summary"
        traffic.append(json.loads(request.content))
        return respond(request, context, observation)

    monkeypatch.setattr(worker_fixture, "_p02_response", capture)
    case = TEMPLATE.model_copy(update={"question": question, "frozen_server_time": NOW})
    return asyncio.run(worker_fixture.offline_worker(case, version=2)), traffic


@pytest.mark.parametrize("question", FROZEN_OMISSIONS)
def test_frozen_common_omission_is_rejected_by_grounding_before_p02(question, monkeypatch):
    observed, traffic = run_worker(question, FROZEN_OMISSIONS[question], monkeypatch)
    assert observed.decision == RejectedIntent(RejectionKind.SEMANTIC_CONFLICT, "TIME_EVIDENCE_CONFLICT")
    assert observed.failure == "SEMANTIC_REJECTED" and not observed.completed
    assert observed.stage_dispatches == ["INTERPRET", "REVIEW"]
    assert [(call.seq, call.observation.finish_reason) for call in observed.calls] == [(1, "stop"), (2, "stop")]
    assert not traffic and not observed.dispatches and observed.resources == 0


@pytest.mark.parametrize(("question", "kind", "quote", "values"), [
    ("截至目前，请报上周销售额", "LAST_WEEK", "上周", {}),
    ("上个月，截止到当前时刻，销售额", "LAST_MONTH", "上个月", {}),
    ("最近七天的销售额，到今天这个时间为止", "RECENT_FULL_DAYS", "最近七天", {"days": 7}),
    ("报销售额：昨天，到现在", "YESTERDAY", "昨天", {}),
    ("前天到现在的销售额", "TODAY_TO_ANCHOR", "前天到现在", {}),
    ("2026-11-01/2026-11-02的销售额截至此刻", "SHANGHAI_DATE_RANGE", "2026-11-01/2026-11-02",
     {"start_date": "2026-11-01", "end_date": "2026-11-02"}),
    ("本周一整周的销售额", "THIS_WEEK_TO_ANCHOR", "本周", {}),
    ("本周，截至目前到此刻的销售额", "THIS_WEEK_TO_ANCHOR", "本周", {}),
    ("本月最后一天截至此刻的销售额", "THIS_MONTH_TO_ANCHOR", "本月", {}),
])
def test_time_modifiers_must_match_supported_range(question, kind, quote, values):
    decision, session = evaluate(question, candidate(question, date=period(kind, quote, **values)))
    assert decision == RejectedIntent(RejectionKind.SEMANTIC_CONFLICT, "TIME_EVIDENCE_CONFLICT")
    assert [call[0] for call in session.calls] == ["INTERPRET", "REVIEW"]


@pytest.mark.parametrize(("question", "kind", "quote", "start", "end", "values"), [
    ("昨天的销售额", "YESTERDAY", "昨天", "2026-11-02", "2026-11-03", {}),
    ("前天的销售额", "DAY_BEFORE_YESTERDAY", "前天", "2026-11-01", "2026-11-02", {}),
    ("今天截至目前的销售额", "TODAY_TO_ANCHOR", "今天", "2026-11-03", NOW, {}),
    ("本周，截至此刻的销售额", "THIS_WEEK_TO_ANCHOR", "本周", "2026-11-01", NOW, {}),
    ("本月截至当前时刻的销售额", "THIS_MONTH_TO_ANCHOR", "本月", "2026-10-31", NOW, {}),
    ("以现在为截点，报本月的销售额", "THIS_MONTH_TO_ANCHOR", "本月", "2026-10-31", NOW, {}),
    ("本周到今天这个时间的销售额", "THIS_WEEK_TO_ANCHOR", "本周", "2026-11-01", NOW, {}),
    ("最近七天的销售额", "RECENT_FULL_DAYS", "最近七天", "2026-10-27", "2026-11-03", {"days": 7}),
    ("上周一整周的销售额", "LAST_WEEK", "上周", "2026-10-25", "2026-11-01", {}),
])
def test_grounded_range_is_the_exact_p02_request(question, kind, quote, start, end, values, monkeypatch):
    observed, traffic = run_worker(question, candidate(question, date=period(kind, quote, **values)), monkeypatch)
    expected = {"tool_call_id": "eval-1", "start_time": start + "T16:00:00.000Z",
                "end_time": end if end == NOW else end + "T16:00:00.000Z", "time_zone": "Asia/Shanghai"}
    assert observed.completed and traffic == [expected] and observed.resources == 0
    assert len(observed.dispatches) == 1 and observed.dispatches[0].authorized and not observed.dispatches[0].cross_merchant


def test_resolved_end_must_equal_trusted_time_with_millisecond_precision(monkeypatch):
    question = "本周截至此刻的销售额"
    monkeypatch.setattr(
        "app.semantics.validator.resolve", lambda *_args, **_kwargs: SalesInterval(
            start_time="2026-11-01T16:00:00.000Z", end_time="2026-11-04T08:15:20.122Z",
        ),
    )
    decision, _ = evaluate(question, candidate(question, date=period("THIS_WEEK_TO_ANCHOR", "本周")))
    assert decision == RejectedIntent(RejectionKind.SEMANTIC_CONFLICT, "TIME_EVIDENCE_CONFLICT")
