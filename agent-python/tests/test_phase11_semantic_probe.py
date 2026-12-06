import asyncio
import hashlib
import json
import sys

import httpx2
import pytest

from app.core.llm_settings import LLMSettings
from app.semantics.trusted_context import _INTERPRET_EXAMPLES, _input_upper_bound, _turn_messages
from evals.phase11_semantic_probe import (
    CHAT_CANDIDATE, QUESTION, SALES_CANDIDATE, assess, diagnose, main, probes, production_messages, production_pair,
)
from evals.phase11_stage3_budget import Stage3Ledger
from test_qwen_provider import Body, DONE, choice, reply, usage


SETTINGS = LLMSettings(api_key="synthetic-offline-probe", thinking_budget=96)


def _encoded(value):
    return json.dumps(value, ensure_ascii=False, sort_keys=True, separators=(",", ":")).encode("utf-8")


def test_current_prompt_keeps_the_archived_user_input_and_schema():
    messages = production_messages("INTERPRET")
    assert hashlib.sha256(messages[1]["content"].encode()).hexdigest() == (
        "552a70e779b18f25d8737c2a9c42af1de64564194723519d4dd5006e600c16b4"
    )
    assert "独立题摘齐明示指标和时间" in messages[0]["content"]
    assert messages[0]["content"].endswith(_INTERPRET_EXAMPLES)
    assert _input_upper_bound(_encoded(messages).decode()) <= 1024
    fmt = probes()[3].description()["response_format"]
    assert fmt["json_schema"]["name"] == "trusted_turn_extraction"
    assert len(_encoded(fmt["json_schema"]["schema"])) == 906


def test_examples_are_omitted_when_only_interpret_core_fits():
    user = json.loads(production_messages("INTERPRET")[1]["content"])
    interpret = _turn_messages("INTERPRET", "TURN", user, 810)
    assert "独立题摘齐明示指标和时间" in interpret[0]["content"]
    assert _INTERPRET_EXAMPLES not in interpret[0]["content"]
    assert _input_upper_bound(_encoded(interpret).decode()) <= 810


@pytest.mark.parametrize("raw_complete", [True, False])
def test_production_pair_reviews_the_actual_interpretation(raw_complete):
    selected = production_pair()
    interpretation = ({**SALES_CANDIDATE, "metric": {"quote": "多少钱", "occurrence": None}}
                      if raw_complete else {**SALES_CANDIDATE, "metric": None, "time": None})
    # 生产链路会先用确定性原文补全漏掉的指标和时间，REVIEW 看到的是补全后的候选。
    repaired = SALES_CANDIDATE
    reviewed_candidate = interpretation if raw_complete else repaired
    review = {"verdict": "SUPPORTED", "fields": []}
    replies = [interpretation, review]
    rows, requests = [], []

    def handler(request):
        index = len(requests)
        body = json.loads(request.content)
        requests.append(body)
        expected_messages = (selected[0].messages if index == 0
                             else production_messages("REVIEW", reviewed_candidate))
        assert body["messages"] == expected_messages
        assert body["response_format"] == selected[index].description()["response_format"]
        assert body["max_completion_tokens"] == 512 and body["thinking_budget"] == 96
        return reply(Body([choice({"content": _encoded(replies[index]).decode()}, "stop"),
                           usage(prompt_tokens=250, completion_tokens=150), DONE]))

    passed = asyncio.run(diagnose(SETTINGS, selected, 15, rows.append, paired=True, transport=httpx2.MockTransport(handler)))
    # 原始提取漏证据时模型质量层仍记失败，但生产决定已由确定性补全恢复。
    assert passed is raw_complete
    assert [row["name"] for row in rows[:-1]] == ["production_interpret", "production_review"]
    assert [row["passed"] for row in rows[:-1]] == [raw_complete, True]
    assert all(row["input_upper_bound"] <= 1024 and row["usage"]["prompt_tokens"] == 250 for row in rows[:-1])
    outgoing = json.loads(requests[1]["messages"][1]["content"])
    assert outgoing.pop("candidate") == reviewed_candidate
    assert outgoing == json.loads(requests[0]["messages"][1]["content"])
    assert rows[-1]["production_decision"]["outcome"] == "SALES"
    assert rows[-1]["provider_http_attempts"] == 2 and rows[-1]["remaining_provider_requests"] == 43


def test_production_pair_does_not_supply_a_replacement_if_extraction_was_invalid():
    rows = []

    def handler(request):
        assert json.loads(request.content)["messages"][0]["content"].startswith("INTERPRET ")
        return reply(Body([choice({"content": '{"intent":"BUSINESS_ANALYTICS"}'}, "stop"),
                           usage(prompt_tokens=250, completion_tokens=150), DONE]))

    assert not asyncio.run(diagnose(SETTINGS, production_pair(), 15, rows.append, paired=True,
                                    transport=httpx2.MockTransport(handler)))
    assert rows[-1]["provider_http_attempts"] == 1 and rows[-1]["remaining_provider_requests"] == 44


@pytest.mark.parametrize(("sent", "expected"), [(False, "NOT_SENT"), (True, "FAILED_AFTER_SEND")])
def test_diagnostic_provider_counts_only_the_wire_boundary_even_when_response_times_out(tmp_path, sent, expected):
    class InterruptedTransport(httpx2.AsyncHTTPTransport):
        async def handle_async_request(self, request):
            if not sent:
                raise httpx2.ConnectError("offline connection failure", request=request)
            await request.extensions["trace"]("http11.send_request_headers.started", {})
            raise httpx2.ReadTimeout("offline response timeout", request=request)

    history = tmp_path / "history.json"
    history.write_text("{}", encoding="utf-8")
    ledger = Stage3Ledger(tmp_path / "budget.sqlite3", history_path=history, archive_root=tmp_path)
    hold = ledger.hold(2)
    rows, journal = [], []
    result = asyncio.run(diagnose(SETTINGS, production_pair(), 0, rows.append, paired=True,
                                  transport=InterruptedTransport(), reservation=(ledger, hold, journal.append)))
    ledger.release(hold)
    assert not result and len(rows) == 2
    assert rows[0]["attempt_state"] == expected
    assert rows[-1]["provider_http_attempts"] == ledger.total() == int(sent)
    if sent:
        assert journal == [{"type": "provider_attempt", "attempt_id": rows[0]["attempt_id"],
                            "state": "SENT", "stage": "production_interpret"}]
    else:
        assert journal == []


def test_all_layers_use_the_real_provider_serializer_and_stop_after_five_calls():
    selected = probes()
    replies = [
        "SALES_AMOUNT", _encoded({"intent": "SALES_AMOUNT"}).decode(),
        _encoded({"metric": "多少钱", "time": "昨天"}).decode(),
        _encoded(SALES_CANDIDATE).decode(),
        _encoded({"A": "CONFLICT", "B": "SUPPORTED"}).decode(),
    ]
    requests = []
    rows = []

    def handler(request):
        index = len(requests)
        body = json.loads(request.content)
        requests.append(body)
        assert body["messages"] == selected[index].messages
        assert body.get("response_format") == selected[index].description()["response_format"]
        assert body["thinking_budget"] == 96 and body["max_completion_tokens"] == 512
        assert {"tools", "enable_thinking", "max_tokens"}.isdisjoint(body)
        assert body["stream"] is True and body["stream_options"] == {"include_usage": True}
        return reply(Body([choice({"content": replies[index]}, "stop"),
                           usage(prompt_tokens=123, completion_tokens=166,
                                 completion_tokens_details={"reasoning_tokens": 96}), DONE]))

    assert asyncio.run(diagnose(SETTINGS, selected, 8, rows.append, transport=httpx2.MockTransport(handler)))
    assert [row["layer"] for row in rows[:-1]] == [1, 2, 3, 4, 5]
    assert all(row["passed"] and row["provider_http_status"] == 200 for row in rows[:-1])
    assert all(row["usage"]["reasoning_tokens"] == 96 for row in rows[:-1])
    assert len(requests) == rows[-1]["provider_http_attempts"] == 5
    assert rows[-1]["remaining_provider_requests"] == 47
    assert SETTINGS.api_key not in json.dumps(rows)
    review_data = json.loads(requests[4]["messages"][1]["content"])
    assert review_data["question"] == QUESTION
    assert review_data["candidates"] == {"A": CHAT_CANDIDATE, "B": SALES_CANDIDATE}


@pytest.mark.parametrize(("payload", "http_status", "code"), [
    ("OTHER", 200, "INTENT_MISMATCH"),
    ("SALES_AMOUNT", 200, "INPUT_TOKEN_LIMIT"),
    ('{"error":{"code":"invalid_api_key","message":"private error text"}}', 401, "authentication"),
])
def test_first_failure_blocks_later_requests_and_keeps_status(payload, http_status, code):
    rows = []

    def handler(_):
        if http_status != 200:
            return reply(Body([payload.encode()]), status=http_status, media="application/json")
        prompt = 1025 if code == "INPUT_TOKEN_LIMIT" else 123
        return reply(Body([choice({"content": payload}, "stop"), usage(prompt_tokens=prompt), DONE]))

    assert not asyncio.run(diagnose(SETTINGS, probes(), 8, rows.append, transport=httpx2.MockTransport(handler)))
    assert len(rows) == 2 and rows[0]["provider_http_status"] == http_status
    assert rows[0]["issues"][0]["code"] == code
    assert rows[-1]["provider_http_attempts"] == 1 and rows[-1]["passed_layers"] == 0
    assert "private error text" not in json.dumps(rows)


@pytest.mark.parametrize("intent", ["GENERAL_CHAT", "UNSUPPORTED"])
def test_recorded_candidate_shape_distinguishes_valid_json_from_semantic_failure(intent):
    observed = {**CHAT_CANDIDATE, "intent": intent}
    report = assess(probes()[3], _encoded(observed).decode(), SETTINGS.api_key)
    assert report["normalized"] == observed
    assert report["issues"] == [
        {"code": "INTENT_MISMATCH", "field": "$.intent"},
        {"code": "METRIC_EVIDENCE_MISMATCH", "field": "$.metric"},
        {"code": "TIME_EVIDENCE_MISMATCH", "field": "$.time"},
    ]


def test_diagnostic_output_does_not_archive_unverified_quotes_or_unknown_keys():
    probe = probes()[3]
    malicious = {**SALES_CANDIDATE, "metric": {"quote": "private invented text", "occurrence": None}}
    report = assess(probe, _encoded(malicious).decode(), SETTINGS.api_key)
    assert report["issues"] == [{"code": "QUOTE_NOT_VERIFIED", "field": "$.metric"}]
    assert "private invented text" not in json.dumps(report)
    report = assess(probe, '{"private-name":"private-value"}', SETTINGS.api_key)
    assert "private-name" not in json.dumps(report)
    report = assess(probe, f'{{"intent":"{SETTINGS.api_key}"}}', SETTINGS.api_key)
    assert report["issues"] == [{"code": "OUTPUT_REDACTED", "field": "$"}]


def test_default_dry_description_never_loads_credentials(monkeypatch, capsys):
    def unexpected():
        pytest.fail("Description must not load Provider settings")

    monkeypatch.setattr(LLMSettings, "from_env", unexpected)
    monkeypatch.setattr(sys, "argv", ["probe"])
    assert main() == 0
    assert [json.loads(line)["layer"] for line in capsys.readouterr().out.splitlines()] == [1, 2, 3, 4, 5]


@pytest.mark.parametrize("args", [["--prior-requests", "56"], ["--production-pair", "--prior-requests", "59"]])
def test_live_cli_checks_cumulative_budget_before_loading_credentials(monkeypatch, args):
    def unexpected():
        pytest.fail("Budget check must run before Provider configuration")

    monkeypatch.setattr(LLMSettings, "from_env", unexpected)
    monkeypatch.setattr(sys, "argv", ["probe", "--live", *args])
    with pytest.raises(SystemExit) as raised:
        main()
    assert raised.value.code == 2
