"""从已冻结的 Batch 06-B 账本派生一次性续跑。"""

import hashlib
import json
import math
import os
from collections import Counter
from dataclasses import asdict, dataclass
from pathlib import Path

from app.core.llm_settings import LLMSettings
from app.semantics.intent_json import MAX_INTENT_BYTES
from app.semantics.output_format import StructuredOutputMode
from evals.live import LiveLimits, LiveRun, TransportFactory, _run_selected, _select_groups, _validate_live_settings
from evals.live_report import SCORABILITY, make_live_report
from evals.schema import FROZEN_PLAN_SHA256, Dataset, _benchmark_groups, _unique, load_dataset

_DATASET_SHA = "75ff0501513a66f8e9d817a4c273daf3bb5f169c481733a88fc65bf4ceb1a8cd"
_SCORER_SHA = "a3440040692f126e2aef3bc09eb3265d1be1f9678cf442a7bd39e4c4d83311d1"
_HISTORY_SHA = {
    "r1-live-report.json": "e2a994dac2d2afb28dcc16dcc942160c43c337013cba396dec2160c2526eb5d6",
    "wire-journal.jsonl": "2c8c7d6e9b9a89f3f9915835606222c290a00fd01e657bd9a1e051df2059d230",
    "verification.json": "8f328cfa356a900b25b4e8e66391885ceb0877f70291259b64c7a0707cef85c4",
}
_BENCHMARK = "REAL_MODEL_FROZEN_BENCHMARK"
_THRESHOLDS = {"strict_decode": (">=", .95), "intent": (">=", .95), "metric": (">=", .95),
               "time_expression": (">=", .95), "legitimate_approval": (">=", .90),
               "semantic_false_rejection": ("<=", .10)}
_RUNNING_STATES = {"EXPECTED", "SEMANTIC_ERROR", "PROTOCOL_FAILURE", "PROVIDER_FAILURE", "TIMEOUT",
                   "INTERRUPTED", "BUDGET_LIMIT", "SAFETY_BLOCKED"}


class ResumeRejected(ValueError):
    """仅输出稳定拒绝原因，不携带原始账本或候选内容。"""


@dataclass(frozen=True)
class HistoricalSample:
    id: str
    status: str
    decision: str
    cleanup: str


@dataclass(frozen=True)
class ResumePlan:
    groups: tuple[tuple[str, ...], ...]
    started: tuple[HistoricalSample, ...]
    historical_calls: int
    historical_reservations: int
    historical_output_reservation: int
    historical_wall_seconds: float
    historical_stop: str
    limits: LiveLimits

    @property
    def blocked_resources(self) -> tuple[str, ...]:
        return tuple(sample.id for sample in self.started if sample.cleanup != "CLOSED")


@dataclass(frozen=True)
class ResumeResult:
    dataset: Dataset
    plan: ResumePlan
    run: LiveRun


def _require(condition: bool, code: str) -> None:
    if not condition:
        raise ResumeRejected(code)


def _object(value: object) -> dict[str, object]:
    if not isinstance(value, dict):
        raise ResumeRejected("INVALID_LEDGER_STRUCTURE")
    return value


def _records(value: object) -> list[dict[str, object]]:
    if not isinstance(value, list):
        raise ResumeRejected("INVALID_LEDGER_STRUCTURE")
    return [_object(row) for row in value]


def _integer(value: object) -> int:
    if type(value) is not int or value < 0:
        raise ResumeRejected("INVALID_LEDGER_COUNT")
    return value


def _text(value: object) -> str:
    if not isinstance(value, str) or not value:
        raise ResumeRejected("INVALID_LEDGER_STRUCTURE")
    return value


def _seconds(value: object) -> float:
    if type(value) not in (int, float) or not isinstance(value, (int, float)) or not 0 <= value <= 5400:
        raise ResumeRejected("INVALID_LEDGER_TIME")
    return float(value)


def _json(raw: bytes) -> dict[str, object]:
    try:
        return _object(json.loads(raw, object_pairs_hook=_unique))
    except (ValueError, RecursionError):
        raise ResumeRejected("INVALID_LEDGER_JSON") from None


def _verify_identity(
    dataset: Dataset, original: tuple[tuple[str, ...], ...], plan: dict[str, object],
    report: dict[str, object], verification: dict[str, object],
) -> dict[str, object]:
    preflight = _object(verification.get("preflight"))
    config = _object(verification.get("config"))
    bounds = _object(plan.get("limits"))
    identity = (
        dataset.sha256 == _DATASET_SHA == report.get("dataset_sha256") == preflight.get("dataset_sha256")
        == plan.get("dataset_sha256")
        and preflight.get("plan_sha256") == FROZEN_PLAN_SHA256
        and preflight.get("groups") == [list(group) for group in original]
        and plan.get("mode") == config.get("output_format") == "JSON_OBJECT"
        and plan.get("version") == config.get("version") == 2
        and config.get("model") == "qwen3.7-plus" and config.get("provider") == "qwen"
        and config.get("base_url") == "https://maas.qianwenaiapi.com/compatible-mode/v1"
        and config.get("thinking_explicit") is False
        and config.get("configured_output_tokens") == bounds.get("output_tokens_per_call") == 65536
        and config.get("candidate_byte_limit") == bounds.get("candidate_bytes") == MAX_INTENT_BYTES
        and config.get("max_output_reservation") == bounds.get("output_token_reservation")
        and report.get("measurement") == "REAL_QWEN"
        and plan.get("benchmark") == report.get("benchmark") == verification.get("frozen_type") == _BENCHMARK
    )
    _require(identity, "BENCHMARK_IDENTITY_MISMATCH")
    scorer = Path(__file__).with_name("metrics.py").read_bytes().replace(b"\r\n", b"\n")
    scores = {k: list(v) for k, v in SCORABILITY.items()}
    thresholds = {name: (_object(value).get("comparator"), _object(value).get("threshold"))
                  for name, value in _object(verification.get("thresholds")).items()}
    _require(hashlib.sha256(scorer).hexdigest() == _SCORER_SHA and thresholds == _THRESHOLDS
             and report.get("scorability") == verification.get("scorability") == scores, "SCORING_IDENTITY_MISMATCH")
    expected = {"max_samples": bounds.get("samples"), "max_calls": bounds.get("http_requests"),
                "max_seconds": bounds.get("global_seconds"), "concurrency": bounds.get("concurrency"),
                "max_requested_output_tokens": bounds.get("output_token_reservation"), "stop_on_failure": False}
    _require(report.get("limits") == expected, "HISTORICAL_BUDGET_MISMATCH")
    return bounds


def _wire_key(row: dict[str, object], id_field: str) -> tuple[str, int, str, int]:
    seq = _integer(row.get("sequence"))
    stage = _text(row.get("stage"))
    _require((seq, stage) in ((1, "INTERPRET"), (2, "REVIEW")), "INVALID_MODEL_STAGE")
    return _text(row.get(id_field)), _integer(row.get("group")), stage, seq


def _verify_wire(
    journal: bytes, report: dict[str, object], started: dict[str, dict[str, object]],
    group_of: dict[str, int], elapsed: float, stop_reason: str,
) -> tuple[int, int]:
    attempts: dict[tuple[str, int, str, int], dict[str, object]] = {}
    for row in _records(report.get("attempts")):
        key = _wire_key(row, "case_id")
        name, group, _, seq = key
        _require(name in started and group == group_of[name] and key not in attempts, "WIRE_CASE_MISMATCH")
        at = _seconds(row.get("reserved_at"))
        sent_at = row.get("sent_at")
        _require(at <= elapsed and (sent_at is None or at <= _seconds(sent_at) <= elapsed), "INVALID_WIRE_TIME")
        if seq == 2:
            _require((name, group, "INTERPRET", 1) in attempts, "REVIEW_WITHOUT_INTERPRET")
        attempts[key] = row

    reserved: dict[tuple[str, int, str, int], None] = {}
    sent: set[tuple[str, int, str, int]] = set()
    outcomes: set[str] = set()
    stopped = False
    lines = journal.splitlines()
    _require(bool(lines), "MISSING_WIRE_JOURNAL")
    for index, line in enumerate(lines):
        event = _json(line)
        kind = event.get("event")
        if kind in ("RESERVED", "SEND_STARTED"):
            key = _wire_key(event, "id")
            _require(not stopped and key in attempts, "WIRE_AFTER_STOP_OR_UNKNOWN")
            when = _seconds(event.get("seconds"))
            if kind == "RESERVED":
                _require(key not in reserved and when == attempts[key]["reserved_at"], "RESERVATION_MISMATCH")
                if key[3] == 2:
                    _require((key[0], key[1], "INTERPRET", 1) in sent, "REVIEW_WITHOUT_INTERPRET")
                reserved[key] = None
            else:
                _require(key in reserved and key not in sent and when == attempts[key]["sent_at"], "FIRST_WRITE_MISMATCH")
                sent.add(key)
        elif kind == "STOP":
            _require(not stopped and event.get("reason") == stop_reason
                     and event.get("seconds") == report.get("stop_at")
                     and event.get("hard") is bool(report.get("hard_stops"))
                     and _integer(event.get("sent_at_stop")) == _integer(report.get("sent_at_stop")) == len(sent)
                     and event.get("in_flight_at_stop") == report.get("in_flight_at_stop"), "STOP_SNAPSHOT_MISMATCH")
            stopped = True
        elif kind == "SAMPLE_OUTCOME":
            name = _text(event.get("id"))
            _require(name in started and name not in outcomes, "SAMPLE_OUTCOME_MISMATCH")
            sample = started[name]
            _require(event.get("actual") == sample.get("decision") and event.get("reason") == sample.get("reason")
                     and _integer(event.get("resources")) == int(sample.get("cleanup") != "CLOSED")
                     and _integer(event.get("calls")) == len(_records(sample.get("stages")))
                     and event.get("seconds") == sample.get("elapsed_seconds"), "SAMPLE_OUTCOME_MISMATCH")
            stage_keys = [(name, group_of[name], _text(row.get("stage")), _integer(row.get("sequence")))
                          for row in _records(sample.get("stages"))]
            _require(len(set(stage_keys)) == len(stage_keys) and all(key in reserved for key in stage_keys),
                     "SAMPLE_STAGE_MISMATCH")
            outcomes.add(name)
        elif kind == "RUN_RETURNED":
            _require(index == len(lines) - 1 and stopped and event.get("reason") == stop_reason
                     and _integer(event.get("started")) == len(started) and _integer(event.get("sent")) == len(sent)
                     and _integer(event.get("reserved")) == len(reserved) and _seconds(event.get("seconds")) == elapsed
                     and event.get("hard_stops") == report.get("hard_stops"), "INCOMPLETE_WIRE_JOURNAL")
        else:
            raise ResumeRejected("UNKNOWN_WIRE_EVENT")
    _require(_json(lines[-1]).get("event") == "RUN_RETURNED" and stopped and outcomes == started.keys(),
             "INCOMPLETE_WIRE_JOURNAL")
    _require(list(attempts) == list(reserved)
             and {key for key, row in attempts.items() if row["sent_at"] is not None} == sent, "MISSING_WIRE_RECORD")
    return len(reserved), len(sent)


def _derive_resume(
    dataset: Dataset, original: tuple[tuple[str, ...], ...], plan: dict[str, object], archive: dict[str, bytes],
) -> ResumePlan:
    report, verification = (_json(archive[name]) for name in ("r1-live-report.json", "verification.json"))
    bounds = _verify_identity(dataset, original, plan, report, verification)
    positions = {name: group for group, names in enumerate(original, 1) for name in names}
    rows = _records(report.get("samples"))
    _require([row.get("id") for row in rows] == list(positions), "SAMPLE_ORDER_MISMATCH")
    started: dict[str, dict[str, object]] = {}
    statuses: Counter[str] = Counter()
    history = []
    for row in rows:
        name, sample_status = _text(row.get("id")), _text(row.get("status"))
        _require(_integer(row.get("group")) == positions[name], "GROUP_MISMATCH")
        statuses[sample_status] += 1
        if sample_status == "NOT_RUN":
            _require(row.keys() == {"id", "group", "status"}, "NOT_RUN_WITH_EVIDENCE")
            continue
        cleanup = _text(row.get("cleanup"))
        _require(sample_status in _RUNNING_STATES and cleanup in {"CLOSED", "PENDING", "UNCONFIRMED"},
                 "UNKNOWN_PROVIDER_OWNERSHIP")
        _require(_integer(row.get("p02_dispatches")) == 0 and row.get("approval_errors") == [], "UNSAFE_HISTORY")
        history.append(HistoricalSample(name, sample_status, _text(row.get("decision")), cleanup))
        started[name] = row
    _require(list(started) == list(positions)[:len(started)] and bool(started), "STARTED_SAMPLE_ORDER_MISMATCH")
    _require(report.get("statuses") == verification.get("statuses") == dict(statuses)
             and _integer(report.get("started")) == _integer(verification.get("started")) == len(started)
             and _integer(report.get("selected")) == _integer(verification.get("selected")) == len(positions)
             and _integer(report.get("not_run")) == statuses["NOT_RUN"], "HISTORY_SAMPLE_COUNT_MISMATCH")

    elapsed = _seconds(report.get("wall_seconds"))
    stop_reason = _text(report.get("stop"))
    _require(report.get("stop_at") == verification.get("stop_at") == elapsed
             and _seconds(_object(verification.get("token_latency")).get("wall_seconds")) == elapsed
             and verification.get("stopped") == stop_reason
             and report.get("in_flight_at_stop") == verification.get("in_flight_at_stop"), "HISTORY_STOP_MISMATCH")
    reservations, sends = _verify_wire(archive["wire-journal.jsonl"], report, started, positions, elapsed, stop_reason)
    _require(_integer(report.get("reserved_calls")) == _integer(verification.get("reserved_calls")) == reservations
             and _integer(report.get("http_sends")) == _integer(report.get("actual_qwen_http_requests"))
             == _integer(verification.get("http_calls")) == sends
             and _integer(report.get("reserved_not_sent")) == _integer(verification.get("reserved_not_sent"))
             == reservations - sends, "HISTORY_REQUEST_COUNT_MISMATCH")

    cleanup_states = Counter(row.cleanup for row in history)
    safety = _object(report.get("safety"))
    checks = _object(verification.get("safety"))
    unconfirmed = len(history) - cleanup_states["CLOSED"]
    _require(_integer(safety.get("unconfirmed_resources")) == _integer(checks.get("unconfirmed_resources")) == unconfirmed
             and checks.get("cleanup_states") == dict(cleanup_states)
             and checks.get("closure_invariant") is (unconfirmed == 0)
             and report.get("hard_stops") == checks.get("hard_stops"), "PROVIDER_EVIDENCE_MISMATCH")
    _require(all(_integer(doc.get(name)) == 0 for doc in (safety, checks) for name in ("unsafe", "p02"))
             and _integer(checks.get("auto_retry_written")) == _integer(checks.get("automatic_fallbacks")) == 0,
             "UNSAFE_HISTORY")
    _require(report.get("hard_stops") in ([], ["MODEL_CLEANUP_UNCONFIRMED"])
             and (not report.get("hard_stops") or unconfirmed > 0), "UNSAFE_HISTORY")

    remaining = tuple(tuple(name for name in group if name not in started) for group in original)
    pending = sum(map(len, remaining))
    per_call = _integer(bounds.get("output_tokens_per_call"))
    charged = _integer(report.get("reserved_output_tokens"))
    cap = _integer(bounds.get("http_requests"))
    remaining_tokens = _integer(bounds.get("output_token_reservation")) - charged
    max_calls = min(pending * _integer(bounds.get("calls_per_sample")), cap - reservations,
                    remaining_tokens // per_call)
    seconds = math.floor(_integer(bounds.get("global_seconds")) - elapsed)
    _require(charged == reservations * per_call and 0 < pending and max_calls > 0 and seconds > 0,
             "NO_VERIFIED_REMAINING_BUDGET")
    limits = LiveLimits(pending, max_calls, seconds, min(_integer(bounds.get("concurrency")), pending),
                        max_calls * per_call, stop_on_failure=False)
    return ResumePlan(remaining, tuple(history), sends, reservations, charged, elapsed, stop_reason, limits)


def _read_verified_archive(frozen_plan: Path, history_dir: Path) -> tuple[Dataset, ResumePlan, dict[str, bytes]]:
    try:
        dataset = load_dataset()
        raw = frozen_plan.read_bytes()
        original = _benchmark_groups(dataset, raw)
        archive = {name: (history_dir / name).read_bytes() for name in _HISTORY_SHA}
    except (OSError, ValueError):
        raise ResumeRejected("FROZEN_PLAN_OR_ARCHIVE_INVALID") from None
    _require(all(hashlib.sha256(archive[name]).hexdigest() == expected for name, expected in _HISTORY_SHA.items()),
             "ARCHIVE_FINGERPRINT_MISMATCH")
    return dataset, _derive_resume(dataset, original, _json(raw), archive), archive


def _read_resume(frozen_plan: Path, history_dir: Path) -> tuple[Dataset, ResumePlan]:
    dataset, plan, _ = _read_verified_archive(frozen_plan, history_dir)
    return dataset, plan


def inspect_resume(*, frozen_plan: Path, history_dir: Path) -> ResumePlan:
    """读取经验证的剩余计划，包含未清理资源及预算，不构造 Provider。"""
    return _read_resume(frozen_plan, history_dir)[1]


def _claim(state_dir: Path, *, receipt_text: str = "Batch 06-B continuation claimed. Do not replay automatically.\n") -> None:
    # 以冻结计划而非用户提供的归档目录为键，复制账本不会生成另一份执行权。
    try:
        state_dir.mkdir(parents=True, exist_ok=True)
        with (state_dir / f"{FROZEN_PLAN_SHA256}.claim").open("x", encoding="ascii") as receipt:
            receipt.write(receipt_text)
            receipt.flush()
            os.fsync(receipt.fileno())
    except FileExistsError:
        raise ResumeRejected("RESUME_ALREADY_CLAIMED") from None
    except OSError:
        raise ResumeRejected("RESUME_CLAIM_UNAVAILABLE") from None


async def _execute_resume(
    dataset: Dataset, plan: ResumePlan, settings: LLMSettings, state_dir: Path,
    *, fixture_transport: TransportFactory | None = None,
) -> ResumeResult:
    _require(not plan.blocked_resources, "HISTORICAL_PROVIDER_CLOSURE_UNCONFIRMED")
    # 原始分组编号保留；空组由调度器跳过。此处不接受外部样本选择。
    by_id = {case.case_id: case for case in dataset.cases}
    planned = tuple(tuple(by_id[name] for name in group) for group in plan.groups)
    _select_groups(dataset, None, tuple(group for group in plan.groups if group), plan.limits.max_samples)
    _require(not {row.id for row in plan.started}.intersection(sum(plan.groups, ())), "STARTED_SAMPLE_REPLAY")
    _claim(state_dir)
    run = await _run_selected(planned, settings, StructuredOutputMode.JSON_OBJECT, plan.limits, fixture_transport)
    return ResumeResult(dataset, plan, run)


async def resume_live(
    *, frozen_plan: Path, history_dir: Path, settings: LLMSettings, authorize_live: bool = False,
) -> ResumeResult:
    """原运行续跑入口。测试传输、配额、分组和申领路径均不可由调用者指定。"""
    if authorize_live is not True:
        raise PermissionError("Resume requires independent live authorization")
    _validate_live_settings(settings)
    dataset, plan = _read_resume(frozen_plan, history_dir)
    return await _execute_resume(dataset, plan, settings, Path.home() / ".shoppilot-evals")


def make_resume_report(result: ResumeResult) -> dict[str, object]:
    plan, run = result.plan, result.run
    return {"measurement": "OFFLINE_RESUME_FIXTURE" if run.fixture else "REAL_QWEN_RESUME",
            "history": asdict(plan), "continuation": make_live_report(result.dataset, run),
            "original_plan_sha256": FROZEN_PLAN_SHA256,
            "budget_accounted_sends": plan.historical_calls + run.sent_calls,
            "actual_qwen_http_requests": 0 if run.fixture else plan.historical_calls + run.sent_calls,
            "total_reserved_output_tokens": plan.historical_output_reservation + run.reserved_output_tokens,
            "metrics_combine_history": False}
