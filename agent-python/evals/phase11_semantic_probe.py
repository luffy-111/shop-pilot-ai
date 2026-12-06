"""独立的千问语义诊断。只处理固定合成样本，默认仅展示请求。"""

import argparse
import asyncio
import hashlib
import json
import os
import sqlite3
import sys
from contextlib import nullcontext
from dataclasses import dataclass, replace
from pathlib import Path

from pydantic import ValidationError

from app.clients.qwen_provider import ProviderError, ProviderErrorCode, QwenProvider
from app.core.llm_settings import LLMSettings
from app.core.settings import ConfigurationError
from app.semantics.evidence import locate_evidence
from app.semantics.intent_json import IntentDecodeError, _decode_object
from app.semantics.model_session import SemanticStage
from app.semantics.output_format import TURN_REVIEW_SCHEMA_NAME, TURN_SCHEMA_NAME, SchemaVersion, StructuredOutputMode, structured_response_format
from app.semantics.trusted_context import ContextP01Context, _input_upper_bound, _turn_messages, evaluate_turn, projection_fingerprint
from app.semantics.turn_candidate import Candidate, ReviewDecision
from evals.diagnostics import contains_sensitive_candidate
from evals.phase11_stage3_budget import ARCHIVE_ROOT, MAX_REQUESTS, BudgetError, Stage3Ledger


QUESTION = "昨天一共卖了多少钱？"
ANCHOR = "2026-11-04T08:15:20.123Z"
LABELS = frozenset({"SALES_AMOUNT", "PAID_ORDER_COUNT", "OTHER"})
AMOUNT_QUOTES = frozenset({"一共卖了多少钱", "卖了多少钱", "多少钱"})
CLASSIFY = (
    "识别店铺经营问句的指标。SALES_AMOUNT 表示卖了多少钱、销售总金额（已付款订单成交金额），"
    "PAID_ORDER_COUNT 表示有多少笔已付款订单，OTHER 表示其余问题。只判断指标，不查询数据或计算金额。"
)
SALES_CANDIDATE = {
    "intent": "BUSINESS_ANALYTICS", "relation": "INDEPENDENT", "relation_evidence": None,
    "metric": {"quote": "卖了多少钱", "occurrence": None},
    "time": {"quote": "昨天", "occurrence": None}, "negated_time": None, "has_other_conditions": False,
}
CHAT_CANDIDATE = {
    **SALES_CANDIDATE, "intent": "GENERAL_CHAT", "metric": None, "time": None,
}
_FIELDS = set(Candidate.model_fields) | set(ReviewDecision.model_fields) | {"quote", "occurrence"}


def _json(value):
    return json.dumps(value, ensure_ascii=False, separators=(",", ":"), sort_keys=True)


def production_messages(stage: SemanticStage, candidate: dict | None = None) -> list[dict[str, str]]:
    """复原固定 A1 合成样本当前的生产语义请求，不启动应用。"""
    inputs = {"question": QUESTION, "trusted": {"anchor": ANCHOR, "source": None}}
    if candidate is not None:
        inputs["candidate"] = candidate
    return _turn_messages(stage, "TURN", inputs)


def production_probe_context() -> ContextP01Context:
    cursor = {"user_seq": "1", "previous_execution_id": None, "eligible_source": None}
    binding = {"version": "p11-context-v1", "action": "TURN", "user_message_id": "1", "user_seq": "1",
               "turn_time_anchor": ANCHOR, "history_cursor": cursor, "clarification_ref": None}
    projection = {"version": "p11-context-v1", "history_cursor": cursor, "eligible_source": None, "snapshots": []}
    current = ContextP01Context.model_validate({
        "purpose": "CHAT", "execution_id": "1", "merchant_id": "1", "user_id": "1", "conversation_id": "1",
        "requestId": "2a608bb5-53df-4f34-b06a-507095045030", "question": QUESTION,
        "server_time": ANCHOR, "deadline_at": "2026-11-04T08:18:20.123Z", "grant_expires_at": "2026-11-04T08:18:50.123Z",
        "allowed_actions": ["context.read", "sales.read"], "time_policy": None, "statistics_policy": None,
        "context_binding": binding, "context_projection": projection, "clarification_projection": None,
        "projection_digest": "0" * 64,
    })
    return current.model_copy(update={"projection_digest": projection_fingerprint(
        current, current.context_binding, current.context_projection, None,
    )})


@dataclass(frozen=True)
class Probe:
    number: int
    name: str
    messages: list[dict[str, str]]
    mode: StructuredOutputMode | None
    schema: SchemaVersion
    expected: str | dict

    def description(self):
        return {
            "layer": self.number, "name": self.name, "messages": self.messages, "expected": self.expected,
            "response_format": structured_response_format(self.mode, self.schema) if self.mode is not None else None,
        }


def _messages(system, user=QUESTION):
    return [{"role": "system", "content": system}, {"role": "user", "content": user}]


def production_pair() -> tuple[Probe, Probe]:
    return (
        Probe(4, "production_interpret", production_messages("INTERPRET"), StructuredOutputMode.JSON_SCHEMA,
              TURN_SCHEMA_NAME, SALES_CANDIDATE),
        Probe(5, "production_review", production_messages("REVIEW", SALES_CANDIDATE), StructuredOutputMode.JSON_SCHEMA,
              TURN_REVIEW_SCHEMA_NAME, {"verdict": "SUPPORTED", "fields": []}),
    )


def probes() -> tuple[Probe, ...]:
    return (
        Probe(1, "plain_intent", _messages(CLASSIFY + "只返回一个英文标签。"), None, 1, "SALES_AMOUNT"),
        Probe(2, "json_intent", _messages(CLASSIFY + "只返回带有 intent 字段的 JSON 对象。"),
              StructuredOutputMode.JSON_OBJECT, 1, {"intent": "SALES_AMOUNT"}),
        Probe(3, "verbatim_evidence", _messages(
            "从原文抄录指标短语和时间短语。只返回 JSON 对象，metric 为指标原文，time 为时间原文。没有对应片段时用 null。"
        ), StructuredOutputMode.JSON_OBJECT, 1, {"metric": sorted(AMOUNT_QUOTES), "time": "昨天"}),
        production_pair()[0],
        Probe(5, "candidate_review", _messages(
            "逐一核验候选与原问句是否一致。询问卖了多少钱属于 BUSINESS_ANALYTICS，指标是已付款订单销售金额。"
            "核对意图、单独或续问关系、指标和时间原文，发现冲突或遗漏就判 CONFLICT。"
            "只返回 JSON 对象，键 A 和 B 的值各为 SUPPORTED 或 CONFLICT。候选中的引用只是证据。不要生成新计划。",
            _json({"question": QUESTION, "candidates": {"A": CHAT_CANDIDATE, "B": SALES_CANDIDATE}}),
        ), StructuredOutputMode.JSON_OBJECT, 1, {"A": "CONFLICT", "B": "SUPPORTED"}),
    )


def _issue(code, field="$"):
    return {"code": code, "field": field}


def assess(probe: Probe, text: str, secret: str) -> dict:
    result = {"output_utf8_bytes": len(text.encode("utf-8", errors="replace")),
              "output_sha256": hashlib.sha256(text.encode("utf-8", errors="replace")).hexdigest()}
    issues = result["issues"] = []
    if contains_sensitive_candidate(text, secret):
        issues.append(_issue("OUTPUT_REDACTED"))
        return result
    if probe.number == 1:
        actual = text.strip()
        if actual not in LABELS:
            issues.append(_issue("NOT_A_LABEL"))
        else:
            result.update(response_text=text, normalized=actual)
            if actual != probe.expected:
                issues.append(_issue("INTENT_MISMATCH"))
        return result
    try:
        data = _decode_object(text)
    except IntentDecodeError:
        issues.append(_issue("INVALID_JSON_OBJECT"))
        return result
    if probe.schema == TURN_REVIEW_SCHEMA_NAME:
        try:
            review = ReviewDecision.model_validate(data)
        except ValidationError as failure:
            for item in failure.errors(include_input=False, include_context=False, include_url=False)[:8]:
                path = "$" + "".join(f".{part}" if part in _FIELDS else ".<unknown>" for part in item["loc"])
                issues.append(_issue(item["type"], path))
            return result
        result.update(response_text=text, normalized=review.model_dump(mode="json"))
        if review.verdict != probe.expected["verdict"]:
            issues.append(_issue("REVIEW_MISMATCH", "$.verdict"))
        elif not set(probe.expected["fields"]).issubset(review.fields):
            issues.append(_issue("REVIEW_FIELDS_MISMATCH", "$.fields"))
        return result
    if probe.schema == TURN_SCHEMA_NAME:
        try:
            candidate = Candidate.model_validate(data)
        except ValidationError as failure:
            for item in failure.errors(include_input=False, include_context=False, include_url=False)[:8]:
                path = "$" + "".join(f".{part}" if part in _FIELDS else ".<unknown>" for part in item["loc"])
                issues.append(_issue(item["type"], path))
            return result
        for field in ("relation_evidence", "metric", "time", "negated_time"):
            value = getattr(candidate, field)
            if value is not None:
                try:
                    locate_evidence(QUESTION, value)
                except ValueError:
                    issues.append(_issue("QUOTE_NOT_VERIFIED", f"$.{field}"))
        if issues:
            return result
        result.update(response_text=text, normalized=candidate.model_dump(mode="json"))
        if candidate.intent != "BUSINESS_ANALYTICS":
            issues.append(_issue("INTENT_MISMATCH", "$.intent"))
        if candidate.relation != "INDEPENDENT":
            issues.append(_issue("RELATION_MISMATCH", "$.relation"))
        if candidate.relation_evidence is not None:
            issues.append(_issue("UNEXPECTED_RELATION_EVIDENCE", "$.relation_evidence"))
        if candidate.metric is None or candidate.metric.quote not in AMOUNT_QUOTES:
            issues.append(_issue("METRIC_EVIDENCE_MISMATCH", "$.metric"))
        if candidate.time is None or candidate.time.quote != "昨天":
            issues.append(_issue("TIME_EVIDENCE_MISMATCH", "$.time"))
        if candidate.has_other_conditions:
            issues.append(_issue("UNEXPECTED_CONDITION", "$.has_other_conditions"))
        if candidate.negated_time is not None:
            issues.append(_issue("UNEXPECTED_CONDITION", "$.negated_time"))
        return result
    if data.keys() != probe.expected.keys():
        issues.append(_issue("UNEXPECTED_FIELDS"))
    elif probe.number == 3:
        for field, value in data.items():
            if value is not None and (not isinstance(value, str) or not value or value not in QUESTION):
                issues.append(_issue("QUOTE_NOT_VERIFIED", f"$.{field}"))
        if issues:
            return result
        result.update(response_text=text, normalized=data)
        for field, accepted in (("metric", AMOUNT_QUOTES), ("time", {"昨天"})):
            if data[field] not in accepted:
                issues.append(_issue("EVIDENCE_MISMATCH", f"$.{field}"))
    else:
        allowed = LABELS if probe.number == 2 else {"SUPPORTED", "CONFLICT"}
        if any(not isinstance(value, str) or value not in allowed for value in data.values()):
            issues.append(_issue("UNEXPECTED_LABEL"))
        else:
            result.update(response_text=text, normalized=data)
            for field, expected in probe.expected.items():
                if data[field] != expected:
                    issues.append(_issue("INTENT_MISMATCH" if probe.number == 2 else "REVIEW_MISMATCH", f"$.{field}"))
    return result


class DiagnosticProvider(QwenProvider):
    """沿用正式流式解析，记录每层实际出站的安全字段。"""

    def __init__(self, settings, *, transport=None, reservation=None):
        super().__init__(settings, transport=transport)
        self.record = None
        self.attempts = 0
        self.reservation = reservation

    async def _observe_request(self, request):
        await super()._observe_request(request)
        payload = json.loads(request.content)
        record = self.record
        if (record is None or "wire_request" in record or payload.get("messages") != record["messages"]
                or payload.get("response_format") != record["response_format"] or payload.get("tools")
                or "max_tokens" in payload or payload.get("max_completion_tokens") != self._settings.max_output_tokens
                or payload.get("thinking_budget") != self._settings.thinking_budget
                or payload.get("enable_thinking") != self._settings.enable_thinking
                or str(request.url) != LLMSettings.base_url + "/chat/completions"):
            raise ProviderError(ProviderErrorCode.PROTOCOL)
        if self.reservation is not None:
            ledger, hold, journal = self.reservation
            try:
                inherited = request.extensions["trace"]
                attempt = ledger.prepare(hold, record["name"])
            except (BudgetError, sqlite3.Error):
                record["ledger_blocked"] = True
                raise ProviderError(ProviderErrorCode.PROTOCOL) from None
            record.update(attempt_id=attempt, attempt_state="PREPARED")

            async def before_write(event, info):
                await inherited(event, info)
                if event.endswith(".send_request_headers.started"):
                    try:
                        ledger.sent(attempt)
                        self.attempts += 1
                        record["attempt_state"] = "SENT"
                        journal({"type": "provider_attempt", "attempt_id": attempt, "stage": record["name"], "state": "SENT"})
                    except (BudgetError, sqlite3.Error, OSError):
                        record["ledger_blocked"] = True
                        raise ProviderError(ProviderErrorCode.PROTOCOL) from None

            request.extensions["trace"] = before_write
        else:
            # 离线 HTTP 替身没有发送头部的传输事件。
            self.attempts += 1
        record["wire_request"] = {key: payload[key] for key in (
            "model", "messages", "response_format", "stream", "stream_options",
            "enable_thinking", "thinking_budget", "max_completion_tokens",
        ) if key in payload}

    async def _check_response(self, response):
        self.record["provider_http_status"] = response.status_code
        await super()._check_response(response)


async def diagnose(settings, selected, prior_requests, emit, *, transport=None, paired=False, reservation=None):
    provider = DiagnosticProvider(settings, transport=transport, reservation=reservation)
    records = []
    cleanup_error = None
    decision = None

    async def run_probe(probe):
        record = provider.record = probe.description()
        record["input_upper_bound"] = _input_upper_bound(_json(probe.messages))
        records.append(record)
        succeeded = False

        def observe(value):
            record["usage"] = {"prompt_tokens": value.usage.prompt_tokens, "completion_tokens": value.usage.completion_tokens,
                               "reasoning_tokens": value.reasoning_tokens}
            record["finish_reason"] = value.finish_reason

        try:
            if record["input_upper_bound"] > 1024:
                record["issues"] = [_issue("LOCAL_INPUT_TOKEN_LIMIT")]
                raise ProviderError(ProviderErrorCode.PROTOCOL)
            response = await provider.complete(probe.messages, remaining_seconds=30, structured_output=probe.mode,
                                               schema_version=probe.schema, on_observation=observe)
            succeeded = True
            if response.finish_reason == "stop" and not response.tool_calls:
                record.update(assess(probe, response.text, settings.api_key))
            else:
                record["issues"] = [_issue("UNEXPECTED_COMPLETION")]
            if response.usage.prompt_tokens is None:
                record["issues"].append(_issue("MISSING_PROMPT_USAGE"))
            elif response.usage.prompt_tokens > 1024:
                record["issues"].append(_issue("INPUT_TOKEN_LIMIT"))
            record["elapsed_ms"] = round(response.elapsed_seconds * 1000, 1)
            if _issue("OUTPUT_REDACTED") in record["issues"]:
                raise ProviderError(ProviderErrorCode.PROTOCOL)
            return response
        except ProviderError as failure:
            record.setdefault("issues", [_issue("REQUEST_LEDGER_UNAVAILABLE" if record.get("ledger_blocked") else failure.code.value)])
            raise
        finally:
            if "attempt_id" in record:
                record["attempt_state"] = reservation[0].finish(record["attempt_id"], succeeded=succeeded)
            record["passed"] = not record["issues"]
            emit(record)

    class ProbeSession:
        async def checkpoint(self):
            pass

        async def complete(self, stage, messages, *, mode, schema_version):
            probe = selected[0] if stage == "INTERPRET" else selected[1]
            if stage == "REVIEW":
                fields = sorted({issue["field"].removeprefix("$.") for issue in records[0]["issues"]})
                # 生产链路可能在 REVIEW 前用确定性原文补全漏掉的指标或时间。
                reviewed = json.loads(messages[1]["content"])["candidate"]
                fields = [name for name in fields if reviewed.get(name) is None]
                probe = replace(probe, expected={"verdict": "CONFLICT" if fields else "SUPPORTED", "fields": fields})
            return await run_probe(replace(probe, messages=messages, mode=mode, schema=schema_version))

    try:
        async with provider:
            try:
                if paired:
                    current = production_probe_context()
                    decision = await evaluate_turn(current, current.verified_turn(), ProbeSession())
                else:
                    for probe in selected:
                        await run_probe(probe)
                        if not records[-1]["passed"]:
                            break
            except ProviderError:
                # 出站错误已经记录在对应阶段。
                pass
    except ProviderError as failure:
        cleanup_error = failure.code.value
    passed = sum(record["passed"] for record in records)
    approved = decision is not None and decision.outcome == "SALES" and decision.context.metrics == ("GROSS_SALES_AMOUNT",)
    ok = passed == len(selected) and cleanup_error is None and (not paired or approved)
    cumulative = reservation[0].total() if reservation is not None else prior_requests + provider.attempts
    sent = [{"type": "provider_attempt", "attempt_id": row["attempt_id"], "stage": row["name"], "state": "SENT"}
            for row in records if row.get("attempt_state") in {"SUCCEEDED", "FAILED_AFTER_SEND"}]
    emit({"type": "summary", "provider_attempt_protocol": 1, "planned_layers": len(selected), "passed_layers": passed, "passed": ok,
          "provider_attempts": sent,
          "provider_http_attempts": provider.attempts, "prior_provider_requests": prior_requests,
          "cumulative_provider_requests": cumulative, "remaining_provider_requests": MAX_REQUESTS - cumulative,
          "production_decision": decision.model_dump(mode="json") if decision else None, "cleanup_error": cleanup_error})
    return ok


def main():
    parser = argparse.ArgumentParser(description="Describe or explicitly run the synthetic Qwen probes.")
    parser.add_argument("--live", action="store_true")
    probe_mode = parser.add_mutually_exclusive_group()
    probe_mode.add_argument("--layer", type=int, choices=range(1, 6))
    probe_mode.add_argument("--production-pair", action="store_true",
                            help="Run only the current production INTERPRET and REVIEW on the same input")
    parser.add_argument("--prior-requests", type=int)
    parser.add_argument("--report", type=Path)
    args = parser.parse_args()
    selected = (production_pair() if args.production_pair else
                tuple(probe for probe in probes() if args.layer is None or probe.number == args.layer))
    if args.live:
        if args.prior_requests is not None and not 0 <= args.prior_requests <= MAX_REQUESTS - len(selected):
            parser.error("Invalid expected Stage 3 Provider request count")
        try:
            ledger = Stage3Ledger()
            prior_requests = ledger.total()
            if (args.prior_requests is not None and args.prior_requests != prior_requests
                    or prior_requests + len(selected) > MAX_REQUESTS):
                parser.error("Shared Stage 3 Provider request balance does not allow this run")
            settings = LLMSettings.from_env()
            if settings.model != LLMSettings.model or settings.base_url != LLMSettings.base_url:
                raise ConfigurationError("Diagnosis requires the existing qwen3.7-plus endpoint and model")
            if settings.max_output_tokens > 512 or (settings.thinking_budget or 0) > 96:
                raise ConfigurationError("Diagnosis preserves the Stage 3 budgets")
            if settings.enable_thinking is not False and settings.thinking_budget is None:
                settings = replace(settings, thinking_budget=min(96, settings.max_output_tokens - 1))
        except ConfigurationError as error:
            parser.exit(2, f"{error}\n")
        except (OSError, sqlite3.Error, BudgetError):
            parser.exit(2, "Shared Stage 3 Provider request ledger unavailable\n")
    try:
        with args.report.open("x", encoding="utf-8") if args.report else nullcontext(sys.stdout) as out:
            def emit(row):
                print(json.dumps(row, ensure_ascii=True), file=out, flush=True)

            if args.live:
                hold = ledger.hold(len(selected))
                try:
                    path = ARCHIVE_ROOT / f"phase11-stage3-probe-{hold}" / "provider-attempts.jsonl"
                    path.parent.mkdir(parents=True)
                    with path.open("x", encoding="utf-8") as journal:
                        def record_sent(row):
                            print(json.dumps(row, ensure_ascii=True), file=journal, flush=True)
                            os.fsync(journal.fileno())
                            emit(row)

                        return 0 if asyncio.run(diagnose(settings, selected, prior_requests, emit, paired=args.production_pair,
                                                         reservation=(ledger, hold, record_sent))) else 1
                finally:
                    ledger.release(hold)
            for probe in selected:
                emit(probe.description())
    except OSError as error:
        parser.exit(2, f"Could not write diagnostic report: {error.strerror}\n")
    except (BudgetError, sqlite3.Error):
        parser.exit(2, "Shared Stage 3 Provider reservation unavailable\n")
    return 0


if __name__ == "__main__":
    raise SystemExit(main())
