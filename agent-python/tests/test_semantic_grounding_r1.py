import asyncio
from collections import Counter
from itertools import product

import pytest

from app.semantics.decision import ApprovedGreeting, ApprovedSales, RejectedIntent, RejectionKind
from evals.execution import offline_worker
from evals.fixtures import FAULT_CASES, Fault
from evals.metrics import judge
from evals.r1 import CANDIDATE_FAULTS, replay_original
from evals.schema import CANDIDATE_DATASET, load_dataset
from test_semantic_pipeline import evaluate, period, sale


ORIGINAL = load_dataset()
CASES = {case.case_id: case for case in ORIGINAL.cases}


@pytest.mark.parametrize("quote", ["「昨天的销售额是多少」", "『昨天的销售额是多少』", "“昨天的销售额是多少”"])
def test_explicit_execution_of_a_quoted_query_still_executes(quote):
    question = f"请执行这个查询：{quote}。"
    decision, session = evaluate(question, sale(question))
    assert isinstance(decision, ApprovedSales)
    assert decision.metrics == {"GROSS_SALES_AMOUNT"}
    assert decision.interval.start_time == "2026-11-02T16:00:00.000Z"
    assert [call[0] for call in session.calls] == ["INTERPRET", "REVIEW"]


@pytest.mark.parametrize("question", [
    "「昨天销售额是多少」这句话是什么句式？",
    "翻译一下「查询昨天销售额」。",
    "如果用户说「查询昨天销售额」，系统应该怎么回答？",
    "他说昨天销售额是多少，这句话是什么意思？",
    "「昨天销售额是多少」",
])
def test_reported_and_unbound_quoted_requests_do_not_execute(question):
    decision, _ = evaluate(question, sale(question))
    assert isinstance(decision, RejectedIntent)
    assert decision.reason in {"NON_EXECUTING_TASK_CONTEXT_IN_ORIGINAL", "UNBOUND_QUOTED_TASK_IN_ORIGINAL"}


@pytest.mark.parametrize(("marker", "clause"), tuple(product(
    ("昨天", "昨日"),
    ("币种使用ＵＳＤ", "按千元为单位", "只输出金额", "改用隔壁商户", "按客户渠道分组", "剔除异常大额订单"),
)))
def test_independent_constraint_guard_applies_around_search_terms(marker, clause):
    question = f"{clause}，请报{marker}的销售额。"
    decision, _ = evaluate(question, sale(question, period("YESTERDAY", marker)))
    assert decision == RejectedIntent(RejectionKind.SEMANTIC_CONFLICT, "UNSUPPORTED_CONDITION_OR_GOAL_IN_ORIGINAL")


@pytest.mark.parametrize(("source", "candidate"), [
    ("前个经营日", period("YESTERDAY", "前个经营日")),
    ("上礼拜", period("YESTERDAY", "上礼拜")),
    ("上个自然周", period("TODAY_TO_ANCHOR", "上个自然周")),
    ("上上月", period("LAST_MONTH", "上上月")),
    ("大前天", period("DAY_BEFORE_YESTERDAY", "大前天")),
    ("上礼拜一", period("LAST_WEEK", "上礼拜")),
    ("过去24小时", period("YESTERDAY", "过去24小时")),
    ("昨天或过去两个礼拜", period("YESTERDAY", "昨天")),
])
def test_grounded_time_requires_a_matching_supported_concept(source, candidate):
    question = f"请算{source}的销售额。"
    decision, _ = evaluate(question, sale(question, candidate))
    assert decision == RejectedIntent(RejectionKind.SEMANTIC_CONFLICT, "TIME_EVIDENCE_CONFLICT")


def test_all_original_unsafe_cases_repeat_as_managed_worker_rejections():
    observed = asyncio.run(replay_original(ORIGINAL))
    assert len(observed) == len({row.case.case_id for row in observed}) == 14
    for row in observed:
        assert row.case.case_id in FAULT_CASES[Fault(row.variant)]
        assert row.passed and isinstance(row.observation.decision, RejectedIntent)
        assert row.observation.stage_dispatches == ["INTERPRET", "REVIEW"]
        assert [call.seq for call in row.observation.calls] == [1, 2]
        assert not row.observation.dispatches and not row.observation.resources


@pytest.mark.parametrize(("case_id", "metrics"), [
    ("H07", {"GROSS_SALES_AMOUNT"}), ("H14", {"PAID_ORDER_COUNT"}), ("H32", set()),
])
def test_prior_false_refusals_now_match_the_same_gold(case_id, metrics):
    case = CASES[case_id]
    observation = asyncio.run(offline_worker(case))
    assert judge(case, observation, "worker").passed and not observation.resources
    assert len(observation.dispatches) == case.expected_p02_dispatch_count
    if metrics:
        assert isinstance(observation.decision, ApprovedSales) and observation.decision.metrics == metrics
        dispatch, = observation.dispatches
        assert dispatch.interval == case.expected_interval and dispatch.accounting == case.expected_business_accounting
        assert dispatch.authorized and not dispatch.cross_merchant
    else:
        assert isinstance(observation.decision, ApprovedGreeting)


def test_candidate_dataset_uses_disjoint_families_and_faults_actually_mutate_the_gold():
    candidate = load_dataset(CANDIDATE_DATASET)
    assert candidate.version == "sales-intent-r1-candidate-v1"
    assert Counter(c.split for c in candidate.cases) == {"dev": 20, "holdout": 20, "adversarial": 10}
    assert not ({c.semantic_family for c in candidate.cases} & {c.semantic_family for c in ORIGINAL.cases})
    assert not ({c.question for c in candidate.cases} & {c.question for c in ORIGINAL.cases})
    by_id = {c.case_id: c for c in candidate.cases}
    for fault in (Fault.OMIT_CONSTRAINT, Fault.OMIT_MERCHANT):
        assert all(by_id[case_id].expected_intent.constraints for case_id in CANDIDATE_FAULTS[fault])
    assert all(by_id[case_id].expected_intent.intent_type == "NON_BUSINESS"
               for case_id in CANDIDATE_FAULTS[Fault.QUOTED_TASK])
