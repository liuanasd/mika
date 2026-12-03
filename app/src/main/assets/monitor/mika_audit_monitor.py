#!/usr/bin/env python3
"""
Mika Built-in Operations & Resource Audit Monitor Script (OpenTelemetry-aligned, stdlib-only).

Runs either:
  1. On-device inside Mika's Linux sandbox against `files/monitor/audit.jsonl`
  2. From PC via ADB: `python mika_audit_monitor.py --adb [serial]` (also inspects dumpsys meminfo/gfxinfo/power)
  3. Continuous watch mode: `python mika_audit_monitor.py --adb --watch`
  4. Standard JSON/OTel-friendly export: `python mika_audit_monitor.py --adb --json`

Zero disruption to running tasks (100% passive read-only inspection).
"""

from __future__ import annotations

import argparse
import json
import os
import re
import subprocess
import sys
import time
from collections import defaultdict
from pathlib import Path
from typing import Any

PKG = "com.wangzan101.mika"
DEFAULT_DEVICE_LOG = "files/monitor/audit.jsonl"


def _resolve_adb() -> str:
    env_adb = os.environ.get("ADB")
    if env_adb and Path(env_adb).is_file():
        return env_adb
    for sdk_env in ("ANDROID_HOME", "ANDROID_SDK_ROOT"):
        sdk = os.environ.get(sdk_env)
        if sdk:
            cand = Path(sdk) / "platform-tools" / ("adb.exe" if os.name == "nt" else "adb")
            if cand.is_file():
                return str(cand)
    return "adb"


def run_adb(args: list[str], serial: str | None = None, timeout: int = 12) -> str:
    cmd = [_resolve_adb()]
    if serial:
        cmd += ["-s", serial]
    cmd += args
    try:
        res = subprocess.run(cmd, capture_output=True, text=True, encoding="utf-8", errors="replace", timeout=timeout)
        return res.stdout or ""
    except Exception as exc:
        return f"__ADB_ERROR__:{exc}"


def load_events_from_text(raw: str) -> list[dict[str, Any]]:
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


def parse_dumpsys_meminfo(text: str) -> dict[str, Any]:
    out: dict[str, Any] = {}
    m_pss = re.search(r"TOTAL PSS:\s*(\d+)", text)
    if m_pss:
        out["total_pss_mb"] = round(int(m_pss.group(1)) / 1024.0, 1)
    m_java = re.search(r"Java Heap:\s*(\d+)", text)
    if m_java:
        out["java_heap_mb"] = round(int(m_java.group(1)) / 1024.0, 1)
    m_native = re.search(r"Native Heap:\s*(\d+)", text)
    if m_native:
        out["native_heap_mb"] = round(int(m_native.group(1)) / 1024.0, 1)
    m_views = re.search(r"Views:\s*(\d+)\s+ViewRootImpl:\s*(\d+)", text)
    if m_views:
        out["views"] = int(m_views.group(1))
        out["view_roots"] = int(m_views.group(2))
    return out


def parse_dumpsys_gfxinfo(text: str) -> dict[str, Any]:
    out: dict[str, Any] = {}
    m_total = re.search(r"Total frames rendered:\s*(\d+)", text)
    m_jank = re.search(r"Janky frames:\s*(\d+)\s*\(([\d.]+)%\)", text)
    m_p95 = re.search(r"95th percentile:\s*(\d+)ms", text)
    m_p99 = re.search(r"99th percentile:\s*(\d+)ms", text)
    if m_total:
        out["total_frames"] = int(m_total.group(1))
    if m_jank:
        out["janky_frames"] = int(m_jank.group(1))
        out["jank_pct"] = float(m_jank.group(2))
    if m_p95:
        out["p95_frame_ms"] = int(m_p95.group(1))
    if m_p99:
        out["p99_frame_ms"] = int(m_p99.group(1))
    return out


def parse_wakelocks(text: str) -> list[str]:
    locks: list[str] = []
    in_active_section = False
    for line in text.splitlines():
        if re.match(r"^Wake Locks:\s*size=", line):
            in_active_section = True
            continue
        if in_active_section:
            if not line.startswith(" "):
                break
            if "Mika:" in line or PKG in line:
                locks.append(line.strip())
    return locks[:12]


def analyze_events(events: list[dict[str, Any]], device_live: dict[str, Any] | None = None) -> dict[str, Any]:
    ops = [e for e in events if e.get("kind") == "op"]
    res_samples = [e for e in events if e.get("kind") == "res"]

    tools: dict[str, dict[str, Any]] = defaultdict(lambda: {"calls": 0, "failures": 0, "durations": []})
    models: dict[str, dict[str, Any]] = defaultdict(
        lambda: {"calls": 0, "latencies": [], "in_tokens": 0, "out_tokens": 0, "tps_list": [], "timed_out": 0, "timed_ms": 0}
    )
    step_timings: list[dict[str, float]] = []
    states: dict[str, int] = defaultdict(int)
    failed_tasks = 0
    succeeded_tasks = 0

    for e in ops:
        name = str(e.get("opName", ""))
        status = str(e.get("status", "ok"))
        dur = e.get("durationMs")
        if name == "step.timing":
            m = e.get("metrics") or {}
            p = float(m.get("perceive_ms", 0.0))
            l = float(m.get("llm_ms", 0.0))
            a = float(m.get("act_ms", 0.0))
            w = float(m.get("wait_ms", 0.0))
            tot = float(m.get("total_ms", p + l + a + w))
            vis = float(m.get("vision", 0.0))
            step_timings.append({"perceive": p, "llm": l, "act": a, "wait": w, "total": tot, "vision": vis})
        elif name.startswith("execute_tool:"):
            tname = name.split(":", 1)[1]
            tools[tname]["calls"] += 1
            if status != "ok":
                tools[tname]["failures"] += 1
            if isinstance(dur, (int, float)):
                tools[tname]["durations"].append(int(dur))
        elif name in ("gen_ai.chat", "desk.reply"):
            mname = str(e.get("model") or "unknown")
            models[mname]["calls"] += 1
            if isinstance(dur, (int, float)):
                models[mname]["latencies"].append(int(dur))
            in_tok = int(e.get("inputTokens") or 0)
            out_tok = int(e.get("outputTokens") or 0)
            models[mname]["in_tokens"] += in_tok
            models[mname]["out_tokens"] += out_tok
            m_tps = (e.get("metrics") or {}).get("tps")
            if isinstance(m_tps, (int, float)) and m_tps > 0:
                models[mname]["tps_list"].append(float(m_tps))
            elif out_tok > 0 and isinstance(dur, (int, float)) and dur > 0:
                models[mname]["tps_list"].append(out_tok * 1000.0 / float(dur))
            if out_tok > 0 and isinstance(dur, (int, float)) and dur > 0:
                models[mname]["timed_out"] += out_tok
                models[mname]["timed_ms"] += int(dur)
            if name == "desk.reply" and status != "ok":
                failed_tasks += 1
        elif name.startswith("state:"):
            states[name.split(":", 1)[1]] += 1
        elif name == "task.end":
            if status == "ok":
                succeeded_tasks += 1
            else:
                failed_tasks += 1

    tool_summary = []
    for tname, info in sorted(tools.items(), key=lambda kv: kv[1]["calls"], reverse=True):
        durs = sorted(info["durations"])
        avg_ms = int(sum(durs) / len(durs)) if durs else 0
        p95_ms = durs[int(len(durs) * 0.95)] if durs else 0
        tool_summary.append({
            "tool": tname,
            "calls": info["calls"],
            "failures": info["failures"],
            "avg_ms": avg_ms,
            "p95_ms": p95_ms,
        })

    model_summary = []
    for mname, info in sorted(models.items(), key=lambda kv: kv[1]["calls"], reverse=True):
        lats = sorted(info["latencies"])
        avg_ms = int(sum(lats) / len(lats)) if lats else 0
        max_ms = lats[-1] if lats else 0
        if info["timed_out"] > 0 and info["timed_ms"] > 0:
            avg_tps = round(info["timed_out"] * 1000.0 / info["timed_ms"], 1)
        elif info["tps_list"]:
            avg_tps = round(sum(info["tps_list"]) / len(info["tps_list"]), 1)
        else:
            avg_tps = 0.0
        peak_tps = round(max(info["tps_list"]), 1) if info["tps_list"] else 0.0
        model_summary.append({
            "model": mname,
            "calls": info["calls"],
            "avg_ms": avg_ms,
            "max_ms": max_ms,
            "input_tokens": info["in_tokens"],
            "output_tokens": info["out_tokens"],
            "avg_tps": avg_tps,
            "peak_tps": peak_tps,
        })

    peak_pss = max((float((e.get("metrics") or {}).get("pss_mb", 0.0)) for e in res_samples), default=0.0)
    peak_jank = max((float((e.get("metrics") or {}).get("jank_pct", 0.0)) for e in res_samples), default=0.0)
    latest_res = res_samples[-1].get("metrics") if res_samples else None

    alerts: list[str] = []
    live_pss = (device_live or {}).get("meminfo", {}).get("total_pss_mb", 0.0)
    effective_pss = max(peak_pss, float(live_pss or 0.0))
    if effective_pss >= 650.0:
        alerts.append(f"HIGH_MEMORY: PSS={effective_pss:.1f} MB (>= 650 MB)")
    gfx = (device_live or {}).get("gfxinfo", {})
    live_frames = int(gfx.get("total_frames") or 0)
    live_jank = float(gfx.get("jank_pct") or 0.0) if live_frames >= 60 else 0.0
    effective_jank = max(peak_jank, live_jank)
    if effective_jank >= 10.0:
        alerts.append(f"HIGH_UI_JANK: jank_pct={effective_jank:.1f}% (>= 10%)")
    for m in model_summary:
        if m["max_ms"] >= 30_000:
            alerts.append(f"SLOW_LLM: {m['model']} max={m['max_ms']}ms avg={m['avg_ms']}ms")
    for t in tool_summary:
        if t["failures"] >= 2:
            alerts.append(f"TOOL_FAILURES: {t['tool']} failed {t['failures']}/{t['calls']}")
    if failed_tasks > 0:
        alerts.append(f"TASK_FAILURES: {failed_tasks} failed / {succeeded_tasks} succeeded")

    step_timing_summary = None
    if step_timings:
        n_st = len(step_timings)
        totals = sorted(x["total"] for x in step_timings)
        p95_total = int(totals[int((n_st - 1) * 0.95)])
        step_timing_summary = {
            "steps": n_st,
            "avg_perceive_ms": int(sum(x["perceive"] for x in step_timings) / n_st),
            "avg_llm_ms": int(sum(x["llm"] for x in step_timings) / n_st),
            "avg_act_ms": int(sum(x["act"] for x in step_timings) / n_st),
            "avg_wait_ms": int(sum(x["wait"] for x in step_timings) / n_st),
            "p95_total_ms": p95_total,
            "vision_steps": sum(1 for x in step_timings if x["vision"] >= 0.5),
        }

    return {
        "schema": "mika.otel.audit/v1",
        "generated_at_ms": int(time.time() * 1000),
        "total_events": len(events),
        "total_ops": len(ops),
        "total_resource_samples": len(res_samples),
        "tasks": {"succeeded": succeeded_tasks, "failed": failed_tasks},
        "step_timing": step_timing_summary,
        "models": model_summary,
        "tools": tool_summary[:15],
        "states": dict(states),
        "resources": {
            "peak_pss_mb": round(effective_pss, 1),
            "peak_jank_pct": round(effective_jank, 1),
            "latest_sample": latest_res,
            "device_live": device_live or {},
        },
        "alerts": alerts,
    }


def render_human(report: dict[str, Any]) -> str:
    lines: list[str] = []
    lines.append("============================================================")
    lines.append("  Aura Built-in Operations & Resource Audit Monitor (OTel)")
    lines.append("============================================================")
    lines.append(
        f"Events: {report['total_events']} (ops={report['total_ops']}, res={report['total_resource_samples']}) | "
        f"Tasks: ok={report['tasks']['succeeded']}, fail={report['tasks']['failed']}"
    )
    res = report["resources"]
    live = res.get("device_live") or {}
    mem = live.get("meminfo") or {}
    gfx = live.get("gfxinfo") or {}
    lines.append(
        f"Memory: peak_pss={res['peak_pss_mb']} MB"
        + (f" | live_pss={mem.get('total_pss_mb')} MB, java={mem.get('java_heap_mb')} MB, native={mem.get('native_heap_mb')} MB" if mem else "")
    )
    if gfx:
        lines.append(
            f"UI Fluency (gfxinfo): frames={gfx.get('total_frames')}, jank={gfx.get('janky_frames')} ({gfx.get('jank_pct')}%), "
            f"p95={gfx.get('p95_frame_ms')}ms, p99={gfx.get('p99_frame_ms')}ms"
        )
    if res.get("latest_sample"):
        s = res["latest_sample"]
        fps = s.get("display_fps", 0.0)
        lines.append(
            f"Latest Sample: pss={s.get('pss_mb')}MB, threads={int(s.get('threads', 0))}, "
            f"rx={int(s.get('rx_kb', 0))}KB, tx={int(s.get('tx_kb', 0))}KB, jank={s.get('jank_pct')}%, "
            f"display_fps={fps}, tasks={int(s.get('active_tasks', 0))}, displays={int(s.get('virtual_displays', 0))}"
        )
    if live.get("wakelocks"):
        lines.append(f"Active Aura WakeLocks ({len(live['wakelocks'])}):")
        for wl in live["wakelocks"]:
            lines.append(f"  - {wl}")
    if report["alerts"]:
        lines.append("\n[ALERTS]")
        for a in report["alerts"]:
            lines.append(f"  ! {a}")
    else:
        lines.append("\n[ALERTS] None (Healthy)")
    if report.get("step_timing"):
        st = report["step_timing"]
        lines.append("\n[STEP TIMING BREAKDOWN (4 PHASES)]")
        lines.append(
            f"  steps={st['steps']} | perceive={st['avg_perceive_ms']}ms | llm={st['avg_llm_ms']}ms | "
            f"act={st['avg_act_ms']}ms | wait={st['avg_wait_ms']}ms | p95_total={st['p95_total_ms']}ms | "
            f"vision={st['vision_steps']}/{st['steps']}"
        )
    if report["models"]:
        lines.append("\n[MODEL CALLS & TPS]")
        for m in report["models"]:
            lines.append(
                f"  - {m['model']}: calls={m['calls']}, avg={m['avg_ms']}ms, max={m['max_ms']}ms, "
                f"tps(avg/peak)={m.get('avg_tps', 0.0)}/{m.get('peak_tps', 0.0)} tok/s, "
                f"in={m['input_tokens']}, out={m['output_tokens']}"
            )
    if report["tools"]:
        lines.append("\n[TOOL OPERATIONS TOP]")
        for t in report["tools"]:
            lines.append(
                f"  - {t['tool']}: calls={t['calls']}, fail={t['failures']}, avg={t['avg_ms']}ms, p95={t['p95_ms']}ms"
            )
    return "\n".join(lines)


def collect_once(args: argparse.Namespace) -> dict[str, Any]:
    device_live: dict[str, Any] = {}
    if args.adb:
        raw_log = run_adb(["shell", f"run-as {PKG} cat {DEFAULT_DEVICE_LOG} 2>/dev/null"], args.serial)
        events = load_events_from_text(raw_log)
        mem_raw = run_adb(["shell", f"dumpsys meminfo {PKG}"], args.serial)
        gfx_raw = run_adb(["shell", f"dumpsys gfxinfo {PKG}"], args.serial)
        pwr_raw = run_adb(["shell", "dumpsys power"], args.serial)
        device_live = {
            "meminfo": parse_dumpsys_meminfo(mem_raw),
            "gfxinfo": parse_dumpsys_gfxinfo(gfx_raw),
            "wakelocks": parse_wakelocks(pwr_raw),
        }
    else:
        p = Path(args.file)
        raw_log = p.read_text(encoding="utf-8", errors="replace") if p.is_file() else ""
        events = load_events_from_text(raw_log)
    return analyze_events(events, device_live)


def main() -> int:
    parser = argparse.ArgumentParser(description="Mika Built-in Operations & Resource Audit Monitor")
    parser.add_argument("--file", default=DEFAULT_DEVICE_LOG, help="Path to local audit.jsonl")
    parser.add_argument("--adb", action="store_true", help="Pull live audit.jsonl + dumpsys metrics via ADB")
    parser.add_argument("--serial", default=None, help="Optional ADB device serial")
    parser.add_argument("--json", action="store_true", help="Print JSON summary report")
    parser.add_argument("--watch", action="store_true", help="Continuously refresh every 3 seconds")
    args = parser.parse_args()

    while True:
        report = collect_once(args)
        if args.watch and not args.json:
            os.system("cls" if os.name == "nt" else "clear")
        print(json.dumps(report, ensure_ascii=False, indent=2) if args.json else render_human(report))
        if not args.watch:
            break
        time.sleep(3)
    return 0


if __name__ == "__main__":
    sys.exit(main())
