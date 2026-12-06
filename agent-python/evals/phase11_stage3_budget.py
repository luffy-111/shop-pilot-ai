"""正式联验和语义诊断共用的本地 Stage 3 请求账本。"""

import json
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
    def __init__(self, path: Path = LEDGER_PATH, *, history_path: Path = HISTORY_PATH,
                 archive_root: Path = ARCHIVE_ROOT, clock=time.time):
        self.path = path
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
        if type(slots) is not int or not 0 <= slots <= MAX_REQUESTS:
            raise ValueError("Invalid Stage 3 request reservation")
        hold_id = str(uuid4())
        with self._write() as db:
            self._recover(db)
            unspent = db.execute(f"""SELECT COALESCE(SUM(h.slots - (SELECT COUNT(*) FROM provider_attempts a
                WHERE a.hold_id=h.id AND a.state IN ({_CHARGED}))),0) FROM capacity_holds h WHERE h.state='ACTIVE'""").fetchone()[0]
            available = MAX_REQUESTS - self._total(db) - unspent
            if available <= 0 or slots > available:
                raise BudgetError("Stage 3 Provider request capacity unavailable")
            db.execute("INSERT INTO capacity_holds VALUES (?, ?, ?, 'ACTIVE')", (hold_id, slots, self.clock() + HOLD_SECONDS))
        return hold_id

    def prepare(self, hold_id: str, stage: str) -> str:
        attempt = str(uuid4())
        with self._write() as db:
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
            if self._total(db) >= MAX_REQUESTS:
                raise BudgetError("Stage 3 Provider request limit reached")
            updated = db.execute("""UPDATE provider_attempts SET state='SENT' WHERE id=? AND state='PREPARED'
                AND hold_id IN (SELECT id FROM capacity_holds WHERE state='ACTIVE' AND expires_at>?)""",
                                 (attempt, self.clock())).rowcount
            if updated != 1:
                raise BudgetError("Stage 3 Provider Attempt cannot start")

    def finish(self, attempt: str, *, succeeded: bool) -> str:
        with self._write() as db:
            db.execute("""UPDATE provider_attempts SET state=CASE WHEN state='PREPARED' THEN 'NOT_SENT' ELSE ? END
                       WHERE id=? AND state IN ('PREPARED','SENT')""", ("SUCCEEDED" if succeeded else "FAILED_AFTER_SEND", attempt))
            return db.execute("SELECT state FROM provider_attempts WHERE id=?", (attempt,)).fetchone()[0]

    def release(self, hold_id: str) -> None:
        with self._write() as db:
            db.execute("UPDATE capacity_holds SET state='RELEASED' WHERE id=? AND state='ACTIVE'", (hold_id,))
            self._recover(db)


if __name__ == "__main__":
    print(Stage3Ledger().total())
