#!/usr/bin/env python3
"""Storage maintenance: purge raw detail logs older than 14 days.

Keeps distilled samples (control_candidates) and golden_trajectories permanently.
Default is dry-run. Optional VACUUM only when --apply --vacuum are both set.
"""
from __future__ import annotations

import argparse
import sqlite3
import time
from pathlib import Path
if __package__:
    from .knowledge_witness import bind_witness
else:
    from knowledge_witness import bind_witness

LIVE_DB = Path("/mika-relay/data/control.db")
DEFAULT_DAYS = 14

# Raw/detail tables eligible for age-based deletion. Distilled + golden are kept.
RAW_LOG_TABLES = (
    # control_steps.response holds encrypted step payloads (detail logs)
    ("control_steps", "started_at", "finished=1"),
    # feedback report bodies are raw detail; worker_status distilled rows are still
    # deletable by age only when explicitly older — but we keep rows that seeded candidates
    # by never touching control_candidates / golden_trajectories.
    ("control_feedback", "stored_at", "worker_status IN ('ineligible','distilled')"),
    ("control_alert_records", "created_at", "1=1"),
)

KEEP_TABLES = ("control_candidates", "golden_trajectories", "completion_specs", "error_taxonomy", "exception_playbooks")


def open_db(db_path: Path, readonly: bool) -> sqlite3.Connection:
    db_path = db_path.resolve(strict=True)
    if not db_path.is_file():
        raise ValueError("not a database file")
    mode = "ro" if readonly else "rw"
    conn = sqlite3.connect(db_path.as_uri() + f"?mode={mode}", uri=True, timeout=5)
    # A real source purge invalidates its derived knowledge in the same DB.
    bind_witness(conn, writer=not readonly)
    conn.execute("PRAGMA busy_timeout=5000")
    return conn


def plan_purge(conn: sqlite3.Connection, now: int, days: int = DEFAULT_DAYS) -> dict:
    cutoff = now - days * 86400
    plan = {"cutoff": cutoff, "days": days, "deletes": [], "kept_tables": list(KEEP_TABLES)}
    for table, ts_col, extra in RAW_LOG_TABLES:
        exists = conn.execute(
            "SELECT 1 FROM sqlite_schema WHERE type='table' AND name=?", (table,)
        ).fetchone()
        if not exists:
            continue
        sql = f"SELECT COUNT(*) FROM {table} WHERE {ts_col} < ? AND ({extra})"
        count = conn.execute(sql, (cutoff,)).fetchone()[0]
        plan["deletes"].append({"table": table, "count": count, "sql_filter": f"{ts_col} < cutoff AND ({extra})"})
    return plan


def apply_purge(conn: sqlite3.Connection, plan: dict) -> dict:
    cutoff = plan["cutoff"]
    deleted = []
    conn.execute("BEGIN IMMEDIATE")
    try:
        for table, ts_col, extra in RAW_LOG_TABLES:
            exists = conn.execute(
                "SELECT 1 FROM sqlite_schema WHERE type='table' AND name=?", (table,)
            ).fetchone()
            if not exists:
                continue
            cur = conn.execute(f"DELETE FROM {table} WHERE {ts_col} < ? AND ({extra})", (cutoff,))
            deleted.append({"table": table, "deleted": cur.rowcount})
        # Refuse to delete keep tables even if asked elsewhere.
        for table in KEEP_TABLES:
            exists = conn.execute(
                "SELECT 1 FROM sqlite_schema WHERE type='table' AND name=?", (table,)
            ).fetchone()
            if not exists:
                deleted.append({"table": table, "kept": 0, "missing": True})
                continue
            n = conn.execute(f"SELECT COUNT(*) FROM {table}").fetchone()[0]
            deleted.append({"table": table, "kept": n})
        conn.execute("COMMIT")
    except Exception:
        conn.execute("ROLLBACK")
        raise
    return {"deleted": deleted}


def maybe_vacuum(conn: sqlite3.Connection) -> None:
    # VACUUM cannot run inside a transaction.
    conn.execute("VACUUM")


def run(db_path: Path, apply: bool = False, vacuum: bool = False, days: int = DEFAULT_DAYS, now: int | None = None) -> dict:
    now = int(time.time()) if now is None else int(now)
    readonly = not apply
    conn = open_db(db_path, readonly=readonly)
    try:
        plan = plan_purge(conn, now=now, days=days)
        result = {"dry_run": not apply, "plan": plan}
        if apply:
            result["apply"] = apply_purge(conn, plan)
            if vacuum:
                maybe_vacuum(conn)
                result["vacuum"] = True
        else:
            result["vacuum"] = False
        return result
    finally:
        conn.close()


def main(argv=None) -> int:
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--db", type=Path, default=LIVE_DB)
    parser.add_argument("--days", type=int, default=DEFAULT_DAYS)
    parser.add_argument("--apply", action="store_true", help="actually delete; default is dry-run")
    parser.add_argument("--vacuum", action="store_true", help="VACUUM after apply")
    args = parser.parse_args(argv)
    if args.vacuum and not args.apply:
        raise SystemExit("--vacuum requires --apply")
    report = run(args.db, apply=args.apply, vacuum=args.vacuum, days=args.days)
    print(report)
    return 0


if __name__ == "__main__":
    raise SystemExit(main())
