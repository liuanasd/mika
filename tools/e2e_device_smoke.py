#!/usr/bin/env python3
"""Observe one authorized Mika run. Does not launch, drive or capture the phone.

Start Mika first on a dedicated test device. After READY, initiate the intended
task in Mika itself. Supply its local runId from an independent task receipt,
NOT by looking up the newest audit entry. No receipt / inaccessible run-as /
overlapping or rotated audits => no PASS. The result covers the local audit
only; business success and the visible UI need separate real-device evidence.
No raw screenshots, log files or fixtures are produced, even on failure.
"""

from __future__ import annotations

import argparse
from dataclasses import dataclass
import hashlib
import json
import math
import os
from pathlib import Path
import re
import shutil
import subprocess
import sys
import time
from typing import Any

DEFAULT_PACKAGE = "com.wangzan101.mika"
AUDIT_REL_PATH = "files/monitor/audit.jsonl"
MAX_WINDOW_SEC = 900
Event = dict[str, Any]


class EvidenceError(Exception):
    """Only constant, non-sensitive reason codes may cross the output boundary."""

    def __init__(self, reason: str, status: str = "UNVERIFIED") -> None:
        super().__init__(reason)
        self.status = status
        self.reason = reason


def require(condition: bool, reason: str, status: str = "UNVERIFIED") -> None:
    if not condition:
        raise EvidenceError(reason, status)


def resolve_adb(explicit: str | None) -> str:
    if explicit:
        return explicit
    env_adb = os.environ.get("ADB")
    if env_adb and Path(env_adb).is_file():
        return env_adb
    found = shutil.which("adb")
    if found:
        return found
    for name in ("ANDROID_HOME", "ANDROID_SDK_ROOT"):
        sdk = os.environ.get(name)
        if sdk:
            path = Path(sdk) / "platform-tools" / ("adb.exe" if os.name == "nt" else "adb")
            if path.is_file():
                return str(path)
    raise EvidenceError("ADB_NOT_AVAILABLE", "BLOCKED")


@dataclass(frozen=True)
class Device:
    adb: str
    serial: str
    package: str

    def read(self, *args: str) -> bytes:
        proc = subprocess.run(
            [self.adb, "-s", self.serial, *args], capture_output=True, timeout=20, stdin=subprocess.DEVNULL,
        )
        require(proc.returncode == 0, "DEVICE_READ_UNAVAILABLE", "BLOCKED")
        return proc.stdout

    def identity(self) -> tuple[str, str, str, str]:
        require(self.read("get-state").strip() == b"device", "NOT_ONLINE", "BLOCKED")
        pkg = self.read("shell", "dumpsys", "package", self.package).decode("utf-8")
        codes = re.findall(r"^\s*versionCode=(\d+)\b", pkg, flags=re.MULTILINE)
        names = re.findall(r"^\s*versionName=(\S+)", pkg, flags=re.MULTILINE)
        require(len(codes) == len(names) == 1 and f"Package [{self.package}]" in pkg,
                "AMBIGUOUS_INSTALLED_PACKAGE")
        require(bool(re.fullmatch(r"[0-9]+\.[0-9]+\.[0-9]+(?:-logs)?", names[0])), "UNEXPECTED_VERSION")
        boot = self.read("shell", "cat", "/proc/sys/kernel/random/boot_id").decode("ascii").strip()
        pid = self.read("shell", "pidof", self.package).decode("ascii").strip()
        require(bool(re.fullmatch(r"[a-f0-9]{8}(?:-[a-f0-9]{4}){3}-[a-f0-9]{12}", boot) and re.fullmatch(r"[1-9][0-9]*", pid)),
                "MISSING_BOOT_OR_PROCESS_IDENTITY")
        return codes[0], names[0], boot, pid

    def epoch(self) -> int:
        raw = self.read("shell", "date", "+%s").strip()
        require(raw.isdigit(), "BAD_DEVICE_CLOCK")
        return int(raw)

    def audit(self) -> bytes:
        # shell -T preserves the remote command's exit code and the exact
        # NDJSON prefix. Never fall back to an exported log or a prior file.
        raw = self.read("shell", "-T", "run-as", self.package, "cat", AUDIT_REL_PATH)
        require(len(raw) <= 3 * 1024 * 1024, "UNEXPECTED_AUDIT_SIZE")
        return raw

    def confirm_summary(self, run_id: str, since_ms: int, metrics: Event) -> int:
        # RunStore writes the named run summary separately from the rolling
        # audit. Never search other directories for a substitute.
        raw = self.read("shell", "-T", "run-as", self.package, "cat", f"files/runs/{run_id}/run.json")
        summary = json.loads(raw.decode("utf-8"), object_pairs_hook=unique_keys)
        require(isinstance(summary, dict) and summary.get("id") == run_id, "MISSING_MATCHING_RUN_SUMMARY")
        require(type(summary.get("startedAtMs")) is int
                and since_ms <= summary["startedAtMs"] <= metrics["taskStartMs"]
                and summary.get("endedAtMs") == metrics["taskEndMs"], "SUMMARY_TIME_MISMATCH")
        require(summary.get("outcome") == "succeeded", "SUMMARY_NOT_SUCCESSFUL")
        require(summary.get("verdict") in (None, "pass") and summary.get("judged") in (None, "done"),
                "SUMMARY_CONFLICT_OR_UNCERTAIN")
        require(summary.get("verdict") == "pass" or summary.get("judged") == "done",
                "NO_CORROBORATING_VERDICT")
        steps = summary.get("steps")
        require(type(steps) is int and steps > 0, "MISSING_STEP_COUNT")
        return steps

    def check_incidents(self, since: int, pid: str) -> None:
        # Read only crash/ANR tags in this window. Do not clear logcat.
        args = ("logcat", "-d", "-v", "epoch", "-T", f"{since}.000")
        fatal = self.read(*args, f"--pid={pid}", "-s", "AndroidRuntime:E")
        require(b"FATAL EXCEPTION" not in fatal, "PROCESS_CRASH", "FAIL")
        alerts = self.read(*args, "-b", "events", "-s", "am_anr:I", "am_crash:I", "am_proc_died:I")
        for line in alerts.splitlines():
            if self.package.encode() in line and re.search(rb"\bam_(?:anr|crash|proc_died)\b", line):
                raise EvidenceError("PROCESS_INCIDENT", "FAIL")


def unique_keys(pairs: list[tuple[str, Any]]) -> Event:
    obj: Event = {}
    for key, value in pairs:
        require(key not in obj, "AMBIGUOUS_JSON_FIELDS")
        obj[key] = value
    return obj


def parse_audit(raw: bytes) -> list[Event]:
    require(not raw or raw.endswith(b"\n"), "TRUNCATED_AUDIT")
    events: list[Event] = []
    for line in raw.splitlines():
        e = json.loads(line.decode("utf-8"), object_pairs_hook=unique_keys)
        require(isinstance(e, dict) and type(e.get("tsMs")) is int
                and isinstance(e.get("opName"), str) and bool(e["opName"])
                and e.get("kind") in ("op", "alert", "res")
                and (e.get("runId") is None or isinstance(e["runId"], str))
                and (e.get("detail") is None or isinstance(e["detail"], str))
                and e.get("status", "ok") in ("ok", "warn", "error"), "MALFORMED_AUDIT")
        events.append(e)
    return events


def analyze_run(events: list[Event], run_id: str, since_ms: int, until_ms: int) -> Event:
    # RuntimeAuditMonitor appends on IO dispatchers; use the device event
    # timestamps rather than assuming the physical append order is causal.
    task = [e for e in events if e["kind"] == "op"]
    require(bool(task), "NO_CURRENT_RUN")
    require(all(e.get("runId") == run_id for e in task), "MIXED_OR_UNRELATED_RUNS")
    require(all(since_ms <= e["tsMs"] < until_ms for e in task), "STALE_OR_FUTURE_EVENT")
    require(not any(e["kind"] == "alert" for e in events), "ALERT_DURING_RUN", "FAIL")
    starts = [e for e in task if e["opName"] == "task.start"]
    ends = [e for e in task if e["opName"] == "task.end"]
    require(len(starts) == len(ends) == 1, "MISSING_OR_DUPLICATE_BOUNDARY")
    start, end = starts[0], ends[0]
    require(start["tsMs"] < end["tsMs"] and all(
        start["tsMs"] <= e["tsMs"] <= end["tsMs"] for e in task
    ), "BROKEN_EVENT_WINDOW")
    # AuditJsonlStore omits the default ok status; the outcome still has to
    # be explicit. A missing detail is not an affirmative terminal receipt.
    require(start.get("status", "ok") == "ok", "BAD_START")
    require(end.get("status", "ok") == "ok", "UNSUCCESSFUL_TERMINAL", "FAIL")
    require(bool(re.match(r"^succeeded(?:\([^)]*\))?: ", end.get("detail") or "")), "NO_SUCCESS_RECEIPT")
    tools = [e for e in task if e["opName"].startswith("execute_tool:")]
    timings = [e for e in task if e["opName"] == "step.timing"]
    failed = sum(e.get("status") == "error" for e in tools)
    require(len(tools) > failed, "FALSE_DONE_NO_SUCCESSFUL_TOOL", "FAIL")
    require(failed * 2 < len(tools), "HIGH_TOOL_FAILURE_RATE", "FAIL")
    require(len(tools) == len(timings), "MISSING_TOOL_OR_TIMING")
    require(any(e["opName"] == "gen_ai.chat" and e.get("status") != "error" for e in task),
            "NO_MODEL_EVENT")
    # Missing rows cannot be repaired by combining unrelated partial runs.
    timed_tools: list[tuple[str, bool]] = []
    durations: list[int] = []
    for e in timings:
        match = re.search(r"\btool=([^\s]+)", e.get("detail") or "")
        if not match:
            raise EvidenceError("UNBOUND_STEP_TIMING")
        timed_tools.append((match[1], e.get("status") == "error"))
        ms = e.get("durationMs")
        require(type(ms) is int and ms >= 0, "BAD_STEP_TIMING")
        durations.append(ms)
    calls = [(e["opName"].removeprefix("execute_tool:"), e.get("status") == "error") for e in tools]
    require(sorted(timed_tools) == sorted(calls), "TOOL_TIMING_MISMATCH")
    expired = sum(bool(re.search(r"ref_expired|ref\s*过期|stale_ref", e["opName"] + " " + (e.get("detail") or ""), re.I))
                  for e in task)
    require(expired <= 2, "HIGH_REF_EXPIRED", "FAIL")
    durations.sort()
    return {
        "runIdSha256": hashlib.sha256(run_id.encode("ascii")).hexdigest(),
        "taskStartMs": start["tsMs"], "taskEndMs": end["tsMs"], "events": len(task),
        "timedTools": len(durations), "p50_ms": durations[math.ceil(len(durations) * 0.50) - 1],
        "p95_ms": durations[math.ceil(len(durations) * 0.95) - 1],
        "tool_calls": len(tools), "tool_failures": failed,
        "tool_failure_rate": round(failed / len(tools), 3), "ref_expired_count": expired,
    }


def observe(args: argparse.Namespace) -> Event:
    require(bool(re.fullmatch(r"[A-Za-z0-9][A-Za-z0-9_.:-]{0,127}", args.serial)), "BAD_SERIAL", "BLOCKED")
    require(1 <= args.wait_sec <= MAX_WINDOW_SEC, "BAD_WAIT_WINDOW", "BLOCKED")
    device = Device(resolve_adb(args.adb), args.serial, args.package)
    before = device.identity()
    baseline = device.audit()
    old_ids = {e.get("runId") for e in parse_audit(baseline)}
    # Round *up*: never accept an activity from the partial baseline second.
    since = device.epoch() + 1
    began = time.monotonic()
    time.sleep(1.1)
    print("READY: run the authorized task once in Mika. Supply its independent local runId.", file=sys.stderr, flush=True)
    if args.run_id_stdin:
        run_id = sys.stdin.readline(160).strip()
    else:
        run_id = args.expected_run_id
        time.sleep(args.wait_sec)
    require(bool(re.fullmatch(r"[0-9]{8}-[0-9]{6}-[a-z0-9]{6}", run_id)), "NO_INTENDED_RUN_ID")
    require(run_id not in old_ids, "RUN_ALREADY_PRESENT")
    elapsed = time.monotonic() - began
    require(elapsed <= MAX_WINDOW_SEC + 2, "OBSERVATION_EXPIRED")
    after = device.audit()
    require(after.startswith(baseline) and len(after) > len(baseline), "NO_CONTIGUOUS_AUDIT_APPEND")
    events = parse_audit(after[len(baseline):])
    until = device.epoch() + 1
    require(abs((until - since) - (time.monotonic() - began)) < 3, "DEVICE_CLOCK_CHANGED")
    metrics = analyze_run(events, run_id, since * 1000, until * 1000)
    metrics["steps"] = device.confirm_summary(run_id, since * 1000, metrics)
    device.check_incidents(since, before[3])
    require(device.identity() == before, "DEVICE_PACKAGE_OR_PROCESS_CHANGED")
    return {"package": args.package, "versionCode": before[0], "versionName": before[1], "auditMetrics": metrics}


def main() -> int:
    parser = argparse.ArgumentParser(description=__doc__, allow_abbrev=False)
    parser.add_argument("--adb", help="Path to adb")
    parser.add_argument("--serial", required=True, help="Explicit authorized device serial")
    parser.add_argument("--package", default=DEFAULT_PACKAGE, choices=[DEFAULT_PACKAGE + ext for ext in ("", ".dev", ".logs")])
    binding = parser.add_mutually_exclusive_group(required=True)
    binding.add_argument("--expected-run-id", help="Independent local runId known before observation (not cloud task_id)")
    binding.add_argument("--run-id-stdin", action="store_true", help="Read independent local runId from stdin after real completion")
    parser.add_argument("--wait-sec", type=int, default=60, help="Observation seconds for pre-bound mode")
    parser.add_argument("--json", action="store_true", help="Write only a redacted JSON summary to stdout")
    args = parser.parse_args()
    report: Event = {"scope": "current_run_local_audit_only"}
    try:
        result = observe(args)
    except EvidenceError as exc:
        report.update(overall=exc.status, reason=exc.reason)
    except (OSError, subprocess.SubprocessError):
        report.update(overall="BLOCKED", reason="OBSERVER_UNAVAILABLE")
    except (ValueError, RecursionError):
        report.update(overall="UNVERIFIED", reason="MALFORMED_DEVICE_DATA")
    else:
        report.update(overall="PASS", **result)
    if args.json:
        print(json.dumps(report, indent=2))
    else:
        print(f"[{report['overall']}] {report['scope']}: {report.get('reason', 'current audit verified')}")
        if "auditMetrics" in report:
            print(json.dumps(report["auditMetrics"]))
    return 0 if report["overall"] == "PASS" else 1


if __name__ == "__main__":
    raise SystemExit(main())
