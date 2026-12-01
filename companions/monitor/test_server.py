#!/usr/bin/env python3
"""End-to-end verification tests for Mika self-hosted monitoring server."""

from __future__ import annotations

import asyncio
import base64
import json
import os
import struct
import tempfile
import time
import unittest
from pathlib import Path
from urllib.error import HTTPError
from urllib.request import Request, urlopen

import server as mon


def ws_encode_client_frame(payload: bytes, opcode: int = 0x1) -> bytes:
    mask = b"\x12\x34\x56\x78"
    b1 = 0x80 | opcode
    n = len(payload)
    if n < 126:
        hdr = bytes([b1, 0x80 | n])
    elif n < 65536:
        hdr = struct.pack("!BBH", b1, 0x80 | 126, n)
    else:
        hdr = struct.pack("!BBQ", b1, 0x80 | 127, n)
    masked = bytes(b ^ mask[i % 4] for i, b in enumerate(payload))
    return hdr + mask + masked


async def ws_read_server_frame(reader: asyncio.StreamReader) -> tuple[int, bytes]:
    hdr = await asyncio.wait_for(reader.readexactly(2), timeout=5)
    opcode = hdr[0] & 0x0F
    length = hdr[1] & 0x7F
    if length == 126:
        length = struct.unpack("!H", await reader.readexactly(2))[0]
    elif length == 127:
        length = struct.unpack("!Q", await reader.readexactly(8))[0]
    data = await asyncio.wait_for(reader.readexactly(length), timeout=5)
    return opcode, data


class MonitorServerTest(unittest.IsolatedAsyncioTestCase):
    async def asyncSetUp(self) -> None:
        self.tmp = tempfile.TemporaryDirectory()
        self.db_path = str(Path(self.tmp.name) / "metrics.sqlite3")
        self.key = "test-monitor-key-isolated"
        self.dash_token = "test-dash-token"
        self.srv = mon.MonitorServer(
            db_path=self.db_path,
            monitor_key=self.key,
            dashboard_token=self.dash_token,
            prefix="/mika-monitor",
        )
        self.port = await self.srv.start("127.0.0.1", 0)
        self.base = f"http://127.0.0.1:{self.port}/mika-monitor"

    async def asyncTearDown(self) -> None:
        await self.srv.stop()
        self.srv.store.conn.close()
        self.tmp.cleanup()

    def _http(self, path: str, method: str = "GET", body: bytes | None = None, headers: dict[str, str] | None = None):
        req = Request(self.base + path, data=body, method=method, headers=headers or {})
        with urlopen(req, timeout=5) as resp:
            return resp.status, resp.read()

    async def test_auth_and_batch_limits(self) -> None:
        # Missing key rejected (401)
        with self.assertRaises(HTTPError) as ctx:
            await asyncio.to_thread(self._http, "/api/ingest", "POST", b'{"events":[]}')
        self.assertEqual(ctx.exception.code, 401)

        # Batch > 20 items rejected (400)
        too_many = json.dumps({"events": [{"runId": "r1", "seq": i, "eventType": "step", "tsMs": mon.now_ms()} for i in range(21)]}).encode()
        with self.assertRaises(HTTPError) as ctx:
            await asyncio.to_thread(self._http, "/api/ingest", "POST", too_many, {"X-Monitor-Key": self.key})
        self.assertEqual(ctx.exception.code, 400)

        # Batch > 64KB rejected (413)
        too_big = b'{"events":[' + (b'{"runId":"r1","goal":"' + b"a" * 4000 + b'"},') * 17 + b"{}]}"
        self.assertGreater(len(too_big), mon.MAX_BATCH_BYTES)
        with self.assertRaises(HTTPError) as ctx:
            await asyncio.to_thread(self._http, "/api/ingest", "POST", too_big, {"X-Monitor-Key": self.key})
        self.assertEqual(ctx.exception.code, 413)

    async def test_ws_ingest_ack_dedup_sse_latency_and_freeze_alert(self) -> None:
        # Connect SSE subscriber first to measure real-time push latency
        sse_reader, sse_writer = await asyncio.open_connection("127.0.0.1", self.port)
        sse_writer.write(
            f"GET /mika-monitor/api/stream?token={self.dash_token} HTTP/1.1\r\nHost: 127.0.0.1\r\n\r\n".encode()
        )
        await sse_writer.drain()
        # Drain response headers + ": connected"
        while True:
            line = await asyncio.wait_for(sse_reader.readline(), timeout=5)
            if line == b": connected\n":
                await sse_reader.readline()
                break

        # Connect WebSocket with dedicated Monitor key
        ws_reader, ws_writer = await asyncio.open_connection("127.0.0.1", self.port)
        ws_key = base64.b64encode(os.urandom(16)).decode()
        ws_writer.write(
            (
                "GET /mika-monitor/ws HTTP/1.1\r\n"
                "Host: 127.0.0.1\r\n"
                "Upgrade: websocket\r\n"
                "Connection: Upgrade\r\n"
                f"Sec-WebSocket-Key: {ws_key}\r\n"
                "Sec-WebSocket-Version: 13\r\n"
                f"X-Monitor-Key: {self.key}\r\n\r\n"
            ).encode()
        )
        await ws_writer.drain()
        status_line = await asyncio.wait_for(ws_reader.readline(), timeout=5)
        self.assertIn(b"101", status_line)
        while (await ws_reader.readline()) not in (b"\r\n", b"\n", b""):
            pass

        # Push 10 step events and verify per-step size <= 1KB, ACK, and SSE latency P95 < 500ms
        latencies_ms = []
        total_wire_bytes = 0
        for step in range(1, 11):
            ev = {
                "eventId": f"ev-{step}",
                "runId": "run-live-1",
                "seq": step,
                "eventType": "step",
                "tsMs": mon.now_ms(),
                "goal": "打开设置查看电池状态",
                "appPackage": "com.android.settings",
                "step": step,
                "inputTokens": step * 2400,
                "outputTokens": step * 180,
                "cachedTokens": step * 800,
                "modelCalls": step,
                "lightCalls": max(0, step - 1),
                "modelMs": step * 900,
                "observeMs": step * 250,
                "actMs": step * 350,
                "readMs": step * 120,
                "shotMs": step * 80,
                "settleMs": step * 300,
                "totalMs": step * 1900,
                "selfHealCount": 1,
                "shizukuReconnects": 0,
                "screenshot": "SHOULD_BE_STRIPPED_BY_SERVER",
            }
            raw = json.dumps(ev, ensure_ascii=False).encode("utf-8")
            self.assertLessEqual(len(raw), 1024)
            total_wire_bytes += len(raw)

            t0 = time.perf_counter()
            ws_writer.write(ws_encode_client_frame(raw))
            await ws_writer.drain()

            op, ack_raw = await ws_read_server_frame(ws_reader)
            self.assertEqual(op, 0x1)
            self.assertEqual(json.loads(ack_raw.decode())["ack"], f"ev-{step}")

            sse_line = await asyncio.wait_for(sse_reader.readline(), timeout=5)
            await sse_reader.readline()
            t1 = time.perf_counter()
            latencies_ms.append((t1 - t0) * 1000.0)
            pushed = json.loads(sse_line.decode().removeprefix("data: ").strip())
            self.assertNotIn("screenshot", pushed)
            self.assertEqual(pushed["step"], step)

        # Replay duplicate event over HTTP batch -> idempotent 0 duplicates
        dup = json.dumps({"events": [{"eventId": "ev-1", "runId": "run-live-1", "seq": 1, "eventType": "step", "tsMs": mon.now_ms()}]}).encode()
        code, body = await asyncio.to_thread(self._http, "/api/ingest", "POST", dup, {"X-Monitor-Key": self.key})
        self.assertEqual(code, 200)
        self.assertEqual(json.loads(body)["accepted"], 0)

        # Verify SSE push latency << 500ms and extrapolated 100-step traffic < 50KB
        latencies_ms.sort()
        p95_ms = latencies_ms[int(len(latencies_ms) * 0.95)]
        self.assertLess(p95_ms, 500.0)
        self.assertLess(total_wire_bytes * 10, 50 * 1024)

        # Simulate stale active run (>60s without heartbeat) -> suspectedFrozen = True
        self.srv.store.conn.execute(
            "UPDATE runs SET last_seen_ms = ? WHERE run_id = ?",
            (mon.now_ms() - 75_000, "run-live-1"),
        )
        self.srv.store.conn.commit()
        code, runs_body = await asyncio.to_thread(self._http, f"/api/runs?token={self.dash_token}")
        self.assertEqual(code, 200)
        runs = json.loads(runs_body)
        self.assertTrue(runs[0]["suspectedFrozen"])

        # Export 24h summary report
        code, exp_body = await asyncio.to_thread(self._http, f"/api/export?token={self.dash_token}")
        self.assertEqual(code, 200)
        report = json.loads(exp_body)
        self.assertEqual(report["summary"]["frozenRuns"], 1)
        self.assertEqual(report["summary"]["avgInputTokensPerStep"], 2400.0)

        ws_writer.close()
        sse_writer.close()


if __name__ == "__main__":
    unittest.main()
