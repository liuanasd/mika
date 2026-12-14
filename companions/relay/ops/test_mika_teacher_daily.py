"""Actual isolated CLI, protected fixture files and a loopback HTTP Relay double."""
import datetime as dt
import http.server
import json
from pathlib import Path
import subprocess
import sys
import tempfile
import threading
import unittest
from urllib.parse import parse_qs, urlsplit
from zoneinfo import ZoneInfo

import mika_teacher_daily as launcher

PROFILE = dict(package_name="org.example.reader", rom_family="OriginOS",
               android_api=36, app_version="123", scope="third_party")
HOST = "relay.invalid:8091"
KEY = "mkdr_" + "a" * 64


class DailyWiringTest(unittest.TestCase):
    def setUp(self):
        tmp = tempfile.TemporaryDirectory()
        self.addCleanup(tmp.cleanup)
        self.root = Path(tmp.name).resolve()
        self.state = self.root / "claims"
        self.state.mkdir(mode=0o700)
        self.path = self.root / "profiles.json"
        self.token = self.root / "submit"
        self.token.write_text(KEY + "\n")
        self.token.chmod(0o600)
        self.calls = []
        self.behavior = "eligible"
        self.active = 0
        self.maximum = 0
        test = self

        class Handler(http.server.BaseHTTPRequestHandler):
            def log_message(self, *args):
                pass

            def respond(self):
                test.active += 1
                test.maximum = max(test.maximum, test.active)
                uri = urlsplit(self.path)
                query = parse_qs(uri.query)
                body = json.loads(self.rfile.read(int(self.headers.get("Content-Length", "0"))) or b"{}")
                route = uri.path.split("/")[-1]
                authorized = (self.headers.get("Authorization") == "Bearer " + KEY
                              and self.headers.get("Host") == HOST
                              and uri.path == "/api/v1/trainer/" + route)
                test.calls.append((self.command, route, query, body, authorized))
                code, result = test.reply(route, query, body)
                raw = json.dumps(result).encode()
                self.send_response(code)
                self.send_header("Content-Type", "application/json")
                self.send_header("Content-Length", str(len(raw)))
                self.end_headers()
                test.active -= 1
                self.wfile.write(raw)

            do_GET = do_POST = respond

        server = http.server.ThreadingHTTPServer(("127.0.0.1", 0), Handler)
        self.addCleanup(server.server_close)
        self.config = dict(host=HOST, port=server.server_port, profiles=[PROFILE, PROFILE])
        self.save()
        thread = threading.Thread(target=server.serve_forever, args=(0.02,), daemon=True)
        thread.start()
        self.addCleanup(thread.join, 3)
        self.addCleanup(server.shutdown)

    def save(self):
        self.path.write_text(json.dumps(self.config))
        self.path.chmod(0o640)

    def reply(self, route, query, body):
        if route in ("knowledge", "strategies"):
            if self.behavior == "uncertain":
                return 503, {}
            return 201, dict(asset_id=body["asset_id"], version=1, status="pending_review", duplicate=False)
        echo = {k: int(query[k][0]) for k in ("from_ts", "to_ts")}
        if self.behavior == "exhaust":
            cursor = int(query.get("cursor", [64])[0])
            if cursor > 1:
                echo["next_cursor"] = str(cursor - 1)
            return 200, dict(echo, metrics=[], eligible_by_kind={}, trajectories=[])
        if self.behavior == "mismatch":
            echo["from_ts"] += 1
        if route == "metrics":
            n = 0 if self.behavior == "empty" else 4
            return 200, dict(echo, metrics=[], eligible_by_kind={query["kind"][0]: n})
        if route == "trajectories":
            rows = [dict(trajectory_id=c*32, rom_family="OriginOS", android_api=36,
                         app_version="123", status="FAILED", obstacle_type=obstacle)
                    for c, obstacle in zip("abcd", ["page_cycle"]*2 + ["model"]*2)]
            return 200, dict(echo, trajectories=[] if self.behavior == "empty" else rows)
        return 404, {}

    def invoke(self, submit=False, expected=0):
        args = [sys.executable, "-B", "-E", "-s", launcher.__file__,
                "--profiles-file", str(self.path), "--submitter-token-file", str(self.token),
                "--state-dir", str(self.state)]
        if submit:
            args.append("--submit")
        ret = subprocess.run(args, timeout=10, capture_output=True, text=True)
        self.assertEqual(ret.returncode, expected, ret.stderr)
        for token in (KEY, "org.example", "relay.invalid", "trajectory_id", "daily_", "backtrack"):
            self.assertNotIn(token, ret.stdout)
        self.assertNotIn(KEY, ret.stderr)
        self.assertNotIn("org.example", ret.stderr)
        self.assertTrue(all(c[4] for c in self.calls))
        return json.loads(ret.stdout) if expected == 0 else None

    def test_default_yesterday_deduplicated_two_kinds_no_writes(self):
        def yesterday():
            return (dt.datetime.now(ZoneInfo("Asia/Shanghai")).date() - dt.timedelta(days=1)).isoformat()
        before = yesterday()
        result = self.invoke()
        self.assertIn(result["date"], (before, yesterday()))
        self.assertTrue(result["dry_run"])
        self.assertEqual((result["profiles"], result["requests"], result["outcomes"]),
                         (1, 4, {"draft_ready": 2}))
        self.assertFalse(list(self.state.glob("*.claim")))
        self.assertEqual([(m, r) for m, r, *_ in self.calls], [("GET", "metrics"), ("GET", "trajectories")]*2)
        self.assertEqual([q["kind"][0] for _, r, q, *_ in self.calls if r == "metrics"], list(launcher.KINDS))
        for _, _, q, *_ in self.calls:
            self.assertEqual(q["package_name"], [PROFILE["package_name"]])
            for name, bound in launcher.teacher.day_window(result["date"]).items():
                self.assertEqual(q[name], [str(bound)])

    def test_opt_in_only_pending_and_single_day_claim(self):
        result = self.invoke(submit=True)
        self.assertEqual(result["outcomes"], {"pending_review": 2})
        self.assertEqual([(m, r) for m, r, *_ in self.calls],
                         [(m, r) for k in launcher.KINDS
                          for m, r in (("GET", "metrics"), ("GET", "trajectories"), ("POST", k))])
        self.assertEqual(self.maximum, 1)
        for _, route, _, body, _ in self.calls:
            if body:
                self.assertEqual(body["status"], "pending_review")
                self.assertNotIn("operation", body)
                self.assertEqual(body, launcher.teacher.proposal(PROFILE, route,
                                 "model" if route == "strategies" else "page_cycle"))
        receipt = (self.state / (result["date"] + ".claim")).read_text().splitlines()
        self.assertEqual((len(receipt), receipt[0], json.loads(receipt[1])), (2, "started", result))
        self.invoke(submit=True, expected=3)
        self.assertEqual(len(self.calls), 6)

    def test_no_qualified_evidence_no_draft(self):
        self.behavior = "empty"
        self.assertEqual(self.invoke(submit=True)["outcomes"], {"insufficient_evidence": 2})
        self.assertEqual([c[0] for c in self.calls], ["GET"] * 4)

    def test_whole_day_get_budget_even_when_individual_scans_fit(self):
        self.config["profiles"] = [PROFILE, dict(PROFILE, app_version="456")]
        self.save()
        self.behavior = "exhaust"
        self.invoke(submit=True, expected=2)
        self.assertEqual([c[0] for c in self.calls], ["GET"] * launcher.MAX_REQUESTS)
        self.assertEqual(next(self.state.glob("*.claim")).read_text(), "started\n")

    def test_wrong_window_no_submission(self):
        self.behavior = "mismatch"
        self.invoke(submit=True, expected=2)
        self.assertEqual([c[0] for c in self.calls], ["GET"])

    def test_uncertain_submission_stops_and_blocks_same_day_replay(self):
        self.behavior = "uncertain"
        self.invoke(submit=True, expected=2)
        self.invoke(submit=True, expected=3)
        self.assertEqual([c[0] for c in self.calls], ["GET", "GET", "POST"])

    def test_reject_malformed_profiles_and_wrong_roles_before_network(self):
        for profiles in ([], [PROFILE]*9, [PROFILE, dict(PROFILE, scope="system")],
                         [dict(PROFILE, operation="approve")], [dict(PROFILE, package_name="com.wangzan101.mika.dev")]):
            self.config["profiles"] = profiles
            self.save()
            self.invoke(submit=True, expected=2)
        self.config["profiles"] = [PROFILE]
        self.save()
        self.path.chmod(0o644)
        self.invoke(submit=True, expected=2)
        self.save()
        for prefix in ("mktr_", "mkrv_"):
            self.token.write_text(prefix + "a"*64)
            self.invoke(submit=True, expected=2)
        self.assertFalse(self.calls)
        self.assertFalse(list(self.state.glob("*.claim")))


if __name__ == "__main__":
    unittest.main()
