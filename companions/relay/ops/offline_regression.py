#!/usr/bin/env python3
"""Offline regression: replay sanitized UI-tree snapshots against rules (read-only DB).

Never promotes. Intended to run before a human decides on promotion.
"""
from __future__ import annotations

import argparse
import json
import sqlite3
from pathlib import Path

LIVE_DB = Path("/mika-relay/data/control.db")


def open_readonly(db_path: Path) -> sqlite3.Connection:
    db_path = db_path.resolve(strict=True)
    if not db_path.is_file():
        raise ValueError("not a database file")
    conn = sqlite3.connect(db_path.as_uri() + "?mode=ro", uri=True, timeout=5)
    conn.row_factory = sqlite3.Row
    return conn


def load_snapshots(path: Path) -> list[dict]:
    raw = json.loads(path.read_text(encoding="utf-8"))
    if not isinstance(raw, list):
        raise ValueError("snapshots must be a JSON array")
    out = []
    for item in raw:
        if not isinstance(item, dict):
            raise ValueError("snapshot must be object")
        for key in ("workflow_id", "app_package", "page_anchor", "ui_tree"):
            if key not in item:
                raise ValueError(f"snapshot missing {key}")
        tree = item["ui_tree"]
        if not isinstance(tree, list):
            raise ValueError("ui_tree must be a sanitized list")
        # Reject unsanitized private-looking strings in labels.
        for node in tree:
            if not isinstance(node, dict):
                raise ValueError("ui_tree node must be object")
            label = str(node.get("label") or "")
            if any(ch.isdigit() for ch in label) and sum(ch.isdigit() for ch in label) >= 5:
                raise ValueError("ui_tree appears unsanitized (long digit run)")
        out.append(item)
    return out


def resource_ids(tree: list[dict]) -> set[str]:
    ids = set()
    for node in tree:
        rid = str(node.get("resourceId") or node.get("resource_id") or "").strip()
        if rid:
            ids.add(rid)
    return ids


def match_rules(conn: sqlite3.Connection, snap: dict) -> dict:
    wf, app, anchor = snap["workflow_id"], snap["app_package"], snap["page_anchor"]
    ids = resource_ids(snap["ui_tree"])
    errors = conn.execute(
        """SELECT id,error_code,status,hint_text FROM error_taxonomy
           WHERE workflow_id=? AND app_package=? AND page_anchor=?
           AND status IN ('active','canary')""",
        (wf, app, anchor),
    ).fetchall()
    exc = conn.execute(
        """SELECT id,exception_type,status,recovery_action FROM exception_playbooks
           WHERE workflow_id=? AND app_package=? AND page_anchor=?
           AND status IN ('active','canary')""",
        (wf, app, anchor),
    ).fetchall()
    golden = conn.execute(
        """SELECT id,status,trajectory_json FROM golden_trajectories
           WHERE workflow_id=? AND app_package=? AND page_anchor=?
           AND status IN ('active','canary')""",
        (wf, app, anchor),
    ).fetchall()
    hit_anchors = sorted(ids)
    return {
        "workflow_id": wf,
        "app_package": app,
        "page_anchor": anchor,
        "resource_ids": hit_anchors,
        "error_rules": [dict(r) for r in errors],
        "exception_rules": [dict(r) for r in exc],
        "golden_rules": [
            {"id": r["id"], "status": r["status"], "has_hint": "hint" in (r["trajectory_json"] or "")}
            for r in golden
        ],
        "empty_tree": len(snap["ui_tree"]) == 0,
    }


def run_regression(db_path: Path, snapshots_path: Path) -> dict:
    snaps = load_snapshots(snapshots_path)
    conn = open_readonly(db_path)
    try:
        results = [match_rules(conn, s) for s in snaps]
    finally:
        conn.close()
    return {
        "db": str(db_path),
        "snapshots": str(snapshots_path),
        "count": len(results),
        "results": results,
        "promotion": "never",  # explicit: this tool never promotes
    }


def main(argv=None) -> int:
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--db", type=Path, default=LIVE_DB)
    parser.add_argument("--snapshots", type=Path, required=True)
    parser.add_argument("--out", type=Path)
    args = parser.parse_args(argv)
    report = run_regression(args.db, args.snapshots)
    text = json.dumps(report, ensure_ascii=False, indent=2)
    if args.out:
        args.out.write_text(text + "\n", encoding="utf-8")
    else:
        print(text)
    return 0


if __name__ == "__main__":
    raise SystemExit(main())
