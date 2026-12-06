"""Stage 3 请求账本必须按真实归档自愈，不能因本地库被重置而少计。"""

import json
import subprocess
import sys
from concurrent.futures import ThreadPoolExecutor
from pathlib import Path
from threading import Barrier

import pytest

from evals.phase11_stage3_budget import HISTORY_PATH, HOLD_SECONDS, BudgetError, Stage3Ledger, archived_requests


def _write(path: Path, text: str) -> None:
    path.parent.mkdir(parents=True, exist_ok=True)
    path.write_text(text, encoding="utf-8")


def test_ledger_counts_archived_runs_missing_from_the_history_file(tmp_path):
    history = tmp_path / "history.json"
    history.write_text(json.dumps({
        "archived_runs": {"phase11-stage3-known": 2},
        "confirmed_without_archive": {"initial-five-layer-semantic-diagnosis": 5},
    }), encoding="utf-8")
    archives = tmp_path / "target"
    attempts = archives / "phase11-stage3-new" / "provider-attempts.jsonl"
    _write(attempts, "\n".join(json.dumps({"request": index, "stage": "INTERPRET"})
                               for index in (1, 2, 3)) + "\n")
    pair = archives / "phase11-stage3-pair.jsonl"
    _write(pair, json.dumps({"layer": 4}) + "\n" + json.dumps({
        "type": "summary", "provider_http_attempts": 2,
    }) + "\n")

    assert archived_requests(archives) == {"phase11-stage3-new": 3, "phase11-stage3-pair.jsonl": 2}
    ledger = Stage3Ledger(tmp_path / "ledger.sqlite3", history_path=history, archive_root=archives)
    assert ledger.expected == 12
    assert ledger.total() == 12
    # 重复启动不重复计入。
    assert Stage3Ledger(tmp_path / "ledger.sqlite3", history_path=history, archive_root=archives).total() == 12


def _ledger(tmp_path, spent=0, *, clock=None):
    history = tmp_path / "history.json"
    _write(history, json.dumps({"archived_runs": {"phase11-stage3-known": spent}}))
    timing = {"clock": clock} if clock is not None else {}
    return Stage3Ledger(tmp_path / "ledger.sqlite3", history_path=history, archive_root=tmp_path / "target", **timing)


def test_concurrent_entries_cannot_take_each_others_reserved_turn_budget(tmp_path):
    formal, diagnostic = (_ledger(tmp_path, 56) for _ in range(2))
    barrier = Barrier(2)

    def claim(ledger):
        barrier.wait(timeout=5)
        try:
            return ledger.hold(4)
        except BudgetError:
            return None

    with ThreadPoolExecutor(max_workers=2) as pool:
        holds = list(pool.map(claim, (formal, diagnostic)))
    assert sum(hold is not None for hold in holds) == 1
    winner = next(hold for hold in holds if hold is not None)
    with pytest.raises(BudgetError, match="capacity unavailable"):
        diagnostic.hold(1)
    formal.release(winner)
    assert diagnostic.hold(4)


def test_multiple_entries_send_concurrently_without_exceeding_sixty(tmp_path):
    formal, diagnostic = (_ledger(tmp_path, 54) for _ in range(2))
    holds = formal.hold(4), diagnostic.hold(2)
    attempts = [(formal, formal.prepare(holds[0], "AGENT")) for _ in range(4)]
    attempts += [(diagnostic, diagnostic.prepare(holds[1], "REVIEW")) for _ in range(2)]
    barrier = Barrier(len(attempts))

    def send(entry):
        ledger, attempt = entry
        barrier.wait(timeout=5)
        ledger.sent(attempt)
        return ledger.finish(attempt, succeeded=True)

    with pytest.raises(BudgetError, match="reservation unavailable"):
        formal.prepare(holds[0], "AGENT")
    with ThreadPoolExecutor(max_workers=len(attempts)) as pool:
        assert list(pool.map(send, attempts)) == ["SUCCEEDED"] * 6
    assert formal.total() == diagnostic.total() == 60
    with pytest.raises(BudgetError, match="capacity unavailable"):
        diagnostic.hold(0)


def test_attempt_is_deduplicated_across_reports_and_recovered_by_id(tmp_path):
    ledger = _ledger(tmp_path, 46)
    hold = ledger.hold(2)
    attempt = ledger.prepare(hold, "REVIEW")
    ledger.sent(attempt)
    row = json.dumps({"type": "provider_attempt", "attempt_id": attempt, "state": "SENT", "stage": "REVIEW"})
    target = tmp_path / "target"
    _write(target / "phase11-stage3-pair-copy.jsonl", row + "\n" + json.dumps({
        "type": "summary", "provider_attempt_protocol": 1, "provider_http_attempts": 1,
        "provider_attempts": [json.loads(row)],
    }) + "\n")
    _write(target / "phase11-stage3-run" / "provider-attempts.jsonl", row + "\n")
    _write(target / "phase11-stage3-summary-only" / "summary.json", json.dumps({
        "provider_attempt_protocol": 1, "provider_requests": 1, "provider_attempts": [json.loads(row)],
    }, indent=2))
    assert _ledger(tmp_path, 46).total() == 47
    restored = Stage3Ledger(tmp_path / "restored.sqlite3", history_path=tmp_path / "history.json", archive_root=target)
    assert restored.total() == 47
    with pytest.raises(BudgetError, match="cannot start"):
        restored.sent(attempt)


def test_checkout_preserves_confirmed_attempts_and_deduplicates_returning_archive(tmp_path):
    archives = tmp_path / "target"
    ledger_path = tmp_path / "ledger.sqlite3"
    ledger = Stage3Ledger(ledger_path, archive_root=archives)
    confirmed = json.loads(HISTORY_PATH.read_text(encoding="utf-8"))["confirmed_attempts"]
    attempt, stage = next(iter(confirmed.items()))
    expected = ledger.total()
    assert expected >= 59
    with pytest.raises(BudgetError, match="capacity unavailable"):
        ledger.hold(2)

    row = {"type": "provider_attempt", "attempt_id": attempt, "state": "SENT", "stage": stage}
    _write(archives / "phase11-stage3-returned" / "provider-attempts.jsonl", json.dumps(row) + "\n")
    assert Stage3Ledger(ledger_path, archive_root=archives).total() == expected


def test_process_abort_recovers_unsent_capacity_and_keeps_suspect_wire_attempt(tmp_path):
    _ledger(tmp_path, 57, clock=lambda: 0)
    command = """
import json, os, sys
from pathlib import Path
from evals.phase11_stage3_budget import Stage3Ledger
root = Path(sys.argv[1])
ledger = Stage3Ledger(root / 'ledger.sqlite3', history_path=root / 'history.json', archive_root=root / 'target', clock=lambda: 0)
hold = ledger.hold(3)
sent = ledger.prepare(hold, 'INTERPRET')
prepared = ledger.prepare(hold, 'REVIEW')
ledger.sent(sent)
print(json.dumps({'sent': sent, 'prepared': prepared}), flush=True)
os._exit(7)
"""
    process = subprocess.run([sys.executable, "-B", "-c", command, str(tmp_path)], capture_output=True, timeout=10)
    assert process.returncode == 7
    attempts = json.loads(process.stdout)
    with pytest.raises(BudgetError, match="capacity unavailable"):
        _ledger(tmp_path, 57, clock=lambda: 1).hold(1)
    recovered = _ledger(tmp_path, 57, clock=lambda: HOLD_SECONDS + 1)
    assert recovered.total() == 58 and recovered.hold(2)
    with pytest.raises(BudgetError, match="cannot start"):
        recovered.sent(attempts["prepared"])
    assert recovered.finish(attempts["prepared"], succeeded=False) == "NOT_SENT"
    assert recovered.total() == 58


def test_failure_before_send_releases_capacity_but_timeout_after_send_keeps_charge(tmp_path):
    ledger = _ledger(tmp_path, 59)
    hold = ledger.hold(1)
    early = ledger.prepare(hold, "INTERPRET")
    assert ledger.finish(early, succeeded=False) == "NOT_SENT" and ledger.total() == 59
    timed_out = ledger.prepare(hold, "INTERPRET")
    ledger.sent(timed_out)
    assert ledger.finish(timed_out, succeeded=False) == "FAILED_AFTER_SEND"
    ledger.release(hold)
    assert ledger.total() == 60


def test_ledger_rejects_a_database_that_falls_below_archived_history(tmp_path, monkeypatch):
    history = tmp_path / "history.json"
    history.write_text(json.dumps({"archived_runs": {"phase11-stage3-known": 2}}), encoding="utf-8")
    archives = tmp_path / "target"
    archives.mkdir()
    # 模拟 MySQL/文件系统之外的重置或只读故障：账本读回 0，但归档仍有 2 次。
    monkeypatch.setattr(Stage3Ledger, "total", lambda self: 0)
    with pytest.raises(BudgetError, match="below archived history"):
        Stage3Ledger(tmp_path / "ledger.sqlite3", history_path=history, archive_root=archives)


def test_incomplete_versioned_archive_cannot_silently_reduce_the_ledger(tmp_path):
    _write(tmp_path / "target" / "phase11-stage3-no-identities" / "summary.json", json.dumps({
        "provider_attempt_protocol": 1, "provider_requests": 2, "provider_attempts": [],
    }))
    with pytest.raises(BudgetError, match="identities are incomplete"):
        _ledger(tmp_path)
