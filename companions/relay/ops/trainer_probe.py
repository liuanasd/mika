#!/usr/bin/env python3
"""Probe the actual Relay over its private listener; never print bodies or keys."""
import argparse
import http.client
import json
import os
from pathlib import Path
import re
import stat
import sys

KEY = re.compile(rb"mktr_[0-9a-f]{64}\n?")
HOST = re.compile(r"[a-z0-9][a-z0-9.:-]{0,252}", re.I)
ROUTES = {"trajectories": "GET", "metrics": "GET", "knowledge": "POST",
          "strategies": "POST", "evaluations": "POST"}

def load_key(path, pattern=KEY):
    fd = os.open(path, os.O_RDONLY | os.O_NOFOLLOW | os.O_NONBLOCK)
    with os.fdopen(fd, "rb") as f:
        info = os.fstat(f.fileno())
        if not stat.S_ISREG(info.st_mode) or stat.S_IMODE(info.st_mode) not in (0o600, 0o640):
            raise ValueError("unsafe mode")
        raw = f.read(71)
    if not pattern.fullmatch(raw):
        raise ValueError("invalid format")
    return raw.rstrip(b"\n").decode("ascii")

def exchange(host, port, name, key=None, data=None, query=""):
    head = {"Host": host, "Connection": "close"}
    body = None
    if key is not None:
        head["Authorization"] = "Bearer " + key
    if ROUTES[name] == "POST":
        head["Content-Type"] = "application/json"
        body = json.dumps(data or {}, separators=(",", ":")).encode()
    conn = http.client.HTTPConnection("127.0.0.1", port, timeout=6)
    try:
        conn.request(ROUTES[name], "/api/v1/trainer/" + name + query, body, head)
        response = conn.getresponse()
        status = response.status
        raw = response.read(64 * 1024 + 1)
        if len(raw) > 64 * 1024:
            raise ValueError("unbounded probe response")
        return status, raw
    finally:
        conn.close()

def call(host, port, name, key=None, data=None, query=""):
    status, _ = exchange(host, port, name, key, data, query)
    return status

def main():
    p = argparse.ArgumentParser(description=__doc__)
    p.add_argument("--host", required=True)
    p.add_argument("--port", type=int, default=18787)
    p.add_argument("--protected-token-file", required=True)
    p.add_argument("--asset-tag", help="Opt in to mutations of disposable fixture rows only")
    args = p.parse_args()
    if not HOST.fullmatch(args.host) or not 1 <= args.port <= 65535:
        p.error("invalid Relay host or local port")
    if args.asset_tag and not re.fullmatch(r"[a-z0-9_]{1,18}", args.asset_tag):
        p.error("invalid fixture suffix")
    good = True

    def expect(label, result, allowed):
        nonlocal good
        ok = result in allowed
        good &= ok
        print(f"{label} HTTP={result} ok={str(ok).lower()}")

    for route in ROUTES:
        expect(f"{route}:no_auth", call(args.host, args.port, route), {401})
    try:
        key = load_key(args.protected_token_file)
    except (OSError, ValueError):
        print("token_file=unavailable_or_invalid")
        return 1
    wrong = "mktr_" + ("0" * 64 if key != "mktr_" + "0" * 64 else "1" * 64)
    for route in ROUTES:
        expect(f"{route}:wrong_auth", call(args.host, args.port, route, wrong), {401})
    for route in ("trajectories", "metrics"):
        expect(f"{route}:accepted", call(args.host, args.port, route, key), {200})
    if not args.asset_tag or not good:
        return int(not good)

    tag = "p4probe_" + args.asset_tag
    # The test package is deliberately nonexistent. Even successful writes
    # cannot provide advice or routing to a real device task.
    fixture = dict(version=1, package_name="org.mikafixture.trainerprobe",
                   rom_family="OriginOS", android_api=36, app_version="1",
                   scope="third_party", intent="storage", hint="search_entry")
    created = []
    try:
        for route, prefix in (("knowledge", "k_"), ("strategies", "s_")):
            asset_id = prefix + tag
            payload = dict(fixture, asset_id=asset_id)
            if route == "strategies":
                payload["route"] = "adaptive"
            status = call(args.host, args.port, route, key, payload)
            expect(f"{route}:fixture_created", status, {200, 201})
            if status in (200, 201):
                created.append(asset_id)
    finally:
        for asset_id in created:
            status = call(args.host, args.port, "evaluations", key,
                          dict(asset_id=asset_id, version=1, operation="stale"))
            expect("evaluations:fixture_retired", status, {200, 201})
    return int(not good)

if __name__ == "__main__":
    try:
        sys.exit(main())
    except (OSError, ValueError, http.client.HTTPException):
        print("probe_interrupted=true; reconcile fixture state before retrying", file=sys.stderr)
        sys.exit(2)
