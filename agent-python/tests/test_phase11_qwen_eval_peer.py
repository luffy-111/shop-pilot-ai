import asyncio
import json
import os
import subprocess
import sys
from pathlib import Path
from types import SimpleNamespace

import httpx2
import pytest

from app.clients.qwen_provider import ProviderError
from app.core.llm_settings import LLMSettings
from app.core.settings import ConfigurationError
from app.semantics.output_format import TURN_REVIEW_SCHEMA_NAME, TURN_SCHEMA_NAME, StructuredOutputMode, structured_response_format
from app.semantics.trusted_context import evaluate_turn
from app.semantics.turn_candidate import Candidate, ReviewDecision
from evals.phase11_stage3_budget import Stage3Ledger
from phase11_context_peer import SUPPORTED_REVIEW
from phase11_qwen_eval_peer import Evaluation, candidate_diagnostics, checked_settings
from test_context_sales import _context, _evidence, _proposal, _snapshot


def begin(evaluation, identity):
    return evaluation.control("begin " + json.dumps({"id": identity, "question": "昨天销售额？"}))


def test_stage3_control_pipe_preserves_original_utf8_under_gbk_locale(tmp_path):
    command = """import json, sys
sys.path.insert(0, 'tests')
from phase11_qwen_eval_peer import Evaluation, LLMSettings, configure_control_stdio
configure_control_stdio()
with open(sys.argv[1], 'x', encoding='utf-8') as ledger:
    evaluation = Evaluation(LLMSettings(api_key='offline-eval-test'), ledger)
    for line in sys.stdin:
        print(json.dumps(evaluation.control(line.strip()), ensure_ascii=True), flush=True)
"""
    entry = {"id": "A1", "question": "昨天一共卖了多少钱？"}
    data = ("begin " + json.dumps(entry, ensure_ascii=False) + "\nend\n").encode("utf-8")
    assert data.decode("cp936", errors="surrogateescape") != data.decode("utf-8")
    ledger = tmp_path / "ledger.jsonl"
    process = subprocess.run(
        [sys.executable, "-B", "-c", command, str(ledger)], input=data, capture_output=True,
        env={**os.environ, "PYTHONIOENCODING": "cp936:surrogateescape"},
        cwd=Path(__file__).resolve().parents[1], timeout=20, check=True,
    )
    acknowledged, evidence = map(json.loads, process.stdout.decode("utf-8").splitlines())
    assert acknowledged == entry
    assert evidence["turn"]["question"] == entry["question"]
    assert evidence["batch_requests"] == 0
    assert ledger.stat().st_size == 0


def test_stage3_begin_rejects_a_surrogate_before_any_request(tmp_path):
    with (tmp_path / "ledger.jsonl").open("x", encoding="utf-8") as ledger:
        evaluation = Evaluation(LLMSettings(api_key="offline-eval-test"), ledger)
        escaped = json.dumps({"id": "A1", "question": "昨天\udc80"})
        assert evaluation.control("begin " + escaped) is False
        assert evaluation.control("audit") == {"batch_requests": 0, "turn": None}


@pytest.mark.parametrize(("prior", "remaining"), [(1, 4), (58, 2)])
def test_targeted_a1_scope_restricts_turns_and_provider_reservations(tmp_path, prior, remaining):
    with (tmp_path / "ledger.jsonl").open("x", encoding="utf-8") as ledger:
        evaluation = Evaluation(LLMSettings(api_key="offline-eval-test"), ledger, scope="A1", prior_requests=prior)
        assert not begin(evaluation, "A2")
        assert begin(evaluation, "A1")
        for _ in range(remaining):
            evaluation.reserve_request(evaluation.active, {"stage": "INTERPRET"})
        with pytest.raises(ProviderError):
            evaluation.reserve_request(evaluation.active, {"stage": "REVIEW"})
        assert evaluation.control("end")["batch_requests"] == remaining
        assert not begin(evaluation, "A1")


def test_four_turn_a_scope_accepts_a1_to_a4_and_caps_at_sixteen(tmp_path):
    with (tmp_path / "ledger.jsonl").open("x", encoding="utf-8") as ledger:
        evaluation = Evaluation(LLMSettings(api_key="offline-eval-test"), ledger, scope="A", prior_requests=0)
        assert evaluation.request_limit == 16
        for identity in ("A1", "A2", "A3", "A4"):
            entry = {"id": identity, "question": "连续经营问题"}
            assert evaluation.control("begin " + json.dumps(entry, ensure_ascii=False)) == entry
            assert evaluation.control("end")["turn"]["id"] == identity
        assert not evaluation.control("begin " + json.dumps({"id": "A1", "question": "重复"}, ensure_ascii=False))
        assert not evaluation.control("begin " + json.dumps({"id": "B1", "question": "越界"}, ensure_ascii=False))


def test_a1_semantic_probe_stops_before_any_agent_request(tmp_path):
    async def run():
        with (tmp_path / "ledger.jsonl").open("x", encoding="utf-8") as ledger:
            settings = LLMSettings(api_key="offline-eval-test")
            evaluation = Evaluation(settings, ledger, scope="A1Semantic", prior_requests=4)
            assert evaluation.request_limit == 2 and begin(evaluation, "A1")
            async with evaluation(settings) as provider:
                with pytest.raises(ProviderError):
                    await provider.complete([{"role": "system", "content": "local probe"}])
            row = evaluation.control("end")
            assert row["turn"]["semantic_probe_stop"] is True
            assert row["batch_requests"] == 0 and row["turn"]["calls"] == []

    asyncio.run(run())


def test_begin_reserves_exact_semantic_scope_capacity_before_provider_requests(tmp_path):
    history = tmp_path / "history.json"
    history.write_text('{"archived_runs":{"prior":58}}', encoding="utf-8")
    budget = Stage3Ledger(tmp_path / "budget.sqlite3", history_path=history, archive_root=tmp_path)
    entry = {"id": "A1", "question": "昨天销售额？", "max_requests": 2}
    command = "begin " + json.dumps(entry)
    with (tmp_path / "ledger.jsonl").open("x", encoding="utf-8") as journal:
        evaluation = Evaluation(LLMSettings(api_key="offline-eval-test"), journal, scope="A1Semantic",
                                prior_requests=58, ledger=budget)
        competing = budget.hold(1)
        assert evaluation.control(command) == {"error": "BATCH_REQUEST_CAP"}
        assert evaluation.active is None and budget.total() == 58
        budget.release(competing)
        assert evaluation.control("begin " + json.dumps({**entry, "max_requests": 4})) is False
        assert evaluation.control(command) == entry
        for stage in ("INTERPRET", "REVIEW"):
            attempt = budget.prepare(evaluation.hold, stage)
            evaluation.reserve_request(evaluation.active, {"attempt_id": attempt, "stage": stage})
            assert budget.finish(attempt, succeeded=True) == "SUCCEEDED"
        assert evaluation.control("end")["batch_requests"] == 2
        assert budget.total() == 60


def test_request_reservations_stop_at_sixty_even_before_any_wire_write(tmp_path):
    path = tmp_path / "ledger.jsonl"
    with path.open("x", encoding="utf-8") as ledger:
        evaluation = Evaluation(LLMSettings(api_key="offline-eval-test"), ledger)
        assert begin(evaluation, "A1")
        sample = evaluation.active
        reserved = {"stage": "INTERPRET", "wire_started": False}
        evaluation.reserve_request(sample, reserved)
        with pytest.raises(ProviderError):
            evaluation.reserve_request(sample, reserved)
        assert evaluation.requests == 1
        for _ in range(59):
            evaluation.reserve_request(sample, {"stage": "REVIEW"})
        denied = {"stage": "REVIEW"}
        with pytest.raises(ProviderError):
            evaluation.reserve_request(sample, denied)
        assert denied["error"] == "BATCH_REQUEST_CAP"
        assert evaluation.control("end")["batch_requests"] == 60
        assert not begin(evaluation, "A2")

    rows = [json.loads(line) for line in path.read_text(encoding="utf-8").splitlines()]
    assert [row["request"] for row in rows] == list(range(1, 61))
    assert all(row["turn"] == "A1" for row in rows)


def test_turn_limit_and_no_out_of_turn_request(tmp_path):
    with (tmp_path / "ledger.jsonl").open("x", encoding="utf-8") as ledger:
        evaluation = Evaluation(LLMSettings(api_key="offline-eval-test"), ledger)
        for identity in (f"{letter}{index}" for letter in "ABCDE" for index in range(1, 5)):
            assert begin(evaluation, identity)
            sample = evaluation.active
            evaluation.control("end")
            with pytest.raises(ProviderError):
                evaluation.reserve_request(sample, {"stage": "INTERPRET"})
        assert not begin(evaluation, "F1")
        assert evaluation.requests == 0


def test_http_hook_reserves_before_write_and_rejects_duplicate_write(tmp_path):
    async def trace(event, info):
        pass

    async def run():
        path = tmp_path / "ledger.jsonl"
        history = tmp_path / "history.json"
        history.write_text("{}", encoding="utf-8")
        budget = Stage3Ledger(tmp_path / "budget.sqlite3", history_path=history, archive_root=tmp_path)
        with path.open("x", encoding="utf-8") as ledger:
            settings = LLMSettings(api_key="offline-eval-test", thinking_budget=96)
            evaluation = Evaluation(settings, ledger, ledger=budget, scope="A1Semantic")
            entry = {"id": "A1", "question": "昨天销售额？", "max_requests": 2}
            assert evaluation.control("begin " + json.dumps(entry)) == entry
            async with evaluation(settings) as provider:
                provider._call = SimpleNamespace(check_stopped=lambda: None, check_deadline=lambda: None, trace_httpcore=trace)
                provider.observed = {"stage": "INTERPRET", "wire_started": False}
                endpoint = settings.base_url + "/chat/completions"
                body = {"model": settings.model, "max_completion_tokens": 512, "thinking_budget": 96,
                        "response_format": structured_response_format(StructuredOutputMode.JSON_SCHEMA, TURN_SCHEMA_NAME)}
                unsafe = httpx2.Request("POST", endpoint, json={**body, "content": settings.api_key})
                with pytest.raises(ProviderError):
                    await provider._observe_request(unsafe)
                assert evaluation.requests == 0

                provider.observed = {"stage": "INTERPRET", "wire_started": False}
                wrong_budget = httpx2.Request("POST", endpoint, json={**body, "thinking_budget": 97})
                with pytest.raises(ProviderError):
                    await provider._observe_request(wrong_budget)
                assert evaluation.requests == 0
                weak_format = httpx2.Request("POST", endpoint, json={**body, "response_format": {"type": "json_object"}})
                with pytest.raises(ProviderError):
                    await provider._observe_request(weak_format)
                assert evaluation.requests == 0

                provider.observed = {"stage": "INTERPRET", "wire_started": False}
                request = httpx2.Request("POST", endpoint, json=body)
                await provider._observe_request(request)
                assert evaluation.requests == budget.total() == 0
                assert provider.observed["attempt_state"] == "PREPARED"
                assert provider.observed["wire_started"] is False
                await request.extensions["trace"]("http11.send_request_headers.started", {})
                assert evaluation.requests == budget.total() == 1
                entry = json.loads(path.read_text(encoding="utf-8"))
                assert entry["request"] == 1 and entry["attempt_id"] == provider.observed["attempt_id"]
                assert provider.observed["wire_started"] is True
                with pytest.raises(ProviderError):
                    await request.extensions["trace"]("http11.send_request_headers.started", {})
                provider._call = None
            evaluation.control("end")
            assert budget.total() == 1

    asyncio.run(run())


@pytest.mark.parametrize("change", [
    {"LLM_MODEL": "other"},
    {"LLM_BASE_URL": "https://example.invalid/v1"},
    {"LLM_API_KEY": "synthetic-fixture"},
    {"LLM_THINKING_BUDGET": "97"},
    {"LLM_THINKING_BUDGET": ""},
    {"LLM_ENABLE_THINKING": "false"},
    {"LLM_MAX_OUTPUT_TOKENS": "513"},
])
def test_config_rejects_unapproved_settings_without_provider(monkeypatch, change):
    for name in ("API_KEY", "PROVIDER", "MODEL", "BASE_URL", "ENABLE_THINKING", "MAX_OUTPUT_TOKENS", "THINKING_BUDGET"):
        monkeypatch.delenv(f"LLM_{name}", raising=False)
    monkeypatch.setenv("LLM_API_KEY", "offline-eval-test")
    monkeypatch.setenv("LLM_PROVIDER", "qwen")
    monkeypatch.setenv("LLM_THINKING_BUDGET", "96")
    assert checked_settings().model == "qwen3.7-plus"
    for name, value in change.items():
        monkeypatch.setenv(name, value)
    with pytest.raises(ConfigurationError):
        checked_settings()


def test_stage3_requires_a_bound_when_the_provider_controls_thinking_by_default(monkeypatch):
    for name in ("MODEL", "BASE_URL", "ENABLE_THINKING", "MAX_OUTPUT_TOKENS", "THINKING_BUDGET"):
        monkeypatch.delenv(f"LLM_{name}", raising=False)
    monkeypatch.setenv("LLM_API_KEY", "offline-eval-test")
    monkeypatch.setenv("LLM_PROVIDER", "qwen")
    with pytest.raises(ConfigurationError):
        checked_settings()
    monkeypatch.setenv("LLM_ENABLE_THINKING", "false")
    assert checked_settings().thinking_budget is None


def test_output_recording_resolves_time_but_drops_sensitive_content(tmp_path):
    with (tmp_path / "ledger.jsonl").open("x", encoding="utf-8") as ledger:
        evaluation = Evaluation(LLMSettings(api_key="offline-eval-test"), ledger)
        anchor = "2026-11-04T04:30:00.000Z"
        assert evaluation.candidate('"offline-eval-test"', anchor) == (None, None, "REDACTED_MODEL_OUTPUT")
        candidate = {"intent": "BUSINESS_ANALYTICS", "relation": "INDEPENDENT", "relation_evidence": None,
                     "metric": None, "time": {"quote": "昨天", "occurrence": None},
                     "has_other_conditions": False, "negated_time": None}
        recorded, interval, diagnostic = evaluation.candidate(json.dumps(candidate, ensure_ascii=False), anchor)
        assert recorded["time"]["quote"] == "昨天"
        assert interval == {"start_time": "2026-11-02T16:00:00.000Z", "end_time": "2026-11-03T16:00:00.000Z",
                            "time_zone": "Asia/Shanghai"}
        assert diagnostic is None


def test_candidate_error_reports_only_known_paths_and_fixed_error_codes():
    result = candidate_diagnostics('{"private-extra-field":"private-value"}')
    assert {"path": "$.intent", "kind": "missing"} in result
    overflow = candidate_diagnostics(
        '{"intent":"UNSUPPORTED","relation":"AMBIGUOUS","relation_evidence":null,"metric":null,'
        '"time":null,"negated_time":null,"has_other_conditions":true,"private-extra-field":"private-value"}',
    )
    assert overflow == [{"path": "$.<unknown>", "kind": "extra_forbidden"}]
    assert candidate_diagnostics('{"intent":1,"intent":2}') == [{"path": "$", "kind": "duplicate_json_key"}]
    assert candidate_diagnostics('not json') == [{"path": "$", "kind": "invalid_json_object"}]


def test_trusted_turn_schema_requires_explicit_slots_and_keeps_evidence_typed():
    response = structured_response_format(StructuredOutputMode.JSON_SCHEMA, TURN_SCHEMA_NAME)
    schema = response["json_schema"]["schema"]
    assert response["type"] == "json_schema" and response["json_schema"]["strict"] is True
    assert set(schema["required"]) == set(schema["properties"]) == set(Candidate.model_fields)
    assert schema["additionalProperties"] is False
    evidence = schema["$defs"]["Evidence"]
    assert set(evidence["required"]) == {"quote", "occurrence"}
    assert evidence["properties"]["quote"]["maxLength"] == 256
    assert {"type": "null"} in schema["properties"]["metric"]["anyOf"]
    assert {"type": "null"} in schema["properties"]["time"]["anyOf"]
    assert "source_execution_id" not in schema["properties"]
    with pytest.raises(ValueError, match="requires strict JSON Schema"):
        structured_response_format(StructuredOutputMode.JSON_OBJECT, TURN_SCHEMA_NAME)


def test_trusted_review_schema_returns_only_verdict_and_conflict_fields():
    response = structured_response_format(StructuredOutputMode.JSON_SCHEMA, TURN_REVIEW_SCHEMA_NAME)
    schema = response["json_schema"]["schema"]
    assert response["json_schema"]["strict"] is True and schema["additionalProperties"] is False
    assert set(schema["required"]) == set(schema["properties"]) == set(ReviewDecision.model_fields)
    assert set(schema["properties"]["verdict"]["enum"]) == {"SUPPORTED", "CONFLICT", "UNCERTAIN"}
    assert "history" in schema["properties"]["fields"]["items"]["enum"]


def test_live_evaluation_records_review_binding_and_grounds_only_interpretation(tmp_path):
    async def run():
        current = _context("昨天销售额？")
        interpreted = _proposal(quote="销售额", time=_evidence("昨天"))
        with (tmp_path / "ledger.jsonl").open("x", encoding="utf-8") as ledger:
            evaluation = Evaluation(LLMSettings(api_key="offline-eval-test"), ledger)
            assert begin(evaluation, "A1")

            class Session:
                async def checkpoint(self):
                    pass

                async def complete(self, stage, messages, *, mode, schema_version):
                    key, result = ("candidate", interpreted) if stage == "INTERPRET" else ("review", SUPPORTED_REVIEW)
                    evaluation.active["calls"].append({"stage": stage, key: result})
                    return SimpleNamespace(text=json.dumps(result, ensure_ascii=False), finish_reason="stop", tool_calls=(),
                                           usage=SimpleNamespace(prompt_tokens=210))

            decision = await evaluation.evaluate(evaluate_turn, current, current.verified_turn(), Session())
            first, second = evaluation.active["preflight"]
            assert first["same_input_digest"] == second["same_input_digest"] and second["review_candidate_bound"]
            interpret, review = evaluation.active["calls"]
            assert decision.outcome == "SALES" and interpret["grounded_plan"]["outcome"] == "SALES"
            assert review == {"stage": "REVIEW", "review": SUPPORTED_REVIEW}

    asyncio.run(run())


@pytest.mark.parametrize("review_field", ["metric", "history", "relation"])
def test_live_evaluation_binds_review_to_the_normalized_continuation_candidate(tmp_path, review_field):
    async def run():
        current = _context("那前天呢？", snapshot=_snapshot())
        empty = _proposal(prefix="那")
        entry = {"id": "A2", "question": "那前天呢？"}
        with (tmp_path / "ledger.jsonl").open("x", encoding="utf-8") as ledger:
            evaluation = Evaluation(LLMSettings(api_key="offline-eval-test"), ledger, scope="A", prior_requests=4)
            assert evaluation.control("begin " + json.dumps(entry, ensure_ascii=False)) == entry

            class Session:
                async def checkpoint(self):
                    pass

                async def complete(self, stage, messages, *, mode, schema_version):
                    result = empty if stage == "INTERPRET" else {"verdict": "CONFLICT", "fields": [review_field]}
                    key = "candidate" if stage == "INTERPRET" else "review"
                    evaluation.active["calls"].append({"stage": stage, key: result})
                    return SimpleNamespace(text=json.dumps(result, ensure_ascii=False), finish_reason="stop", tool_calls=(),
                                           usage=SimpleNamespace(prompt_tokens=210))

            decision = await evaluation.evaluate(evaluate_turn, current, current.verified_turn(), Session())
            if review_field == "metric":
                assert decision.outcome == "SALES"
                assert decision.source_execution_id == "80"
                assert decision.context.interval.start_time == "2026-10-30T16:00:00.000Z"
                proof = evaluation.active["inheritance_adjudication"]
                assert proof["fields"] == ["metric"] and proof["source_execution_id"] == "80"
                assert evaluation.active["effective_review_verdict"] == "SUPPORTED"
            else:
                assert decision.outcome == "REJECT"
                assert evaluation.active["inheritance_adjudication"] is None
                assert evaluation.active["effective_review_verdict"] == "CONFLICT"
            assert evaluation.active["raw_review_verdict"] == "CONFLICT"
            assert evaluation.active["calls"][1]["review"] == {"verdict": "CONFLICT", "fields": [review_field]}
            first, second = evaluation.active["preflight"]
            assert first["stage"] == "INTERPRET" and second["stage"] == "REVIEW"
            assert second["review_candidate_bound"] is True
            interpret = evaluation.active["calls"][0]
            assert interpret["candidate"]["time"] is None
            assert interpret["raw_grounding_diagnostic"] == "CANDIDATE_NOT_GROUNDED"
            assert interpret["repair_reason"] == "DETERMINISTIC_TERMS_FILLED_TIME"
            assert interpret["grounded_plan"]["source_execution_id"] == "80"

    asyncio.run(run())


def test_live_evaluation_records_deterministic_repair_of_an_empty_candidate(tmp_path):
    async def run():
        current = _context("昨天一共卖了多少钱？")
        empty = _proposal()
        entry = {"id": "A1", "question": "昨天一共卖了多少钱？"}
        with (tmp_path / "ledger.jsonl").open("x", encoding="utf-8") as ledger:
            evaluation = Evaluation(LLMSettings(api_key="offline-eval-test"), ledger)
            assert evaluation.control("begin " + json.dumps(entry, ensure_ascii=False)) == entry

            class Session:
                async def checkpoint(self):
                    pass

                async def complete(self, stage, messages, *, mode, schema_version):
                    result = empty if stage == "INTERPRET" else SUPPORTED_REVIEW
                    key = "candidate" if stage == "INTERPRET" else "review"
                    evaluation.active["calls"].append({"stage": stage, key: result})
                    return SimpleNamespace(text=json.dumps(result, ensure_ascii=False), finish_reason="stop", tool_calls=(),
                                           usage=SimpleNamespace(prompt_tokens=210))

            decision = await evaluation.evaluate(evaluate_turn, current, current.verified_turn(), Session())
            first, second = evaluation.active["preflight"]
            assert first["stage"] == "INTERPRET" and second["stage"] == "REVIEW"
            assert second["review_candidate_bound"] is True
            interpret = evaluation.active["calls"][0]
            assert decision.outcome == "SALES"
            assert interpret["candidate"]["metric"] is None and interpret["candidate"]["time"] is None
            assert interpret["repaired_candidate"]["metric"] == _evidence("卖了多少钱")
            assert interpret["repaired_candidate"]["time"] == _evidence("昨天")
            assert interpret["repair_reason"] == "DETERMINISTIC_TERMS_FILLED_METRIC+FILLED_TIME"
            assert interpret["grounded_plan"]["outcome"] == "SALES"
            assert "grounding_diagnostic" not in interpret

    asyncio.run(run())
