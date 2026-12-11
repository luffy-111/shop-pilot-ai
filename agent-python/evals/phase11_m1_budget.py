"""Phase 11 Semantic Redesign M1 独立影子评估预算账本与授权校验。

与 Stage 3 Batch 01–03 完全隔离：独立 SQLite、独立初始化标记、独立归档目录、独立授权文件。
禁止跨批次借用额度；禁止无授权真实调用；超过 28 次硬上限一律拒绝。
"""

from __future__ import annotations

import argparse
from contextlib import closing, contextmanager
import hashlib
import json
import os
from pathlib import Path
import re
import sqlite3
import time
from uuid import UUID, uuid4

from app.semantics import trusted_context as legacy_tc
from app.semantics.output_format import (
    TURN_REVIEW_SCHEMA_NAME,
    TURN_SCHEMA_NAME,
    StructuredOutputMode,
    structured_response_format,
)
from app.semantics.typed_plan import typed_contract_hashes
from evals.phase11_stage3_budget import (
    ARCHIVE_ROOT as STAGE3_ARCHIVE_ROOT,
    AUTHORIZED_BATCH_IDS as STAGE3_BATCH_IDS,
    LEDGER_PATH as STAGE3_FIRST_LEDGER,
)

ROOT = Path(__file__).resolve().parents[2]
M1_EVALUATION_ID = "phase11-m1-shadow-04"
M1_BATCH_ID = "m1-shadow-04"
M1_APPROVED_MODEL = "qwen3.7-plus"
M1_THINKING_BUDGET = 96
M1_MAX_COMPLETION_TOKENS = 512
M1_REQUEST_TIMEOUT_SECONDS = 60
M1_MAX_REQUESTS = 28
M1_SAMPLE_COUNT = 7
HOLD_SECONDS = 300
_CHARGED = "'SENT','SUCCEEDED','FAILED_AFTER_SEND'"

M1_01_LEDGER_PATH = ROOT / "runtime-data" / "phase11-m1-shadow-01.sqlite3"
M1_01_ARCHIVE_ROOT = ROOT / "backend-java" / "target" / "phase11-m1-shadow-01"
M1_02_LEDGER_PATH = ROOT / "runtime-data" / "phase11-m1-shadow-02.sqlite3"
M1_02_ARCHIVE_ROOT = ROOT / "backend-java" / "target" / "phase11-m1-shadow-02"
M1_03_LEDGER_PATH = ROOT / "runtime-data" / "phase11-m1-shadow-03.sqlite3"
M1_03_ARCHIVE_ROOT = ROOT / "backend-java" / "target" / "phase11-m1-shadow-03"

FORMAL_AUTHORIZATION_PATH = ROOT / "runtime-data" / "phase11-m1-shadow-04-authorization.json"
FORMAL_LEDGER_PATH = ROOT / "runtime-data" / "phase11-m1-shadow-04.sqlite3"
FORMAL_ARCHIVE_ROOT = ROOT / "backend-java" / "target" / "phase11-m1-shadow-04"


class M1BudgetError(RuntimeError):
    """M1 预算、授权或对账失败。"""


def _canonical_json(value: object) -> str:
    return json.dumps(value, ensure_ascii=False, separators=(",", ":"), sort_keys=True)


def _strict_object(pairs: list[tuple[str, object]]) -> dict[str, object]:
    result: dict[str, object] = {}
    for key, value in pairs:
        if key in result:
            raise M1BudgetError("Duplicate M1 authorization JSON key")
        result[key] = value
    return result


def _canonical_uuid(value: object) -> bool:
    try:
        return isinstance(value, str) and str(UUID(value)) == value
    except ValueError:
        return False


def legacy_contract_hashes() -> dict[str, str]:
    """实时计算冻结 Legacy 契约（3 项 Prompt + 2 项严格 Schema）的 SHA-256 指纹。"""
    interpret_rf = structured_response_format(StructuredOutputMode.JSON_SCHEMA, TURN_SCHEMA_NAME)
    review_rf = structured_response_format(StructuredOutputMode.JSON_SCHEMA, TURN_REVIEW_SCHEMA_NAME)
    return {
        "interpret_prompt": hashlib.sha256(legacy_tc._INTERPRET_PROMPT.encode("utf-8")).hexdigest(),
        "optional_example": hashlib.sha256(legacy_tc._INTERPRET_EXAMPLES.encode("utf-8")).hexdigest(),
        "review_prompt": hashlib.sha256(legacy_tc._REVIEW_PROMPT.encode("utf-8")).hexdigest(),
        "interpret_schema": hashlib.sha256(_canonical_json(interpret_rf).encode("utf-8")).hexdigest(),
        "review_schema": hashlib.sha256(_canonical_json(review_rf).encode("utf-8")).hexdigest(),
    }


def _forbidden_historical_paths() -> tuple[set[Path], set[Path]]:
    forbidden_dbs = {
        STAGE3_FIRST_LEDGER.resolve(),
        M1_01_LEDGER_PATH.resolve(),
        M1_02_LEDGER_PATH.resolve(),
        M1_03_LEDGER_PATH.resolve(),
    }
    forbidden_archives = {
        STAGE3_ARCHIVE_ROOT.resolve(),
        M1_01_ARCHIVE_ROOT.resolve(),
        M1_02_ARCHIVE_ROOT.resolve(),
        M1_03_ARCHIVE_ROOT.resolve(),
    }
    for batch in STAGE3_BATCH_IDS:
        forbidden_dbs.add((ROOT / "runtime-data" / f"phase11-{batch}.sqlite3").resolve())
        forbidden_archives.add((STAGE3_ARCHIVE_ROOT / batch).resolve())
    return forbidden_dbs, forbidden_archives


def validate_m1_authorization(
    authorization: Path,
    approved_sha256: str,
    *,
    expected_samples_sha256: str,
) -> tuple[dict[str, object], str]:
    """严格校验 M1-02 授权文件摘要、模型参数、60 秒诊断超时、冻结样本哈希与双路径契约哈希。"""
    from app.semantics.typed_plan import TYPED_TURN_PLAN_SCHEMA_NAME

    if not authorization.is_file():
        raise M1BudgetError("M1 authorization file not found")
    data = authorization.read_bytes()
    digest = hashlib.sha256(data).hexdigest()
    if not re.fullmatch(r"[0-9a-f]{64}", approved_sha256) or digest != approved_sha256:
        raise M1BudgetError("M1 authorization digest mismatch")
    try:
        grant = json.loads(data, object_pairs_hook=_strict_object)
    except ValueError as exc:
        raise M1BudgetError("Invalid M1 authorization JSON") from exc

    expected_fields = {
        "evaluation_id",
        "batch_id",
        "typed_schema_version",
        "model",
        "thinking_budget",
        "max_completion_tokens",
        "request_timeout_seconds",
        "review_policy",
        "auto_retry",
        "max_requests",
        "sample_count",
        "samples_sha256",
        "legacy_contract_hashes",
        "typed_contract_hashes",
        "approval_ref",
    }
    if not isinstance(grant, dict) or set(grant) != expected_fields:
        raise M1BudgetError("Invalid M1 authorization fields")
    if (
        grant["evaluation_id"] != M1_EVALUATION_ID
        or grant["batch_id"] != M1_BATCH_ID
        or grant["typed_schema_version"] != TYPED_TURN_PLAN_SCHEMA_NAME
        or grant["model"] != M1_APPROVED_MODEL
        or type(grant["thinking_budget"]) is not int
        or grant["thinking_budget"] != M1_THINKING_BUDGET
        or type(grant["max_completion_tokens"]) is not int
        or grant["max_completion_tokens"] != M1_MAX_COMPLETION_TOKENS
        or type(grant["request_timeout_seconds"]) is not int
        or grant["request_timeout_seconds"] != M1_REQUEST_TIMEOUT_SECONDS
        or grant["review_policy"] != "MANDATORY"
        or grant["auto_retry"] is not False
        or type(grant["max_requests"]) is not int
        or grant["max_requests"] != M1_MAX_REQUESTS
        or type(grant["sample_count"]) is not int
        or grant["sample_count"] != M1_SAMPLE_COUNT
        or not isinstance(grant["approval_ref"], str)
        or not re.fullmatch(r"[A-Za-z0-9._-]{1,80}", grant["approval_ref"])
    ):
        raise M1BudgetError("M1 authorization parameters do not match frozen contract")
    if grant["samples_sha256"] != expected_samples_sha256:
        raise M1BudgetError("M1 frozen samples digest mismatch")
    if grant["legacy_contract_hashes"] != legacy_contract_hashes():
        raise M1BudgetError("M1 legacy contract hashes mismatch")
    if grant["typed_contract_hashes"] != typed_contract_hashes():
        raise M1BudgetError("M1 typed contract hashes mismatch")
    return grant, digest


class M1ShadowLedger:
    """M1 独立影子评估 SQLite 账本，提供单次初始化、预占、发包前计费与归档对账。"""

    def __init__(
        self,
        authorization: Path,
        approved_sha256: str,
        *,
        expected_samples_sha256: str,
        run_id: str | None = None,
        initialize: bool = False,
        path: Path | None = None,
        archive_root: Path | None = None,
        clock=time.time,
    ):
        grant, digest = validate_m1_authorization(
            authorization,
            approved_sha256,
            expected_samples_sha256=expected_samples_sha256,
        )
        self.evaluation_id = str(grant["evaluation_id"])
        self.batch_id = str(grant["batch_id"])
        self.digest = digest
        self.limit = int(grant["max_requests"])
        self.grant = grant
        self.clock = clock

        db_path = path if path is not None else FORMAL_LEDGER_PATH
        arch_root = archive_root if archive_root is not None else FORMAL_ARCHIVE_ROOT
        forbidden_dbs, forbidden_archives = _forbidden_historical_paths()
        if db_path.resolve() in forbidden_dbs or arch_root.resolve() in forbidden_archives:
            raise M1BudgetError("M1-04 ledger storage must be strictly separated from Stage 3, M1-01, M1-02, and M1-03")
        if run_id is not None and not _canonical_uuid(run_id):
            raise M1BudgetError("Invalid M1 run identity")

        self.path = db_path
        self.archive_root = arch_root
        self.run_id = run_id
        self.marker = db_path.with_suffix(".initialized")

        identity = (self.evaluation_id, self.batch_id, self.digest, self.limit)
        if initialize:
            db_path.parent.mkdir(parents=True, exist_ok=True)
            if db_path.exists() or self.marker.exists() or (arch_root.exists() and any(arch_root.iterdir())):
                raise M1BudgetError("M1 ledger already has durable evidence; do not reinitialize")
            # 先原子写入一次性初始化标记，防止中途退出后静默重置余额。
            with self.marker.open("x", encoding="ascii") as handle:
                handle.write(digest + "\n")
                handle.flush()
                os.fsync(handle.fileno())
            with closing(sqlite3.connect(db_path)) as db, db:
                db.executescript(
                    """
                    CREATE TABLE batch_identity (
                        evaluation_id TEXT PRIMARY KEY,
                        batch_id TEXT NOT NULL,
                        digest TEXT NOT NULL,
                        request_limit INTEGER NOT NULL
                    );
                    CREATE TABLE runs (id TEXT PRIMARY KEY);
                    CREATE TABLE capacity_holds (
                        id TEXT PRIMARY KEY,
                        slots INTEGER NOT NULL,
                        expires_at REAL NOT NULL,
                        state TEXT NOT NULL
                    );
                    CREATE TABLE run_holds (id TEXT PRIMARY KEY, run_id TEXT NOT NULL);
                    CREATE TABLE provider_attempts (
                        id TEXT PRIMARY KEY,
                        hold_id TEXT NOT NULL,
                        request_no INTEGER UNIQUE,
                        sample_key TEXT NOT NULL,
                        scenario_id TEXT NOT NULL,
                        path TEXT NOT NULL,
                        stage TEXT NOT NULL,
                        state TEXT NOT NULL
                    );
                    """
                )
                db.execute("INSERT INTO batch_identity VALUES (?, ?, ?, ?)", identity)

        if not db_path.is_file() or not self.marker.is_file() or self.marker.read_text(encoding="ascii").strip() != digest:
            raise M1BudgetError("M1 budget ledger is not initialized; run InitializeBudget first")
        with closing(self._connect()) as db:
            if db.execute("SELECT * FROM batch_identity").fetchall() != [identity]:
                raise M1BudgetError("M1 authorization differs from provisioned ledger")

    def _connect(self) -> sqlite3.Connection:
        # mode=rw 防止账本缺失时静默新建空库。
        return sqlite3.connect(self.path.resolve().as_uri() + "?mode=rw", uri=True)

    @contextmanager
    def _write(self):
        with closing(self._connect()) as db, db:
            db.execute("BEGIN IMMEDIATE")
            yield db

    @staticmethod
    def _total(db: sqlite3.Connection) -> int:
        return int(db.execute(f"SELECT COUNT(*) FROM provider_attempts WHERE state IN ({_CHARGED})").fetchone()[0])

    def total(self) -> int:
        with closing(self._connect()) as db:
            return self._total(db)

    def _recover(self, db: sqlite3.Connection) -> None:
        db.execute("UPDATE capacity_holds SET state='EXPIRED' WHERE state='ACTIVE' AND expires_at <= ?", (self.clock(),))
        db.execute(
            """UPDATE provider_attempts SET state='NOT_SENT'
               WHERE state='PREPARED' AND hold_id IN (SELECT id FROM capacity_holds WHERE state!='ACTIVE')"""
        )

    def register_run(self) -> None:
        if self.run_id is None:
            raise M1BudgetError("M1 dispatch requires a run_id")
        try:
            with self._write() as db:
                db.execute("INSERT INTO runs VALUES (?)", (self.run_id,))
        except sqlite3.IntegrityError as exc:
            raise M1BudgetError("M1 run_id already used") from exc

    def hold(self, slots: int) -> str:
        if type(slots) is not int or not 1 <= slots <= self.limit:
            raise M1BudgetError("Invalid M1 hold slots")
        if self.run_id is None:
            raise M1BudgetError("M1 hold requires a run_id")
        hold_id = str(uuid4())
        with self._write() as db:
            if db.execute("SELECT 1 FROM runs WHERE id=?", (self.run_id,)).fetchone() is None:
                raise M1BudgetError("M1 hold requires a registered run")
            self._recover(db)
            unspent = db.execute(
                f"""SELECT COALESCE(SUM(h.slots - (SELECT COUNT(*) FROM provider_attempts a
                    WHERE a.hold_id=h.id AND a.state IN ({_CHARGED}))), 0)
                    FROM capacity_holds h WHERE h.state='ACTIVE'"""
            ).fetchone()[0]
            available = self.limit - self._total(db) - int(unspent)
            if available <= 0 or slots > available:
                raise M1BudgetError("M1 Provider request budget exhausted")
            db.execute("INSERT INTO capacity_holds VALUES (?, ?, ?, 'ACTIVE')", (hold_id, slots, self.clock() + HOLD_SECONDS))
            db.execute("INSERT INTO run_holds VALUES (?, ?)", (hold_id, self.run_id))
        return hold_id

    def _assert_hold_owner(self, db: sqlite3.Connection, hold_id: str | None) -> None:
        if self.run_id is None or db.execute("SELECT run_id FROM run_holds WHERE id=?", (hold_id,)).fetchone() != (self.run_id,):
            raise M1BudgetError("M1 reservation does not belong to this run")

    def prepare(self, hold_id: str, *, sample_key: str, scenario_id: str, path: str, stage: str) -> str:
        if path not in ("legacy", "typed") or stage not in ("INTERPRET", "REVIEW"):
            raise M1BudgetError("Invalid M1 attempt path or stage")
        attempt_id = str(uuid4())
        with self._write() as db:
            self._assert_hold_owner(db, hold_id)
            row = db.execute(
                "SELECT slots FROM capacity_holds WHERE id=? AND state='ACTIVE' AND expires_at>?",
                (hold_id, self.clock()),
            ).fetchone()
            used_in_hold = db.execute(
                "SELECT COUNT(*) FROM provider_attempts WHERE hold_id=? AND state!='NOT_SENT'",
                (hold_id,),
            ).fetchone()[0]
            if row is None or int(used_in_hold) >= int(row[0]):
                raise M1BudgetError("M1 request reservation unavailable")
            if self._total(db) >= self.limit:
                raise M1BudgetError("M1 Provider request limit reached")
            db.execute(
                """INSERT INTO provider_attempts (id, hold_id, request_no, sample_key, scenario_id, path, stage, state)
                   VALUES (?, ?, NULL, ?, ?, ?, ?, 'PREPARED')""",
                (attempt_id, hold_id, sample_key, scenario_id, path, stage),
            )
        return attempt_id

    def sent(self, attempt_id: str) -> int:
        """在 HTTP 请求写头边界前原子计费并分配全局递增序号（1..28）。"""
        with self._write() as db:
            row = db.execute("SELECT hold_id FROM provider_attempts WHERE id=?", (attempt_id,)).fetchone()
            self._assert_hold_owner(db, row[0] if row else None)
            spent = self._total(db)
            if spent >= self.limit:
                raise M1BudgetError("M1 Provider request limit reached")
            max_no = db.execute("SELECT COALESCE(MAX(request_no), 0) FROM provider_attempts").fetchone()[0]
            request_no = int(max_no) + 1
            if request_no > self.limit:
                raise M1BudgetError("M1 Provider request sequence exceeds limit")
            updated = db.execute(
                """UPDATE provider_attempts SET state='SENT', request_no=?
                   WHERE id=? AND state='PREPARED'
                     AND hold_id IN (SELECT id FROM capacity_holds WHERE state='ACTIVE' AND expires_at>?)""",
                (request_no, attempt_id, self.clock()),
            ).rowcount
            if updated != 1:
                raise M1BudgetError("M1 Provider attempt cannot transition to SENT")
            return request_no

    def finish(self, attempt_id: str, *, succeeded: bool) -> str:
        with self._write() as db:
            row = db.execute("SELECT hold_id FROM provider_attempts WHERE id=?", (attempt_id,)).fetchone()
            self._assert_hold_owner(db, row[0] if row else None)
            db.execute(
                """UPDATE provider_attempts
                   SET state=CASE WHEN state='PREPARED' THEN 'NOT_SENT' ELSE ? END
                   WHERE id=? AND state IN ('PREPARED','SENT')""",
                ("SUCCEEDED" if succeeded else "FAILED_AFTER_SEND", attempt_id),
            )
            state_row = db.execute("SELECT state FROM provider_attempts WHERE id=?", (attempt_id,)).fetchone()
            if state_row is None:
                raise M1BudgetError("M1 Provider attempt missing")
            return str(state_row[0])

    def release(self, hold_id: str) -> None:
        with self._write() as db:
            self._assert_hold_owner(db, hold_id)
            db.execute("UPDATE capacity_holds SET state='RELEASED' WHERE id=? AND state='ACTIVE'", (hold_id,))
            self._recover(db)

    def balance(self) -> dict[str, object]:
        spent = self.total()
        return {
            "evaluation_id": self.evaluation_id,
            "batch_id": self.batch_id,
            "batch_limit": self.limit,
            "spent": spent,
            "remaining": self.limit - spent,
        }

    def audit(self) -> dict[str, object]:
        """对账 SQLite 账本与归档目录下每次运行的 journal 和 summary。"""
        with closing(self._connect()) as db:
            db.execute("BEGIN")
            charged = {
                attempt_id: (run_id, request_no, sample_key, scenario_id, path, stage)
                for attempt_id, run_id, request_no, sample_key, scenario_id, path, stage in db.execute(
                    f"""SELECT a.id, h.run_id, a.request_no, a.sample_key, a.scenario_id, a.path, a.stage
                        FROM provider_attempts a
                        JOIN run_holds h ON h.id = a.hold_id
                        WHERE a.state IN ({_CHARGED})"""
                )
            }
            runs = {row[0] for row in db.execute("SELECT id FROM runs")}

        expected_by_run: dict[str, set[str]] = {}
        for attempt_id, meta in charged.items():
            expected_by_run.setdefault(meta[0], set()).add(attempt_id)

        found: dict[str, tuple] = {}
        for directory in sorted(self.archive_root.iterdir()) if self.archive_root.exists() else ():
            if not directory.is_dir():
                raise M1BudgetError("Unexpected M1 archive entry")
            summary_path = directory / "summary.json"
            journal_path = directory / "provider-attempts.jsonl"
            if not summary_path.exists() and not journal_path.exists():
                continue
            if not journal_path.is_file():
                raise M1BudgetError("M1 archive journal missing")
            journal_lines = [line for line in journal_path.read_text(encoding="utf-8").splitlines() if line.strip()]
            journal = [json.loads(line, object_pairs_hook=_strict_object) for line in journal_lines]
            ids: set[str] = set()
            for row in journal:
                if (
                    not isinstance(row, dict)
                    or row.get("evaluation_id") != self.evaluation_id
                    or row.get("batch_id") != self.batch_id
                    or row.get("batch_limit") != self.limit
                    or row.get("type") != "provider_attempt"
                    or row.get("state") != "SENT"
                    or not _canonical_uuid(row.get("attempt_id"))
                    or row["attempt_id"] in ids
                ):
                    raise M1BudgetError("Invalid or duplicate M1 journal row")
                attempt_id = str(row["attempt_id"])
                actual_meta = (
                    row.get("run_id"),
                    row.get("request_no"),
                    row.get("sample_key"),
                    row.get("scenario_id"),
                    row.get("path"),
                    row.get("stage"),
                )
                if charged.get(attempt_id) != actual_meta:
                    raise M1BudgetError("M1 journal row differs from ledger")
                ids.add(attempt_id)
            if ids and not summary_path.is_file():
                raise M1BudgetError("M1 archive summary missing")
            if summary_path.is_file():
                summary = json.loads(summary_path.read_text(encoding="utf-8"), object_pairs_hook=_strict_object)
                if (
                    not isinstance(summary, dict)
                    or summary.get("evaluation_id") != self.evaluation_id
                    or summary.get("batch_id") != self.batch_id
                    or summary.get("batch_limit") != self.limit
                    or not _canonical_uuid(summary.get("run_id"))
                    or summary["run_id"] not in runs
                    or ids != expected_by_run.get(summary["run_id"], set())
                    or summary.get("provider_requests") != len(ids)
                ):
                    raise M1BudgetError("M1 archive summary differs from journal or ledger")
            for attempt_id in ids:
                found[attempt_id] = charged[attempt_id]

        if found != charged:
            raise M1BudgetError("M1 charged attempts are missing from archives")
        return {**self.balance(), "archive_verified": True}


def main() -> int:
    from evals.phase11_m1_shadow import m1_samples_sha256

    parser = argparse.ArgumentParser(description="M1 独立影子评估预算初始化与对账工具")
    parser.add_argument("--authorization", type=Path, required=True)
    parser.add_argument("--approved-sha256", required=True)
    parser.add_argument("--initialize", action="store_true")
    parser.add_argument("--ledger", type=Path)
    parser.add_argument("--archive-root", type=Path)
    args = parser.parse_args()
    ledger = M1ShadowLedger(
        args.authorization,
        args.approved_sha256,
        expected_samples_sha256=m1_samples_sha256(),
        initialize=args.initialize,
        path=args.ledger,
        archive_root=args.archive_root,
    )
    print(json.dumps(ledger.audit(), ensure_ascii=False))
    return 0


if __name__ == "__main__":
    raise SystemExit(main())
