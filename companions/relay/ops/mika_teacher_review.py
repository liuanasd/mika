#!/usr/bin/env python3
"""One bounded daily review. No network except the private Trainer loopback."""
import argparse
import datetime as dt
import hashlib
import http.client
import json
import re
import sys
import time
from urllib.parse import urlencode

from mika_teacher_cron import HINTS, PACKAGE, PAGE_LIMIT, ROMS, day_window, pages, proposal, unique_fields
from open_seed_importer import verify_approval_digest, evaluate_canary_health
from trainer_probe import HOST, exchange, load_key

REVIEWER = re.compile(rb"mkrv_[0-9a-f]{64}\n?")
TICKET = re.compile(r"[0-9a-f]{64}")
PROFILE = ("package_name", "rom_family", "android_api", "app_version", "scope")
OUTPUT_LIMIT = 24


def content_digest(row):
    # Same versioned, closed field order as Relay's trainerDraft.scan. The
    # server recomputes this independently before changing the stored row.
    values = ["mika-trainer-review-v1", row["asset_id"], row["version"], row["kind"],
              *(row[key] for key in PROFILE), row["intent"], row["hint"],
              row.get("route", ""), row["status"], row["submitted_at"]]
    return hashlib.sha256(json.dumps(values, separators=(",", ":")).encode()).hexdigest()


def check_card(row):
    # Daily drafts are closed technical enums, never operator-authored prose.
    kind = row.get("kind")
    if kind not in ("knowledge", "strategies"):
        return None
    if not all(k in row for k in PROFILE):
        return None
    profile = {key: row[key] for key in PROFILE}
    if (not PACKAGE.fullmatch(profile["package_name"]) or len(profile["package_name"]) > 160
            or profile["rom_family"] not in ROMS or profile["scope"] not in ("system", "third_party")
            or type(profile["android_api"]) is not int or not 23 <= profile["android_api"] <= 100
            or not re.fullmatch(r"[1-9][0-9]{0,18}", profile["app_version"])
            or type(row.get("submitted_at")) is not int or row["submitted_at"] <= 0
            or type(row.get("version")) is not int):
        return None
    for obstacle in (HINTS if kind == "knowledge" else ("model",)):
        expected = dict(proposal(profile, kind, obstacle), kind=kind, submitted_at=row["submitted_at"])
        # Older queues are still inspectable/rejectable, never approvable.
        if "content_digest" in row:
            expected["content_digest"] = content_digest(expected)
        if row == expected:
            return obstacle
    return None


def queue(request):
    cursor = None
    for _ in range(PAGE_LIMIT):
        filters = {"status": "pending_review", "limit": OUTPUT_LIMIT}
        if cursor is not None:
            filters["cursor"] = cursor
        status, raw = request("metrics", query="?" + urlencode(filters))
        if status != 200:
            raise ValueError("queue unavailable")
        page = json.loads(raw, object_pairs_hook=unique_fields)
        if page.get("truncated", False) is not False:
            raise ValueError("truncated queue")
        rows = page["pending_review"]
        if not isinstance(rows, list) or len(rows) > OUTPUT_LIMIT:
            raise ValueError("invalid queue")
        for row in rows:
            obstacle = check_card(row)
            if obstacle:
                ticket = hashlib.sha256(json.dumps(row, sort_keys=True).encode()).hexdigest()
                yield ticket, row, obstacle
        if "next_cursor" not in page:
            return
        value = page["next_cursor"]
        if (not isinstance(value, str) or not re.fullmatch(r"[1-9][0-9]{0,18}", value)
                or cursor is not None and int(value) >= int(cursor)):
            raise ValueError("invalid cursor")
        cursor = value
    raise ValueError("incomplete queue")


def digest(request):
    # Count-only output, scoped to package, ROM and kind. The aggregate is
    # not version-specific, and is not itself a device success receipt.
    cards = []
    summary = {"pending": cards, "basis": "all_history_package_rom_kind", "truncated": False}
    for ticket, row, obstacle in queue(request):
        if len(cards) == OUTPUT_LIMIT:
            return dict(summary, truncated=True)
        filters = {k: row[k] for k in ("package_name", "rom_family", "kind")}
        eligible = regressions = 0
        for page in pages(request, "metrics", filters):
            size = page["eligible_by_kind"].get(row["kind"], 0)
            values = [m["regressions"] for m in page["metrics"]]
            if any(type(n) is not int or n < 0 for n in [size, *values]) or sum(values) > size:
                raise ValueError("invalid metrics")
            eligible += size
            regressions += sum(values)
        cards.append({"ticket": ticket, "kind": row["kind"], "scope": row["scope"],
                      "obstacle": obstacle, "hint": row["hint"], "route": row.get("route"),
                      "eligible": eligible, "regressions": regressions})
    return summary


def _window_counts(request, draft, day, bounds):
    # These are terminal rows in a package/ROM/kind cohort, not an evaluation
    # of the selected draft. Misses are version zero and count in the cohort.
    filters = {key: draft[key] for key in ("package_name", "rom_family", "kind")}
    counters = ("hits", "verified", "regressions", "metered_tasks", "model_calls")
    totals = dict.fromkeys(counters, 0)
    totals.update(date=day, eligible=0, candidate_version_rows=0, **bounds)
    for page in pages(request, "metrics", dict(filters, **bounds)):
        eligible = page["eligible_by_kind"].get(draft["kind"], 0)
        if type(eligible) is not int or not 0 <= eligible <= 64:
            raise ValueError("invalid eligibility")
        tasks = 0
        for row in page["metrics"]:
            if (row["kind"] != draft["kind"] or not isinstance(row["asset_id"], str)
                    or type(row["version"]) is not int or row["version"] < 0
                    or type(row["tasks"]) is not int or not 1 <= row["tasks"] <= eligible
                    or any(type(row[k]) is not int or row[k] < 0 for k in counters)
                    or max(row["hits"], row["verified"], row["metered_tasks"]) > row["tasks"]
                    or row["regressions"] > row["hits"]
                    or (row["metered_tasks"] == 0 and row["model_calls"] != 0)):
                raise ValueError("invalid review counters")
            tasks += row["tasks"]
            if (row["asset_id"], row["version"]) == (draft["asset_id"], draft["version"]):
                totals["candidate_version_rows"] += row["tasks"]
            for key in counters:
                totals[key] += row[key]
        if tasks != eligible:
            raise ValueError("incomplete review counters")
        totals["eligible"] += eligible  # once per page, not once per asset
    if not totals["metered_tasks"]:
        totals["model_calls"] = None  # missing telemetry is not a measured zero
    return totals


def compare(request, ticket, date):
    """Read-only context for one ticket. A submission timestamp is not a source date."""
    selected = day_window(date)
    if not TICKET.fullmatch(ticket) or selected["to_ts"] > time.time():
        raise ValueError("a pending ticket and a completed Shanghai day are required")
    prior_date = (dt.date.fromisoformat(date) - dt.timedelta(days=1)).isoformat()
    prior = day_window(prior_date)
    remaining = 64
    deadline = time.monotonic() + 30

    def read(route, *, query):
        nonlocal remaining
        if route != "metrics" or not remaining or time.monotonic() >= deadline:
            raise ValueError("comparison unavailable")
        remaining -= 1
        return request(route, query=query)

    def current():
        for ref, draft, _ in queue(read):
            if ref == ticket and "content_digest" in draft:
                return draft
        raise ValueError("refresh review queue")

    draft = current()
    result = {"kind": draft["kind"], "timezone": "Asia/Shanghai",
              "cohort": "package_rom_kind_all_versions", "date_binding": "operator_selected_unbound",
              "comparison": "adjacent_days_not_control_group", "holdout": "not_attested",
              "confidence": None, "candidate_effect": None,
              "selected_day": _window_counts(read, draft, date, selected),
              "previous_day": _window_counts(read, draft, prior_date, prior)}
    # No cross-request snapshot. Refuse if the pending candidate changed
    # while its two windows were being read.
    if current() != draft:
        raise ValueError("refresh review queue")
    return result


def exact_fields(pairs):
    if len(pairs) != 2 or {name for name, _ in pairs} != {"ticket", "operation"}:
        raise ValueError("invalid decision grammar")
    return dict(pairs)


def parse_decision(raw):
    if len(raw) > 256:
        raise ValueError("oversized decision")
    decision = json.loads(raw, object_pairs_hook=exact_fields)
    if (not isinstance(decision, dict) or not TICKET.fullmatch(decision["ticket"])
            or decision["operation"] not in ("approve", "reject")):
        raise ValueError("invalid decision")
    return decision


def decide(request, ticket, operation, apply=False):
    if not TICKET.fullmatch(ticket) or operation not in ("approve", "reject"):
        raise ValueError("invalid selection")
    for ref, row, _ in queue(request):
        if ref != ticket:
            continue
        result = {"ticket": ref, "operation": operation, "dry_run": not apply}
        if not apply:
            return dict(result, outcome="would_review")
        body = dict(asset_id=row["asset_id"], version=row["version"], operation=operation)
        if operation == "approve":
            if "content_digest" not in row:
                return dict(result, outcome="refresh_required")
            body["content_digest"] = row["content_digest"]
        status, raw = request("evaluations", data=body)
        # Never automatically retry an uncertain decision or a busy lane.
        if status == 409:
            return dict(result, outcome="refresh_required")
        if status != 200:
            raise ValueError("reconcile before retry")
        reply = json.loads(raw)
        want = "canary" if operation == "approve" else "rejected"
        if (reply.get("asset_id") != body["asset_id"] or reply.get("version") != body["version"]
                or reply.get("status") != want or reply.get("duplicate") is not False
                or reply.get("confidence") != 60):
            raise ValueError("decision response mismatch")
        return dict(result, outcome=want)
    return {"ticket": ticket, "dry_run": not apply, "outcome": "not_pending"}


def canary_review_gate(candidate_sha256, approved_sha256, score, sample_count):
    """Offline policy diagnostic only. Relay owns the transactional digest
    check and the independent device-receipt promotion/rollback decision."""
    if not verify_approval_digest(candidate_sha256, approved_sha256):
        return "DIGEST_MISMATCH"
    return evaluate_canary_health(score, sample_count)


def main():
    cli = argparse.ArgumentParser(description=__doc__, allow_abbrev=False)
    cli.add_argument("--host", required=True)
    cli.add_argument("--port", type=int, default=18787)
    cli.add_argument("--reviewer-token-file", required=True)
    group = cli.add_mutually_exclusive_group()
    group.add_argument("--compare", nargs=2, metavar=("TICKET", "YYYY-MM-DD"),
                       help="compare a completed Shanghai day to its previous day (read-only)")
    group.add_argument("--approve", metavar="TICKET")
    group.add_argument("--reject", metavar="TICKET")
    group.add_argument("--decision-stdin", action="store_true", help="one independent reviewer JSON decision")
    cli.add_argument("--apply", action="store_true", help="commit one exact decision; otherwise preview")
    args = cli.parse_args()
    if args.compare and args.apply:
        cli.error("comparison is read-only")
    if not HOST.fullmatch(args.host) or not 1 <= args.port <= 65535:
        cli.error("invalid relay")
    key = load_key(args.reviewer_token_file, REVIEWER)

    def request(route, **kwargs):
        return exchange(args.host, args.port, route, key, **kwargs)

    if args.compare:
        result = compare(request, *args.compare)
    elif args.decision_stdin:
        result = decide(request, apply=args.apply, **parse_decision(sys.stdin.buffer.read(257)))
    elif args.approve is not None or args.reject is not None:
        op = "approve" if args.approve is not None else "reject"
        result = decide(request, getattr(args, op), op, args.apply)
    elif args.apply:
        cli.error("nothing selected")
    else:
        result = digest(request)
    print(json.dumps(result, sort_keys=True))


if __name__ == "__main__":
    try:
        main()
    except (OSError, ValueError, TypeError, KeyError, AttributeError, http.client.HTTPException):
        print("review_incomplete; reconcile private queue before retry", file=sys.stderr)
        sys.exit(2)
