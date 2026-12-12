#!/usr/bin/env python3
"""
Mika Self-Hosted Real-Time Monitoring Server (single-process asyncio + SQLite).

- Zero third-party Python dependencies (stdlib only -> ~18-25 MiB RSS, well under 50 MiB).
- Mounted behind Caddy on port 8091 at /mika-monitor/* (no new public port).
- Dedicated API key via MIKA_MONITOR_KEY env var (never reuses LiteLLM key).
- Endpoints:
  - WS   /mika-monitor/ws           (on-demand device telemetry + per-event ACK)
  - POST /mika-monitor/api/ingest   (batch HTTP <= 20 items & <= 64 KiB, idempotent dedup)
  - GET  /mika-monitor/api/stream   (SSE real-time stream to dashboard)
  - GET  /mika-monitor/api/runs     (recent + active runs with >60s freeze detection)
  - GET  /mika-monitor/api/summary  (aggregate KPIs: avg tokens/step, P50/P95 latency, alerts)
  - GET  /mika-monitor/api/export   (24h summary JSON report)
  - GET  /mika-monitor/healthz      (health + RSS memory)
  - GET  /mika-monitor/             (real-time HTML dashboard)
"""

from __future__ import annotations

import asyncio
import base64
import hashlib
import hmac
import json
import os
import re
import sqlite3
import struct
import time
from pathlib import Path
from typing import Any
from urllib.parse import parse_qs, urlparse

WS_GUID = "258EAFA5-E914-47DA-95CA-C5AB0DC85B11"
MAX_BATCH_ITEMS = 20
MAX_BATCH_BYTES = 64 * 1024
MAX_WS_FRAME_BYTES = 8 * 1024
FREEZE_THRESHOLD_SEC = 60

ALLOWED_KEYS = {
    "eventId", "runId", "seq", "eventType", "tsMs", "goal", "appPackage", "siteDomain",
    "step", "inputTokens", "outputTokens", "cachedTokens", "modelCalls", "lightCalls",
    "modelMs", "observeMs", "actMs", "readMs", "shotMs", "ocrMs", "settleMs", "totalMs",
    "screenSwitchState", "selfHealCount", "shizukuReconnects", "errorKind", "outcome",
}

PKG_RE = re.compile(r"^[A-Za-z][A-Za-z0-9_]*(\.[A-Za-z0-9_]+)+$")


def now_ms() -> int:
    return int(time.time() * 1000)


def process_rss_mib() -> float:
    try:
        with open("/proc/self/status", "r", encoding="utf-8") as f:
            for line in f:
                if line.startswith("VmRSS:"):
                    kb = int(line.split()[1])
                    return round(kb / 1024.0, 2)
    except OSError:
        pass
    return 0.0


def sanitize_event(raw: dict[str, Any]) -> dict[str, Any]:
    ev = {k: raw[k] for k in ALLOWED_KEYS if k in raw and raw[k] is not None}
    run_id = str(ev.get("runId", "")).strip()[:64]
    event_id = str(ev.get("eventId") or f"{run_id}:{ev.get('seq', 0)}:{ev.get('tsMs', now_ms())}")[:128]
    ev["runId"] = run_id or "unknown"
    ev["eventId"] = event_id
    ev["seq"] = int(ev.get("seq", 0))
    ev["eventType"] = str(ev.get("eventType", "step"))[:32]
    ev["tsMs"] = int(ev.get("tsMs", now_ms()))
    ev["goal"] = str(ev.get("goal", ""))[:80]
    pkg = ev.get("appPackage")
    ev["appPackage"] = pkg if isinstance(pkg, str) and len(pkg) <= 128 and PKG_RE.match(pkg) else None
    dom = ev.get("siteDomain")
    if isinstance(dom, str) and dom and "/" not in dom and "?" not in dom:
        ev["siteDomain"] = dom.lower()[:128]
    else:
        ev["siteDomain"] = None
    for int_field in (
        "step", "inputTokens", "outputTokens", "cachedTokens", "modelCalls", "lightCalls",
        "modelMs", "observeMs", "actMs", "readMs", "shotMs", "ocrMs", "settleMs", "totalMs",
        "selfHealCount", "shizukuReconnects",
    ):
        ev[int_field] = max(0, int(ev.get(int_field, 0)))
    for str_field in ("screenSwitchState", "errorKind", "outcome"):
        val = ev.get(str_field)
        ev[str_field] = str(val)[:64] if val is not None else None
    return ev


class MonitorStore:
    def __init__(self, db_path: str):
        Path(db_path).parent.mkdir(parents=True, exist_ok=True)
        self.conn = sqlite3.connect(db_path, check_same_thread=False)
        self.conn.row_factory = sqlite3.Row
        self.conn.execute("PRAGMA journal_mode=WAL;")
        self.conn.execute("PRAGMA synchronous=NORMAL;")
        self.conn.executescript(
            """
            CREATE TABLE IF NOT EXISTS events (
                event_id TEXT PRIMARY KEY,
                run_id TEXT NOT NULL,
                seq INTEGER NOT NULL,
                event_type TEXT NOT NULL,
                ts_ms INTEGER NOT NULL,
                received_ms INTEGER NOT NULL,
                payload_json TEXT NOT NULL
            );
            CREATE INDEX IF NOT EXISTS idx_events_run_ts ON events(run_id, ts_ms);
            CREATE TABLE IF NOT EXISTS runs (
                run_id TEXT PRIMARY KEY,
                goal TEXT NOT NULL DEFAULT '',
                app_package TEXT,
                site_domain TEXT,
                status TEXT NOT NULL DEFAULT 'running',
                step INTEGER NOT NULL DEFAULT 0,
                input_tokens INTEGER NOT NULL DEFAULT 0,
                output_tokens INTEGER NOT NULL DEFAULT 0,
                cached_tokens INTEGER NOT NULL DEFAULT 0,
                model_calls INTEGER NOT NULL DEFAULT 0,
                light_calls INTEGER NOT NULL DEFAULT 0,
                model_ms INTEGER NOT NULL DEFAULT 0,
                observe_ms INTEGER NOT NULL DEFAULT 0,
                act_ms INTEGER NOT NULL DEFAULT 0,
                read_ms INTEGER NOT NULL DEFAULT 0,
                shot_ms INTEGER NOT NULL DEFAULT 0,
                ocr_ms INTEGER NOT NULL DEFAULT 0,
                settle_ms INTEGER NOT NULL DEFAULT 0,
                total_ms INTEGER NOT NULL DEFAULT 0,
                screen_switch_state TEXT,
                self_heal_count INTEGER NOT NULL DEFAULT 0,
                shizuku_reconnects INTEGER NOT NULL DEFAULT 0,
                error_kind TEXT,
                outcome TEXT,
                started_ms INTEGER NOT NULL,
                last_seen_ms INTEGER NOT NULL
            );
            CREATE INDEX IF NOT EXISTS idx_runs_last_seen ON runs(last_seen_ms DESC);
            """
        )
        self.conn.commit()

    def ingest(self, raw: dict[str, Any]) -> tuple[dict[str, Any], bool]:
        ev = sanitize_event(raw)
        recv = now_ms()
        cur = self.conn.execute(
            "INSERT OR IGNORE INTO events(event_id, run_id, seq, event_type, ts_ms, received_ms, payload_json) "
            "VALUES (?, ?, ?, ?, ?, ?, ?)",
            (ev["eventId"], ev["runId"], ev["seq"], ev["eventType"], ev["tsMs"], recv, json.dumps(ev, ensure_ascii=False)),
        )
        inserted = cur.rowcount > 0
        if inserted:
            status = "finished" if ev["eventType"] == "finish" else (
                "error" if ev["eventType"] in ("error", "rollback") else "running"
            )
            existing = self.conn.execute("SELECT * FROM runs WHERE run_id = ?", (ev["runId"],)).fetchone()
            if existing is None:
                self.conn.execute(
                    """
                    INSERT INTO runs(
                        run_id, goal, app_package, site_domain, status, step,
                        input_tokens, output_tokens, cached_tokens, model_calls, light_calls,
                        model_ms, observe_ms, act_ms, read_ms, shot_ms, ocr_ms, settle_ms, total_ms,
                        screen_switch_state, self_heal_count, shizuku_reconnects, error_kind, outcome,
                        started_ms, last_seen_ms
                    ) VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?)
                    """,
                    (
                        ev["runId"], ev["goal"], ev["appPackage"], ev["siteDomain"], status, ev["step"],
                        ev["inputTokens"], ev["outputTokens"], ev["cachedTokens"], ev["modelCalls"], ev["lightCalls"],
                        ev["modelMs"], ev["observeMs"], ev["actMs"], ev["readMs"], ev["shotMs"], ev["ocrMs"],
                        ev["settleMs"], ev["totalMs"], ev["screenSwitchState"], ev["selfHealCount"],
                        ev["shizukuReconnects"], ev["errorKind"], ev["outcome"], ev["tsMs"], recv,
                    ),
                )
            else:
                next_status = "finished" if existing["status"] == "finished" or status == "finished" else status
                self.conn.execute(
                    """
                    UPDATE runs SET
                        goal = CASE WHEN ? != '' THEN ? ELSE goal END,
                        app_package = COALESCE(?, app_package),
                        site_domain = COALESCE(?, site_domain),
                        status = ?,
                        step = MAX(step, ?),
                        input_tokens = MAX(input_tokens, ?),
                        output_tokens = MAX(output_tokens, ?),
                        cached_tokens = MAX(cached_tokens, ?),
                        model_calls = MAX(model_calls, ?),
                        light_calls = MAX(light_calls, ?),
                        model_ms = MAX(model_ms, ?),
                        observe_ms = MAX(observe_ms, ?),
                        act_ms = MAX(act_ms, ?),
                        read_ms = MAX(read_ms, ?),
                        shot_ms = MAX(shot_ms, ?),
                        ocr_ms = MAX(ocr_ms, ?),
                        settle_ms = MAX(settle_ms, ?),
                        total_ms = MAX(total_ms, ?),
                        screen_switch_state = COALESCE(?, screen_switch_state),
                        self_heal_count = MAX(self_heal_count, ?),
                        shizuku_reconnects = MAX(shizuku_reconnects, ?),
                        error_kind = COALESCE(?, error_kind),
                        outcome = COALESCE(?, outcome),
                        last_seen_ms = MAX(last_seen_ms, ?)
                    WHERE run_id = ?
                    """,
                    (
                        ev["goal"], ev["goal"], ev["appPackage"], ev["siteDomain"], next_status,
                        ev["step"], ev["inputTokens"], ev["outputTokens"], ev["cachedTokens"],
                        ev["modelCalls"], ev["lightCalls"], ev["modelMs"], ev["observeMs"], ev["actMs"],
                        ev["readMs"], ev["shotMs"], ev["ocrMs"], ev["settleMs"], ev["totalMs"],
                        ev["screenSwitchState"], ev["selfHealCount"], ev["shizukuReconnects"],
                        ev["errorKind"], ev["outcome"], recv, ev["runId"],
                    ),
                )
            self.conn.commit()
        ev["receivedMs"] = recv
        return ev, inserted

    def list_runs(self, limit: int = 100, since_ms: int | None = None) -> list[dict[str, Any]]:
        now = now_ms()
        if since_ms is not None:
            rows = self.conn.execute(
                "SELECT * FROM runs WHERE last_seen_ms >= ? ORDER BY last_seen_ms DESC LIMIT ?",
                (since_ms, limit),
            ).fetchall()
        else:
            rows = self.conn.execute(
                "SELECT * FROM runs ORDER BY last_seen_ms DESC LIMIT ?",
                (limit,),
            ).fetchall()
        out = []
        for r in rows:
            d = dict(r)
            age_sec = max(0, (now - d["last_seen_ms"]) // 1000)
            d["ageSec"] = age_sec
            d["suspectedFrozen"] = d["status"] == "running" and age_sec > FREEZE_THRESHOLD_SEC
            d["avgInputTokensPerStep"] = round(d["input_tokens"] / d["step"], 1) if d["step"] > 0 else d["input_tokens"]
            out.append(d)
        return out

    def summary(self, hours: int = 24) -> dict[str, Any]:
        since = now_ms() - hours * 3600 * 1000
        runs = self.list_runs(limit=1000, since_ms=since)
        active = [r for r in runs if r["status"] == "running"]
        frozen = [r for r in active if r["suspectedFrozen"]]
        finished = [r for r in runs if r["status"] == "finished"]
        succeeded = [r for r in finished if r.get("outcome") in ("succeeded", "unverified")]
        step_tokens = [r["avgInputTokensPerStep"] for r in runs if r["step"] > 0]
        step_ms = [round(r["total_ms"] / r["step"], 1) for r in runs if r["step"] > 0 and r["total_ms"] > 0]
        step_ms_sorted = sorted(step_ms)

        def pct(xs: list[float], p: float) -> float:
            if not xs:
                return 0.0
            idx = min(len(xs) - 1, int(len(xs) * p))
            return xs[idx]

        alerts = self.conn.execute(
            "SELECT event_id, run_id, event_type, ts_ms, payload_json FROM events "
            "WHERE event_type IN ('error', 'rollback', 'screen_switch', 'self_heal', 'shizuku_reconnect') "
            "AND received_ms >= ? ORDER BY received_ms DESC LIMIT 50",
            (since,),
        ).fetchall()
        return {
            "windowHours": hours,
            "totalRuns": len(runs),
            "activeRuns": len(active),
            "frozenRuns": len(frozen),
            "finishedRuns": len(finished),
            "successRate": round(len(succeeded) / len(finished), 4) if finished else 0.0,
            "avgInputTokensPerStep": round(sum(step_tokens) / len(step_tokens), 1) if step_tokens else 0.0,
            "p50StepMs": pct(step_ms_sorted, 0.50),
            "p95StepMs": pct(step_ms_sorted, 0.95),
            "totalSelfHeals": sum(r["self_heal_count"] for r in runs),
            "totalShizukuReconnects": sum(r["shizuku_reconnects"] for r in runs),
            "rssMiB": process_rss_mib(),
            "recentAlerts": [json.loads(a["payload_json"]) for a in alerts],
        }


DASHBOARD_HTML = """<!doctype html>
<html lang="zh-CN"><head><meta charset="utf-8"><meta name="viewport" content="width=device-width,initial-scale=1">
<title>Mika 实时监控看板</title>
<style>
:root{--bg:#0f172a;--card:#1e293b;--fg:#e2e8f0;--muted:#94a3b8;--ok:#22c55e;--warn:#f59e0b;--err:#ef4444;--accent:#38bdf8}
body{margin:0;background:var(--bg);color:var(--fg);font:14px/1.5 system-ui,-apple-system,sans-serif;padding:16px}
h1{margin:0 0 12px;font-size:20px;display:flex;align-items:center;gap:10px}
.dot{width:10px;height:10px;border-radius:50%;background:var(--ok);display:inline-block}
.grid{display:grid;grid-template-columns:repeat(auto-fit,minmax(160px,1fr));gap:10px;margin-bottom:16px}
.card{background:var(--card);border-radius:10px;padding:12px;border:1px solid #334155}
.k{color:var(--muted);font-size:12px}.v{font-size:22px;font-weight:700;margin-top:4px}
table{width:100%;border-collapse:collapse;background:var(--card);border-radius:10px;overflow:hidden;font-size:13px}
th,td{padding:8px 10px;border-bottom:1px solid #334155;text-align:left;white-space:nowrap}
th{color:var(--muted);background:#0b1220}
tr.frozen{background:rgba(239,68,68,.22);animation:pulse 1.5s infinite}
@keyframes pulse{0%,100%{background:rgba(239,68,68,.18)}50%{background:rgba(239,68,68,.35)}}
.badge{padding:2px 8px;border-radius:999px;font-size:11px;font-weight:600}
.b-run{background:#0284c7;color:#fff}.b-ok{background:#16a34a;color:#fff}.b-err{background:#dc2626;color:#fff}.b-frz{background:#ef4444;color:#fff}
.bar{display:flex;gap:8px;margin-bottom:12px;align-items:center;flex-wrap:wrap}
button{background:var(--accent);color:#0f172a;border:0;border-radius:6px;padding:6px 12px;font-weight:600;cursor:pointer}
</style></head><body>
<h1><span class="dot" id="sseDot"></span>Mika 实时运行监控看板</h1>
<div class="bar">
  <span id="status" class="k">连接实时流中...</span>
  <button onclick="exportReport()">导出 24h 汇总报表 (JSON)</button>
</div>
<div class="grid" id="kpis"></div>
<table><thead><tr>
  <th>状态</th><th>Run ID</th><th>目标(截断)</th><th>App/域名</th><th>步数</th>
  <th>累计 Token (入/出/缓存)</th><th>均入 Token/步</th><th>耗时拆解(模型/读/操作/采集)</th>
  <th>切屏/自愈/重连</th><th>错误/结局</th><th>心跳延迟</th>
</tr></thead><tbody id="rows"></tbody></table>
<script>
const BASE = location.pathname.replace(/\\/$/, '');
const TOKEN = new URLSearchParams(location.search).get('token') || '';
const q = TOKEN ? '?token=' + encodeURIComponent(TOKEN) : '';
// Only fixed element names/classes. Neither API nor stored telemetry is markup.
function element(tag, className, value) {
  const node = document.createElement(tag);
  if (className) node.className = className;
  if (value != null) node.textContent = String(value);
  return node;
}
async function refresh(){
  const [runs, sum] = await Promise.all([
    fetch(BASE + '/api/runs' + q).then(r=>r.json()),
    fetch(BASE + '/api/summary' + q).then(r=>r.json())
  ]);
  const cards = [
    ['进行中任务', sum.activeRuns],
    ['疑似冻结(>60s)', sum.frozenRuns],
    ['均入 Token/步', sum.avgInputTokensPerStep],
    ['单步耗时 P50/P95', (sum.p50StepMs/1000).toFixed(2)+'s / '+(sum.p95StepMs/1000).toFixed(2)+'s'],
    ['24h 成功率', (sum.successRate*100).toFixed(1)+'%'],
    ['自愈 / Shizuku重连', sum.totalSelfHeals + ' / ' + sum.totalShizukuReconnects],
    ['监控进程内存', sum.rssMiB + ' MiB']
  ].map(([key,value])=>{
    const card = element('div', 'card');
    card.append(element('div', 'k', key), element('div', 'v', value));
    return card;
  });
  const rows = runs.map(r=>{
    const frz = r.suspectedFrozen === true;
    const [style, label] = frz ? ['b-frz', '疑似冻结/被杀'] :
      r.status === 'running' ? ['b-run', '运行中'] :
      r.error_kind ? ['b-err', '异常'] : ['b-ok', '完成'];
    const row = element('tr', frz ? 'frozen' : '');
    row.insertCell().append(element('span', 'badge ' + style, label));
    const values = [
      r.run_id, r.goal || '', r.app_package || r.site_domain || '-', r.step,
      `${r.input_tokens}/${r.output_tokens}/${r.cached_tokens}`, r.avgInputTokensPerStep,
      `${r.model_ms}/${r.observe_ms}/${r.act_ms}/${r.read_ms+r.shot_ms}ms`,
      `${r.screen_switch_state||'-'} / ${r.self_heal_count} / ${r.shizuku_reconnects}`,
      r.error_kind || r.outcome || '-', `${r.ageSec}s`
    ];
    for (const value of values) row.insertCell().textContent = String(value);
    return row;
  });
  document.getElementById('kpis').replaceChildren(...cards);
  document.getElementById('rows').replaceChildren(...rows);
}
function exportReport(){ window.open(BASE + '/api/export' + q, '_blank', 'noopener,noreferrer'); }
const es = new EventSource(BASE + '/api/stream' + q);
es.onopen = ()=>{ document.getElementById('status').textContent='SSE 实时流已连接'; document.getElementById('sseDot').style.background='#22c55e'; };
es.onerror = ()=>{ document.getElementById('status').textContent='SSE 重连中...'; document.getElementById('sseDot').style.background='#f59e0b'; };
es.onmessage = ()=>{ refresh(); };
refresh();
setInterval(refresh, 5000);
</script></body></html>"""


class MonitorServer:
    def __init__(self, db_path: str, monitor_key: str, dashboard_token: str = "", prefix: str = "/mika-monitor"):
        self.store = MonitorStore(db_path)
        self.monitor_key = monitor_key
        self.dashboard_token = dashboard_token
        self.prefix = prefix.rstrip("/")
        self.sse_clients: set[asyncio.Queue[str]] = set()
        self._server: asyncio.AbstractServer | None = None

    def _auth_ingest(self, headers: dict[str, str]) -> bool:
        if not self.monitor_key:
            return False
        cand = headers.get("x-monitor-key", "")
        if not cand:
            auth = headers.get("authorization", "")
            if auth.lower().startswith("bearer "):
                cand = auth[7:].strip()
        return hmac.compare_digest(cand, self.monitor_key)

    def _auth_read(self, headers: dict[str, str], query: dict[str, list[str]]) -> bool:
        if not self.dashboard_token:
            return True
        if self._auth_ingest(headers):
            return True
        cand = headers.get("x-dashboard-token", "") or (query.get("token", [""])[0])
        return hmac.compare_digest(cand, self.dashboard_token)

    def _broadcast_sse(self, event: dict[str, Any]) -> None:
        payload = f"data: {json.dumps(event, ensure_ascii=False)}\n\n"
        dead = []
        for q in list(self.sse_clients):
            try:
                q.put_nowait(payload)
            except asyncio.QueueFull:
                dead.append(q)
        for q in dead:
            self.sse_clients.discard(q)

    async def handle_client(self, reader: asyncio.StreamReader, writer: asyncio.StreamWriter) -> None:
        try:
            req_line = await asyncio.wait_for(reader.readline(), timeout=15)
            if not req_line:
                return
            parts = req_line.decode("latin1").strip().split(" ")
            if len(parts) < 2:
                return
            method, target = parts[0].upper(), parts[1]
            headers: dict[str, str] = {}
            while True:
                line = await asyncio.wait_for(reader.readline(), timeout=10)
                if not line or line in (b"\r\n", b"\n"):
                    break
                if b":" in line:
                    k, v = line.decode("latin1").split(":", 1)
                    headers[k.strip().lower()] = v.strip()

            parsed = urlparse(target)
            path = parsed.path
            if self.prefix and path.startswith(self.prefix):
                path = path[len(self.prefix):] or "/"
            query = parse_qs(parsed.query)

            if method == "GET" and path == "/healthz":
                body = json.dumps({"ok": True, "rssMiB": process_rss_mib()}).encode("utf-8")
                await self._send_http(writer, 200, "application/json", body)
                return

            if method == "GET" and path == "/ws" and headers.get("upgrade", "").lower() == "websocket":
                if not self._auth_ingest(headers):
                    await self._send_http(writer, 401, "application/json", b'{"error":"unauthorized"}')
                    return
                await self._handle_ws(reader, writer, headers)
                return

            if method == "POST" and path == "/api/ingest":
                if not self._auth_ingest(headers):
                    await self._send_http(writer, 401, "application/json", b'{"error":"unauthorized"}')
                    return
                content_len = int(headers.get("content-length", "0"))
                if content_len <= 0 or content_len > MAX_BATCH_BYTES:
                    await self._send_http(writer, 413, "application/json", b'{"error":"payload_too_large"}')
                    return
                raw_body = await asyncio.wait_for(reader.readexactly(content_len), timeout=15)
                doc = json.loads(raw_body.decode("utf-8"))
                events = doc.get("events") if isinstance(doc, dict) else None
                if not isinstance(events, list) or len(events) > MAX_BATCH_ITEMS:
                    await self._send_http(writer, 400, "application/json", b'{"error":"batch_limit_exceeded"}')
                    return
                accepted = 0
                acked = []
                for item in events:
                    if isinstance(item, dict):
                        ev, inserted = self.store.ingest(item)
                        acked.append(ev["eventId"])
                        if inserted:
                            accepted += 1
                            self._broadcast_sse(ev)
                resp = json.dumps({"ok": True, "accepted": accepted, "acked": acked}).encode("utf-8")
                await self._send_http(writer, 200, "application/json", resp)
                return

            if not self._auth_read(headers, query):
                await self._send_http(writer, 401, "application/json", b'{"error":"unauthorized"}')
                return

            if method == "GET" and path == "/api/stream":
                await self._handle_sse(writer)
                return
            if method == "GET" and path == "/api/runs":
                limit = min(500, int(query.get("limit", ["100"])[0]))
                body = json.dumps(self.store.list_runs(limit=limit), ensure_ascii=False).encode("utf-8")
                await self._send_http(writer, 200, "application/json; charset=utf-8", body)
                return
            if method == "GET" and path == "/api/summary":
                hours = min(168, max(1, int(query.get("hours", ["24"])[0])))
                body = json.dumps(self.store.summary(hours=hours), ensure_ascii=False).encode("utf-8")
                await self._send_http(writer, 200, "application/json; charset=utf-8", body)
                return
            if method == "GET" and path == "/api/export":
                hours = min(168, max(1, int(query.get("hours", ["24"])[0])))
                report = {
                    "exportedAtMs": now_ms(),
                    "summary": self.store.summary(hours=hours),
                    "runs": self.store.list_runs(limit=1000, since_ms=now_ms() - hours * 3600 * 1000),
                }
                body = json.dumps(report, ensure_ascii=False, indent=2).encode("utf-8")
                await self._send_http(writer, 200, "application/json; charset=utf-8", body)
                return
            if method == "GET" and path in ("", "/"):
                await self._send_http(writer, 200, "text/html; charset=utf-8", DASHBOARD_HTML.encode("utf-8"))
                return
            await self._send_http(writer, 404, "application/json", b'{"error":"not_found"}')
        except Exception:
            pass
        finally:
            try:
                writer.close()
                await writer.wait_closed()
            except Exception:
                pass

    async def _send_http(self, writer: asyncio.StreamWriter, code: int, content_type: str, body: bytes) -> None:
        reason = {200: "OK", 400: "Bad Request", 401: "Unauthorized", 404: "Not Found", 413: "Payload Too Large"}.get(code, "Error")
        header = (
            f"HTTP/1.1 {code} {reason}\r\n"
            f"Content-Type: {content_type}\r\n"
            f"Content-Length: {len(body)}\r\n"
            f"Referrer-Policy: no-referrer\r\n"
            f"X-Content-Type-Options: nosniff\r\n"
            f"Cache-Control: no-store\r\n"
            f"Connection: close\r\n\r\n"
        ).encode("latin1")
        writer.write(header + body)
        await writer.drain()

    async def _handle_sse(self, writer: asyncio.StreamWriter) -> None:
        writer.write(
            b"HTTP/1.1 200 OK\r\n"
            b"Content-Type: text/event-stream\r\n"
            b"Cache-Control: no-cache\r\n"
            b"X-Accel-Buffering: no\r\n"
            b"Connection: keep-alive\r\n\r\n"
            b": connected\n\n"
        )
        await writer.drain()
        q: asyncio.Queue[str] = asyncio.Queue(maxsize=200)
        self.sse_clients.add(q)
        try:
            while True:
                try:
                    msg = await asyncio.wait_for(q.get(), timeout=25)
                    if not msg:
                        break
                    writer.write(msg.encode("utf-8"))
                except asyncio.TimeoutError:
                    writer.write(b": keepalive\n\n")
                await writer.drain()
        except Exception:
            pass
        finally:
            self.sse_clients.discard(q)

    async def _handle_ws(self, reader: asyncio.StreamReader, writer: asyncio.StreamWriter, headers: dict[str, str]) -> None:
        key = headers.get("sec-websocket-key", "")
        accept = base64.b64encode(hashlib.sha1((key + WS_GUID).encode("latin1")).digest()).decode("latin1")
        writer.write(
            (
                "HTTP/1.1 101 Switching Protocols\r\n"
                "Upgrade: websocket\r\n"
                "Connection: Upgrade\r\n"
                f"Sec-WebSocket-Accept: {accept}\r\n\r\n"
            ).encode("latin1")
        )
        await writer.drain()

        while True:
            frame = await self._ws_read_frame(reader)
            if frame is None:
                break
            opcode, payload = frame
            if opcode == 0x8:  # close
                await self._ws_send_frame(writer, 0x8, b"")
                break
            if opcode == 0x9:  # ping
                await self._ws_send_frame(writer, 0xA, payload)
                continue
            if opcode == 0x1:  # text
                try:
                    obj = json.loads(payload.decode("utf-8"))
                    if isinstance(obj, dict):
                        ev, inserted = self.store.ingest(obj)
                        if inserted:
                            self._broadcast_sse(ev)
                        ack = json.dumps({"ack": ev["eventId"]}).encode("utf-8")
                        await self._ws_send_frame(writer, 0x1, ack)
                except Exception:
                    pass

    async def _ws_read_frame(self, reader: asyncio.StreamReader) -> tuple[int, bytes] | None:
        try:
            hdr = await asyncio.wait_for(reader.readexactly(2), timeout=120)
        except Exception:
            return None
        opcode = hdr[0] & 0x0F
        masked = (hdr[1] & 0x80) != 0
        length = hdr[1] & 0x7F
        if length == 126:
            length = struct.unpack("!H", await reader.readexactly(2))[0]
        elif length == 127:
            length = struct.unpack("!Q", await reader.readexactly(8))[0]
        if length > MAX_WS_FRAME_BYTES:
            return None
        mask = await reader.readexactly(4) if masked else b""
        data = await reader.readexactly(length)
        if masked:
            data = bytes(b ^ mask[i % 4] for i, b in enumerate(data))
        return opcode, data

    async def _ws_send_frame(self, writer: asyncio.StreamWriter, opcode: int, payload: bytes) -> None:
        b1 = 0x80 | (opcode & 0x0F)
        n = len(payload)
        if n < 126:
            hdr = bytes([b1, n])
        elif n < 65536:
            hdr = struct.pack("!BBH", b1, 126, n)
        else:
            hdr = struct.pack("!BBQ", b1, 127, n)
        writer.write(hdr + payload)
        await writer.drain()

    async def start(self, host: str = "127.0.0.1", port: int = 18108) -> int:
        self._server = await asyncio.start_server(self.handle_client, host, port)
        sock = self._server.sockets[0]
        return int(sock.getsockname()[1])

    async def stop(self) -> None:
        for q in list(self.sse_clients):
            try:
                q.put_nowait("")
            except asyncio.QueueFull:
                pass
        if self._server:
            self._server.close()
            await self._server.wait_closed()


async def main() -> None:
    host = os.environ.get("MIKA_MONITOR_HOST", "127.0.0.1")
    port = int(os.environ.get("MIKA_MONITOR_PORT", "18108"))
    db_path = os.environ.get("MIKA_MONITOR_DB", "/var/lib/mika-monitor/metrics.sqlite3")
    key = os.environ.get("MIKA_MONITOR_KEY", "")
    dash_token = os.environ.get("MIKA_MONITOR_DASHBOARD_TOKEN", "")
    if not key:
        raise SystemExit("MIKA_MONITOR_KEY must be set in environment")
    srv = MonitorServer(db_path=db_path, monitor_key=key, dashboard_token=dash_token)
    bound_port = await srv.start(host, port)
    print(f"mika-monitor listening on {host}:{bound_port}, rss={process_rss_mib()}MiB", flush=True)
    async with srv._server:
        await srv._server.serve_forever()


if __name__ == "__main__":
    asyncio.run(main())
