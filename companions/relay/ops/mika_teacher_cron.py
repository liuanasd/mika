#!/usr/bin/env python3
"""One-shot private Trainer digest per public app profile. Dry-run unless --submit."""

import argparse
from collections import Counter
import datetime as dt
import hashlib
import http.client
import json
import re
import sys
from urllib.parse import urlencode

from trainer_probe import HOST, exchange, load_key

SUBMITTER = re.compile(rb"mkdr_[0-9a-f]{64}\n?")
PACKAGE = re.compile(r"[A-Za-z][A-Za-z0-9_]{0,63}(?:\.[A-Za-z][A-Za-z0-9_]{0,63}){1,11}")
ROMS = ("OriginOS", "HyperOS", "ColorOS", "HarmonyOS", "OneUI", "AOSP")
# Recovery hypotheses for independent review. Never reuse a screen, model
# answer, app-supplied instruction or trajectory identifier as draft content.
HINTS = {"page_cycle": "backtrack", "no_change": "search_entry"}
PAGE_LIMIT = 64


def day_window(date):
    """A local calendar day, not a rolling 24 hours or the host timezone."""
    if not isinstance(date, str) or not re.fullmatch(r"[0-9]{4}-[0-9]{2}-[0-9]{2}", date):
        raise ValueError("expected YYYY-MM-DD")
    try:
        # Historical diagnostics also work on hosts without a timezone database.
        from zoneinfo import ZoneInfo
        zone = ZoneInfo("Asia/Shanghai")
        day = dt.date.fromisoformat(date)
        start = dt.datetime.combine(day, dt.time.min, tzinfo=zone)
        end = dt.datetime.combine(day + dt.timedelta(days=1), dt.time.min, tzinfo=zone)
        lower, upper = int(start.timestamp()), int(end.timestamp())
    except (ImportError, KeyError, OverflowError, ValueError, OSError) as exc:
        raise ValueError("invalid or unavailable Shanghai day") from exc
    if not 0 < lower < upper or upper - lower > 86400:
        raise ValueError("day outside supported trainer window")
    return {"from_ts": lower, "to_ts": upper}


def unique_fields(pairs):
    obj = dict(pairs)
    if len(obj) != len(pairs):
        raise ValueError("ambiguous page")
    return obj


def pages(request, route, filters):
    cursor = None
    for _ in range(PAGE_LIMIT):
        query = dict(filters)
        if cursor is not None:
            query["cursor"] = str(cursor)
        status, raw = request(route, query="?" + urlencode(query))
        if status != 200:
            raise ValueError("read failed")
        page = json.loads(raw, object_pairs_hook=unique_fields)
        if not isinstance(page, dict) or not isinstance(page.get(route), list):
            raise ValueError("invalid page")
        if page.get("truncated", False) is not False:
            raise ValueError("truncated page")
        # A legacy Relay may return 200 while ignoring date parameters.
        # Verify every page, including empty pages, before using any row.
        if "from_ts" in filters or "to_ts" in filters:
            for key in ("from_ts", "to_ts"):
                if type(page.get(key)) is not int or page[key] != filters.get(key):
                    raise ValueError("unverified trainer window")
        yield page
        if "next_cursor" not in page:
            return
        value = page["next_cursor"]
        if not isinstance(value, str) or not re.fullmatch(r"[1-9][0-9]{0,18}", value):
            raise ValueError("invalid cursor")
        if cursor is not None and int(value) >= cursor:
            raise ValueError("stalled scan")
        cursor = int(value)
    raise ValueError("incomplete scan")


def private_commitment(date, invocation, kind, card):
    # No identifiers, tokens or application metadata in the journal.
    raw = json.dumps(["mika-private-daily-v1", date, invocation, kind, card],
                     sort_keys=True, separators=(",", ":")).encode()
    return hashlib.sha256(raw).hexdigest()


def proposal(profile, kind, obstacle):
    if kind == "knowledge":
        extra = dict(hint=HINTS[obstacle])
    elif kind == "strategies" and obstacle == "model":
        # Route selection remains bounded by Relay's existing model pool.
        # Never name a custom endpoint, override configured backoff or change step caps.
        extra = dict(hint="verify_detail", route="adaptive")
    else:
        raise ValueError("unsupported proposal")
    card = dict(profile, intent="recovery", version=1, status="pending_review", **extra)
    fingerprint = hashlib.sha256(json.dumps(card, sort_keys=True).encode()).hexdigest()
    card["asset_id"] = "daily_" + fingerprint[:24]
    return card


def daily(profile, request, submit=False, kind="knowledge", *, date=None):
    if kind not in ("knowledge", "strategies"):
        raise ValueError("invalid kind")
    if submit and date is None:
        raise ValueError("submission requires an explicit Shanghai date")
    window = day_window(date) if date is not None else {}
    obstacles = HINTS if kind == "knowledge" else {"model": "adaptive"}
    filters = {name: profile[name] for name in ("package_name", "rom_family")}
    filters.update(window)
    result = {"dry_run": not submit, "eligible_" + kind: 0, "regressions": 0,
              "outcome": "insufficient_evidence", **dict.fromkeys(obstacles, 0)}
    for page in pages(request, "metrics", dict(filters, kind=kind)):
        eligible = page["eligible_by_kind"].get(kind, 0)
        regressions = [row["regressions"] for row in page["metrics"]]
        if any(type(n) is not int or n < 0 for n in [eligible, *regressions]) or sum(regressions) > eligible:
            raise ValueError("invalid counters")
        result["eligible_" + kind] += eligible
        result["regressions"] += sum(regressions)

    # Pseudonymous references deduplicate failures without exposing timestamps
    # or requesting raw task text. Both scans must finish before any write.
    seen = set()
    counts = Counter()
    for page in pages(request, "trajectories", dict(filters, status="FAILED", limit=12)):
        for row in page["trajectories"]:
            if (row["status"] != "FAILED" or row["rom_family"] != profile["rom_family"]
                    or row["android_api"] != profile["android_api"]
                    or row["app_version"] != profile["app_version"]):
                continue
            ref, obstacle = row["trajectory_id"], row["obstacle_type"]
            if not re.fullmatch(r"[a-f0-9]{32}", ref):
                raise ValueError("invalid trajectory reference")
            if ref not in seen and obstacle in obstacles:
                counts[obstacle] += 1
            seen.add(ref)
    result.update(counts)
    if not window:
        return dict(result, outcome="historical_diagnostic")
    result.update(window, date=date, timezone="Asia/Shanghai")
    obstacle = max(obstacles, key=lambda name: counts[name])
    if counts[obstacle] < 2 or result["eligible_" + kind] < 2:
        return result

    card = proposal(profile, kind, obstacle)
    result.update(outcome="draft_ready", hint=card["hint"])
    if kind == "strategies":
        result["route"] = card["route"]
    if submit:
        status, raw = request(kind, data=card)
        if status not in (200, 201):
            raise ValueError("review submission failed")
        reply = json.loads(raw, object_pairs_hook=unique_fields)
        if type(reply["version"]) is not int or reply["asset_id"] != card["asset_id"] or reply["version"] != card["version"]:
            raise ValueError("review response mismatch")
        if status == 201 and reply["status"] == "pending_review" and reply["duplicate"] is False:
            result["outcome"] = "pending_review"
        elif status == 200 and reply["duplicate"] is True:
            result["outcome"] = "already_recorded"
        else:
            raise ValueError("unexpected review state")
    return result


def main():
    parser = argparse.ArgumentParser(description=__doc__, allow_abbrev=False)
    parser.add_argument("--host", required=True, help="primary Relay Host on loopback")
    parser.add_argument("--port", type=int, default=18787)
    parser.add_argument("--submitter-token-file", required=True)
    parser.add_argument("--package-name", required=True)
    parser.add_argument("--rom-family", choices=ROMS, required=True)
    parser.add_argument("--android-api", type=int, required=True)
    parser.add_argument("--app-version", required=True)
    parser.add_argument("--scope", choices=("system", "third_party"), required=True)
    parser.add_argument("--kind", choices=("knowledge", "strategies"), default="knowledge")
    parser.add_argument("--date", action="append", default=[], metavar="YYYY-MM-DD",
                        help="one Asia/Shanghai calendar day; omit for historical diagnostics only")
    parser.add_argument("--submit", action="store_true", help="submit at most one pending draft for --date")
    args = parser.parse_args()
    if len(args.date) > 1 or (args.submit and not args.date):
        parser.error("specify exactly one --date for submission")
    date = args.date[0] if args.date else None
    if date is not None:
        try:
            day_window(date)  # reject invalid dates before accessing the token
        except ValueError as exc:
            parser.error(str(exc))
    if (not HOST.fullmatch(args.host) or not 1 <= args.port <= 65535
            or not PACKAGE.fullmatch(args.package_name) or len(args.package_name) > 160
            or args.package_name in ("com.wangzan101.mika", "com.wangzan101.mika.dev")
            or not 23 <= args.android_api <= 100 or not re.fullmatch(r"[1-9][0-9]{0,18}", args.app_version)):
        parser.error("invalid endpoint or app profile")
    profile = {name: getattr(args, name) for name in
               ("package_name", "rom_family", "android_api", "app_version", "scope")}
    key = load_key(args.submitter_token_file, SUBMITTER)

    def request(route, **kwargs):
        return exchange(args.host, args.port, route, key, **kwargs)

    print(json.dumps(daily(profile, request, args.submit, args.kind, date=date), sort_keys=True))


if __name__ == "__main__":
    try:
        main()
    except (OSError, ValueError, TypeError, KeyError, AttributeError, http.client.HTTPException):
        print("daily_review_incomplete; reconcile pending queue before retry", file=sys.stderr)
        sys.exit(2)
