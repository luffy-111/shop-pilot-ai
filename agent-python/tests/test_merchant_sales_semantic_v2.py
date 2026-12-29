"""正式商家单轮 V2：从双候选到实际 P02 HTTP 边界。"""

import asyncio
import json
from datetime import date, timedelta
from unittest.mock import patch

import httpx
import httpx2
import pytest

from app.clients.p02_client import P02Client
from app.clients.qwen_provider import QwenProvider
from app.core.llm_settings import LLMSettings
from app.semantics.decision import ApprovedSales, RejectedIntent
from app.semantics.validator import SemanticValidator
from app.workers.agent_worker import AgentWorker, AgentWorkerError
from test_agent_worker import (
    AUTH, CONTEXT, GRANT, MODEL_KEY, ORIGIN, SERVICE_KEY, TRACE, java_reply,
    model_event, model_reply, reserve, sales_data, tool_reply,
)
from test_semantic_coverage_v2 import candidate
from test_semantic_pipeline import period

G = "GROSS_SALES_AMOUNT"
P = "PAID_ORDER_COUNT"
YESTERDAY = ("YESTERDAY", "昨天", "2026-11-10", "2026-11-11")
BEFORE = ("DAY_BEFORE_YESTERDAY", "前天", "2026-11-09", "2026-11-10")


def proposal(question, window, mentions, unknown):
    kind, word, *_ = window
    time = period(kind, word, **({"days": 7} if kind == "RECENT_FULL_DAYS" else {}))
    data = candidate(question, quote=mentions[0][1], date=time)
    data["objectives"][0]["metrics"] = [
        {"metric": metric, "evidence": {"quote": quote, "occurrence": None}} for metric, quote in mentions
    ]
    if unknown == "link":
        ref = data["segments"][0]["source"]
        link = question.index("的")
        data["segments"] = [
            {"role": "TIME", "objective_id": 1, "source": {**ref, "end": link}},
            {"role": "UNKNOWN", "objective_id": None, "source": {**ref, "start": link, "end": link + 1}},
            {"role": "PRIMARY", "objective_id": 1, "source": {**ref, "start": link + 1}},
        ]
    elif unknown:
        ref = data["segments"][0]["source"]
        cut = question.index("销售额") + len("销售额")
        data["segments"].append({"role": "UNKNOWN", "objective_id": None, "source": {**ref, "start": cut}})
        ref["end"] = cut
    return data


async def check(question, expected, *, window=YESTERDAY, mentions=((G, "销售额"),), split=(False, False), fast_reject=False):
    context = CONTEXT.model_copy(update={
        "question": question, "server_time": "2026-11-11T16:00:00.000Z",
        "deadline_at": "2026-11-11T16:03:00.000Z", "grant_expires_at": "2026-11-11T16:03:30.000Z",
        "allowed_actions": [*CONTEXT.allowed_actions, "products.read", "orders.read"],
    })
    interval = {"start_time": window[2] + "T16:00:00.000Z", "end_time": window[3] + "T16:00:00.000Z",
                "time_zone": "Asia/Shanghai"}
    candidates = [proposal(question, window, mentions, flag) for flag in split]
    stages, requests, decisions = [], [], []
    validator = SemanticValidator(version=2)
    evaluate = validator.evaluate

    async def observe(*args, **kwargs):
        decision = await evaluate(*args, **kwargs)
        decisions.append(decision)
        return decision

    def model(request):
        payload = json.loads(request.content)
        if "response_format" in payload:
            assert payload["messages"][-1]["content"] == question
            reply = candidates[len(stages)]
            stages.append("semantic")
            return model_reply(model_event({"content": json.dumps(reply)}, "stop"))
        assert [t["function"]["name"] for t in payload["tools"]] == ["get_sales_summary"]
        stages.append("agent")
        if len(stages) == 3:
            return tool_reply(interval)
        return model_reply(model_event({"content": "虚构金额 9999.99"}, "stop"))

    def java(request):
        requests.append(json.loads(request.content))
        assert request.method == "POST" and str(request.url) == ORIGIN + "/internal/v1/tools/sales-summary"
        assert request.headers["X-Execution-Grant"] == GRANT and request.headers["X-Service-Key"] == SERVICE_KEY
        assert request.headers["X-Request-ID"] == TRACE
        facts = sales_data("7.25", "1")
        facts["interval"] = {**interval, "boundary": "[start,end)"}
        start, end = map(date.fromisoformat, window[2:])
        facts["daily"] = [
            {**facts["daily"][min(i, 1)], "business_date": (start + timedelta(days=i + 1)).isoformat()}
            for i in range((end - start).days)
        ]
        return java_reply(data=facts)

    def provider():
        return QwenProvider(LLMSettings(MODEL_KEY), transport=httpx2.MockTransport(model))

    registry, reservation = await reserve(context, asyncio.get_running_loop().time)
    async with httpx.AsyncClient(base_url=ORIGIN, transport=httpx.MockTransport(java), trust_env=False) as client:
        worker = AgentWorker(provider, P02Client(client, AUTH), registry, semantics=validator, fast_path_enabled=True)
        with patch.object(validator, "evaluate", observe):
            try:
                result = await worker.run(reservation, context, grant=GRANT)
            except AgentWorkerError as exc:
                result = exc
    if fast_reject:
        assert isinstance(result, AgentWorkerError) and result.code == "UNSUPPORTED_INTENT"
        assert result.user_error_code == "CAPABILITY_UNSUPPORTED"
        assert not decisions and not requests and not stages and not result.model_usage
        assert (await registry.snapshot(reservation)).resources == ()
        return
    assert len(decisions) == 1
    decision = decisions[0]
    print(json.dumps({"question": question, "candidates": candidates, "decision": decision.kind,
                      "reason": getattr(decision, "reason", None), "metrics": sorted(getattr(decision, "metrics", [])),
                      "p02": requests, "worker": getattr(result, "code", "OK"),
                      "feedback": getattr(result, "user_message", None) or getattr(result, "answer", None)}, ensure_ascii=False))
    assert [m.stage for m in result.model_usage[:2]] == ["INTERPRET", "REVIEW"]
    assert (await registry.snapshot(reservation)).resources == ()
    if not expected:
        assert isinstance(decision, RejectedIntent)
        assert isinstance(result, AgentWorkerError) and result.code == "SEMANTIC_REJECTED"
        assert result.user_error_code in {"CAPABILITY_UNSUPPORTED", "MISSING_BUSINESS_PARAM"}
        assert result.user_message and "7.25" not in result.user_message
        assert not requests and stages == ["semantic", "semantic"]
        return
    assert isinstance(decision, ApprovedSales) and decision.binding.matches(context)
    assert decision.metrics == expected and decision.interval.model_dump() == interval
    assert requests == [{"tool_call_id": "sales-1", **interval}]
    assert result.sales_verified and stages == ["semantic", "semantic", "agent", "agent"]
    assert "7.25 CNY" in result.answer and "支付订单 1 笔" in result.answer
    assert "PAID_AT_GROSS" in result.answer and "9999.99" not in result.answer
    assert result.answer == (
        f"统计区间 [{interval['start_time']}, {interval['end_time']})（Asia/Shanghai）："
        "销售额 7.25 CNY，支付订单 1 笔，统计口径 PAID_AT_GROSS。"
    )


@pytest.mark.parametrize("split", [(False, False), (False, True), (True, False), (True, True)])
@pytest.mark.parametrize("tail,ordinary", [
    ("和数量是多少", False), ("实际收了多少", False), ("和几笔", False), ("和几张", False),
    ("是多少吗", True), ("是多少顺便统计一下", True),
])
def test_historical_pairs(tail, ordinary, split):
    # 整句口语不新增义务。把整段尾词标作 UNKNOWN 仍违反既有角色契约。
    expected = {G} if ordinary and not any(split) else set()
    asyncio.run(check("前天的销售额" + tail + "？", expected, window=BEFORE, split=split))


@pytest.mark.parametrize("extra", [
    "和实收金额", "和净额", "和退款金额", "和商品数量", "和订单数量", "和付款订单数", "和实际收了多少",
    "只看直播间且限已完成订单", "不要统计已退款的订单", "不含未付款订单", "和商品销售数量", "并导出报告",
    "对比上个月", "排除退款", "顺便计算复购率",
    "和数量", "有多少笔", "和几张", "，顺便统计一下数量", "是多少吗，顺便统计一下件数", "，实际 收了多少",
])
def test_double_omission(extra):
    asyncio.run(check("昨天销售额" + extra + "？", set()))


def test_net_sales_rejected_before_interpret():
    asyncio.run(check("昨天销售额和净销售额？", set(), fast_reject=True))


@pytest.mark.parametrize("question,quote", [
    ("昨天的付款订单数是多少？", "付款订单"), ("昨天有多少笔付款订单？", "付款订单"),
    ("付款订单有几笔，统计昨天的。", "付款订单"), ("昨天已付款订单数量是多少？", "已付款订单"),
    ("昨天付过款的单共几张？", "付过款的单"),
])
def test_paid_count(question, quote):
    asyncio.run(check(question, {P}, mentions=((P, quote),)))


@pytest.mark.parametrize("question,paid", [
    ("昨天销售额和付款订单数是多少？", "付款订单"),
    ("昨天实际收了多少销售额，合计多少笔已付款的订单？", "已付款的订单"),
])
def test_both_metrics(question, paid):
    asyncio.run(check(question, {G, P}, mentions=((G, "销售额"), (P, paid))))


@pytest.mark.parametrize("question,window,quote", [
    ("昨天的销售额是多少？", YESTERDAY, "销售额"),
    ("昨天的销售额是多少吗？", YESTERDAY, "销售额"),
    ("昨天销售额是多少，顺便统计一下。", YESTERDAY, "销售额"),
    ("前天销售额是多少？", BEFORE, "销售额"),
    ("昨儿个卖了多少？", ("YESTERDAY", "昨儿个", *YESTERDAY[2:]), "卖了多少"),
    ("最近七天的销售额是多少？", ("RECENT_FULL_DAYS", "最近七天", "2026-11-04", "2026-11-11"), "销售额"),
    ("本月的销售额是多少？", ("THIS_MONTH_TO_ANCHOR", "本月", "2026-10-31", "2026-11-11"), "销售额"),
])
def test_sales(question, window, quote):
    asyncio.run(check(question, {G}, window=window, mentions=((G, quote),)))


@pytest.mark.parametrize("split", [("link", False), (False, "link"), ("link", "link")])
@pytest.mark.parametrize("tail", ["是多少吗", "是多少顺便统计一下"])
def test_ordinary_tail_with_valid_unknown_link(tail, split):
    asyncio.run(check("前天的销售额" + tail + "？", {G}, window=BEFORE, split=split))


@pytest.mark.parametrize("tail", ["和几笔", "，顺便统计数量", "和实收金额", "和销售额", "只看某个渠道"])
def test_paid_anchor_does_not_license_extra_task(tail):
    asyncio.run(check("昨天的付款订单数" + tail + "？", set(), mentions=((P, "付款订单"),)))


@pytest.mark.parametrize("tail", [
    "各是多少", "和多少", "和", "分别是多少", "各是几笔",
    "与", "与有多少", "和 和多少", "多少和", "有多少多少", "是多少有多少",
    "和，多少", "和\n多少", "各是", "多少顺便统计多少", "和营业额各是多少",
])
def test_unbound_sales_words(tail):
    # 两轮都只报昨天的毛销售额，不能依赖模型主动声明遗漏项。
    asyncio.run(check("昨天销售额" + tail + "？", set()))


@pytest.mark.parametrize("question", [
    "昨天销售额和付款订单数各是多少？",
    "昨天付款订单数与销售额各是多少？",
    "昨天销售额与付款订单数一起给我。",
])
def test_linked_metrics(question):
    asyncio.run(check(question, {G, P}, mentions=((G, "销售额"), (P, "付款订单"))))


@pytest.mark.parametrize("question", [
    "昨天销售额和和付款订单数是多少？",
    "昨天销售额与多少付款订单数各是多少？",
    "昨天销售额和付款订单数和多少？",
    "昨天销售额和付款订单数各是多少多少？",
])
def test_dangling_word_even_with_two_metrics(question):
    asyncio.run(check(question, set(), mentions=((G, "销售额"), (P, "付款订单"))))


@pytest.mark.parametrize("question", [
    "昨天销售额有多少？", "昨天销售额多少来着？", "销售额昨天是多少？",
    "昨天销售额合计多少？", "昨天有多少销售额？",
])
def test_bound_question_words(question):
    asyncio.run(check(question, {G}))


def test_count_before_paid_anchor():
    asyncio.run(check("昨天有多少已付款的订单？", {P}, mentions=((P, "已付款的订单"),)))


@pytest.mark.parametrize("question", [
    "昨天销售额一起给我。", "昨天销售额一起统计一下。",
    "昨天一起统计销售额。", "昨天销售额，一起给我。", "昨天销售额和营业额一起给我。",
])
def test_single_metric_cannot_explain_joint_request(question):
    quote = "销售额" if "销售额" in question else "营业额"
    asyncio.run(check(question, set(), mentions=((G, quote),)))


@pytest.mark.parametrize("question", [
    "昨天销售额是多少？", "昨天销售额是多少吗？", "昨天销售额是多少，顺便统计一下。",
])
def test_explicit_value_question(question):
    asyncio.run(check(question, {G}))


@pytest.mark.parametrize("question,accepted", [
    ("昨天销售额和付款订单数是多少？", True),
    ("昨天销售额与付款订单数一起给我。", True),
    ("昨天销售额和付款订单数各是多少？", True),
    ("昨天付款订单数与销售额一起统计一下。", True),
    ("昨天销售额和付款订单数怎么样？", True),
    ("昨天销售额与付款订单数一起给我，顺便看趋势。", False),
    ("昨天销售额，付款订单数一起给我。", False),
    ("昨天销售额和付款订单数一起一起给我。", False),
])
def test_joint_delivery_needs_same_segment_and_clear_task(question, accepted):
    asyncio.run(check(question, {G, P} if accepted else set(), mentions=((G, "销售额"), (P, "付款订单"))))


def test_joint_action_before_two_metrics():
    asyncio.run(check("昨天一起统计销售额和付款订单数。", {G, P}, mentions=((G, "销售额"), (P, "付款订单"))))


@pytest.mark.parametrize("question", [
    "昨天销售额怎么样？", "昨天销售额咋样？", "昨天营业额咋样？", "昨天营业额怎么样？",
    "昨天销售额怎么样，顺便统计一下。",
])
def test_summary_question_bound_to_metric(question):
    quote = "销售额" if "销售额" in question else "营业额"
    asyncio.run(check(question, {G}, mentions=((G, quote),)))


@pytest.mark.parametrize("split", [(False, False), (False, True), (True, False), (True, True)])
@pytest.mark.parametrize("question", [
    "昨天销售额和商品销售数量各是多少？", "昨天销售额和实收金额分别是多少？",
    "昨天销售额怎么样，顺便统计商品销量。", "昨天销售额比前天增长多少？",
    "昨天销售额怎么样，排除退款订单。", "昨天销售额表现怎么样，分析下降原因。",
    "昨天销售额和付款订单数怎么样？", "昨天销售额怎么样，分析趋势。",
    "昨天销售额怎么样怎么样？", "昨天销售额是多少怎么样？",
])
def test_summary_cannot_hide_uncovered_task(question, split):
    asyncio.run(check(question, set(), split=split))


@pytest.mark.parametrize("split", [(False, False), ("link", False), (False, "link"), ("link", "link")])
def test_summary_with_verified_particle(split):
    asyncio.run(check("昨天的销售额怎么样？", {G}, split=split))


@pytest.mark.parametrize("question,accepted", [
    ("昨天销售额顺便。", False),
    ("昨天销售额，顺便。", False),
    ("昨天销售额怎么样，顺便统计一下。", True),
    ("昨天销售额，顺便统计一下。", True),
    ("昨天销售额，顺便统计商品销量。", False),
])
def test_incidental_action_requires_supported_task(question, accepted):
    asyncio.run(check(question, {G} if accepted else set()))
