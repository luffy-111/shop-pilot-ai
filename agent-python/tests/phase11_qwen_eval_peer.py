"""Stage 3 专用入口。保留正式 J01、Worker 和 QwenProvider，只观察实际执行。"""

import argparse
import asyncio
import hashlib
import json
import os
import re
import sqlite3
import sys
import time
from dataclasses import asdict
from pathlib import Path

from pydantic import ValidationError

from app.clients.qwen_provider import ProviderError, ProviderErrorCode, QwenProvider
from app.core.llm_settings import LLMSettings
from app.core.settings import ConfigurationError
from app.semantics.intent_json import IntentDecodeError, _decode_object
from app.semantics.output_format import TURN_REVIEW_SCHEMA_NAME, TURN_SCHEMA_NAME
from app.semantics.temporal_resolver import resolve
from app.semantics.trusted_context import (
    _check_evidence, _complete_terms_evidence, _ground_turn_candidate, _input_upper_bound, _json, _period_expression, _turn_terms,
    evidence_repair_reason,
)
from app.semantics.turn_candidate import Candidate, ReviewDecision
from app.workers import agent_worker
from evals.diagnostics import contains_sensitive_candidate
from evals.phase11_stage3_budget import APPROVED_MODEL, AUTHORIZED_BATCH_IDS, BATCH03_ID, MAX_REQUESTS, AuthorizedBatchLedger, BudgetError
from phase09_j01_peer import run


MAX_TURNS = 20
REQUEST_LIMITS = {"full": MAX_REQUESTS, "A": 16, "A1": 4, "A1Semantic": 2}
MAX_THINKING_TOKENS = 96
_RESULT_FIELDS = frozenset(Candidate.model_fields) | set(ReviewDecision.model_fields) | {"quote", "occurrence"}


def candidate_diagnostics(text, model=Candidate):
    try:
        decoded = _decode_object(text)
        model.model_validate(decoded)
    except IntentDecodeError as error:
        if type(error.__context__) is ValueError and str(error.__context__) == "Duplicate JSON key":
            return [{"path": "$", "kind": "duplicate_json_key"}]
        return [{"path": "$", "kind": "invalid_json_object"}]
    except ValidationError as error:
        return [
            {"path": "$" + "".join(f"[{part}]" if type(part) is int and 0 <= part <= 8
                                   else f".{part}" if isinstance(part, str) and part in _RESULT_FIELDS
                                   else ".<unknown>" for part in item["loc"]),
             "kind": item["type"]}
            for item in error.errors(include_input=False, include_context=False, include_url=False)[:8]
        ]
    return [{"path": "$", "kind": "invalid_candidate_encoding"}]


def checked_settings():
    settings = LLMSettings.from_env()
    if settings.model != APPROVED_MODEL or settings.base_url != LLMSettings.base_url:
        raise ConfigurationError("Stage 3 requires the project's approved Qwen model and endpoint")
    if settings.max_output_tokens > LLMSettings.max_output_tokens or (
        settings.enable_thinking is not False and not 0 < (settings.thinking_budget or 0) <= MAX_THINKING_TOKENS
    ):
        raise ConfigurationError("Stage 3 preserves the existing model output budget")
    if settings.api_key.startswith("synthetic-"):
        raise ConfigurationError("Stage 3 requires an existing live Qwen credential")
    return settings


class Evaluation:
    def __init__(self, settings, journal, *, scope="full", prior_requests=0, ledger=None, identity=None):
        limit = MAX_REQUESTS if identity is None else identity["batch_limit"]
        if scope not in REQUEST_LIMITS or not 0 <= prior_requests < limit <= MAX_REQUESTS:
            raise ValueError("Invalid Stage 3 evaluation scope")
        self.settings = settings
        self.journal = journal
        self.scope = scope
        self.request_limit = min(REQUEST_LIMITS[scope], limit - prior_requests)
        self.identity = identity or {}
        self.budget = {**self.identity, "spent": prior_requests, "request_limit": self.request_limit}
        self.samples = {}
        self.active = None
        self.requests = 0
        self.ledger = ledger
        self.hold = None
        self.secrets = tuple(filter(None, (settings.api_key, os.getenv("JAVA_TO_PYTHON_SERVICE_KEY"),
                                           os.getenv("PYTHON_TO_JAVA_SERVICE_KEY"))))

    def _accepts(self, identity):
        if self.scope == "full":
            return True
        if self.scope == "A":
            return identity.startswith("A")
        return identity == "A1"

    def control(self, command):
        if command == "budget":
            return self.budget
        if command == "audit":
            return {"batch_requests": self.requests, "turn": self.active}
        if command == "end":
            self.release()
            sample, self.active = self.active, None
            return {"batch_requests": self.requests, "turn": sample}
        prefix, _, data = command.partition(" ")
        if prefix != "begin" or self.active is not None:
            raise ValueError("Unexpected Stage 3 control command")
        turn = json.loads(data)
        identity, question = turn["id"], turn["question"]
        if not re.fullmatch(r"[A-F][1-4]", identity) or not isinstance(question, str) or not 0 < len(question) <= 200:
            raise ValueError("Invalid synthetic turn")
        if (not self._accepts(identity) or identity in self.samples
                or len(self.samples) >= MAX_TURNS or self.requests >= self.request_limit):
            return False
        try:
            question.encode("utf-8", errors="strict")
        except UnicodeEncodeError:
            return False
        maximum = turn.get("max_requests")
        if self.ledger is not None or maximum is not None:
            if (type(maximum) is not int or not 0 <= maximum <= 4
                    or self.scope == "A1Semantic" and maximum != 2):
                return False
            if self.requests + maximum > self.request_limit:
                return {"error": "BATCH_REQUEST_CAP"}
            if self.ledger is not None:
                try:
                    self.hold = self.ledger.hold(maximum)
                except BudgetError:
                    return {"error": "BATCH_REQUEST_CAP"}
        self.active = {"id": identity, "question": question, "preflight": [], "calls": [],
                       "source": None, "merge": None, "semantic_error": None,
                       "inheritance_adjudication": None}
        self.samples[identity] = self.active
        return {"id": identity, "question": question} if maximum is None else {
            "id": identity, "question": question, "max_requests": maximum,
        }

    def release(self):
        if self.hold is not None:
            self.ledger.release(self.hold)
            self.hold = None

    def reserve_request(self, sample, call):
        if self.active is not sample or self.requests >= self.request_limit or call.get("request") is not None:
            call["error"] = "BATCH_REQUEST_CAP" if self.requests >= self.request_limit else "UNEXPECTED_PROVIDER_REQUEST"
            raise ProviderError(ProviderErrorCode.PROTOCOL)
        number = self.requests + 1
        record = {"request": number, "turn": sample["id"], "stage": call["stage"]}
        if self.ledger is not None:
            try:
                self.ledger.sent(call["attempt_id"])
            except BudgetError:
                call["error"] = "BATCH_REQUEST_CAP"
                raise ProviderError(ProviderErrorCode.PROTOCOL) from None
            except sqlite3.Error:
                call["error"] = "REQUEST_LEDGER_UNAVAILABLE"
                raise ProviderError(ProviderErrorCode.PROTOCOL) from None
            call["attempt_state"] = "SENT"
            record.update(type="provider_attempt", attempt_id=call["attempt_id"], state="SENT", **self.identity)
        self.requests = number
        call["request"] = number
        self.journal.write(json.dumps(record) + "\n")
        self.journal.flush()
        os.fsync(self.journal.fileno())

    def candidate(self, text, anchor):
        if any(contains_sensitive_candidate(text, secret) for secret in self.secrets):
            return None, None, "REDACTED_MODEL_OUTPUT"
        try:
            text.encode("utf-8", errors="strict")
            candidate = Candidate.model_validate(_decode_object(text))
            recorded = candidate.model_dump(mode="json")
            json.dumps(recorded, ensure_ascii=False).encode("utf-8", errors="strict")
        except ValueError:
            return None, None, "INVALID_STRUCTURED_OUTPUT"
        try:
            interval = resolve(_period_expression(candidate.time), server_time=anchor) if candidate.time else None
        except ValueError:
            return recorded, None, "INVALID_CANDIDATE_TIME"
        return recorded, interval.model_dump(mode="json") if interval else None, None

    def __call__(self, settings):
        if self.active is None or settings != self.settings:
            raise ProviderError(ProviderErrorCode.PROTOCOL)
        return ObservedProvider(settings, self, self.active)

    async def evaluate(self, implementation, current, turn, session, **options):
        sample = self.active
        if sample is None or sample["question"] != current.question:
            raise ProviderError(ProviderErrorCode.PROTOCOL)
        sample["execution"] = current.execution_id
        sample["anchor"] = turn.binding.turn_time_anchor
        sample["action"] = turn.binding.action
        sample["source"] = turn.binding.eligible_source.model_dump(mode="json") if turn.binding.eligible_source else None
        terms = _turn_terms(current.question) if turn.binding.action == "TURN" else None
        sample["supported_turn_surface"] = terms is not None if turn.binding.action == "TURN" else None

        def measure(serialized):
            messages = json.loads(serialized)
            size = _input_upper_bound(serialized)
            stage = messages[0]["content"].split(" ", 1)[0]
            inputs = json.loads(messages[1]["content"])
            reviewed = inputs.pop("candidate", None)
            entry = {"stage": stage,
                "input_utf8_bytes": len(serialized.encode("utf-8")), "conservative_tokens": size,
                "same_input_digest": hashlib.sha256(_json(inputs).encode()).hexdigest()}
            if stage == "REVIEW":
                interpreted = next((call.get("candidate") for call in sample["calls"] if call["stage"] == "INTERPRET"), None)
                expected = interpreted
                if interpreted is not None and terms is not None:
                    # REVIEW 看到的是生产链路归一化后的候选，不是原始模型候选。
                    expected = _complete_terms_evidence(
                        Candidate.model_validate(interpreted), current.question, terms,
                    ).model_dump(mode="json")
                entry["review_candidate_bound"] = reviewed is not None and reviewed == expected
            sample["preflight"].append(entry)
            return size

        def record_adjudication(value):
            sample["inheritance_adjudication"] = value.model_dump(mode="json")

        try:
            decision = await implementation(current, turn, session, count_input_tokens=measure,
                                            record_adjudication=record_adjudication, **options)
            sample["merge"] = decision.model_dump(mode="json")
            return decision
        except ProviderError as error:
            sample["semantic_error"] = error.code.value
            raise
        finally:
            review = next((call.get("review") for call in sample["calls"] if call["stage"] == "REVIEW"), None)
            raw_verdict = review["verdict"] if review is not None else None
            sample["raw_review_verdict"] = raw_verdict
            sample["effective_review_verdict"] = "SUPPORTED" if sample["inheritance_adjudication"] is not None else raw_verdict
            for item in sample["calls"]:
                if item["stage"] != "INTERPRET" or item.get("candidate") is None:
                    continue
                candidate = Candidate.model_validate(item["candidate"])
                try:
                    _check_evidence(candidate, current.question)
                    raw = _ground_turn_candidate(candidate, current, turn, terms)
                    if raw.outcome not in {"SALES", "CLARIFY"}:
                        item["raw_grounding_diagnostic"] = "CANDIDATE_NOT_GROUNDED"
                except ValueError:
                    item["raw_grounding_diagnostic"] = "CANDIDATE_NOT_GROUNDED"
                repaired = _complete_terms_evidence(candidate, current.question, terms) if terms is not None else candidate
                try:
                    _check_evidence(repaired, current.question)
                except ValueError:
                    item["grounding_diagnostic"] = "UNVERIFIED_EVIDENCE_QUOTE"
                    continue
                # 记录生产链路在 REVIEW 前实际使用的补全/归一化候选，原始候选仍保留在 candidate。
                if repaired != candidate:
                    item["repaired_candidate"] = repaired.model_dump(mode="json")
                    item["repair_reason"] = evidence_repair_reason(candidate, repaired)
                try:
                    grounded = _ground_turn_candidate(repaired, current, turn, terms)
                except ValueError:
                    item["grounding_diagnostic"] = "CANDIDATE_CONFLICTS_WITH_TRUSTED_CONTEXT"
                    continue
                item["grounded_plan"] = grounded.model_dump(mode="json")


class ObservedProvider(QwenProvider):
    def __init__(self, settings, evaluation, sample, *, transport=None):
        super().__init__(settings, transport=transport)
        self.evaluation = evaluation
        self.sample = sample
        self.observed = None

    async def complete(self, messages, **options):
        stage = messages[0]["content"].split(" ", 1)[0] if options.get("structured_output") else "AGENT"
        if self.evaluation.scope == "A1Semantic" and stage == "AGENT":
            self.sample["semantic_probe_stop"] = True
            raise ProviderError(ProviderErrorCode.PROTOCOL)
        row = {"stage": stage, "request": None, "wire_started": False, "usage": None}
        self.sample["calls"].append(row)
        self.observed = row
        on_observation = options.pop("on_observation", None)

        def observe(observation):
            row["usage"] = asdict(observation.usage)
            row["finish_reason"] = observation.finish_reason
            row["reasoning_tokens"] = observation.reasoning_tokens
            if observation.first_token_seconds is not None:
                row["first_token_ms"] = round(observation.first_token_seconds * 1000, 3)
            if on_observation is not None:
                on_observation(observation)

        started = time.monotonic()
        succeeded = False
        try:
            completion = await super().complete(messages, on_observation=observe, **options)
            if stage == "INTERPRET":
                row["candidate"], row["candidate_interval"], row["diagnostic"] = self.evaluation.candidate(
                    completion.text, self.sample["anchor"])
                if row["candidate"] is not None:
                    row["raw_response_text"] = completion.text
                if row["diagnostic"] == "INVALID_STRUCTURED_OUTPUT":
                    row["diagnostic_fields"] = candidate_diagnostics(completion.text)
            elif stage == "REVIEW":
                if any(contains_sensitive_candidate(completion.text, secret) for secret in self.evaluation.secrets):
                    row["diagnostic"] = "REDACTED_MODEL_OUTPUT"
                else:
                    try:
                        row["review"] = ReviewDecision.model_validate(_decode_object(completion.text)).model_dump(mode="json")
                        row["raw_response_text"] = completion.text
                    except ValueError:
                        row["diagnostic"] = "INVALID_STRUCTURED_OUTPUT"
                        row["diagnostic_fields"] = candidate_diagnostics(completion.text, ReviewDecision)
            if stage in {"INTERPRET", "REVIEW"}:
                row["completion_utf8_bytes"] = len(completion.text.encode("utf-8", errors="replace"))
            succeeded = True
            return completion
        except asyncio.CancelledError:
            row.setdefault("error", "cancelled")
            raise
        except ProviderError as error:
            row.setdefault("error", error.code.value)
            raise
        finally:
            if "attempt_id" in row:
                row["attempt_state"] = self.evaluation.ledger.finish(row["attempt_id"], succeeded=succeeded)
            row["elapsed_ms"] = round((time.monotonic() - started) * 1000, 3)

    async def _observe_request(self, request):
        await super()._observe_request(request)
        body = json.loads(request.content)
        if (request.method != "POST" or str(request.url) != self.evaluation.settings.base_url + "/chat/completions"
                or body.get("model") != self.evaluation.settings.model or request.headers.get("x-execution-grant")
                or body.get("max_completion_tokens") != self.evaluation.settings.max_output_tokens or "max_tokens" in body
                or body.get("thinking_budget") != self.evaluation.settings.thinking_budget
                or body.get("enable_thinking") != self.evaluation.settings.enable_thinking
                or any(secret.encode() in request.content for secret in self.evaluation.secrets)):
            self.observed["error"] = "REQUEST_CONTRACT_VIOLATION"
            raise ProviderError(ProviderErrorCode.PROTOCOL)
        row = self.observed
        if row["stage"] in {"INTERPRET", "REVIEW"}:
            response_format = body.get("response_format", {})
            schema = response_format.get("json_schema", {})
            expected = TURN_SCHEMA_NAME if row["stage"] == "INTERPRET" else TURN_REVIEW_SCHEMA_NAME
            if response_format.get("type") != "json_schema" or schema.get("name") != expected or schema.get("strict") is not True:
                row["error"] = "REQUEST_CONTRACT_VIOLATION"
                raise ProviderError(ProviderErrorCode.PROTOCOL)
            row["response_format"] = {"type": response_format["type"], "name": schema["name"], "strict": True}
            row["response_schema_bytes"] = len(json.dumps(schema["schema"], separators=(",", ":")).encode("utf-8"))
            row["wire_request"] = {key: body[key] for key in (
                "model", "messages", "response_format", "stream", "stream_options", "enable_thinking",
                "thinking_budget", "max_completion_tokens",
            ) if key in body}
        row["output_token_limit"] = body["max_completion_tokens"]
        row["thinking_budget"] = body.get("thinking_budget")
        row["enable_thinking"] = body.get("enable_thinking")
        row["enable_thinking_sent"] = "enable_thinking" in body
        inherited = request.extensions.get("trace")
        if self.evaluation.ledger is not None:
            try:
                row["attempt_id"] = self.evaluation.ledger.prepare(self.evaluation.hold, row["stage"])
                row["attempt_state"] = "PREPARED"
            except BudgetError:
                row["error"] = "BATCH_REQUEST_CAP"
                raise ProviderError(ProviderErrorCode.PROTOCOL) from None
            except sqlite3.Error:
                row["error"] = "REQUEST_LEDGER_UNAVAILABLE"
                raise ProviderError(ProviderErrorCode.PROTOCOL) from None

        async def before_write(event, info):
            if inherited is not None:
                await inherited(event, info)
            if event.endswith(".send_request_headers.started"):
                if row["wire_started"] or self.evaluation.active is not self.sample:
                    raise ProviderError(ProviderErrorCode.PROTOCOL)
                self.evaluation.reserve_request(self.sample, row)
                row["wire_started"] = True

        request.extensions["trace"] = before_write

    async def _check_response(self, response):
        self.observed["http_status"] = response.status_code
        await super()._check_response(response)


def configure_control_stdio():
    # Windows 重定向管道可能继承本地代码页。Java 控制端固定使用 UTF-8。
    sys.stdin.reconfigure(encoding="utf-8", errors="strict")
    sys.stdout.reconfigure(encoding="utf-8", errors="strict")


def main():
    parser = argparse.ArgumentParser()
    parser.add_argument("--check-config", action="store_true")
    args = parser.parse_args()
    try:
        settings = checked_settings()
    except ConfigurationError as error:
        parser.exit(2, f"Stage 3 configuration unavailable: {error}\n")
    scope = os.getenv("SHOPPILOT_PHASE11_STAGE3_SCOPE", "full")
    spent = os.getenv("SHOPPILOT_PHASE11_STAGE3_PRIOR_REQUESTS", "0")
    limit = os.getenv("SHOPPILOT_PHASE11_STAGE3_BATCH_LIMIT", "")
    run_id = os.getenv("SHOPPILOT_PHASE11_STAGE3_RUN_ID", "")
    batch_id = os.getenv("SHOPPILOT_PHASE11_STAGE3_BATCH_ID")
    if (scope not in REQUEST_LIMITS or batch_id not in AUTHORIZED_BATCH_IDS
            or not re.fullmatch(r"[0-9]{1,2}", spent) or not re.fullmatch(r"[0-9]{1,2}", limit)
            or not 0 <= int(spent) < int(limit) <= MAX_REQUESTS):
        parser.exit(2, "Invalid or unauthorized Stage 3 batch\n")
    prior_requests, batch_limit = int(spent), int(limit)
    if batch_id == BATCH03_ID and (scope != "full" or batch_limit != MAX_REQUESTS or prior_requests != 0):
        parser.exit(2, "Stage 3 Batch 03 requires full scope and its untouched request budget\n")
    try:
        ledger = AuthorizedBatchLedger(Path(os.environ["SHOPPILOT_PHASE11_STAGE3_AUTHORIZATION"]),
                                       os.environ["SHOPPILOT_PHASE11_STAGE3_APPROVED_SHA256"], run_id=run_id)
        balance = ledger.audit()
    except (BudgetError, OSError, ValueError, KeyError, sqlite3.Error):
        parser.exit(2, "Stage 3 batch authorization or ledger audit failed\n")
    if balance["batch_id"] != batch_id or balance["spent"] != prior_requests or balance["batch_limit"] != batch_limit:
        parser.exit(2, "Stage 3 Provider request balance changed since preflight\n")
    identity = {"batch_id": batch_id, "batch_limit": batch_limit, "run_id": run_id}
    if args.check_config:
        print(json.dumps({"model": settings.model, "endpoint": settings.base_url,
                          **identity,
                          "scope": scope, "max_turns": MAX_TURNS if scope in ("full", "A") else 1,
                          "max_provider_requests": min(REQUEST_LIMITS[scope], batch_limit - prior_requests),
                          "prior_provider_requests": prior_requests, "output_token_limit": settings.max_output_tokens,
                          "thinking_budget": settings.thinking_budget, "enable_thinking": settings.enable_thinking}))
        return
    if os.getenv("SHOPPILOT_PHASE11_STAGE3") != "1":
        parser.exit(2, "Stage 3 live mode requires the isolated runner\n")
    configure_control_stdio()
    os.environ["J01_CONTEXT_ENABLED"] = "true"
    original = agent_worker.evaluate_turn
    archive = Path(os.environ["SHOPPILOT_PHASE11_STAGE3_REPORT_DIR"])
    if archive.resolve() != (ledger.archive_root / run_id).resolve():
        parser.exit(2, "Stage 3 archive must belong to the authorized batch and run\n")
    ledger.register_run()
    with (archive / "provider-attempts.jsonl").open("x", encoding="utf-8") as journal:
        evaluation = Evaluation(settings, journal, scope=scope, prior_requests=prior_requests, ledger=ledger, identity=identity)

        async def evaluate(current, turn, session, **options):
            return await evaluation.evaluate(original, current, turn, session, **options)

        agent_worker.evaluate_turn = evaluate
        try:
            asyncio.run(run(control=evaluation.control, live_provider=evaluation))
        finally:
            agent_worker.evaluate_turn = original
            evaluation.release()


if __name__ == "__main__":
    main()
