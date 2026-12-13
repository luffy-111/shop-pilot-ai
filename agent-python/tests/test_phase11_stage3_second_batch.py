import hashlib
import json
import shutil
import subprocess
import sys
import time
from concurrent.futures import ThreadPoolExecutor
from pathlib import Path
from uuid import uuid4

import pytest

from evals import phase11_stage3_budget as budgets
from evals.phase11_stage3_budget import (
    APPROVED_MODEL, BATCH02_ID, BATCH03_ID, HOLD_SECONDS, AuthorizedBatchLedger, BudgetError, Stage3Ledger, first_batch_audit,
)


def authorization(root, limit=60, *, batch_id=BATCH02_ID, changes=None):
    path = root / ("authorization.json" if batch_id == BATCH02_ID else f"{batch_id}-authorization.json")
    grant = {"batch_id": batch_id, "max_requests": limit, "approval_ref": "offline-fixture"}
    if batch_id == BATCH03_ID:
        grant["model"] = APPROVED_MODEL
    raw = json.dumps({**grant, **(changes or {})}).encode()
    path.write_bytes(raw)
    return path, hashlib.sha256(raw).hexdigest()


def ledger(root, grant, *, initialize=False, run_id=None, clock=None):
    return AuthorizedBatchLedger(*grant, initialize=initialize, run_id=run_id, path=root / "batch.sqlite3",
                             archive_root=root / "reports", **({} if clock is None else {"clock": clock}))


def archive(owner, ids, *, destination=None):
    target = owner.archive_root / (destination or owner.run_id)
    target.mkdir(parents=True)
    calls = [{"type": "provider_attempt", "batch_id": owner.batch_id, "batch_limit": owner.limit, "run_id": owner.run_id,
              "attempt_id": attempt, "state": "SENT", "stage": "INTERPRET"} for attempt in ids]
    (target / "provider-attempts.jsonl").write_text("".join(json.dumps(x) + "\n" for x in calls), encoding="utf-8")
    summary = {"batch_id": owner.batch_id, "run_id": owner.run_id, "batch_limit": owner.limit,
               "provider_requests": len(ids), "provider_attempts": calls}
    (target / "summary.json").write_text(json.dumps(summary), encoding="utf-8")
    return target


def test_explicit_authorization_provisions_only_once_and_never_recreates_missing_sqlite(tmp_path):
    grant = authorization(tmp_path)
    with pytest.raises(BudgetError, match="unavailable"):
        ledger(tmp_path, grant)
    with pytest.raises(BudgetError, match="digest mismatch"):
        ledger(tmp_path, (grant[0], "0" * 64), initialize=True)
    assert ledger(tmp_path, grant, initialize=True).audit()["remaining"] == 60
    with pytest.raises(BudgetError, match="durable evidence"):
        ledger(tmp_path, grant, initialize=True)
    (tmp_path / "batch.sqlite3").unlink()
    with pytest.raises(BudgetError, match="unavailable"):
        ledger(tmp_path, grant)
    with pytest.raises(FileExistsError):
        ledger(tmp_path, grant, initialize=True)


def _snapshot_directory(path: Path) -> dict[str, tuple[int, int]] | None:
    """记录目录快照，用于核对测试不会创建或修改仓库 runtime-data。"""
    if not path.exists():
        return None
    snapshot: dict[str, tuple[int, int]] = {}
    for item in sorted(path.rglob("*")):
        if item.is_file():
            stat = item.stat()
            snapshot[item.relative_to(path).as_posix()] = (stat.st_size, stat.st_mtime_ns)
    return snapshot


def _provision_isolated_first_batch(root: Path, monkeypatch) -> tuple[Stage3Ledger, Path, Path]:
    """在临时目录构建完整的第一批 59 次请求归档、历史与静默账本，完全隔离本机 runtime-data。"""
    old_archives = root / "legacy"
    legacy_dir = old_archives / "phase11-stage3-legacy-fixture"
    legacy_dir.mkdir(parents=True)
    (legacy_dir / "summary.json").write_text(json.dumps({"provider_requests": 42}), encoding="utf-8")

    attempt_dir = old_archives / "phase11-stage3-attempts-fixture"
    attempt_dir.mkdir(parents=True)
    stages = ("INTERPRET", "REVIEW", "AGENT")
    attempt_map = {str(uuid4()): stages[i % len(stages)] for i in range(12)}
    attempt_rows = [
        {"type": "provider_attempt", "attempt_id": aid, "state": "SENT", "stage": stage}
        for aid, stage in attempt_map.items()
    ]
    (attempt_dir / "provider-attempts.jsonl").write_text(
        "".join(json.dumps(row) + "\n" for row in attempt_rows), encoding="utf-8",
    )
    (attempt_dir / "summary.json").write_text(
        json.dumps({
            "provider_attempt_protocol": 1,
            "provider_requests": len(attempt_rows),
            "provider_attempts": attempt_rows,
        }),
        encoding="utf-8",
    )

    history = root / "first.json"
    history.write_text(
        json.dumps({
            "archived_runs": {legacy_dir.name: 42},
            "confirmed_without_archive": {"old": 5},
            "confirmed_attempts": attempt_map,
        }),
        encoding="utf-8",
    )
    first_ledger_path = root / "first.sqlite3"
    old = Stage3Ledger(first_ledger_path, history_path=history, archive_root=old_archives)
    monkeypatch.setattr(budgets, "ROOT", root)
    monkeypatch.setattr(budgets, "LEDGER_PATH", first_ledger_path)
    monkeypatch.setattr(budgets, "HISTORY_PATH", history)
    monkeypatch.setattr(budgets, "ARCHIVE_ROOT", old_archives)
    return old, history, old_archives


def test_legacy_59_and_second_batch_balances_are_independent(tmp_path, monkeypatch):
    repo_runtime_data = budgets.ROOT / "runtime-data"
    runtime_before = _snapshot_directory(repo_runtime_data)
    old, history, old_archives = _provision_isolated_first_batch(tmp_path, monkeypatch)
    before = old.path.read_bytes()
    grant = authorization(tmp_path)
    new = ledger(tmp_path, grant, initialize=True, run_id=str(uuid4()))
    new.register_run()
    hold = new.hold(60)
    attempt = new.prepare(hold, "INTERPRET")
    new.sent(attempt)
    archive(new, [attempt])
    assert new.audit()["remaining"] == 59 and old.total() == 59
    assert old.path.read_bytes() == before
    assert first_batch_audit() == {"batch_id": "stage3-batch-01", "batch_limit": 60, "spent": 59, "remaining": 1}

    # 校验 first_batch_audit 真正核对隔离归档与历史一致性，而非跳过审计。
    tampered = old_archives / "phase11-stage3-legacy-fixture" / "summary.json"
    tampered.write_text(json.dumps({"provider_requests": 41}), encoding="utf-8")
    with pytest.raises(BudgetError, match="differ from frozen history"):
        first_batch_audit()
    tampered.write_text(json.dumps({"provider_requests": 42}), encoding="utf-8")
    assert first_batch_audit()["spent"] == 59
    assert history.is_file() and _snapshot_directory(repo_runtime_data) == runtime_before


def test_repeat_send_and_reimport_do_not_change_balance(tmp_path):
    grant = authorization(tmp_path)
    one = ledger(tmp_path, grant, initialize=True, run_id=str(uuid4()))
    one.register_run()
    hold = one.hold(2)
    attempt = one.prepare(hold, "INTERPRET")
    one.sent(attempt)
    with pytest.raises(BudgetError, match="cannot start"):
        one.sent(attempt)
    with pytest.raises(BudgetError, match="already used"):
        one.register_run()
    archive(one, [attempt])
    archive(one, [attempt], destination="copy-renamed")
    assert ledger(tmp_path, grant).audit()["spent"] == 1


def test_another_run_cannot_send_or_release_a_foreign_reservation(tmp_path):
    grant = authorization(tmp_path)
    owner = ledger(tmp_path, grant, initialize=True, run_id=str(uuid4()))
    other = ledger(tmp_path, grant, run_id=str(uuid4()))
    owner.register_run()
    other.register_run()
    hold = owner.hold(60)
    attempt = owner.prepare(hold, "INTERPRET")
    for operation, value in ((other.prepare, hold), (other.release, hold), (other.sent, attempt)):
        with pytest.raises(BudgetError, match="does not belong"):
            operation(value, "REVIEW") if operation == other.prepare else operation(value)
    with pytest.raises(BudgetError, match="capacity unavailable"):
        other.hold(1)
    assert owner.total() == 0


@pytest.mark.parametrize("fault", ["missing", "bad-json", "foreign-batch", "missing-summary", "unknown-attempt", "duplicate"])
def test_bad_archives_fail_closed_without_refunding_sent_attempt(tmp_path, fault):
    grant = authorization(tmp_path)
    owner = ledger(tmp_path, grant, initialize=True, run_id=str(uuid4()))
    owner.register_run()
    hold = owner.hold(1)
    attempt = owner.prepare(hold, "INTERPRET")
    owner.sent(attempt)
    directory = archive(owner, [attempt])
    journal = directory / "provider-attempts.jsonl"
    original = journal.read_text(encoding="utf-8")
    if fault == "missing":
        directory.rename(tmp_path / "lost-archive")
    elif fault == "missing-summary":
        (directory / "summary.json").unlink()
    else:
        modified = {"bad-json": "{", "foreign-batch": original.replace(BATCH02_ID, BATCH03_ID),
                    "unknown-attempt": original.replace(attempt, str(uuid4())), "duplicate": original * 2}[fault]
        journal.write_text(modified, encoding="utf-8")
    reopened = ledger(tmp_path, grant)
    with pytest.raises((BudgetError, ValueError)):
        reopened.audit()
    assert reopened.total() == 1


def test_early_failure_releases_attempt_but_uncertain_send_timeout_does_not(tmp_path):
    grant = authorization(tmp_path, 1)
    owner = ledger(tmp_path, grant, initialize=True, run_id=str(uuid4()))
    owner.register_run()
    hold = owner.hold(1)
    assert owner.finish(owner.prepare(hold, "INTERPRET"), succeeded=False) == "NOT_SENT"
    late = owner.prepare(hold, "INTERPRET")
    owner.sent(late)
    assert owner.finish(late, succeeded=False) == "FAILED_AFTER_SEND"
    owner.release(hold)
    archive(owner, [late])
    assert owner.audit()["remaining"] == 0


def test_two_processes_contend_for_last_slot_and_crash_after_send_keeps_charge(tmp_path):
    grant = authorization(tmp_path)
    initial = ledger(tmp_path, grant, initialize=True, run_id=str(uuid4()), clock=lambda: 0)
    initial.register_run()
    hold = initial.hold(59)
    for _ in range(59):
        initial.sent(initial.prepare(hold, "INTERPRET"))
    initial.release(hold)
    command = """
import os, sys, time
from pathlib import Path
from uuid import uuid4
from evals.phase11_stage3_budget import AuthorizedBatchLedger, BudgetError
root = Path(sys.argv[1])
ledger = AuthorizedBatchLedger(root/'authorization.json', sys.argv[2], path=root/'batch.sqlite3',
    archive_root=root/'reports', run_id=str(uuid4()), clock=lambda: 0)
ledger.register_run()
(root / f"ready-{os.getpid()}").touch()
while not (root/'start').exists():
    time.sleep(.01)
try:
    hold = ledger.hold(1)
except BudgetError:
    print('BLOCKED', flush=True)
else:
    ledger.sent(ledger.prepare(hold, 'INTERPRET'))
    print('SENT', flush=True)
    os._exit(7)
"""
    processes = [subprocess.Popen([sys.executable, "-B", "-c", command, str(tmp_path), grant[1]],
                                  stdout=subprocess.PIPE, stderr=subprocess.PIPE, text=True) for _ in range(2)]
    deadline = time.monotonic() + 5
    while len(list(tmp_path.glob("ready-*"))) != 2 and time.monotonic() < deadline:
        time.sleep(.01)
    both_ready = len(list(tmp_path.glob("ready-*"))) == 2
    (tmp_path / "start").touch()
    with ThreadPoolExecutor(max_workers=2) as pool:
        results = list(pool.map(lambda process: process.communicate(timeout=10), processes))
    assert sorted(stdout.strip() for stdout, _ in results) == ["BLOCKED", "SENT"], results
    assert both_ready
    assert sorted(p.returncode for p in processes) == [0, 7]
    reopened = ledger(tmp_path, grant, run_id=str(uuid4()), clock=lambda: HOLD_SECONDS + 1)
    reopened.register_run()
    assert reopened.total() == 60
    with pytest.raises(BudgetError, match="capacity unavailable"):
        reopened.hold(1)
    with pytest.raises(BudgetError, match="missing from the archives"):
        reopened.audit()


def test_third_batch_uses_independent_storage_and_enforces_its_own_sixty_request_cap(tmp_path, monkeypatch):
    monkeypatch.setattr(budgets, "ROOT", tmp_path)
    monkeypatch.setattr(budgets, "ARCHIVE_ROOT", tmp_path / "target")
    second = AuthorizedBatchLedger(*authorization(tmp_path), initialize=True, run_id=str(uuid4()))
    second.register_run()
    hold = second.hold(4)
    sent = []
    for _ in range(4):
        attempt = second.prepare(hold, "INTERPRET")
        second.sent(attempt)
        sent.append(attempt)
    second.release(hold)
    second_run = archive(second, sent)
    before = [second.path.read_bytes(), (second_run / "provider-attempts.jsonl").read_bytes()]

    grant = authorization(tmp_path, batch_id=BATCH03_ID)
    third_path = tmp_path / "runtime-data" / "phase11-stage3-batch-03.sqlite3"
    with pytest.raises(BudgetError, match="unavailable"):
        AuthorizedBatchLedger(*grant)
    with pytest.raises(BudgetError, match="digest mismatch"):
        AuthorizedBatchLedger(grant[0], "0" * 64, initialize=True)
    assert not third_path.exists() and not third_path.with_suffix(".initialized").exists()
    for overrides in ({"path": second.path}, {"archive_root": second.archive_root}):
        with pytest.raises(BudgetError, match="storage must be separate"):
            AuthorizedBatchLedger(*grant, initialize=True, **overrides)

    third = AuthorizedBatchLedger(*grant, initialize=True, run_id=str(uuid4()))
    assert third.path == third_path and third.archive_root == tmp_path / "target" / BATCH03_ID
    assert third.audit() == {"batch_id": BATCH03_ID, "batch_limit": 60, "spent": 0, "remaining": 60}
    third.register_run()
    with pytest.raises(ValueError, match="Invalid Stage 3 request reservation"):
        third.hold(61)
    hold = third.hold(60)
    sent = []
    for _ in range(60):
        attempt = third.prepare(hold, "INTERPRET")
        third.sent(attempt)
        sent.append(attempt)
    third.release(hold)
    archive(third, sent)
    assert third.audit()["remaining"] == 0
    with pytest.raises(BudgetError, match="capacity unavailable"):
        third.hold(1)
    shutil.copytree(second_run, third.archive_root / second.run_id)
    with pytest.raises(BudgetError, match="mixed Stage 3 batch journal"):
        third.audit()
    assert third.total() == 60 and second.audit()["spent"] == 4
    assert [second.path.read_bytes(), (second_run / "provider-attempts.jsonl").read_bytes()] == before


@pytest.mark.parametrize("changes", [
    {"model": "unapproved"}, {"model": None}, {"max_requests": 59}, {"max_requests": 61},
    {"batch_id": "stage3-batch-04"},
])
def test_invalid_third_batch_authorizations_never_initialize(tmp_path, changes):
    grant = authorization(tmp_path, batch_id=BATCH03_ID, changes=changes)
    with pytest.raises(BudgetError, match="authorization|approved model"):
        ledger(tmp_path, grant, initialize=True)
    assert not (tmp_path / "batch.sqlite3").exists() and not (tmp_path / "batch.initialized").exists()


@pytest.mark.parametrize(("batch_id", "scope", "spent", "expected_limit"), [
    (BATCH03_ID, "full", "0", 60),
    (BATCH03_ID, "A1Semantic", "0", None),
    (BATCH03_ID, "full", "1", None),
    (BATCH02_ID, "full", "0", None),
])
def test_python_peer_binds_scope_budget_and_authorization_batch(tmp_path, monkeypatch, capsys,
                                                           batch_id, scope, spent, expected_limit):
    import phase11_qwen_eval_peer as peer
    from app.core.llm_settings import LLMSettings

    monkeypatch.setattr(budgets, "ROOT", tmp_path)
    monkeypatch.setattr(budgets, "ARCHIVE_ROOT", tmp_path / "target")
    monkeypatch.setattr(peer, "checked_settings", lambda: LLMSettings("offline-fixture", thinking_budget=96))
    monkeypatch.setattr(peer, "run", lambda **_: pytest.fail("Preflight must not start a Provider"))
    monkeypatch.setattr(sys, "argv", ["phase11_qwen_eval_peer.py", "--check-config"])
    grant = authorization(tmp_path, batch_id=BATCH03_ID)
    AuthorizedBatchLedger(*grant, initialize=True)
    run_id = str(uuid4())
    for key, value in {
        "BATCH_ID": batch_id, "SCOPE": scope, "PRIOR_REQUESTS": spent, "BATCH_LIMIT": "60", "RUN_ID": run_id,
        "AUTHORIZATION": str(grant[0]), "APPROVED_SHA256": grant[1],
    }.items():
        monkeypatch.setenv(f"SHOPPILOT_PHASE11_STAGE3_{key}", value)
    if expected_limit is None:
        with pytest.raises(SystemExit) as rejected:
            peer.main()
        assert rejected.value.code == 2
    else:
        peer.main()
        output = json.loads(capsys.readouterr().out)
        assert output["batch_id"] == BATCH03_ID and output["run_id"] == run_id
        assert output["max_provider_requests"] == expected_limit and output["model"] == APPROVED_MODEL
