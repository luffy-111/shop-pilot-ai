"""正式联验和语义诊断共用的本地 Stage 3 请求账本。"""

import json
import argparse
import hashlib
import os
import re
import sqlite3
import time
from contextlib import closing, contextmanager
from pathlib import Path
from uuid import UUID, uuid4


MAX_REQUESTS = 60
ROOT = Path(__file__).resolve().parents[2]
LEDGER_PATH = ROOT / "runtime-data" / "phase11-stage3-provider.sqlite3"
HISTORY_PATH = Path(__file__).with_name("phase11_stage3_history.json")
ARCHIVE_ROOT = ROOT / "backend-java" / "target"
HOLD_SECONDS = 300
_CHARGED = "'SENT','SUCCEEDED','FAILED_AFTER_SEND'"
BATCH02_ID = "stage3-batch-02"
BATCH03_ID = "stage3-batch-03"
AUTHORIZED_BATCH_IDS = (BATCH02_ID, BATCH03_ID)
APPROVED_MODEL = "qwen3.7-plus"


class BudgetError(RuntimeError):
    pass


def _archive_rows(path: Path) -> tuple[list[dict], int | None]:
    try:
        lines = [line for line in path.read_text(encoding="utf-8").splitlines() if line.strip()]
    except (OSError, UnicodeError):
        return [], None
    rows = []
    for line in lines:
        try:
            row = json.loads(line)
        except ValueError:
            continue
        if isinstance(row, dict):
            rows.append(row)
    return rows, len(lines)


def _summary(path: Path) -> dict | None:
    try:
        data = json.loads(path.read_text(encoding="utf-8"))
    except (OSError, UnicodeError, ValueError):
        return None
    return data if isinstance(data, dict) else None


def _archived(root: Path) -> tuple[dict[str, int], dict[str, str]]:
    legacy: dict[str, int] = {}
    sent: dict[str, str] = {}
    for entry in sorted(root.glob("phase11-stage3-*")):
        if not entry.is_dir() and entry.suffix != ".jsonl":
            continue
        rows, physical_count = _archive_rows(entry / "provider-attempts.jsonl" if entry.is_dir() else entry)
        summary = None
        if entry.is_dir():
            summary = _summary(entry / "summary.json")
        else:
            summary = next((row for row in reversed(rows) if row.get("type") == "summary"), None)
        records = [row for row in rows if row.get("type") == "provider_attempt"]
        versioned = summary is not None and summary.get("provider_attempt_protocol") == 1
        if versioned:
            attempts = summary.get("provider_attempts", [])
            if not isinstance(attempts, list):
                raise BudgetError("Invalid archived Provider Attempt list")
            records.extend(attempts)
        ids = set()
        for record in records:
            try:
                attempt = str(UUID(record["attempt_id"]))
            except (KeyError, TypeError, ValueError, AttributeError) as error:
                raise BudgetError("Invalid archived Provider Attempt identity") from error
            if record.get("state") != "SENT" or not isinstance(record.get("stage"), str):
                raise BudgetError("Invalid archived Provider Attempt state")
            if sent.setdefault(attempt, record["stage"]) != record["stage"]:
                raise BudgetError("Conflicting archived Provider Attempt stage")
            ids.add(attempt)
        if versioned:
            count = summary.get("provider_requests" if entry.is_dir() else "provider_http_attempts")
            if type(count) is not int or not 0 <= count <= len(ids):
                raise BudgetError("Archived Provider Attempt identities are incomplete")
        if records or versioned:
            continue
        count = None  # 只有没有 Attempt ID 的旧归档使用已核对的历史计数。
        if entry.is_dir():
            reported = summary.get("provider_requests") if summary is not None else None
            if type(reported) is not int or reported < 0:
                reported = None
            count = max(physical_count, reported or 0) if physical_count is not None else reported
        else:
            count = summary.get("provider_http_attempts") if summary is not None else None
            if type(count) is not int or count < 0:
                count = None
        if count is not None:
            legacy[entry.name] = count
    return legacy, sent


def archived_requests(root: Path = ARCHIVE_ROOT) -> dict[str, int]:
    """对账时显示旧归档的批次计数。新版归档按 Attempt ID 导入。"""
    return _archived(root)[0]


def _declared_history(history: dict[str, object]) -> dict[str, int]:
    runs: dict[str, int] = {}
    for section in ("confirmed_without_archive", "archived_runs"):
        entries = history.get(section, {})
        if not isinstance(entries, dict):
            continue
        for run, count in entries.items():
            if isinstance(run, str) and type(count) is int and count >= 0:
                runs[run] = max(runs.get(run, 0), count)
    return runs


class Stage3Ledger:
    limit = MAX_REQUESTS

    def __init__(self, path: Path = LEDGER_PATH, *, history_path: Path = HISTORY_PATH,
                 archive_root: Path = ARCHIVE_ROOT, clock=time.time):
        self.path = path
        if path.resolve() == LEDGER_PATH.resolve():
            raise BudgetError("The first Stage 3 batch is frozen")
        self.clock = clock
        path.parent.mkdir(parents=True, exist_ok=True)
        history = json.loads(history_path.read_text(encoding="utf-8"))
        runs = _declared_history(history)
        # 账本或历史文件被重置时，已归档的真实请求仍然计入，避免静默漏计。
        legacy, sent = _archived(archive_root)
        confirmed = history.get("confirmed_attempts", {})
        if not isinstance(confirmed, dict):
            raise BudgetError("Invalid confirmed Provider Attempt list")
        for attempt, stage in confirmed.items():
            try:
                attempt = str(UUID(attempt))
            except ValueError as error:
                raise BudgetError("Invalid confirmed Provider Attempt identity") from error
            if not isinstance(stage, str) or sent.setdefault(attempt, stage) != stage:
                raise BudgetError("Conflicting confirmed Provider Attempt stage")
        for run, count in legacy.items():
            runs[run] = max(runs.get(run, 0), count)
        self.expected = sum(runs.values()) + len(sent)
        with self._write() as db:
            db.execute("""CREATE TABLE IF NOT EXISTS reservations (
                run_id TEXT NOT NULL, request_no INTEGER NOT NULL, stage TEXT NOT NULL,
                reserved_at TEXT NOT NULL DEFAULT CURRENT_TIMESTAMP, PRIMARY KEY (run_id, request_no)
            )""")
            db.executemany("INSERT OR IGNORE INTO reservations(run_id, request_no, stage) VALUES (?, ?, ?)", (
                (run, number, "archived") for run, count in runs.items() for number in range(1, count + 1)
            ))
            db.execute("""CREATE TABLE IF NOT EXISTS capacity_holds (
                id TEXT PRIMARY KEY, slots INTEGER NOT NULL, expires_at REAL NOT NULL, state TEXT NOT NULL
            )""")
            db.execute("""CREATE TABLE IF NOT EXISTS provider_attempts (
                id TEXT PRIMARY KEY, hold_id TEXT, stage TEXT NOT NULL, state TEXT NOT NULL
            )""")
            for attempt, stage in sent.items():
                existing = db.execute("SELECT stage FROM provider_attempts WHERE id=?", (attempt,)).fetchone()
                if existing is not None and existing[0] != stage:
                    raise BudgetError("Archived Provider Attempt conflicts with the ledger")
            db.executemany("""INSERT INTO provider_attempts VALUES (?, NULL, ?, 'SENT')
                ON CONFLICT(id) DO UPDATE SET state = 'SENT' WHERE state IN ('PREPARED','NOT_SENT')""", sent.items())
            self._recover(db)
        if self.total() < self.expected:
            raise BudgetError("Stage 3 Provider ledger is below archived history")

    def _connect(self):
        return sqlite3.connect(self.path)

    @contextmanager
    def _write(self):
        with closing(self._connect()) as db, db:
            db.execute("BEGIN IMMEDIATE")
            yield db

    @staticmethod
    def _total(db):
        return db.execute(f"""SELECT (SELECT COUNT(*) FROM reservations) +
                          (SELECT COUNT(*) FROM provider_attempts WHERE state IN ({_CHARGED}))""").fetchone()[0]

    def total(self):
        with closing(self._connect()) as db:
            return self._total(db)

    def _recover(self, db):
        db.execute("UPDATE capacity_holds SET state='EXPIRED' WHERE state='ACTIVE' AND expires_at <= ?", (self.clock(),))
        db.execute("""UPDATE provider_attempts SET state='NOT_SENT' WHERE state='PREPARED'
                      AND hold_id IN (SELECT id FROM capacity_holds WHERE state!='ACTIVE')""")

    def hold(self, slots: int) -> str:
        if type(slots) is not int or not 0 <= slots <= self.limit:
            raise ValueError("Invalid Stage 3 request reservation")
        hold_id = str(uuid4())
        with self._write() as db:
            self._recover(db)
            unspent = db.execute(f"""SELECT COALESCE(SUM(h.slots - (SELECT COUNT(*) FROM provider_attempts a
                WHERE a.hold_id=h.id AND a.state IN ({_CHARGED}))),0) FROM capacity_holds h WHERE h.state='ACTIVE'""").fetchone()[0]
            available = self.limit - self._total(db) - unspent
            if available <= 0 or slots > available:
                raise BudgetError("Stage 3 Provider request capacity unavailable")
            db.execute("INSERT INTO capacity_holds VALUES (?, ?, ?, 'ACTIVE')", (hold_id, slots, self.clock() + HOLD_SECONDS))
            self._bind_hold(db, hold_id)
        return hold_id

    def _bind_hold(self, db, hold_id):
        pass

    def _assert_hold_owner(self, db, hold_id):
        pass

    def prepare(self, hold_id: str, stage: str) -> str:
        attempt = str(uuid4())
        with self._write() as db:
            self._assert_hold_owner(db, hold_id)
            limit = db.execute("SELECT slots FROM capacity_holds WHERE id=? AND state='ACTIVE' AND expires_at>?",
                               (hold_id, self.clock())).fetchone()
            count = db.execute("SELECT COUNT(*) FROM provider_attempts WHERE hold_id=? AND state!='NOT_SENT'", (hold_id,)).fetchone()[0]
            if limit is None or count >= limit[0]:
                raise BudgetError("Stage 3 request reservation unavailable")
            db.execute("INSERT INTO provider_attempts VALUES (?, ?, ?, 'PREPARED')", (attempt, hold_id, stage))
        return attempt

    def sent(self, attempt: str) -> None:
        # 在 HTTP 写头开始前执行。中断发生在该边界之后时，按可能已发出计费。
        with self._write() as db:
            row = db.execute("SELECT hold_id FROM provider_attempts WHERE id=?", (attempt,)).fetchone()
            self._assert_hold_owner(db, row[0] if row else None)
            if self._total(db) >= self.limit:
                raise BudgetError("Stage 3 Provider request limit reached")
            updated = db.execute("""UPDATE provider_attempts SET state='SENT' WHERE id=? AND state='PREPARED'
                AND hold_id IN (SELECT id FROM capacity_holds WHERE state='ACTIVE' AND expires_at>?)""",
                                 (attempt, self.clock())).rowcount
            if updated != 1:
                raise BudgetError("Stage 3 Provider Attempt cannot start")

    def finish(self, attempt: str, *, succeeded: bool) -> str:
        with self._write() as db:
            row = db.execute("SELECT hold_id FROM provider_attempts WHERE id=?", (attempt,)).fetchone()
            self._assert_hold_owner(db, row[0] if row else None)
            db.execute("""UPDATE provider_attempts SET state=CASE WHEN state='PREPARED' THEN 'NOT_SENT' ELSE ? END
                       WHERE id=? AND state IN ('PREPARED','SENT')""", ("SUCCEEDED" if succeeded else "FAILED_AFTER_SEND", attempt))
            return db.execute("SELECT state FROM provider_attempts WHERE id=?", (attempt,)).fetchone()[0]

    def release(self, hold_id: str) -> None:
        with self._write() as db:
            self._assert_hold_owner(db, hold_id)
            db.execute("UPDATE capacity_holds SET state='RELEASED' WHERE id=? AND state='ACTIVE'", (hold_id,))
            self._recover(db)


def _strict_object(pairs):
    result = {}
    for key, value in pairs:
        if key in result:
            raise BudgetError("Duplicate Stage 3 JSON key")
        result[key] = value
    return result


def _canonical_uuid(value):
    try:
        return isinstance(value, str) and str(UUID(value)) == value
    except ValueError:
        return False


class AuthorizedBatchLedger(Stage3Ledger):
    """以授权批次独立建账。归档只核验，不导入或退还额度。"""

    def __init__(self, authorization: Path, approved_sha256: str, *, run_id=None, initialize=False,
                 path=None, archive_root=None, clock=time.time):
        data = authorization.read_bytes()
        digest = hashlib.sha256(data).hexdigest()
        if not re.fullmatch(r"[0-9a-f]{64}", approved_sha256) or digest != approved_sha256:
            raise BudgetError("Stage 3 batch authorization digest mismatch")
        grant = json.loads(data, object_pairs_hook=_strict_object)
        if (not isinstance(grant, dict) or grant.get("batch_id") not in AUTHORIZED_BATCH_IDS
                or type(grant.get("max_requests")) is not int
                or not 1 <= grant["max_requests"] <= MAX_REQUESTS or not isinstance(grant.get("approval_ref"), str)
                or not re.fullmatch(r"[A-Za-z0-9._-]{1,80}", grant["approval_ref"])):
            raise BudgetError("Invalid Stage 3 batch authorization")
        self.batch_id = grant["batch_id"]
        fields = {"batch_id", "max_requests", "approval_ref"}
        if self.batch_id == BATCH03_ID:
            fields.add("model")
            if grant.get("model") != APPROVED_MODEL or grant["max_requests"] != MAX_REQUESTS:
                raise BudgetError("Stage 3 Batch 03 requires the approved model and full request limit")
        if set(grant) != fields:
            raise BudgetError("Invalid Stage 3 batch authorization fields")
        path = path if path is not None else self._batch_path(self.batch_id)
        archive_root = archive_root if archive_root is not None else ARCHIVE_ROOT / self.batch_id
        database, archives = path.resolve(), archive_root.resolve()
        if (database == LEDGER_PATH.resolve() or archives == ARCHIVE_ROOT.resolve()
                or any(database == self._batch_path(batch).resolve() or archives == (ARCHIVE_ROOT / batch).resolve()
                       for batch in AUTHORIZED_BATCH_IDS if batch != self.batch_id)):
            raise BudgetError("Stage 3 batch storage must be separate")
        if run_id is not None and not _canonical_uuid(run_id):
            raise BudgetError("Invalid Stage 3 run identity")
        self.path, self.archive_root, self.clock, self.run_id = path, archive_root, clock, run_id
        self.limit = grant["max_requests"]
        identity = (self.batch_id, digest, self.limit)
        marker = path.with_suffix(".initialized")
        if initialize:
            path.parent.mkdir(parents=True, exist_ok=True)
            if path.exists() or (archive_root.exists() and any(archive_root.iterdir())):
                raise BudgetError("Stage 3 batch already has durable evidence")
            # 先写一次性标记。中途退出须人工核对，不能自动初始化重置余额。
            with marker.open("x", encoding="ascii") as handle:
                handle.write(digest + "\n")
                handle.flush()
                os.fsync(handle.fileno())
            with closing(sqlite3.connect(path)) as db, db:
                db.executescript("""
                    CREATE TABLE batch_identity (id TEXT PRIMARY KEY, digest TEXT NOT NULL, request_limit INTEGER NOT NULL);
                    CREATE TABLE runs (id TEXT PRIMARY KEY);
                    CREATE TABLE capacity_holds (
                        id TEXT PRIMARY KEY, slots INTEGER NOT NULL, expires_at REAL NOT NULL, state TEXT NOT NULL);
                    CREATE TABLE run_holds (id TEXT PRIMARY KEY, run_id TEXT NOT NULL);
                    CREATE TABLE provider_attempts (id TEXT PRIMARY KEY, hold_id TEXT, stage TEXT NOT NULL, state TEXT NOT NULL);
                    """)
                db.execute("INSERT INTO batch_identity VALUES (?, ?, ?)", identity)
        if not path.is_file() or not marker.is_file() or marker.read_text(encoding="ascii").strip() != digest:
            raise BudgetError("Stage 3 batch ledger unavailable; do not reinitialize")
        with closing(self._connect()) as db:
            if db.execute("SELECT * FROM batch_identity").fetchall() != [identity]:
                raise BudgetError("Stage 3 batch authorization differs from the provisioned ledger")

    @staticmethod
    def _batch_path(batch_id):
        return ROOT / "runtime-data" / f"phase11-{batch_id}.sqlite3"

    def _connect(self):
        # mode=rw 禁止余额库缺失时自动建空库。
        return sqlite3.connect(self.path.resolve().as_uri() + "?mode=rw", uri=True)

    @staticmethod
    def _total(db):
        return db.execute(f"SELECT COUNT(*) FROM provider_attempts WHERE state IN ({_CHARGED})").fetchone()[0]

    def register_run(self):
        if self.run_id is None:
            raise BudgetError("Stage 3 dispatch requires a run identity")
        try:
            with self._write() as db:
                db.execute("INSERT INTO runs VALUES (?)", (self.run_id,))
        except sqlite3.IntegrityError as error:
            raise BudgetError("Stage 3 run identity already used") from error

    def _bind_hold(self, db, hold_id):
        if db.execute("SELECT 1 FROM runs WHERE id=?", (self.run_id,)).fetchone() is None:
            raise BudgetError("Stage 3 dispatch requires a registered run")
        db.execute("INSERT INTO run_holds VALUES (?, ?)", (hold_id, self.run_id))

    def _assert_hold_owner(self, db, hold_id):
        if self.run_id is None or db.execute("SELECT run_id FROM run_holds WHERE id=?", (hold_id,)).fetchone() != (self.run_id,):
            raise BudgetError("Stage 3 reservation does not belong to this run")

    def balance(self):
        return self._balance(self.total())

    def _balance(self, spent):
        return {"batch_id": self.batch_id, "batch_limit": self.limit, "spent": spent, "remaining": self.limit - spent}

    def audit(self):
        with closing(self._connect()) as db:
            db.execute("BEGIN")
            charged = {attempt: (run, stage) for attempt, run, stage in db.execute(
                f"""SELECT a.id, h.run_id, a.stage FROM provider_attempts a LEFT JOIN run_holds h ON h.id=a.hold_id
                    WHERE a.state IN ({_CHARGED})""")}
            runs = {row[0] for row in db.execute("SELECT id FROM runs")}
        expected_by_run = {}
        for attempt, (run, _) in charged.items():
            expected_by_run.setdefault(run, set()).add(attempt)
        found = {}
        for directory in sorted(self.archive_root.iterdir()) if self.archive_root.exists() else ():
            if not directory.is_dir():
                raise BudgetError("Unexpected Stage 3 batch archive entry")
            summary_path, journal_path = directory / "summary.json", directory / "provider-attempts.jsonl"
            if not summary_path.exists() and not journal_path.exists():
                continue
            if not journal_path.is_file():
                raise BudgetError("Stage 3 batch archive journal missing")
            journal = [json.loads(line, object_pairs_hook=_strict_object)
                       for line in journal_path.read_text(encoding="utf-8").splitlines()]
            ids = set()
            for row in journal:
                if (not isinstance(row, dict) or row.get("batch_id") != self.batch_id
                        or row.get("batch_limit") != self.limit
                        or row.get("type") != "provider_attempt" or row.get("state") != "SENT"
                        or not _canonical_uuid(row.get("attempt_id")) or row["attempt_id"] in ids):
                    raise BudgetError("Invalid or mixed Stage 3 batch journal")
                attempt = row["attempt_id"]
                if charged.get(attempt) != (row.get("run_id"), row.get("stage")):
                    raise BudgetError("Stage 3 Provider Attempt differs from its ledger")
                ids.add(attempt)
            if ids and not summary_path.is_file():
                raise BudgetError("Stage 3 batch archive summary missing")
            if summary_path.is_file():
                summary = json.loads(summary_path.read_text(encoding="utf-8"), object_pairs_hook=_strict_object)
                if (not isinstance(summary, dict) or summary.get("batch_id") != self.batch_id
                        or type(summary.get("batch_limit")) is not int or summary["batch_limit"] != self.limit
                        or not _canonical_uuid(summary.get("run_id")) or summary["run_id"] not in runs
                        or ids != expected_by_run.get(summary["run_id"], set())
                        or type(summary.get("provider_requests")) is not int or summary["provider_requests"] != len(ids)
                        or not isinstance(summary.get("provider_attempts"), list)
                        or len(summary["provider_attempts"]) != len(ids)
                        or any(not isinstance(row, dict) or not _canonical_uuid(row.get("attempt_id"))
                               for row in summary["provider_attempts"])
                        or {row.get("attempt_id") for row in summary["provider_attempts"]} != ids
                        or any(row.get("batch_id") != self.batch_id or row.get("batch_limit") != self.limit
                               or row.get("run_id") != summary["run_id"]
                               or charged.get(row.get("attempt_id")) != (summary["run_id"], row.get("stage"))
                               or row.get("type") != "provider_attempt" or row.get("state") != "SENT"
                               for row in summary["provider_attempts"])):
                    raise BudgetError("Stage 3 batch summary differs from its journal or ledger")
            found.update((attempt, charged[attempt]) for attempt in ids)
        if found != charged:
            raise BudgetError("Stage 3 charged requests are missing from the archives")
        return self._balance(len(charged))


def first_batch_audit():
    history = json.loads(HISTORY_PATH.read_text(encoding="utf-8"))
    legacy, attempts = _archived(ARCHIVE_ROOT)
    if legacy != history["archived_runs"] or attempts != history["confirmed_attempts"]:
        raise BudgetError("First Stage 3 batch archives differ from frozen history")
    if any(LEDGER_PATH.parent.glob(LEDGER_PATH.name + "-*")) or not LEDGER_PATH.is_file():
        raise BudgetError("First Stage 3 batch requires a quiescent read-only ledger")
    with closing(sqlite3.connect(LEDGER_PATH.as_uri() + "?mode=ro&immutable=1", uri=True)) as db:
        stored = dict(db.execute(f"SELECT id, stage FROM provider_attempts WHERE state IN ({_CHARGED})"))
        legacy_runs = dict(db.execute("SELECT run_id, COUNT(*) FROM reservations GROUP BY run_id"))
        expected = {run: count for run, count in _declared_history(history).items() if count}
        active = db.execute("SELECT COUNT(*) FROM capacity_holds WHERE state='ACTIVE'").fetchone()[0]
        if legacy_runs != expected or stored != attempts or sum(expected.values()) + len(attempts) != 59 or active:
            raise BudgetError("First Stage 3 batch differs from its frozen 59 requests")
    return {"batch_id": "stage3-batch-01", "batch_limit": 60, "spent": 59, "remaining": 1}


if __name__ == "__main__":
    parser = argparse.ArgumentParser()
    parser.add_argument("--authorization", type=Path)
    parser.add_argument("--approved-sha256")
    parser.add_argument("--initialize", action="store_true")
    args = parser.parse_args()
    if args.authorization is None:
        if args.approved_sha256 or args.initialize:
            parser.error("Stage 3 batch authorization is required")
        print(json.dumps(first_batch_audit()))
    else:
        first_batch_audit()
        ledger = AuthorizedBatchLedger(args.authorization, args.approved_sha256 or "", initialize=args.initialize)
        try:
            print(json.dumps(ledger.audit()))
        except (BudgetError, OSError, ValueError, sqlite3.Error):
            print(json.dumps({**ledger.balance(), "archive_verified": False}), flush=True)
            raise
