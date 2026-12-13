"""使用合成响应验证路由、实际派发和知识证据，不评估真实模型。"""

import json
from dataclasses import replace
from pathlib import Path

import pytest

from app.knowledge.answering import bounded_quotes
from app.semantics.fast_path import (
    CAPABILITY_DEFAULT_MESSAGE, CAPABILITY_ORDER_MESSAGE, CAPABILITY_PRODUCT_MESSAGE, SAFE_CAPABILITY_REPLY,
)
from test_agent_worker import sales_data
from test_knowledge_answering import HIT
from test_semantic_coverage_v2 import candidate
from test_v1_1_batch02_catalog_tools import (
    DeterministicFakeProvider, P01, _run_j01_catalog, _stop_completion, _tool_completion, java_reply,
)


DATA = json.loads((Path(__file__).parent / "fixtures/v1_1_decision_cases.json").read_text(encoding="utf-8"))
PATHS = {
    "list_orders": "/internal/v1/tools/orders/list",
    "list_products": "/internal/v1/tools/products/list",
    "get_sales_summary": "/internal/v1/tools/sales-summary",
}
KNOWN = {
    "R01-on": ("read-blocked", CAPABILITY_ORDER_MESSAGE),
    "R03-on": ("read-blocked", CAPABILITY_PRODUCT_MESSAGE),
    "R06-on": ("catalog-missed", CAPABILITY_DEFAULT_MESSAGE),
    "R06-off": ("catalog-missed", CAPABILITY_DEFAULT_MESSAGE),
    "R09-on": ("capability-missed", CAPABILITY_DEFAULT_MESSAGE),
    "R10-on": ("capability-missed", CAPABILITY_DEFAULT_MESSAGE),
}


def test_ci_failure_probe():
    pytest.fail("Batch 04 CI 受控失败验证")


def test_decision_matrix():
    assert DATA["fast_path"] == [True, False]
    assert DATA["queries"] == ["退货规则是什么？", "本店退货规则是什么？"]
    for key, prefix, count in (("routes", "R", 13), ("evidence", "K", 7)):
        ids = [case["id"] for case in DATA[key]]
        assert len(ids) == len(set(ids))
        assert {f"{prefix}{i:02}" for i in range(1, count + 1)} <= set(ids)


def _responses(case):
    route = case["route"]
    args = case.get("args", {})
    if route == "get_sales_summary":
        plan = candidate(case["question"], quote="付款订单")
        plan["objectives"][0]["metrics"][0]["metric"] = "PAID_ORDER_COUNT"
        review = plan
        facts = sales_data("7.25", "1")
        facts["interval"] = {**args, "boundary": "[start,end)"}
        facts["daily"] = [{**facts["daily"][0], "business_date": "2026-12-11"}]
    else:
        plan = {"action": route.upper() if route in PATHS else "UNSUPPORTED"}
        if "status" in args:
            plan["order_status" if route == "list_orders" else "product_status"] = args["status"]
        review = {"verdict": "SUPPORTED"}
        facts = {"items": [], "page": 1, "size": 10, "total": "0", "has_data": False}
    responses = [_stop_completion(json.dumps(value)) for value in (plan, review)]
    if route in PATHS:
        responses.extend([_tool_completion("decision-1", route, args), _stop_completion("ok")])
    return responses, facts


@pytest.mark.parametrize(("case", "fast"), [
    pytest.param(case, fast, id=f"{case['id']}-{'on' if fast else 'off'}")
    for case in DATA["routes"] for fast in DATA["fast_path"]
])
def test_route(case, fast, request, monkeypatch):
    case_id = request.node.callspec.id
    question, route = case["question"], case["route"]
    responses, facts = _responses(case)
    schemas = []
    complete = DeterministicFakeProvider.complete

    # 只记录真实选择的协议。旧语义路径收到非统计问题时由替身明确拒绝，避免用无效 JSON 制造失败。
    async def record(self, messages, **options):
        schema = options.get("schema_version")
        schemas.append(schema)
        if len(schemas) == 1 and schema == 2 and route != "get_sales_summary":
            fallback = candidate(question, kind="BUSINESS_UNSUPPORTED", quote=question)
            self.responses = iter([_stop_completion(json.dumps(fallback))])
        return await complete(self, messages, **options)

    monkeypatch.setattr(DeterministicFakeProvider, "complete", record)
    frames, calls = _run_j01_catalog(
        question, responses, lambda _: java_reply(data=facts), fast_path=fast,
    )
    assert calls[0][0] == P01
    assert frames[-1][0] == "event: done"
    done = frames[-1][1]
    result = done["execution_result"]
    usage = result["model_usage"]
    stages = [item["stage"] for item in usage]
    assert len(schemas) == len(usage)
    assert all(item["outcome"] == "SUCCEEDED" for item in usage)

    if done["status"] == "FAILED":
        assert [event for event, _ in frames] == ["event: error", "event: done"]
        assert frames[0][1]["code"] == result["error_code"] == "CAPABILITY_UNSUPPORTED"
        assert frames[0][1]["message"] == result["error_message"]
        assert not result.get("fast_path") and result["tool_calls"] == [] and calls[1:] == []
        if case_id in KNOWN:
            reason, message = KNOWN[case_id]
            assert result["error_message"] == message
            assert (schemas, stages) == (([], []) if reason == "read-blocked" else ([2], ["INTERPRET"]))
            pytest.xfail(f"V11 {case_id} {reason}")

    assert len(calls[1:]) == len(result["tool_calls"]) == case["dispatches"]
    if route == "reject":
        assert done["status"] == "FAILED"
        assert stages == ([] if fast else ["INTERPRET", "REVIEW"])
    elif route == "capability":
        if fast:
            assert done["status"] == "SUCCEEDED" and result["fast_path"] == "CAPABILITY"
            assert frames[1][1]["text"] == SAFE_CAPABILITY_REPLY and schemas == []
        else:
            assert done["status"] == "FAILED" and schemas == [2] and stages == ["INTERPRET"]
    else:
        assert done["status"] == "SUCCEEDED" and not result.get("fast_path")
        assert calls[1:] == [(PATHS[route], {"tool_call_id": "decision-1", **case["args"]})]
        ref, = result["tool_calls"]
        assert (ref["tool_name"], ref["arguments"], ref["tool_call_id"]) == (route, case["args"], "decision-1")
    if case_id in KNOWN:
        pytest.fail(f"{case_id} 已符合预期，请复核并移除已知缺陷标记")


@pytest.mark.parametrize("case", DATA["evidence"], ids=lambda case: case["id"])
def test_evidence(case, capsys):
    hit = replace(HIT, text=case["text"])
    pair = [bounded_quotes(query, (hit,)) for query in DATA["queries"]]
    if case["expect"] == "complete":
        assert "定制商品除外。" in hit.text
        assert pair == [((hit, hit.text),), ((hit, hit.text),)]
    elif case["expect"] == "none":
        assert pair == [(), ()]
    else:
        # 只核对来源与原文完整程度，不断言冲突或截断时必须引用还是拒答。
        assert case["expect"] == "observe"
        if case["id"] == "K06":
            assert "七天内可退货" in hit.text and "十天内可退货" in hit.text
        if case["id"] == "K07":
            assert hit.text.encode().index("定制商品除外".encode()) >= 512
        observed = []
        for quotes in pair:
            if not quotes:
                observed.append("none")
                continue
            (source, excerpt), = quotes
            assert source == hit and excerpt and hit.text.startswith(excerpt)
            observed.append("full" if excerpt == hit.text else "partial")
        with capsys.disabled():
            print(f"\nOBSERVE {case['id']} literal={observed[0]} shop={observed[1]}")
