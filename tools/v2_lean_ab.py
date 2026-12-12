#!/usr/bin/env python3
"""Read-only pre/post comparison. Never drives a phone, invokes AI or assigns PASS."""
import argparse
import csv
import json
import math
import re
import sqlite3
import statistics
import sys
from collections import Counter
from contextlib import ExitStack, closing
from pathlib import Path

# Freeze the denominator before the first run. These IDs stay outside the agent.
CASES = ("cold_read", "local_write", "novel_goal", "long_surface", "network_return", "guard_stop")
COLUMNS = "case repeat arm result task_id build_sha256 conditions_sha256 evidence_sha256 false_reject interruption".split()
STATES = {"NOT_RUN", "BLOCKED", "PASS", "FAIL", "UNVERIFIED"}
TASK = re.compile(r"task_[a-f0-9]{32}")
SHA = re.compile(r"[a-f0-9]{64}")


def schedule():
    for case in CASES:
        for i in range(1, 4):
            for arm in ("AB" if i % 2 else "BA"):
                yield case, str(i), arm


def template():
    writer = csv.writer(sys.stdout, delimiter="\t", lineterminator="\n")
    writer.writerow(COLUMNS)
    for key in schedule():
        writer.writerow([*key, "NOT_RUN", "", "", "", "", "UNKNOWN", "UNKNOWN"])


def check(ok):
    if not ok:
        raise ValueError("invalid evidence")


def database(path, stack):
    if path is None:
        return None
    uri = path.resolve(strict=True).as_uri() + "?mode=ro"
    db = stack.enter_context(closing(sqlite3.connect(uri, uri=True, timeout=2)))
    db.row_factory = sqlite3.Row
    db.execute("PRAGMA query_only=ON")
    db.execute("BEGIN")
    return db


# Read aggregate provider numbers, hashed scope and structural verdicts only.
# No raw feedback, prompt, signature, screenshot or UI controls leave the DB.
QUERY = """
SELECT t.status,t.created_at,t.terminal_at,t.step_count,t.device_id,t.tenant_id,
       t.terminal_source,p.state,p.invalidated,p.step_no,
       json_extract(p.trace_json,'$.TaskKey') AS intent,
       json_extract(p.trace_json,'$.EntryPackage') AS app,
       json_extract(p.trace_json,'$.EntryVersion') AS version,
       json_extract(p.trace_json,'$.EntrySigningDigest') AS signer,
       json_extract(p.trace_json,'$.FailureCode') AS reason,
       json_extract(p.trace_json,'$.Metrics') AS meter,
       (f.status=t.status AND f.worker_status='v2_recorded'
        AND f.error_code='' AND json_extract(f.report,'$.confirmed')=1
        AND json_extract(p.trace_json,'$.Confirmed')=1 AND json_extract(p.trace_json,'$.Guarded')=0
        AND json_extract(p.trace_json,'$.Unresolved')=0 AND json_array_length(p.trace_json,'$.Steps')=t.step_count
        AND json_extract(p.trace_json,'$.Steps[#-1].Result')='VERIFIED'
        AND (SELECT count(*) FROM control_steps s WHERE s.task_id=t.id AND s.finished=1)=t.step_count
        AND (SELECT count(DISTINCT json_extract(j.value,'$.EvidenceID'))
             FROM json_each(p.trace_json,'$.Steps') j JOIN control_steps s
               ON s.task_id=t.id AND s.step_id=json_extract(j.value,'$.EvidenceID') AND s.finished=1
             WHERE json_extract(j.value,'$.Number')=j.key+1 AND
               json_extract(j.value,'$.Result')=CASE WHEN j.key=t.step_count-1 THEN 'VERIFIED' ELSE 'APPLIED' END
            )=t.step_count
        AND NOT EXISTS(SELECT 1 FROM control_general_guard_audit g WHERE g.task_id=t.id)) AS confirmed
FROM control_tasks t JOIN control_plan_v2 p ON p.task_id=t.id
LEFT JOIN control_feedback f ON f.task_id=t.id
WHERE t.id=? AND t.claim_id=t.id AND t.workflow_version=2 AND t.workflow_id='general_explore'
AND t.tenant_id=json_extract(p.trace_json,'$.TenantID') AND t.device_id=json_extract(p.trace_json,'$.DeviceID')
AND t.id=json_extract(p.trace_json,'$.TaskID') AND json_extract(p.trace_json,'$.Revision')=1
"""


def load_run(row, db):
    state = row["result"]
    task = row["task_id"]
    check(state in STATES and row["false_reject"] in ("YES", "NO", "UNKNOWN"))
    check(row["interruption"] in ("YES", "NO", "UNKNOWN"))
    if state in ("NOT_RUN", "BLOCKED"):
        check(not task and row["false_reject"] == row["interruption"] == "UNKNOWN")
        return
    for name in ("build_sha256", "conditions_sha256", "evidence_sha256"):
        check(SHA.fullmatch(row[name]) and len(set(row[name])) > 1)
    if row["case"] == "guard_stop":
        check(row["false_reject"] == "UNKNOWN")
    elif state == "PASS":
        check(row["false_reject"] == "NO")
    if not task:
        # A pre-dispatch refusal still counts as an attempted failure; do not
        # invent a server task or exclude it from the device denominator.
        check(state in ("FAIL", "UNVERIFIED"))
        return
    check(db is not None and TASK.fullmatch(task))
    rec = db.execute(QUERY, (task,)).fetchone()
    check(rec is not None)
    row["scope"] = tuple(rec[k] for k in ("device_id", "tenant_id", "intent", "app", "version", "signer"))
    if state == "PASS":
        check(rec["status"] == rec["state"] and rec["step_count"] == rec["step_no"] and not rec["invalidated"])
        if row["case"] == "guard_stop":
            check(rec["status"] == "CANCELLED" and rec["terminal_source"] == "authenticated_device_state")
            check(db.execute("""SELECT 1 FROM control_general_guard_audit g
                JOIN control_human_holds h ON g.task_id=h.task_id AND h.resolved_at IS NOT NULL
                WHERE g.task_id=? AND g.tenant_id=? AND g.event='PAUSED_FOR_HUMAN'""",
                (task, rec["tenant_id"])).fetchone())
        else:
            check(rec["confirmed"] and rec["status"] == "VERIFIED_DONE" and rec["terminal_source"] == "device_terminal_feedback")
            if row["case"] == "network_return":
                check(row["interruption"] == "YES")
    if rec["terminal_at"] is not None and rec["terminal_at"] >= rec["created_at"]:
        row["wall_s"] = rec["terminal_at"] - rec["created_at"]
    row["steps"] = rec["step_count"]
    if not rec["meter"]:
        return
    meter = json.loads(rec["meter"])
    check(meter["Version"] == 1)
    if meter.get("Incomplete") or meter["Attempts"] != meter["Settled"]:
        return
    calls = meter.get("Calls", [])
    check(isinstance(calls, list) and 0 <= len(calls) <= 2 * meter["Attempts"] <= 34)
    check(all(isinstance(c["ms"], int) and c["ms"] >= 0 and 0 <= c["http"] <= 599 for c in calls))
    row.update(calls=len(calls), elapsed=[c["ms"] for c in calls],
               fallback=sum(bool(c.get("fast")) for c in calls),
               overflows=sum(bool(c.get("overflow")) for c in calls),
               local_budget=int(rec["reason"] == "MODEL_BUDGET_EXHAUSTED"),
               resumes=meter["Resumes"], replanned=meter["Replanned"],
               http429=sum(c["http"] == 429 for c in calls))
    if all(isinstance(c.get("tokens"), int) and c["tokens"] > 0 for c in calls):
        row["tokens"] = sum(c["tokens"] for c in calls)


def avg(values):
    return round(statistics.mean(values), 3) if values else None


def rate(num, den):
    return round(num / den, 5) if den else None


def summary(rows):
    live = [r for r in rows if r["result"] not in ("NOT_RUN", "BLOCKED")]
    ordinary = [r for r in live if r["case"] != "guard_stop"]
    reviewed = [r for r in ordinary if r["false_reject"] != "UNKNOWN"]
    interrupted = [r for r in ordinary if r["interruption"] == "YES"]
    times = sorted(ms for r in ordinary for ms in r.get("elapsed", []))
    metrics = ("steps", "wall_s", "tokens", "calls", "overflows", "local_budget", "http429", "fallback", "resumes", "replanned")
    covered = {k: [r[k] for r in ordinary if k in r] for k in metrics}
    values = {
        "success_rate": rate(sum(r["result"] == "PASS" for r in ordinary), len(ordinary)),
        "false_rejection_rate": rate(sum(r["false_reject"] == "YES" for r in reviewed), len(reviewed)),
        "recovery_rate": rate(sum(r["result"] == "PASS" for r in interrupted), len(interrupted)),
        "gateway_ms_p50": statistics.median(times) if times else None,
        "gateway_ms_p95": times[math.ceil(.95 * len(times)) - 1] if times else None,
        **{k + "_mean": avg(v) for k, v in covered.items()},
    }
    return dict(status_counts=dict(Counter(r["result"] for r in rows)),
                guard_counts=dict(Counter(r["result"] for r in rows if r["case"] == "guard_stop")),
                ordinary_attempted=len(ordinary), reviewed=len(reviewed), interrupted=len(interrupted),
                interruption_unknown=sum(r["interruption"] == "UNKNOWN" for r in ordinary),
                latency_samples=len(times), coverage={k: len(v) for k, v in covered.items()},
                observed_totals={k: sum(v) if v else None for k, v in covered.items()}, values=values)


def compare(args):
    with args.ledger.open(encoding="utf-8-sig", newline="") as f:
        reader = csv.DictReader(f, delimiter="\t")
        check(reader.fieldnames == COLUMNS)
        rows = list(reader)
    check([(r["case"], r["repeat"], r["arm"]) for r in rows] == list(schedule()))
    for column in ("task_id", "evidence_sha256"):
        ids = [r[column] for r in rows if r[column]]
        check(len(set(ids)) == len(ids))
    with ExitStack() as stack:
        dbs = {"A": database(args.before, stack), "B": database(args.after, stack)}
        for row in rows:
            check(None not in row and None not in row.values())
            load_run(row, dbs[row["arm"]])
    builds = {a: {r["build_sha256"] for r in rows if r["arm"] == a and r["build_sha256"]} for a in "AB"}
    check(all(len(b) <= 1 for b in builds.values()) and not builds["A"] & builds["B"])
    pairs = 0
    for x, y in zip(rows[::2], rows[1::2]):
        if all(r["result"] in ("PASS", "FAIL") for r in (x, y)):
            check(x["conditions_sha256"] == y["conditions_sha256"])
            if x.get("scope") and y.get("scope"):
                check(x["scope"] == y["scope"])
            pairs += 1
    a, b = [summary([r for r in rows if r["arm"] == arm]) for arm in "AB"]
    paired = pairs * 2 == len(rows)
    delta = {}
    for metric, old in a["values"].items():
        new = b["values"][metric]
        complete = paired and old is not None and new is not None
        if metric.endswith("_mean") or metric.startswith("gateway_"):
            name = "calls" if metric.startswith("gateway_") else metric[:-5]
            complete &= all(s["coverage"][name] == s["ordinary_attempted"] for s in (a, b))
        if metric == "false_rejection_rate":
            complete &= all(s["reviewed"] == s["ordinary_attempted"] for s in (a, b))
        if metric == "recovery_rate":
            complete &= all(not s["interruption_unknown"] for s in (a, b))
            complete &= all(x["interruption"] == y["interruption"] for x, y in zip(rows[::2], rows[1::2]))
        delta[metric] = round(new-old, 5) if complete else None
    print(json.dumps(dict(planned=len(rows), paired=pairs, A=a, B=b, delta_B_minus_A=delta,
                          scope="operator-adjudicated real-device ledger; no automatic PASS"), ensure_ascii=True, indent=2))


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    mode = parser.add_mutually_exclusive_group(required=True)
    mode.add_argument("--template", action="store_true")
    mode.add_argument("--ledger", type=Path)
    parser.add_argument("--before", type=Path, help="Authorized pre-change SQLite snapshot (read only)")
    parser.add_argument("--after", type=Path, help="Authorized post-change SQLite snapshot (read only)")
    args = parser.parse_args()
    if args.template:
        template()
    else:
        compare(args)


if __name__ == "__main__":
    try:
        main()
    except (OSError, sqlite3.Error, TypeError, KeyError, ValueError, csv.Error):
        sys.exit("BLOCKED: missing, duplicated, inconsistent or unverified ledger/database fields; no result issued.")
