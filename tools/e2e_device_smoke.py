#!/usr/bin/env python3
"""Lightweight real-device ADB smoke check and audit scanner for Mika (Aura).

Stdlib-only script intended for quick Windows/Linux local verification:
  1. Verifies ADB connection & installed package version, clears logcat, launches
     MainActivity, waits 3s, and scans logcat for FATAL EXCEPTION / ANR / process death.
  2. Captures a PNG screenshot to `build/e2e-smoke/screen.png` for visual inspection.
  3. Pulls `files/monitor/audit.jsonl` via `run-as`, summarizes the latest task's
     P50/P95 step latency, tool failure rate, `ref_expired` count (> 2 alerts),
     and false-Done detection (`0` successful tools yet marked `succeeded`).
  4. Optionally exports a sanitized bug fixture (`--capture-fixture <name>`) to
     `core/src/test/resources/fixtures/real-bugs/<name>/`.
"""

from __future__ import annotations

import argparse
from dataclasses import asdict, dataclass
import json
import math
import os
from pathlib import Path
import re
import shutil
import struct
import subprocess
import sys
import time
from typing import Any

DEFAULT_SERIAL = "10AD9L003E002BA"
DEFAULT_PACKAGE = "com.wangzan101.mika"
MAIN_ACTIVITY = "com.wangzan101.mika.ui.MainActivity"
AUDIT_REL_PATH = "files/monitor/audit.jsonl"
PNG_MAGIC = b"\x89PNG\r\n\x1a\n"

SECRET_PATTERNS: list[tuple[re.Pattern[str], str]] = [
    (re.compile(r"\bsk-[A-Za-z0-9_\-]{12,}\b"), "sk-***REDACTED***"),
    (re.compile(r"\bAIza[0-9A-Za-z\-_]{20,}\b"), "AIza***REDACTED***"),
    (re.compile(r"\bgh[pousr]_[A-Za-z0-9]{16,}\b"), "gh_***REDACTED***"),
    (re.compile(r"(?i)(Bearer\s+)[A-Za-z0-9._\-]{12,}"), r"\1***REDACTED***"),
    (re.compile(r"\b1[3-9]\d{9}\b"), "1**********"),
    (re.compile(r"[A-Za-z0-9._%+\-]+@[A-Za-z0-9.\-]+\.[A-Za-z]{2,}"), "***@***.***"),
]


@dataclass
class CheckResult:
    name: str
    status: str  # PASS | FAIL | WARN | SKIP
    detail: str


def repo_root() -> Path:
    return Path(__file__).resolve().parent.parent


def resolve_adb(explicit: str | None = None) -> str:
    if explicit:
        return explicit
    env_adb = os.environ.get("ADB")
    if env_adb and Path(env_adb).is_file():
        return env_adb
    which_adb = shutil.which("adb")
    if which_adb:
        return which_adb
    for sdk_env in ("ANDROID_HOME", "ANDROID_SDK_ROOT"):
        sdk = os.environ.get(sdk_env)
        if sdk:
            cand = Path(sdk) / "platform-tools" / ("adb.exe" if os.name == "nt" else "adb")
            if cand.is_file():
                return str(cand)
    win_default = Path(r"D:\Android\Sdk\platform-tools\adb.exe")
    if win_default.is_file():
        return str(win_default)
    return "adb"


def run_cmd(cmd: list[str], timeout: int = 20) -> subprocess.CompletedProcess[bytes]:
    return subprocess.run(cmd, capture_output=True, timeout=timeout)


def list_online_devices(adb: str) -> list[str]:
    proc = run_cmd([adb, "devices"], timeout=10)
    out = proc.stdout.decode("utf-8", errors="replace")
    devices: list[str] = []
    for line in out.splitlines():
        parts = line.strip().split()
        if len(parts) >= 2 and parts[1] == "device":
            devices.append(parts[0])
    return devices


def pick_serial(adb: str, requested: str | None) -> str:
    online = list_online_devices(adb)
    if requested:
        if requested not in online:
            raise RuntimeError(f"Device '{requested}' is not online. Online devices: {online or 'none'}")
        return requested
    if DEFAULT_SERIAL in online:
        return DEFAULT_SERIAL
    if online:
        return online[0]
    raise RuntimeError("No online ADB device found. Connect iQOO 11S or pass --serial.")


def get_package_version(adb: str, serial: str, pkg: str) -> tuple[bool, str]:
    proc = run_cmd([adb, "-s", serial, "shell", "dumpsys", "package", pkg], timeout=15)
    text = proc.stdout.decode("utf-8", errors="replace")
    if f"Unable to find package: {pkg}" in text or "versionCode=" not in text:
        return False, f"Package {pkg} not installed on {serial}"
    vc = re.search(r"versionCode=(\d+)", text)
    vn = re.search(r"versionName=([^\s]+)", text)
    return True, f"versionName={vn.group(1) if vn else '?'} versionCode={vc.group(1) if vc else '?'}"


def check_cold_start(adb: str, serial: str, pkg: str, wait_sec: float = 3.0) -> CheckResult:
    ok_pkg, ver_info = get_package_version(adb, serial, pkg)
    if not ok_pkg:
        return CheckResult("package_and_launch", "FAIL", ver_info)

    run_cmd([adb, "-s", serial, "shell", "input", "keyevent", "KEYCODE_WAKEUP"], timeout=8)
    run_cmd([adb, "-s", serial, "logcat", "-c"], timeout=10)
    component = f"{pkg}/{MAIN_ACTIVITY}"
    launch = run_cmd(
        [adb, "-s", serial, "shell", "am", "start", "-W", "-n", component],
        timeout=20,
    )
    launch_out = (launch.stdout + launch.stderr).decode("utf-8", errors="replace").strip()
    if launch.returncode != 0 or "Error" in launch_out:
        return CheckResult("package_and_launch", "FAIL", f"{ver_info}; am start failed: {launch_out}")

    time.sleep(wait_sec)

    pid_proc = run_cmd([adb, "-s", serial, "shell", "pidof", pkg], timeout=10)
    pid = pid_proc.stdout.decode("utf-8", errors="replace").strip()

    log_proc = run_cmd([adb, "-s", serial, "logcat", "-d", "-v", "time", "-t", "500"], timeout=15)
    logs = log_proc.stdout.decode("utf-8", errors="replace")

    fatal_hits: list[str] = []
    for idx, line in enumerate(logs.splitlines()):
        if "FATAL EXCEPTION" in line or f"ANR in {pkg}" in line:
            window = logs.splitlines()[idx : idx + 4]
            joined = " | ".join(l.strip() for l in window)
            if pkg in joined or "FATAL EXCEPTION" in line:
                fatal_hits.append(joined[:240])
        elif "AndroidRuntime" in line and " E " in line and pkg in line:
            fatal_hits.append(line.strip()[:240])

    if fatal_hits:
        return CheckResult(
            "package_and_launch",
            "FAIL",
            f"{ver_info}; crash/ANR detected after launch: {fatal_hits[0]}",
        )
    if not pid:
        return CheckResult(
            "package_and_launch",
            "FAIL",
            f"{ver_info}; process {pkg} exited within {wait_sec:.0f}s of launch",
        )
    return CheckResult("package_and_launch", "PASS", f"{ver_info}; alive pid={pid}; zero FATAL/ANR in {wait_sec:.0f}s")


def parse_png_dimensions(data: bytes) -> tuple[int, int] | None:
    if len(data) < 24 or not data.startswith(PNG_MAGIC) or data[12:16] != b"IHDR":
        return None
    w, h = struct.unpack(">II", data[16:24])
    return w, h


def capture_screenshot(adb: str, serial: str, dest: Path) -> CheckResult:
    dest.parent.mkdir(parents=True, exist_ok=True)
    proc = run_cmd([adb, "-s", serial, "exec-out", "screencap", "-p"], timeout=20)
    raw = proc.stdout
    dims = parse_png_dimensions(raw)
    if proc.returncode != 0 or dims is None or len(raw) < 10_000:
        err = proc.stderr.decode("utf-8", errors="replace").strip()
        return CheckResult("screenshot_capture", "FAIL", f"Invalid screencap ({len(raw)} bytes): {err}")
    dest.write_bytes(raw)
    w, h = dims
    if len(raw) < 35_000:
        return CheckResult(
            "screenshot_capture",
            "WARN",
            f"{dest} ({w}x{h}, {len(raw)} bytes — compressed size unusually small; screen may be off/black)",
        )
    return CheckResult("screenshot_capture", "PASS", f"{dest} ({w}x{h}, {len(raw)} bytes)")


def pull_audit_jsonl(adb: str, serial: str, pkg: str) -> tuple[str | None, str | None]:
    probe = run_cmd([adb, "-s", serial, "shell", "run-as", pkg, "ls", AUDIT_REL_PATH], timeout=10)
    if probe.returncode != 0:
        msg = (probe.stdout + probe.stderr).decode("utf-8", errors="replace").strip()
        if "No such file" in msg or probe.returncode == 1 and not msg:
            return None, f"{AUDIT_REL_PATH} not created on device yet"
        return None, f"run-as probe note: {msg}"

    cat = run_cmd([adb, "-s", serial, "exec-out", "run-as", pkg, "cat", AUDIT_REL_PATH], timeout=15)
    if cat.returncode != 0:
        err = cat.stderr.decode("utf-8", errors="replace").strip()
        return None, f"Failed to read {AUDIT_REL_PATH}: {err}"
    return cat.stdout.decode("utf-8", errors="replace"), None


def percentile(values: list[int], pct: float) -> int:
    if not values:
        return 0
    ordered = sorted(values)
    rank = max(0, min(len(ordered) - 1, math.ceil(pct * len(ordered)) - 1))
    return ordered[rank]


def parse_audit_events(raw: str) -> list[dict[str, Any]]:
    events: list[dict[str, Any]] = []
    for line in raw.splitlines():
        line = line.strip()
        if not line:
            continue
        try:
            obj = json.loads(line)
            if isinstance(obj, dict):
                events.append(obj)
        except json.JSONDecodeError:
            continue
    return events


def analyze_latest_run(events: list[dict[str, Any]]) -> tuple[CheckResult, dict[str, Any]]:
    task_runs = [e.get("runId") for e in events if e.get("runId") and str(e.get("opName", "")).startswith(("task.", "step.", "execute_tool:"))]
    if not task_runs:
        return CheckResult("audit_redlines", "SKIP", f"audit.jsonl loaded ({len(events)} events), no task runs recorded yet"), {}

    latest_run_id = str(task_runs[-1])
    run_events = [e for e in events if e.get("runId") == latest_run_id]

    step_durations: list[int] = []
    tool_total = 0
    tool_fail = 0
    tool_ok = 0
    ref_expired_count = 0
    task_end_status: str | None = None
    task_end_detail: str = ""

    for ev in run_events:
        op = str(ev.get("opName", ""))
        status = str(ev.get("status", "ok"))
        detail = str(ev.get("detail") or "")

        if op == "step.timing":
            dur = ev.get("durationMs")
            if isinstance(dur, (int, float)) and dur >= 0:
                step_durations.append(int(dur))
        elif op.startswith("execute_tool:"):
            tool_total += 1
            if status == "error":
                tool_fail += 1
            else:
                tool_ok += 1
        elif op == "task.end":
            task_end_status = status
            task_end_detail = detail

        hay = f"{op} {detail}".lower()
        if "ref_expired" in hay or "ref 过期" in hay or "ref过期" in hay or "stale_ref" in hay:
            ref_expired_count += 1

    p50 = percentile(step_durations, 0.50)
    p95 = percentile(step_durations, 0.95)
    fail_rate = (tool_fail / tool_total) if tool_total > 0 else 0.0

    false_done = (
        task_end_status == "ok"
        and task_end_detail.startswith("succeeded")
        and tool_total > 0
        and tool_ok == 0
    )

    alerts: list[str] = []
    if ref_expired_count > 2:
        alerts.append(f"HIGH ref_expired count={ref_expired_count} (>2)")
    if false_done:
        alerts.append("FALSE_DONE: task marked succeeded with 0 successful tool calls")

    metrics = {
        "runId": latest_run_id,
        "events": len(run_events),
        "steps": len(step_durations),
        "p50_ms": p50,
        "p95_ms": p95,
        "tool_calls": tool_total,
        "tool_failures": tool_fail,
        "tool_failure_rate": round(fail_rate, 3),
        "ref_expired_count": ref_expired_count,
        "task_end_status": task_end_status,
        "false_done": false_done,
        "alerts": alerts,
    }
    summary = (
        f"runId={latest_run_id} steps={len(step_durations)} P50={p50}ms P95={p95}ms "
        f"tools={tool_ok}/{tool_total} ok (fail_rate={fail_rate:.1%}) ref_expired={ref_expired_count}"
    )
    if alerts:
        return CheckResult("audit_redlines", "FAIL", f"{summary}; ALERTS: {'; '.join(alerts)}"), metrics
    if tool_total > 0 and fail_rate >= 0.5:
        return CheckResult("audit_redlines", "WARN", f"{summary}; high tool failure rate"), metrics
    return CheckResult("audit_redlines", "PASS", summary), metrics


def sanitize_text(text: str) -> str:
    out = text
    for pattern, repl in SECRET_PATTERNS:
        out = pattern.sub(repl, out)
    return out


def save_fixture(name: str, screen_path: Path, raw_audit: str | None, metrics: dict[str, Any]) -> Path:
    safe_name = re.sub(r"[^A-Za-z0-9._\-]", "_", name).strip("._") or "bug-sample"
    fixture_dir = repo_root() / "core" / "src" / "test" / "resources" / "fixtures" / "real-bugs" / safe_name
    fixture_dir.mkdir(parents=True, exist_ok=True)
    if screen_path.is_file():
        shutil.copy2(screen_path, fixture_dir / "screen.png")
    if raw_audit is not None:
        lines = raw_audit.splitlines()[-120:]
        sanitized = "\n".join(sanitize_text(line) for line in lines) + "\n"
        (fixture_dir / "audit_excerpt.jsonl").write_text(sanitized, encoding="utf-8")
    (fixture_dir / "metadata.json").write_text(
        json.dumps({"fixture": safe_name, "capturedAt": time.strftime("%Y-%m-%dT%H:%M:%S"), "auditMetrics": metrics}, indent=2, ensure_ascii=False),
        encoding="utf-8",
    )
    return fixture_dir


def main() -> int:
    parser = argparse.ArgumentParser(description="Real-device ADB smoke check & audit scanner for Mika")
    parser.add_argument("--adb", default=None, help="Path to adb binary")
    parser.add_argument("--serial", default=None, help=f"ADB device serial (default: auto or {DEFAULT_SERIAL})")
    parser.add_argument("--package", default=DEFAULT_PACKAGE, help="Android application package")
    parser.add_argument("--output-dir", default=str(repo_root() / "build" / "e2e-smoke"), help="Artifact output directory")
    parser.add_argument("--wait-sec", type=float, default=3.0, help="Seconds to wait after cold launch before crash scan")
    parser.add_argument("--skip-launch", action="store_true", help="Skip foreground launch check (never force-stops Mika)")
    parser.add_argument("--capture-fixture", default=None, help="Save sanitized screen.png + audit excerpt under real-bugs/<name>/")
    parser.add_argument("--json", action="store_true", help="Print JSON report to stdout")
    args = parser.parse_args()

    if not re.fullmatch(r"[A-Za-z][A-Za-z0-9_]*(?:\.[A-Za-z][A-Za-z0-9_]*)+", args.package):
        parser.error("Invalid Android package name")

    adb = resolve_adb(args.adb)
    try:
        serial = pick_serial(adb, args.serial)
    except RuntimeError as exc:
        print(f"[FAIL] adb_device: {exc}", file=sys.stderr)
        return 1

    out_dir = Path(args.output_dir)
    out_dir.mkdir(parents=True, exist_ok=True)
    screen_path = out_dir / "screen.png"

    results: list[CheckResult] = [CheckResult("adb_device", "PASS", f"serial={serial} adb={adb}")]

    if args.skip_launch:
        ok_pkg, ver_info = get_package_version(adb, serial, args.package)
        results.append(CheckResult("package_and_launch", "PASS" if ok_pkg else "FAIL", f"skip-launch; {ver_info}"))
    else:
        results.append(check_cold_start(adb, serial, args.package, wait_sec=args.wait_sec))

    results.append(capture_screenshot(adb, serial, screen_path))

    raw_audit, audit_note = pull_audit_jsonl(adb, serial, args.package)
    audit_metrics: dict[str, Any] = {}
    if raw_audit is None:
        results.append(CheckResult("audit_redlines", "SKIP", audit_note or "no audit.jsonl"))
    else:
        (out_dir / "audit.jsonl").write_text(raw_audit, encoding="utf-8")
        events = parse_audit_events(raw_audit)
        res, audit_metrics = analyze_latest_run(events)
        results.append(res)

    fixture_dir: Path | None = None
    if args.capture_fixture:
        fixture_dir = save_fixture(args.capture_fixture, screen_path, raw_audit, audit_metrics)
        results.append(CheckResult("capture_fixture", "PASS", str(fixture_dir)))

    has_fail = any(r.status == "FAIL" for r in results)
    report = {
        "serial": serial,
        "package": args.package,
        "overall": "FAIL" if has_fail else "PASS",
        "checks": [asdict(r) for r in results],
        "auditMetrics": audit_metrics,
        "screenshotPath": str(screen_path) if screen_path.is_file() else None,
        "fixtureDir": str(fixture_dir) if fixture_dir else None,
    }
    (out_dir / "smoke-report.json").write_text(json.dumps(report, indent=2, ensure_ascii=False), encoding="utf-8")

    if args.json:
        print(json.dumps(report, indent=2, ensure_ascii=False))
    else:
        print(f"=== Mika E2E Device Smoke ({serial} / {args.package}) -> {report['overall']} ===")
        for r in results:
            print(f"[{r.status}] {r.name}: {r.detail}")
        print(f"Report saved: {out_dir / 'smoke-report.json'}")

    return 1 if has_fail else 0


if __name__ == "__main__":
    raise SystemExit(main())
