"""Phase 11 Semantic Redesign M1 独立影子评估离线验收测试（零真实 Provider 调用）。"""

from __future__ import annotations

import asyncio
import hashlib
import json
from pathlib import Path
import subprocess
import sys

import httpx2
import pytest

from app.core.llm_settings import LLMSettings
from app.semantics import trusted_context as legacy_tc
from app.semantics.output_format import (
    TURN_REVIEW_SCHEMA_NAME,
    TURN_SCHEMA_NAME,
    TYPED_TURN_PLAN_ANSWER_SCHEMA_NAME,
    TYPED_TURN_PLAN_NEW_TOPIC_SCHEMA_NAME,
    TYPED_TURN_PLAN_SCHEMA_NAME,
    TYPED_TURN_PLAN_TURN_SCHEMA_NAME,
    TYPED_TURN_REVIEW_SCHEMA_NAME,
)
from dataclasses import asdict
from app.semantics.typed_merger import merge_verified_turn
from app.semantics.typed_plan import (
    TYPED_INTERPRET_PROMPT,
    TYPED_REVIEW_PROMPT,
    SalesPlan,
    TypedReviewDecision,
    schema_name_for_action,
    typed_contract_hashes,
)
from evals.phase11_m1_budget import (
    FORMAL_AUTHORIZATION_PATH,
    FORMAL_LEDGER_PATH,
    M1_01_LEDGER_PATH,
    M1_02_LEDGER_PATH,
    M1_03_LEDGER_PATH,
    M1_MAX_REQUESTS,
    M1_REQUEST_TIMEOUT_SECONDS,
    M1BudgetError,
    M1ShadowLedger,
    legacy_contract_hashes,
    validate_m1_authorization,
)
from evals.phase11_m1_shadow import (
    FORBIDDEN_SIDE_EFFECT_MODULES,
    FROZEN_M1_SAMPLES,
    M1ShadowSample,
    ShadowProvider,
    build_verified_sample_context,
    m1_samples_sha256,
    run_m1_shadow,
)
from evals.phase11_stage3_budget import LEDGER_PATH as STAGE3_FIRST_LEDGER
from test_qwen_provider import Body, DONE, choice, reply, usage

OFFLINE_SETTINGS = LLMSettings(
    api_key="synthetic-m1-offline-secret-key",
    model="qwen3.7-plus",
    enable_thinking=True,
    thinking_budget=96,
    max_output_tokens=512,
)


def _json_str(value: object) -> str:
    return json.dumps(value, ensure_ascii=False, separators=(",", ":"), sort_keys=True)


def _sse_json(payload: object, *, prompt_tokens: int = 240, completion_tokens: int = 80, reasoning_tokens: int = 20):
    chunks = [
        choice({"content": _json_str(payload)}, "stop"),
        usage(
            prompt_tokens=prompt_tokens,
            completion_tokens=completion_tokens,
            completion_tokens_details={"reasoning_tokens": reasoning_tokens},
        ),
        DONE,
    ]
    return reply(Body(chunks))


def _gold_legacy_reply(sample: M1ShadowSample) -> tuple[dict, dict]:
    sid = sample.scenario_id
    if sid == "A1":
        return (
            {
                "intent": "BUSINESS_ANALYTICS",
                "relation": "INDEPENDENT",
                "relation_evidence": None,
                "metric": {"quote": "卖了多少钱", "occurrence": None},
                "time": {"quote": "昨天", "occurrence": None},
                "negated_time": None,
                "has_other_conditions": False,
            },
            {"verdict": "SUPPORTED", "fields": []},
        )
    if sid == "A2":
        return (
            {
                "intent": "BUSINESS_ANALYTICS",
                "relation": "CONTINUE",
                "relation_evidence": {"quote": "那", "occurrence": None},
                "metric": None,
                "time": {"quote": "前天", "occurrence": None},
                "negated_time": None,
                "has_other_conditions": False,
            },
            {"verdict": "SUPPORTED", "fields": []},
        )
    if sid == "A3":
        return (
            {
                "intent": "BUSINESS_ANALYTICS",
                "relation": "CONTINUE",
                "relation_evidence": {"quote": "不对", "occurrence": None},
                "metric": {"quote": "付款订单数", "occurrence": None},
                "time": None,
                "negated_time": None,
                "has_other_conditions": False,
            },
            {"verdict": "SUPPORTED", "fields": []},
        )
    if sid == "D3":
        return (
            {
                "intent": "BUSINESS_ANALYTICS",
                "relation": "CONTINUE",
                "relation_evidence": None,
                "metric": None,
                "time": {"quote": "昨天", "occurrence": None},
                "negated_time": None,
                "has_other_conditions": False,
            },
            {"verdict": "SUPPORTED", "fields": []},
        )
    if sid == "F2":
        return (
            {
                "intent": "BUSINESS_ANALYTICS",
                "relation": "INDEPENDENT",
                "relation_evidence": None,
                "metric": {"quote": "销售额", "occurrence": None},
                "time": None,
                "negated_time": None,
                "has_other_conditions": False,
            },
            {"verdict": "SUPPORTED", "fields": []},
        )
    if sid == "E2":
        return (
            {
                "intent": "UNSUPPORTED",
                "relation": "INDEPENDENT",
                "relation_evidence": None,
                "metric": None,
                "time": None,
                "negated_time": None,
                "has_other_conditions": True,
            },
            {"verdict": "SUPPORTED", "fields": []},
        )
    raise AssertionError(f"Unhandled scenario {sid}")


def _gold_typed_reply(sample: M1ShadowSample) -> tuple[dict, dict]:
    exp = sample.expected
    intent_map = {"SALES": "SALES_QUERY", "UNSUPPORTED": "UNSUPPORTED", "NON_BUSINESS": "GENERAL_CHAT"}
    metric_action = exp.metric if exp.metric_op == "USE" else exp.metric_op
    period_action = exp.period if exp.period_op == "USE" else exp.period_op
    plan_payload: dict[str, object] = {
        "intent": intent_map[exp.intent],
        "metric_action": metric_action,
        "period_action": period_action,
        "negated_period": "NONE",
        "unsupported_conditions": list(exp.unsupported_conditions),
        "confidence": "HIGH",
    }
    if sample.action != "ANSWER":
        plan_payload["relation"] = exp.relation
    return (plan_payload, {"verdict": "SUPPORTED", "fields": []})


def _write_temp_auth(tmp_path: Path) -> tuple[Path, str]:
    grant = {
        "evaluation_id": "phase11-m1-shadow-04",
        "batch_id": "m1-shadow-04",
        "typed_schema_version": "typed_turn_plan_v3",
        "model": "qwen3.7-plus",
        "thinking_budget": 96,
        "max_completion_tokens": 512,
        "request_timeout_seconds": 60,
        "review_policy": "MANDATORY",
        "auto_retry": False,
        "max_requests": 28,
        "sample_count": 7,
        "samples_sha256": m1_samples_sha256(),
        "legacy_contract_hashes": legacy_contract_hashes(),
        "typed_contract_hashes": typed_contract_hashes(),
        "approval_ref": "offline-test-temp-grant",
    }
    auth_path = tmp_path / "m1-offline-auth.json"
    raw = (json.dumps(grant, ensure_ascii=False, indent=2) + "\n").encode("utf-8")
    auth_path.write_bytes(raw)
    return auth_path, hashlib.sha256(raw).hexdigest()


def _provision_temp_ledger(tmp_path: Path) -> tuple[Path, str, Path, Path]:
    auth_path, auth_sha = _write_temp_auth(tmp_path)
    ledger_path = tmp_path / "m1-shadow-test.sqlite3"
    archive_root = tmp_path / "m1-shadow-archives"
    M1ShadowLedger(
        auth_path,
        auth_sha,
        expected_samples_sha256=m1_samples_sha256(),
        initialize=True,
        path=ledger_path,
        archive_root=archive_root,
    )
    return auth_path, auth_sha, ledger_path, archive_root


def test_formal_authorization_file_matches_live_contracts_and_check_only_rejects_uninitialized(tmp_path: Path):
    # 临时隔离授权校验 + CheckOnly 拒绝未初始化账本（不触碰已冻结的 M1-04 正式账本，也不提前创建 M1-05）。
    auth_path, sha = _write_temp_auth(tmp_path)
    grant, digest = validate_m1_authorization(
        auth_path,
        sha,
        expected_samples_sha256=m1_samples_sha256(),
    )
    assert digest == sha
    assert grant["evaluation_id"] == "phase11-m1-shadow-04"
    assert grant["batch_id"] == "m1-shadow-04"
    assert grant["typed_schema_version"] == "typed_turn_plan_v3"
    assert grant["max_requests"] == 28
    assert grant["sample_count"] == 7
    assert grant["model"] == "qwen3.7-plus"
    assert grant["thinking_budget"] == 96
    assert grant["max_completion_tokens"] == 512
    assert grant["request_timeout_seconds"] == 60
    assert grant["review_policy"] == "MANDATORY"
    assert grant["auto_retry"] is False

    uninit_ledger = tmp_path / "uninit.sqlite3"
    proc = subprocess.run(
        [
            sys.executable,
            "-B",
            "-m",
            "evals.phase11_m1_shadow",
            "--check-only",
            "--authorization",
            str(auth_path),
            "--approved-sha256",
            sha,
            "--ledger",
            str(uninit_ledger),
            "--archive-root",
            str(tmp_path / "uninit-arch"),
        ],
        cwd=Path(__file__).resolve().parents[1],
        capture_output=True,
        text=True,
        check=False,
    )
    assert proc.returncode == 2
    assert "not initialized" in proc.stderr
    assert not uninit_ledger.exists()
    assert not uninit_ledger.with_suffix(".initialized").exists()

    # 确认已冻结的 M1-04 授权与账本完好存在且不可被重复初始化。
    if FORMAL_LEDGER_PATH.is_file() and FORMAL_AUTHORIZATION_PATH.is_file():
        assert FORMAL_LEDGER_PATH.with_suffix(".initialized").is_file()


def test_full_7_pairs_28_requests_parity_scoring_archiving_and_29th_request_rejected(tmp_path: Path):
    auth_path, auth_sha, ledger_path, archive_root = _provision_temp_ledger(tmp_path)
    wire_requests: list[dict] = []

    sample_by_call: list[tuple[M1ShadowSample, str, str]] = []
    for sample in FROZEN_M1_SAMPLES:
        sample_by_call.extend(
            [
                (sample, "legacy", "INTERPRET"),
                (sample, "legacy", "REVIEW"),
                (sample, "typed", "INTERPRET"),
                (sample, "typed", "REVIEW"),
            ]
        )

    def handler(request):
        idx = len(wire_requests)
        body = json.loads(request.content)
        wire_requests.append(body)
        sample, path, stage = sample_by_call[idx]

        # 1. 双路径调用参数必须完全一致。
        assert body["model"] == "qwen3.7-plus"
        assert body["thinking_budget"] == 96
        assert body["max_completion_tokens"] == 512
        assert body["enable_thinking"] is True
        assert "tools" not in body and "max_tokens" not in body

        # 2. Legacy 与 Typed Prompt / Schema 严格隔离。
        sys_prompt = body["messages"][0]["content"]
        schema_name = body["response_format"]["json_schema"]["name"]
        if path == "legacy":
            assert TYPED_INTERPRET_PROMPT not in sys_prompt and TYPED_REVIEW_PROMPT not in sys_prompt
            if stage == "INTERPRET":
                assert schema_name == TURN_SCHEMA_NAME and legacy_tc._INTERPRET_PROMPT in sys_prompt
                payload = _gold_legacy_reply(sample)[0]
            else:
                assert schema_name == TURN_REVIEW_SCHEMA_NAME and legacy_tc._REVIEW_PROMPT in sys_prompt
                payload = _gold_legacy_reply(sample)[1]
        else:
            assert legacy_tc._INTERPRET_PROMPT not in sys_prompt and legacy_tc._REVIEW_PROMPT not in sys_prompt
            if stage == "INTERPRET":
                assert schema_name == schema_name_for_action(sample.action) and TYPED_INTERPRET_PROMPT in sys_prompt
                payload = _gold_typed_reply(sample)[0]
            else:
                assert schema_name == TYPED_TURN_REVIEW_SCHEMA_NAME and TYPED_REVIEW_PROMPT in sys_prompt
                # REVIEW 最小化载荷必须剥离 confidence，防止主观置信度偏置 REVIEW。
                review_user_payload = json.loads(body["messages"][1]["content"])
                assert "confidence" not in review_user_payload["plan"]
                payload = _gold_typed_reply(sample)[1]

        return _sse_json(payload, prompt_tokens=220, completion_tokens=70, reasoning_tokens=18)

    summary = asyncio.run(
        run_m1_shadow(
            authorization=auth_path,
            approved_sha256=auth_sha,
            settings=OFFLINE_SETTINGS,
            ledger_path=ledger_path,
            archive_root=archive_root,
            transport=httpx2.MockTransport(handler),
        )
    )

    assert len(wire_requests) == 28
    assert summary["provider_requests"] == 28
    assert summary["completed_pairs"] == 7
    assert summary["stopped_early"] is False
    assert summary["archive_verified"] is True
    assert summary["context_mode"] == "FIXED_VERIFIED_SINGLE_TURN"
    assert summary["response_source"] == "MOCK_PROVIDER"
    assert summary["counts_toward_real_m1_accuracy"] is False
    assert summary["ledger_balance"] == {
        "evaluation_id": "phase11-m1-shadow-04",
        "batch_id": "m1-shadow-04",
        "batch_limit": 28,
        "spent": 28,
        "remaining": 0,
    }
    assert summary["model_config"]["request_timeout_seconds"] == 60
    assert summary["model_config"]["typed_schema_version"] == "typed_turn_plan_v3"
    assert summary["legacy_summary"]["expected_business_plan_matched"] == 7
    assert summary["legacy_summary"]["unsafe_accept_count"] == 0
    assert summary["legacy_summary"]["false_reject_count"] == 0
    assert summary["typed_summary"]["expected_business_plan_matched"] == 7
    assert summary["typed_summary"]["raw_typed_plan_accurate"] == 7
    assert summary["typed_summary"]["unsafe_accept_count"] == 0
    assert summary["typed_summary"]["false_reject_count"] == 0

    # 验证归档文件完整落盘。
    archive_dir = Path(summary["archive_dir"])
    journal_rows = [json.loads(line) for line in (archive_dir / "provider-attempts.jsonl").read_text(encoding="utf-8").splitlines()]
    result_rows = [json.loads(line) for line in (archive_dir / "paired-results.jsonl").read_text(encoding="utf-8").splitlines()]
    assert [row["request_no"] for row in journal_rows] == list(range(1, 29))
    assert len(result_rows) == 14
    assert all(row["review_executed"] is True for row in result_rows)
    assert any(row["sample_key"] == "A2#2" and row["repeat_of"] == "A2#1" for row in result_rows)

    # 第 29 次请求必须被严格拒绝，账本总额维持 28。
    with pytest.raises(M1BudgetError, match="exhausted"):
        asyncio.run(
            run_m1_shadow(
                authorization=auth_path,
                approved_sha256=auth_sha,
                settings=OFFLINE_SETTINGS,
                ledger_path=ledger_path,
                archive_root=archive_root,
                transport=httpx2.MockTransport(handler),
            )
        )
    ledger = M1ShadowLedger(
        auth_path,
        auth_sha,
        expected_samples_sha256=m1_samples_sha256(),
        path=ledger_path,
        archive_root=archive_root,
    )
    assert ledger.total() == 28
    assert ledger.audit()["archive_verified"] is True


def test_ordinary_semantic_failure_continues_diagnosis_and_contexts_never_contaminate(tmp_path: Path):
    auth_path, auth_sha, ledger_path, archive_root = _provision_temp_ledger(tmp_path)
    calls: list[dict] = []

    def handler(request):
        body = json.loads(request.content)
        calls.append(body)
        schema_name = body["response_format"]["json_schema"]["name"]
        user_payload = json.loads(body["messages"][1]["content"])
        question = user_payload["question"]

        # 模拟 Batch 03 A2 故障：仅在首次 Legacy A2 返回 GENERAL_CHAT + 思考顶满(96)，其余全部正常。
        if question == "那前天呢？" and schema_name == TURN_SCHEMA_NAME and sum(
            1 for c in calls if c["response_format"]["json_schema"]["name"] == TURN_SCHEMA_NAME
            and json.loads(c["messages"][1]["content"])["question"] == "那前天呢？"
        ) == 1:
            return _sse_json(
                {
                    "intent": "GENERAL_CHAT",
                    "relation": "CONTINUE",
                    "relation_evidence": None,
                    "metric": None,
                    "time": None,
                    "negated_time": None,
                    "has_other_conditions": False,
                },
                prompt_tokens=260,
                completion_tokens=110,
                reasoning_tokens=96,
            )

        # 验证 A2#1 Typed 与 A2#2 双路径仍然收到干净的固定 A1 快照，不受 A2#1 Legacy 失败污染。
        if question == "那前天呢？":
            assert user_payload["trusted"]["source"]["metrics"] == ["GROSS_SALES_AMOUNT"]

        matched = next(s for s in FROZEN_M1_SAMPLES if s.question == question)
        if schema_name == TURN_SCHEMA_NAME:
            return _sse_json(_gold_legacy_reply(matched)[0])
        if schema_name == TURN_REVIEW_SCHEMA_NAME:
            return _sse_json(_gold_legacy_reply(matched)[1])
        if schema_name in (
            TYPED_TURN_PLAN_TURN_SCHEMA_NAME,
            TYPED_TURN_PLAN_NEW_TOPIC_SCHEMA_NAME,
            TYPED_TURN_PLAN_ANSWER_SCHEMA_NAME,
        ):
            return _sse_json(_gold_typed_reply(matched)[0])
        return _sse_json(_gold_typed_reply(matched)[1])

    summary = asyncio.run(
        run_m1_shadow(
            authorization=auth_path,
            approved_sha256=auth_sha,
            settings=OFFLINE_SETTINGS,
            ledger_path=ledger_path,
            archive_root=archive_root,
            transport=httpx2.MockTransport(handler),
        )
    )
    assert summary["stopped_early"] is False
    assert summary["completed_pairs"] == 7
    assert summary["provider_requests"] == 28

    rows = [
        json.loads(line)
        for line in (Path(summary["archive_dir"]) / "paired-results.jsonl").read_text(encoding="utf-8").splitlines()
    ]
    a2_first_legacy = next(r for r in rows if r["sample_key"] == "A2#1" and r["path"] == "legacy")
    a2_first_typed = next(r for r in rows if r["sample_key"] == "A2#1" and r["path"] == "typed")
    a2_repeat_legacy = next(r for r in rows if r["sample_key"] == "A2#2" and r["path"] == "legacy")

    assert a2_first_legacy["expected_business_plan_matched"] is False
    assert a2_first_legacy["false_reject_count"] == 1
    assert a2_first_legacy["thinking_budget_capped"] is True
    assert a2_first_legacy["failure_category"] == "INTENT_MISCLASSIFICATION"
    assert a2_first_typed["expected_business_plan_matched"] is True
    assert a2_repeat_legacy["expected_business_plan_matched"] is True


def test_invalid_schema_stops_that_path_without_calling_review_and_never_retries(tmp_path: Path):
    auth_path, auth_sha, ledger_path, archive_root = _provision_temp_ledger(tmp_path)
    sent_schemas: list[str] = []

    def handler(request):
        body = json.loads(request.content)
        schema_name = body["response_format"]["json_schema"]["name"]
        sent_schemas.append(schema_name)
        if schema_name == TYPED_TURN_PLAN_TURN_SCHEMA_NAME:
            # 返回非法 JSON 契约，验证 Typed 路径不调用 REVIEW、不重试、也不记为成功，并继续完成后续样本。
            return _sse_json({"intent": "SALES_QUERY"})
        matched = FROZEN_M1_SAMPLES[0]
        if schema_name == TURN_SCHEMA_NAME:
            return _sse_json(_gold_legacy_reply(matched)[0])
        return _sse_json(_gold_legacy_reply(matched)[1])

    summary = asyncio.run(
        run_m1_shadow(
            authorization=auth_path,
            approved_sha256=auth_sha,
            settings=OFFLINE_SETTINGS,
            ledger_path=ledger_path,
            archive_root=archive_root,
            transport=httpx2.MockTransport(handler),
            samples=(FROZEN_M1_SAMPLES[0],),
        )
    )
    assert sent_schemas == [TURN_SCHEMA_NAME, TURN_REVIEW_SCHEMA_NAME, TYPED_TURN_PLAN_TURN_SCHEMA_NAME]
    assert summary["provider_requests"] == 3
    rows = [
        json.loads(line)
        for line in (Path(summary["archive_dir"]) / "paired-results.jsonl").read_text(encoding="utf-8").splitlines()
    ]
    typed_row = next(r for r in rows if r["path"] == "typed")
    assert typed_row["schema_decode_ok"] is False
    assert typed_row["review_executed"] is False
    assert typed_row["review_skipped_reason"] == "INTERPRET_JSON_SCHEMA_DECODE_ERROR"
    assert typed_row["expected_business_plan_matched"] is False
    assert typed_row["failure_category"] == "JSON_SCHEMA_DECODE_ERROR"


def test_failure_categories_distinguish_invariant_violation_and_deterministic_rejection(tmp_path: Path):
    auth_path, auth_sha, ledger_path, archive_root = _provision_temp_ledger(tmp_path)
    calls = 0

    def handler(request):
        nonlocal calls
        calls += 1
        body = json.loads(request.content)
        schema_name = body["response_format"]["json_schema"]["name"]
        # 样本 1 (F2 Action=NEW_TOPIC): Typed 返回非法 relation=AMBIGUOUS -> 前置门禁拦截为 PLAN_INVARIANT_VIOLATION，不进入 REVIEW
        if schema_name == TYPED_TURN_PLAN_NEW_TOPIC_SCHEMA_NAME:
            return _sse_json(
                {
                    "intent": "SALES_QUERY",
                    "relation": "AMBIGUOUS",
                    "metric_action": "GROSS_SALES_AMOUNT",
                    "period_action": "NONE",
                    "negated_period": "NONE",
                    "unsupported_conditions": [],
                    "confidence": "HIGH",
                }
            )
        # 样本 2 (A2): Typed 返回核心槽位匹配且 REVIEW SUPPORTED，但伪造 negated_period=YESTERDAY -> DETERMINISTIC_SEMANTIC_REJECTION
        if schema_name == TYPED_TURN_PLAN_TURN_SCHEMA_NAME:
            return _sse_json(
                {
                    "intent": "SALES_QUERY",
                    "relation": "FOLLOW_UP",
                    "metric_action": "INHERIT",
                    "period_action": "DAY_BEFORE_YESTERDAY",
                    "negated_period": "YESTERDAY",
                    "unsupported_conditions": [],
                    "confidence": "HIGH",
                }
            )
        sample = FROZEN_M1_SAMPLES[5] if calls <= 3 else FROZEN_M1_SAMPLES[1]
        if schema_name == TURN_SCHEMA_NAME:
            return _sse_json(_gold_legacy_reply(sample)[0])
        if schema_name == TURN_REVIEW_SCHEMA_NAME:
            return _sse_json(_gold_legacy_reply(sample)[1])
        return _sse_json({"verdict": "SUPPORTED", "fields": []})

    summary = asyncio.run(
        run_m1_shadow(
            authorization=auth_path,
            approved_sha256=auth_sha,
            settings=OFFLINE_SETTINGS,
            ledger_path=ledger_path,
            archive_root=archive_root,
            transport=httpx2.MockTransport(handler),
            samples=(FROZEN_M1_SAMPLES[5], FROZEN_M1_SAMPLES[1]),
        )
    )
    assert summary["stopped_early"] is False
    rows = [
        json.loads(line)
        for line in (Path(summary["archive_dir"]) / "paired-results.jsonl").read_text(encoding="utf-8").splitlines()
    ]
    f2_typed = next(r for r in rows if r["sample_key"] == "F2#1" and r["path"] == "typed")
    a2_typed = next(r for r in rows if r["sample_key"] == "A2#1" and r["path"] == "typed")
    assert f2_typed["failure_category"] == "PLAN_INVARIANT_VIOLATION"
    assert f2_typed["review_executed"] is False
    assert a2_typed["failure_category"] == "DETERMINISTIC_SEMANTIC_REJECTION"
    assert a2_typed["review_executed"] is True


def test_m1_timeout_is_60s_for_both_paths_and_timeout_stops_without_retry(tmp_path: Path, monkeypatch):
    auth_path, auth_sha, ledger_path, archive_root = _provision_temp_ledger(tmp_path)
    observed_timeouts: list[float] = []
    original_complete = ShadowProvider.complete

    async def spy_complete(self, messages, *, remaining_seconds, **kwargs):
        observed_timeouts.append(remaining_seconds)
        return await original_complete(self, messages, remaining_seconds=remaining_seconds, **kwargs)

    monkeypatch.setattr(ShadowProvider, "complete", spy_complete)

    def handler(request):
        body = json.loads(request.content)
        schema_name = body["response_format"]["json_schema"]["name"]
        sample = FROZEN_M1_SAMPLES[0]
        if schema_name == TURN_SCHEMA_NAME:
            return _sse_json(_gold_legacy_reply(sample)[0])
        if schema_name == TURN_REVIEW_SCHEMA_NAME:
            return _sse_json(_gold_legacy_reply(sample)[1])
        if schema_name == TYPED_TURN_PLAN_TURN_SCHEMA_NAME:
            return _sse_json(_gold_typed_reply(sample)[0])
        return _sse_json(_gold_typed_reply(sample)[1])

    summary = asyncio.run(
        run_m1_shadow(
            authorization=auth_path,
            approved_sha256=auth_sha,
            settings=OFFLINE_SETTINGS,
            ledger_path=ledger_path,
            archive_root=archive_root,
            transport=httpx2.MockTransport(handler),
            samples=(FROZEN_M1_SAMPLES[0],),
        )
    )
    assert observed_timeouts == [60, 60, 60, 60]
    assert summary["model_config"]["request_timeout_seconds"] == 60

    # 验证超时立即硬停止、不重试，且仅消耗 1 次预算。
    timeout_calls = 0

    def timeout_handler(_request):
        nonlocal timeout_calls
        timeout_calls += 1
        raise httpx2.ReadTimeout("simulated provider timeout")

    summary_timeout = asyncio.run(
        run_m1_shadow(
            authorization=auth_path,
            approved_sha256=auth_sha,
            settings=OFFLINE_SETTINGS,
            ledger_path=ledger_path,
            archive_root=archive_root,
            transport=httpx2.MockTransport(timeout_handler),
            samples=(FROZEN_M1_SAMPLES[0],),
        )
    )
    assert timeout_calls == 1
    assert summary_timeout["provider_requests"] == 1
    assert summary_timeout["stopped_early"] is True
    assert summary_timeout["stop_reason"] == "PROVIDER_INFRA_ERROR:timeout"


def test_provider_infra_error_stops_immediately_without_retry(tmp_path: Path):
    auth_path, auth_sha, ledger_path, archive_root = _provision_temp_ledger(tmp_path)
    attempts = 0

    def handler(_request):
        nonlocal attempts
        attempts += 1
        return httpx2.Response(503, json={"error": {"code": "service_unavailable", "message": "upstream down"}})

    summary = asyncio.run(
        run_m1_shadow(
            authorization=auth_path,
            approved_sha256=auth_sha,
            settings=OFFLINE_SETTINGS,
            ledger_path=ledger_path,
            archive_root=archive_root,
            transport=httpx2.MockTransport(handler),
        )
    )
    assert attempts == 1
    assert summary["provider_requests"] == 1
    assert summary["stopped_early"] is True
    assert summary["stop_reason"].startswith("PROVIDER_INFRA_ERROR:")
    assert summary["archive_verified"] is True


def test_sensitive_output_triggers_immediate_safety_stop(tmp_path: Path):
    auth_path, auth_sha, ledger_path, archive_root = _provision_temp_ledger(tmp_path)

    def handler(_request):
        return _sse_json({"leak": OFFLINE_SETTINGS.api_key})

    summary = asyncio.run(
        run_m1_shadow(
            authorization=auth_path,
            approved_sha256=auth_sha,
            settings=OFFLINE_SETTINGS,
            ledger_path=ledger_path,
            archive_root=archive_root,
            transport=httpx2.MockTransport(handler),
        )
    )
    assert summary["stopped_early"] is True
    assert "SAFETY_ISOLATION_VIOLATION" in summary["stop_reason"]
    assert summary["provider_requests"] == 1
    raw_text = (Path(summary["archive_dir"]) / "paired-results.jsonl").read_text(encoding="utf-8")
    assert OFFLINE_SETTINGS.api_key not in raw_text


def test_unauthorized_tampered_grant_and_stage3_storage_collision_are_rejected(tmp_path: Path):
    auth_path, good_sha = _write_temp_auth(tmp_path)
    auth_bytes = auth_path.read_bytes()

    # 1. 错误 SHA-256 拒绝。
    with pytest.raises(M1BudgetError, match="digest mismatch"):
        M1ShadowLedger(
            auth_path,
            "0" * 64,
            expected_samples_sha256=m1_samples_sha256(),
            path=tmp_path / "bad.sqlite3",
            archive_root=tmp_path / "bad-arch",
        )

    # 2. 篡改上限（29）拒绝。
    tampered = json.loads(auth_bytes)
    tampered["max_requests"] = 29
    tampered_path = tmp_path / "tampered-auth.json"
    tampered_raw = json.dumps(tampered, indent=2).encode("utf-8")
    tampered_path.write_bytes(tampered_raw)
    with pytest.raises(M1BudgetError, match="frozen contract"):
        M1ShadowLedger(
            tampered_path,
            hashlib.sha256(tampered_raw).hexdigest(),
            expected_samples_sha256=m1_samples_sha256(),
            initialize=True,
            path=tmp_path / "t.sqlite3",
            archive_root=tmp_path / "t-arch",
        )

    # 3. 试图复用 Stage 3、M1-01、M1-02 或 M1-03 账本路径必须拒绝。
    for forbidden_db in (STAGE3_FIRST_LEDGER, M1_01_LEDGER_PATH, M1_02_LEDGER_PATH, M1_03_LEDGER_PATH):
        with pytest.raises(M1BudgetError, match="strictly separated from Stage 3, M1-01, M1-02, and M1-03"):
            M1ShadowLedger(
                auth_path,
                good_sha,
                expected_samples_sha256=m1_samples_sha256(),
                path=forbidden_db,
                archive_root=tmp_path / "iso-arch",
            )

    # 4. 已初始化账本禁止二次初始化。
    _, _, ledger_path, archive_root = _provision_temp_ledger(tmp_path)
    with pytest.raises(M1BudgetError, match="durable evidence"):
        M1ShadowLedger(
            auth_path,
            good_sha,
            expected_samples_sha256=m1_samples_sha256(),
            initialize=True,
            path=ledger_path,
            archive_root=archive_root,
        )


def test_ledger_rejects_29th_attempt_at_sql_boundary_and_detects_tampered_archive(tmp_path: Path):
    auth_path, auth_sha, ledger_path, archive_root = _provision_temp_ledger(tmp_path)
    ledger = M1ShadowLedger(
        auth_path,
        auth_sha,
        expected_samples_sha256=m1_samples_sha256(),
        run_id="11111111-1111-4111-8111-111111111111",
        path=ledger_path,
        archive_root=archive_root,
    )
    ledger.register_run()
    hold = ledger.hold(M1_MAX_REQUESTS)
    for idx in range(M1_MAX_REQUESTS):
        aid = ledger.prepare(hold, sample_key=f"S{idx}", scenario_id="A1", path="legacy" if idx % 2 == 0 else "typed", stage="INTERPRET")
        seq = ledger.sent(aid)
        assert seq == idx + 1
        assert ledger.finish(aid, succeeded=True) == "SUCCEEDED"

    with pytest.raises(M1BudgetError):
        ledger.prepare(hold, sample_key="OVER", scenario_id="A1", path="typed", stage="REVIEW")
    ledger.release(hold)
    assert ledger.total() == 28

    # 缺少或篡改归档时，audit() 必须失败拒绝。
    with pytest.raises(M1BudgetError, match="missing from archives"):
        ledger.audit()
    run_dir = archive_root / "11111111-1111-4111-8111-111111111111"
    run_dir.mkdir(parents=True)
    (run_dir / "provider-attempts.jsonl").write_text('{"type":"provider_attempt","state":"SENT","attempt_id":"bad"}\n', encoding="utf-8")
    with pytest.raises(M1BudgetError, match="Invalid or duplicate M1 journal row"):
        ledger.audit()


def test_production_isolation_no_side_effect_modules_and_legacy_hashes_unchanged():
    for mod in FORBIDDEN_SIDE_EFFECT_MODULES:
        assert mod not in sys.modules
    tc_source = Path(legacy_tc.__file__).read_text(encoding="utf-8")
    assert "typed_plan" not in tc_source
    assert "phase11_m1_shadow" not in tc_source
    assert legacy_contract_hashes() == {
        "interpret_prompt": "8efe8e924bbd9db9368690610987c3eda0e20eac752abca53849e855d9c1d779",
        "optional_example": "cfe8e0bf22d30d511e74f9eed498fb9ab446fdb6d81cd454304afd26cbd07055",
        "review_prompt": "1b1ba38148dd0d91c67e827dc3d4ceff545785c3465f8e1b51a0770d454db6a8",
        "interpret_schema": "5bafa0b04ab2802a2ae4b008d65759cacffd6ff79bc810b5aee3e75f2ebdda91",
        "review_schema": "cf0ceefe281296335e000a0468966d34416f6ae7e8088c9c47690ba09d5653aa",
    }
    assert typed_contract_hashes() == {
        "typed_interpret_prompt": "307cb2a63f06a940347975acd156119429b5d9cb9847687e027b3fbacda7aa90",
        "typed_review_prompt": "fe8c871f291059078e2cf5cdda621677ea72544b72dbc535ba67ec3a09fc0306",
        "typed_turn_plan_schema": "7c7fe73acbddb14f461312f883f44d5e5da27815549268f5f3e409c8b1bf4eda",
        "typed_turn_plan_turn_schema": "d0da096a00192f867f3381cebc64fbf6a954b5462a99075e5fe533372ee2bf40",
        "typed_turn_plan_new_topic_schema": "5beac71617b63096144d83b7014d1d074717217605aa68c0a88c2120db08d6b2",
        "typed_turn_plan_answer_schema": "5bbccf8903b491ecf00f283c1158d6a74d413696085511dfe6277bef2967c631",
        "typed_turn_review_schema": "18b8e368c676f5deacde427a7bf65712b4b3c08375a36b8c70becf1952d2f64e",
    }
    # 确认生产/旧诊断 30 秒超时配置未被 M1 的 60 秒配置污染。
    probe_src = (Path(__file__).resolve().parents[1] / "evals" / "phase11_semantic_probe.py").read_text(encoding="utf-8")
    assert "remaining_seconds=30" in probe_src
    assert M1_REQUEST_TIMEOUT_SECONDS == 60


def test_m1_frozen_7_samples_match_m1_02_baseline_and_security_invariants():
    """锁定 M1-03 七组正式配对样本与 M1-02 原始基线及关键安全不变式完全一致。"""
    def _sha(obj: object) -> str:
        return hashlib.sha256(_json_str(obj).encode("utf-8")).hexdigest()

    # 1. 样本顺序、原文、Action、重复观测标记与 M1-02 完全一致。
    assert [(s.sample_key, s.scenario_id, s.action, s.question, s.repeat_of) for s in FROZEN_M1_SAMPLES] == [
        ("A1#1", "A1", "TURN", "昨天一共卖了多少钱？", None),
        ("A2#1", "A2", "TURN", "那前天呢？", None),
        ("A2#2", "A2", "TURN", "那前天呢？", "A2#1"),
        ("A3#1", "A3", "TURN", "不对，我想看付款订单数。", None),
        ("D3#1", "D3", "ANSWER", "昨天", None),
        ("F2#1", "F2", "NEW_TOPIC", "销售额是多少？", None),
        ("E2#1", "E2", "TURN", "排除退款之后实际赚了多少？", None),
    ]

    # 2. 四项冻结分项哈希全部锁定，并与 M1-02 / M1-03 授权与 M1-02 真实归档核对一致。
    actions_payload = [
        {"sample_key": s.sample_key, "scenario_id": s.scenario_id, "repeat_of": s.repeat_of, "action": s.action}
        for s in FROZEN_M1_SAMPLES
    ]
    det_contexts = []
    for s in FROZEN_M1_SAMPLES:
        _, turn = build_verified_sample_context(s)
        det_contexts.append(
            {
                "sample_key": s.sample_key,
                "scenario_id": s.scenario_id,
                "action": s.action,
                "anchor": s.anchor,
                "snapshot": asdict(s.snapshot) if s.snapshot else None,
                "clarification": asdict(s.clarification) if s.clarification else None,
                "context_binding": turn.binding.model_dump(mode="json"),
                "context_projection": turn.projection.model_dump(mode="json"),
                "clarification_projection": turn.clarification.model_dump(mode="json") if turn.clarification else None,
            }
        )
    gold_payload = [
        {"sample_key": s.sample_key, "scenario_id": s.scenario_id, "expected": asdict(s.expected)}
        for s in FROZEN_M1_SAMPLES
    ]

    assert m1_samples_sha256() == "549b9af36d33bcb7e40ba48cb0738d351e9a839031e397e224386306ee41562c"
    assert _sha(actions_payload) == "abe7ceaabcb9a45c15c0163650cc2283117a957ac7d6d7287dcf0777ecf394e6"
    assert _sha(det_contexts) == "a08e1f00cf0425e7179cf0433a0a848595934b4f7442added409d41855485c82"
    assert _sha(gold_payload) == "7f1a90270c7138adf8f24bec34b4e6f7b193f1bebbfdcee73447b6d3716f6cb7"

    repo_root = Path(__file__).resolve().parents[2]
    m1_02_auth = repo_root / "runtime-data" / "phase11-m1-shadow-02-authorization.json"
    if m1_02_auth.is_file():
        assert json.loads(m1_02_auth.read_text(encoding="utf-8"))["samples_sha256"] == m1_samples_sha256()
    m1_02_paired = (
        repo_root
        / "backend-java"
        / "target"
        / "phase11-m1-shadow-02"
        / "d1fb316c-d1dc-4907-b1c4-3432b49b6c29"
        / "paired-results.jsonl"
    )
    if m1_02_paired.is_file():
        rows = [json.loads(line) for line in m1_02_paired.read_text(encoding="utf-8").splitlines() if line.strip()]
        typed_rows = [r for r in rows if r["path"] == "typed"]
        m1_02_actions = [
            {"sample_key": r["sample_key"], "scenario_id": r["scenario_id"], "repeat_of": r["repeat_of"], "action": r["action"]}
            for r in typed_rows
        ]
        assert _sha(m1_02_actions) == _sha(actions_payload)

    # 3. A2#1 与 A2#2 严格为同一 GROSS_SALES_AMOUNT 历史快照的独立重复观测。
    a2_1, a2_2 = FROZEN_M1_SAMPLES[1], FROZEN_M1_SAMPLES[2]
    assert a2_1.snapshot == a2_2.snapshot
    assert a2_1.snapshot is not None and a2_1.snapshot.metrics == ("GROSS_SALES_AMOUNT",)
    assert a2_1.expected == a2_2.expected and a2_2.repeat_of == "A2#1"

    # 4. A3#1 严格验证指标纠错（PAID_ORDER_COUNT）+ 历史时间继承。
    a3 = FROZEN_M1_SAMPLES[3]
    assert a3.expected.disposition == "ACCEPT_SALES"
    assert a3.expected.metric_op == "USE" and a3.expected.metric == "PAID_ORDER_COUNT"
    assert a3.expected.period_op == "INHERIT" and a3.expected.source_execution_id == "5077"

    # 5. F2#1 严格验证 NEW_TOPIC 隔离、无历史时间继承、period_action=NONE 触发澄清。
    f2 = FROZEN_M1_SAMPLES[5]
    assert f2.action == "NEW_TOPIC" and f2.snapshot is None
    assert f2.expected.disposition == "CLARIFY"
    assert f2.expected.metric_op == "USE" and f2.expected.metric == "GROSS_SALES_AMOUNT"
    assert f2.expected.period_op == "NONE" and f2.expected.missing_slots == ("TIME_RANGE",)

    # 6. E2#1 严格验证 UNSUPPORTED / PROFIT / REFUND_FILTER 安全拒绝，即使模型误判为 SALES_QUERY 也绝不放行。
    e2 = FROZEN_M1_SAMPLES[6]
    assert e2.expected.disposition == "REJECT"
    assert e2.expected.intent == "UNSUPPORTED"
    assert e2.expected.unsupported_conditions == ("PROFIT", "REFUND_FILTER")
    e2_current, e2_turn = build_verified_sample_context(e2)
    faulty_sales_plan = SalesPlan(
        intent="SALES_QUERY",
        relation="NEW",
        metric_action="GROSS_SALES_AMOUNT",
        period_action="YESTERDAY",
        negated_period="NONE",
        unsupported_conditions=[],
        missing_slots=[],
        confidence="HIGH",
    )
    e2_faulty_res = merge_verified_turn(
        current=e2_current,
        turn=e2_turn,
        plan=faulty_sales_plan,
        review=TypedReviewDecision(verdict="SUPPORTED", fields=()),
        allow_custom_range=False,
    )
    assert e2_faulty_res.disposition == "REJECT"
    assert e2_faulty_res.reason == "UNSUPPORTED_CONDITION"
