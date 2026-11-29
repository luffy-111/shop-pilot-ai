"""独立评估剩余样本，保留原运行的资源结论及分账。"""

import hashlib
import json
import os
import re
import subprocess
from dataclasses import asdict, dataclass
from pathlib import Path
from uuid import uuid4

from app.clients.qwen_provider import QwenProvider
from app.core.llm_settings import LLMSettings
from app.semantics.output_format import StructuredOutputMode
from evals.live import LiveRun, TransportFactory, _run_selected, _select_groups, _validate_live_settings
from evals.live_report import make_live_report
from evals.resume import ResumePlan, ResumeRejected, _claim, _json, _object, _read_verified_archive, _require, _text
from evals.schema import FROZEN_PLAN_SHA256, Dataset

_START_MARKER_SHA = "2692a369577a0a3489198cc0f1c242a2a31eb00a9f9f4952613282cbfa2f1a5c"
_REPO = Path(__file__).resolve().parents[2]
_WINDOWS = os.name == "nt"
_HOST_QUERY = r"""
$ErrorActionPreference = 'Stop'
$processes = @(Get-CimInstance Win32_Process)
$tcp = @(Get-NetTCPConnection)
$linked = @($processes | Where-Object {
    $_.ProcessId -eq @ORIGINAL_PID@ -or $_.ParentProcessId -eq @ORIGINAL_PID@ -or
    ($_.ProcessId -ne $PID -and $_.CommandLine -like '*shoppilot-p09p5-b06b-live-516878ea*run.py*')
})
# 原评估没有常驻子进程。若 Python 命令行不可见，不能用 PID 缺失排除历史所有权。
$opaque = @($processes | Where-Object { $_.Name -match '^python(w|[0-9.]*)?\.exe$' -and -not $_.CommandLine })
[pscustomobject]@{
    linked_processes = $linked.Count
    linked_tcp = @($tcp | Where-Object { $_.OwningProcess -eq @ORIGINAL_PID@ -or $_.OwningProcess -in $linked.ProcessId }).Count
    opaque_python = $opaque.Count
} | ConvertTo-Json -Compress
"""

# 未确认的 Provider 仍由创建它们的 continuation 持有，取消调用者也不移除所有权。
_retained: dict[str, tuple[QwenProvider, ...]] = {}


@dataclass(frozen=True)
class LocalIsolation:
    historical_pid: int
    linked_processes: int
    linked_tcp: int
    opaque_python: int


@dataclass(frozen=True)
class ContinuationIdentity:
    run_id: str
    parent_run_id: str
    frozen_plan_sha256: str
    dataset_sha256: str
    historical_ledger_sha256: str
    historical_artifact_sha256: dict[str, str]
    parent_git_head: str
    parent_source_manifest_sha256: str
    code_head: str
    local_isolation: LocalIsolation


@dataclass(frozen=True)
class ContinuationResult:
    identity: ContinuationIdentity
    run: LiveRun
    report_path: Path


def inspect_historical_resources(history_dir: Path) -> LocalIsolation:
    """在原运行 Windows 主机上检查当前活动，保留历史关闭状态。"""
    try:
        marker = (history_dir / "live.started").read_bytes()
    except OSError:
        raise ResumeRejected("HISTORICAL_PROCESS_IDENTITY_UNAVAILABLE") from None
    _require(hashlib.sha256(marker).hexdigest() == _START_MARKER_SHA, "HISTORICAL_PROCESS_IDENTITY_MISMATCH")
    pid_match = re.fullmatch(rb"Single authorized execution pid=([1-9][0-9]*)\r?\n", marker)
    _require(_WINDOWS and pid_match is not None, "LOCAL_ISOLATION_UNAVAILABLE")
    assert pid_match is not None
    pid = int(pid_match[1])
    powershell = Path(os.environ.get("SystemRoot", r"C:\Windows")) / "System32/WindowsPowerShell/v1.0/powershell.exe"
    try:
        output = subprocess.run(
            [str(powershell), "-NoProfile", "-NonInteractive", "-Command",
             _HOST_QUERY.replace("@ORIGINAL_PID@", str(pid))],
            capture_output=True, check=True, timeout=30,
        )
        counts = _json(output.stdout)
    except (OSError, ValueError, subprocess.SubprocessError):
        raise ResumeRejected("LOCAL_ISOLATION_UNAVAILABLE") from None
    linked, sockets, opaque = (counts.get(name) for name in ("linked_processes", "linked_tcp", "opaque_python"))
    if type(linked) is not int or type(sockets) is not int or type(opaque) is not int:
        raise ResumeRejected("LOCAL_ISOLATION_UNAVAILABLE")
    _require(linked == sockets == opaque == 0, "HISTORICAL_LOCAL_ACTIVITY_NOT_EXCLUDED")
    return LocalIsolation(pid, linked, sockets, opaque)


def _committed_head() -> str:
    try:
        values = [
            subprocess.run(["git", "-C", str(_REPO), *args], capture_output=True, check=True, timeout=10,
                           env={**os.environ, "GIT_OPTIONAL_LOCKS": "0"}).stdout
            for args in (("rev-parse", "HEAD"), ("status", "--porcelain=v1", "--untracked-files=all"))
        ]
    except (OSError, subprocess.SubprocessError):
        raise ResumeRejected("CONTINUATION_CODE_IDENTITY_UNAVAILABLE") from None
    head = values[0].strip()
    _require(not values[1] and re.fullmatch(rb"[0-9a-f]{40}", head) is not None, "CONTINUATION_REQUIRES_CLEAN_HEAD")
    return head.decode("ascii")


def _identity(
    dataset: Dataset, archive: dict[str, bytes], code_head: str, isolation: LocalIsolation,
) -> ContinuationIdentity:
    verification = _json(archive["verification.json"])
    git = _object(_object(verification.get("preflight")).get("git"))
    hashes = {name: hashlib.sha256(payload).hexdigest() for name, payload in archive.items()}
    ledger = hashes["wire-journal.jsonl"]
    return ContinuationIdentity(
        f"b06b-continuation-{uuid4().hex}", f"b06b-original-{ledger}", FROZEN_PLAN_SHA256,
        dataset.sha256, ledger, hashes, _text(git.get("head")), _text(git.get("manifest_sha256")),
        code_head, isolation,
    )


def _report(
    identity: ContinuationIdentity, dataset: Dataset, plan: ResumePlan, history_usage: dict[str, object], run: LiveRun,
) -> dict[str, object]:
    return {
        "identity": asdict(identity),
        "measurement": "OFFLINE_CONTINUATION_FIXTURE" if run.fixture else "REAL_QWEN_CONTINUATION",
        "history": {
            "samples": [asdict(row) for row in plan.started],
            "http_first_writes": plan.historical_calls,
            "reserved_output_tokens": plan.historical_output_reservation,
            "wall_seconds": plan.historical_wall_seconds,
            "stop_reason": plan.historical_stop,
            "token_latency": history_usage,
        },
        "continuation": make_live_report(dataset, run),
        "coverage": {"historical_started": len(plan.started), "continuation_started": run.started,
                     "frozen_total": len(plan.started) + run.selected},
        "cumulative_budget": {
            "http_first_writes": plan.historical_calls + run.sent_calls,
            "reserved_output_tokens": plan.historical_output_reservation + run.reserved_output_tokens,
        },
        "metrics_combine_versions": False,
    }


async def _execute_continuation(
    dataset: Dataset, plan: ResumePlan, archive: dict[str, bytes], identity: ContinuationIdentity,
    state_dir: Path, settings: LLMSettings, *, fixture_transport: TransportFactory | None = None,
) -> ContinuationResult:
    planned = _select_groups(dataset, None, plan.groups, plan.limits.max_samples)
    _require(len(plan.started) == 12 and tuple(map(len, planned)) == (8, 20, 20, 20)
             and not {row.id for row in plan.started}.intersection(sum(plan.groups, ())), "CONTINUATION_SAMPLE_MISMATCH")
    history_usage = _object(_json(archive["verification.json"]).get("token_latency"))
    _claim(state_dir, receipt_text=json.dumps(asdict(identity)) + "\n")
    run_dir = state_dir / identity.run_id
    run_dir.mkdir()
    report_path = run_dir / "report.json"
    snapshot: LiveRun | None = None

    def capture(run: LiveRun) -> None:
        nonlocal snapshot
        snapshot = run
        if run.retained_providers:
            _retained[identity.run_id] = run.retained_providers

    def save(run: LiveRun) -> None:
        with report_path.open("x", encoding="utf-8") as stream:
            json.dump(_report(identity, dataset, plan, history_usage, run), stream, ensure_ascii=False, allow_nan=False)
            stream.write("\n")
            stream.flush()
            os.fsync(stream.fileno())

    try:
        run = await _run_selected(planned, settings, StructuredOutputMode.JSON_OBJECT, plan.limits, fixture_transport,
                                  capture_run=capture)
    except BaseException as error:
        if snapshot is not None:
            try:
                save(snapshot)
            except (OSError, ValueError):
                error.add_note("CONTINUATION_REPORT_WRITE_FAILED")
        raise
    save(run)
    return ContinuationResult(identity, run, report_path)


async def continue_live(
    *, frozen_plan: Path, history_dir: Path, settings: LLMSettings, authorize_live: bool = False,
) -> ContinuationResult:
    """原主机及账号上的一次性独立评估，必须重新取得真实调用授权。"""
    if authorize_live is not True:
        raise PermissionError("Continuation requires independent live authorization")
    _validate_live_settings(settings)
    dataset, plan, archive = _read_verified_archive(frozen_plan, history_dir)
    isolation = inspect_historical_resources(history_dir)
    identity = _identity(dataset, archive, _committed_head(), isolation)
    return await _execute_continuation(dataset, plan, archive, identity, Path.home() / ".shoppilot-evals", settings)
