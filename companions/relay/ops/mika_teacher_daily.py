#!/usr/bin/env python3
"""Bounded loopback producer for yesterday. No scheduler or reviewer inside Relay."""
import argparse
from collections import Counter
import datetime as dt
import hashlib
import http.client
import json
import os
from pathlib import Path
import re
import stat
import sys
import time
from zoneinfo import ZoneInfo

import mika_teacher_cron as teacher
from trainer_probe import HOST, exchange, load_key

FIELDS = ("package_name", "rom_family", "android_api", "app_version", "scope")
KINDS = ("knowledge", "strategies")
MAX_PROFILES, MAX_REQUESTS, MAX_SECONDS = 8, 256, 120


def checked(path, directory=False):
    # The service unit uses fixed, root-provisioned paths. Never search homes,
    # guess another credential or accept a symlink along a configured path.
    path = Path(path)
    if not path.is_absolute() or path.resolve(strict=True) != path:
        raise ValueError("unsafe path")
    for parent in path.parents:
        info = parent.stat()
        # A private test directory may live under a root-owned sticky /tmp.
        # Never accept a shared writable *direct* parent for a protected file.
        sticky_ancestor = (parent != path.parent and info.st_uid == 0
                           and info.st_mode & stat.S_ISVTX)
        if info.st_uid not in (0, os.geteuid()) or (info.st_mode & 0o022 and not sticky_ancestor):
            raise ValueError("untrusted parent")
    info = path.lstat()
    if directory:
        ok = (stat.S_ISDIR(info.st_mode) and info.st_uid == os.geteuid()
              and stat.S_IMODE(info.st_mode) == 0o700)
    else:
        ok = (stat.S_ISREG(info.st_mode) and info.st_uid in (0, os.geteuid())
              and stat.S_IMODE(info.st_mode) in (0o600, 0o640))
    if not ok:
        raise ValueError("unsafe local object")
    return path


def read_profiles(path):
    fd = os.open(checked(path), os.O_RDONLY | os.O_NOFOLLOW | os.O_NONBLOCK)
    with os.fdopen(fd, "rb") as stream:
        raw = stream.read(8193)
    if len(raw) > 8192:
        raise ValueError("oversized config")
    cfg = json.loads(raw, object_pairs_hook=teacher.unique_fields)
    if not isinstance(cfg, dict) or set(cfg) != {"host", "port", "profiles"}:
        raise ValueError("invalid config")
    host, port, rows = cfg["host"], cfg["port"], cfg["profiles"]
    if (not HOST.fullmatch(host) or type(port) is not int or not 1 <= port <= 65535
            or not isinstance(rows, list) or not 1 <= len(rows) <= MAX_PROFILES):
        raise ValueError("invalid endpoint or profile count")
    profiles = {}
    for row in rows:
        if not isinstance(row, dict) or set(row) != set(FIELDS):
            raise ValueError("unexpected profile fields")
        pkg, rom, api, version, scope = (row[k] for k in FIELDS)
        if (not teacher.PACKAGE.fullmatch(pkg) or len(pkg) > 160
                or pkg in ("com.wangzan101.mika", "com.wangzan101.mika.dev")
                or rom not in teacher.ROMS or type(api) is not int or not 23 <= api <= 100
                or not re.fullmatch(r"[1-9][0-9]{0,18}", version)
                or scope not in ("third_party", "system")):
            raise ValueError("invalid profile")
        if profiles.setdefault((pkg, rom, api, version), row) != row:
            raise ValueError("conflicting scopes")
    return host, port, list(profiles.values())


def claim(directory, date):
    # Never retry an interrupted mutation on a timer. A private file is kept
    # even on SIGKILL. Approval and the user database are not accessible here.
    directory = checked(directory, directory=True)
    path = directory / (date + ".claim")
    fd = os.open(path, os.O_EXCL | os.O_CREAT | os.O_WRONLY | os.O_NOFOLLOW, 0o600)
    with os.fdopen(fd, "wb") as stream:
        stream.write(b"started\n")
        stream.flush()
        os.fsync(stream.fileno())
    parent = os.open(directory, os.O_RDONLY | os.O_DIRECTORY | os.O_NOFOLLOW)
    try:
        os.fsync(parent)
    finally:
        os.close(parent)
    return path


def timer_context(start):
    # Reported activation metadata, NOT proof of systemd provenance. Verify
    # against the independent system journal on the host before review.
    invocation = os.environ.get("INVOCATION_ID", "")
    trigger = os.environ.get("TRIGGER_TIMER_REALTIME_USEC", "")
    if (os.environ.get("TRIGGER_UNIT") != "mika-teacher-daily.timer"
            or not re.fullmatch(r"[0-9a-f]{32}", invocation) or int(invocation, 16) == 0
            or not re.fullmatch(r"[1-9][0-9]{14,17}", trigger)
            or not 0 <= start - int(trigger) // 1000000 <= 150):
        raise ValueError("timer metadata unavailable")
    return dict(invocation_sha256=hashlib.sha256(invocation.encode()).hexdigest(),
                trigger_ts=int(trigger) // 1000000, start_ts=start, pending_commitments=[])


def run(args):
    start = int(time.time())
    evidence = timer_context(start) if args.require_timer else {}
    host, port, profiles = read_profiles(args.profiles_file)
    key = load_key(checked(args.submitter_token_file), teacher.SUBMITTER)
    yesterday = dt.datetime.fromtimestamp(start, ZoneInfo("Asia/Shanghai")).date() - dt.timedelta(days=1)
    date = yesterday.isoformat()
    window = teacher.day_window(date)
    receipt = claim(args.state_dir, date) if args.submit else None
    deadline = time.monotonic() + MAX_SECONDS
    remaining = MAX_REQUESTS
    outcomes = Counter()

    def request(route, *, query="", data=None):
        nonlocal remaining, wrote
        if remaining <= 0 or time.monotonic() >= deadline:
            raise ValueError("daily budget")
        remaining -= 1
        if route in ("trajectories", "metrics") and data is None:
            return exchange(host, port, route, key, query=query)
        if (not args.submit or wrote or route != kind or query
                or data.get("status") != "pending_review"):
            raise ValueError("not a single pending draft")
        wrote = True
        reply = exchange(host, port, route, key, data=data)
        if evidence and reply[0] == 201:
            evidence["pending_commitments"].append(
                teacher.private_commitment(date, evidence["invocation_sha256"], kind, data))
        return reply

    for profile in profiles:
        for kind in KINDS:
            wrote = False
            result = teacher.daily(profile, request, submit=args.submit, kind=kind, date=date)
            outcomes[result["outcome"]] += 1
    # No profile identifiers, tickets, hints, request bodies or credentials.
    summary = dict(date=date, **window, dry_run=not args.submit, profiles=len(profiles),
                   outcomes=outcomes, requests=MAX_REQUESTS - remaining, scan_complete=True)
    if evidence:
        evidence["finish_ts"] = int(time.time())
        if not 0 <= evidence["finish_ts"] - start <= 150:
            raise ValueError("clock or activation drift")
        summary.update(evidence)
    if receipt is not None:
        fd = os.open(receipt, os.O_APPEND | os.O_WRONLY | os.O_NOFOLLOW | os.O_NONBLOCK)
        with os.fdopen(fd, "a", encoding="ascii") as stream:
            stream.write(json.dumps(summary, sort_keys=True) + "\n")
            stream.flush()
            os.fsync(stream.fileno())
    return summary


def main():
    cli = argparse.ArgumentParser(description=__doc__, allow_abbrev=False)
    cli.add_argument("--profiles-file", required=True)
    cli.add_argument("--submitter-token-file", required=True)
    cli.add_argument("--state-dir", help="private 0700 directory required for --submit")
    cli.add_argument("--require-timer", action="store_true",
                     help="require fresh manager timer metadata before any read, claim or submission")
    cli.add_argument("--submit", action="store_true", help="submit pending drafts, never approve")
    args = cli.parse_args()
    if args.submit and not args.state_dir:
        cli.error("missing --state-dir")
    try:
        print(json.dumps(run(args), sort_keys=True))
    except FileExistsError:
        print("daily_claim_exists; reconcile before any repeat", file=sys.stderr)
        return 3
    except (OSError, ValueError, TypeError, KeyError, AttributeError, RecursionError, http.client.HTTPException):
        print("daily_incomplete; check configuration and reconcile pending queue before retry", file=sys.stderr)
        return 2
    return 0


if __name__ == "__main__":
    sys.exit(main())
