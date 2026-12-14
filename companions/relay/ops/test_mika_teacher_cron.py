"""No socket, credentials, device or production database are needed."""

from contextlib import redirect_stdout, redirect_stderr
import io
import json
from unittest import TestCase, main, mock
from urllib.parse import parse_qs

import mika_teacher_cron as worker


PROFILE = dict(package_name="org.example.reader", rom_family="OriginOS",
               android_api=36, app_version="123", scope="third_party")


DAY = "2026-12-14"
BOUNDS = {"from_ts": 1797177600, "to_ts": 1797264000}  # Dec 13 16:00 UTC to Dec 14 16:00 UTC


def cli_args():
    args = ["mika_teacher_cron.py", "--host", "relay.example", "--submitter-token-file", "/unused"]
    for key, value in PROFILE.items():
        args.extend(["--" + key.replace("_", "-"), str(value)])
    return args


def sample(ref, **changes):
    row = dict(trajectory_id=ref * 32, rom_family="OriginOS", android_api=36,
               app_version="123", status="FAILED", obstacle_type="page_cycle",
               actions=[{"from": "not-for-output"}])
    row.update(changes)
    return row


class DailyTest(TestCase):
    def setUp(self):
        self.cards = []
        self.reads = []
        self.samples = [sample("a"), sample("b")]

    def request(self, route, query="", data=None):
        if route == "knowledge":
            self.assertEqual(data["status"], "pending_review")
            self.assertEqual(data["intent"], "recovery")
            self.assertEqual(data["hint"], "backtrack")
            self.assertEqual(set(data), set(PROFILE) | {"asset_id", "version", "intent", "hint", "status"})
            self.assertNotIn("not-for-output", json.dumps(data))
            self.assertNotIn("a" * 32, json.dumps(data))
            self.cards.append(data)
            duplicate = len(self.cards) > 1
            return (200 if duplicate else 201), json.dumps({
                "asset_id": data["asset_id"], "version": 1,
                "status": "rejected" if duplicate else "pending_review", "duplicate": duplicate})
        self.assertIn(route, ("trajectories", "metrics"))
        values = parse_qs(query[1:])
        self.assertEqual(values["package_name"], [PROFILE["package_name"]])
        self.assertEqual(values["rom_family"], [PROFILE["rom_family"]])
        self.reads.append((route, values))
        echo = {}
        if "from_ts" in values or "to_ts" in values:
            for key, value in BOUNDS.items():
                self.assertEqual(values[key], [str(value)])
            echo = BOUNDS
        if route == "metrics":
            self.assertEqual(values["kind"], ["knowledge"])
            if "cursor" not in values:
                return 200, json.dumps(dict(echo, metrics=[], eligible_by_kind={}, next_cursor="21"))
            self.assertEqual(values["cursor"], ["21"])
            return 200, json.dumps(dict(echo, metrics=[{"regressions": 1}], eligible_by_kind={"knowledge": 3}))
        self.assertEqual(values["status"], ["FAILED"])
        if "cursor" not in values:
            return 200, json.dumps(dict(echo, trajectories=[], next_cursor="13"))
        self.assertEqual(values["cursor"], ["13"])
        return 200, json.dumps(dict(echo, trajectories=self.samples))

    def test_default_cli_read_only_digest(self):
        args = cli_args()
        output = io.StringIO()
        with mock.patch("sys.argv", args), mock.patch.object(worker, "load_key", return_value="fixture") as key, \
                mock.patch.object(worker, "exchange", side_effect=lambda host, port, name, secret, **kw: self.request(name, **kw)), \
                redirect_stdout(output):
            worker.main()
        key.assert_called_once_with("/unused", worker.SUBMITTER)
        self.assertFalse(self.cards)
        self.assertEqual(json.loads(output.getvalue()), {
            "dry_run": True, "eligible_knowledge": 3, "regressions": 1, "page_cycle": 2,
            "no_change": 0, "outcome": "historical_diagnostic"})
        for _, query in self.reads:
            self.assertFalse(set(query) & BOUNDS.keys())
        for prefix in ("mktr_", "mkrv_"):
            self.assertIsNone(worker.SUBMITTER.fullmatch((prefix + "1" * 64).encode()))

    def test_shanghai_calendar_and_cli_all_pages(self):
        self.assertEqual(worker.day_window(DAY), BOUNDS)
        self.assertEqual(worker.day_window("2026-12-31"), {"from_ts": 1798646400, "to_ts": 1798732800})
        self.assertEqual(worker.day_window("2027-01-01")["from_ts"], 1798732800)
        self.assertEqual(worker.day_window("2024-02-29")["from_ts"], 1709136000)
        output = io.StringIO()
        with mock.patch("sys.argv", cli_args() + ["--date", DAY]), \
                mock.patch.object(worker, "load_key", return_value="fixture"), \
                mock.patch.object(worker, "exchange", side_effect=lambda host, port, name, secret, **kw: self.request(name, **kw)), \
                redirect_stdout(output):
            worker.main()
        self.assertEqual(json.loads(output.getvalue()), dict(
            BOUNDS, date=DAY, timezone="Asia/Shanghai", dry_run=True, eligible_knowledge=3,
            regressions=1, page_cycle=2, no_change=0, outcome="draft_ready", hint="backtrack"))
        self.assertEqual([route for route, _ in self.reads], ["metrics"]*2 + ["trajectories"]*2)
        for _, query in self.reads:
            for key, value in BOUNDS.items():
                self.assertEqual(query[key], [str(value)])
        self.assertFalse(self.cards)

    def test_no_submit_without_explicit_valid_window(self):
        for args in [[], ["--date", DAY, "--date", DAY], ["--date", "2026-02-29"],
                     ["--date", "2026-1-02"], ["--date", "20261214"], ["--date", "1970-01-01"],
                     ["--date", "9999-12-31"], ["--date", "2026-12-14T00:00:00Z"]]:
            with self.subTest(args=args), mock.patch("sys.argv", cli_args() + ["--submit"] + args), \
                    mock.patch.object(worker, "load_key") as key, mock.patch.object(worker, "exchange") as call, \
                    redirect_stderr(io.StringIO()), self.assertRaises(SystemExit) as quit_cli:
                worker.main()
            self.assertEqual(quit_cli.exception.code, 2)
            key.assert_not_called()
            call.assert_not_called()
        with self.assertRaises(ValueError):
            worker.daily(PROFILE, self.request, True)
        self.assertFalse(self.reads or self.cards)

    def test_legacy_200_missing_or_conflicting_echo_on_any_page_never_submits(self):
        for index in range(4):
            for replacement in [{}, {"from_ts": BOUNDS["from_ts"]},
                                dict(BOUNDS, to_ts=BOUNDS["to_ts"] + 1),
                                dict(BOUNDS, from_ts=float(BOUNDS["from_ts"])),
                                dict(BOUNDS, to_ts=str(BOUNDS["to_ts"])), dict(BOUNDS, truncated=True)]:
                self.reads.clear()

                def corrupt(route, **kwargs):
                    status, raw = self.request(route, **kwargs)
                    if len(self.reads) == index + 1:
                        page = json.loads(raw)
                        for key in BOUNDS:
                            del page[key]
                        raw = json.dumps(dict(page, **replacement))
                    return status, raw

                with self.subTest(page=index, replacement=replacement), self.assertRaises(ValueError):
                    worker.daily(PROFILE, corrupt, True, date=DAY)
                self.assertEqual(len(self.reads), index + 1)
                self.assertFalse(self.cards)

    def test_ambiguous_echo_or_legacy_dry_run_is_not_a_daily_result(self):
        for raw in ['{"metrics":[],"eligible_by_kind":{}}',
                    '{"from_ts":1,"from_ts":1797177600,"to_ts":1797264000,"metrics":[],"eligible_by_kind":{}}']:
            read = mock.Mock(return_value=(200, raw))
            with self.assertRaises(ValueError):
                worker.daily(PROFILE, read, date=DAY)
            self.assertEqual(read.call_count, 1)
            self.assertEqual(read.call_args.args, ("metrics",))
            self.assertIn("from_ts=1797177600", read.call_args.kwargs["query"])

    def test_no_evidence_no_proposal_even_with_zero_metrics_only(self):
        def empty(route, **kwargs):
            if route == "metrics":
                return 200, json.dumps(dict(BOUNDS, metrics=[], eligible_by_kind={}))
            return self.request(route, **kwargs)
        for samples in [[], [sample("a"), sample("b")]]:
            self.samples = samples
            result = worker.daily(PROFILE, empty, True, date=DAY)
            self.assertEqual(result["outcome"], "insufficient_evidence")
            self.assertEqual(result["eligible_knowledge"], 0)
            self.assertFalse(self.cards)

    def test_no_partial_submission_after_enough_first_page_evidence(self):
        def interrupted(route, **kwargs):
            if route == "trajectories":
                cursor = "13" if "cursor=" in kwargs["query"] else "14"
                return 200, json.dumps(dict(BOUNDS, trajectories=self.samples, next_cursor=cursor))
            return self.request(route, **kwargs)
        with mock.patch.object(worker, "PAGE_LIMIT", 2), self.assertRaises(ValueError):
            worker.daily(PROFILE, interrupted, True, date=DAY)
        self.assertFalse(self.cards)

    def test_reconciliation_never_revives_rejected_draft(self):
        self.assertEqual(worker.daily(PROFILE, self.request, True, date=DAY)["outcome"], "pending_review")
        self.assertEqual(worker.daily(PROFILE, self.request, True, date=DAY)["outcome"], "already_recorded")
        self.assertEqual(self.cards[0], self.cards[1])

    def test_no_unqualified_or_duplicate_evidence(self):
        self.samples = [sample("a"), sample("a"), sample("b", app_version="124"),
                        sample("c", android_api=33), sample("d", status="VERIFIED_DONE"),
                        sample("e", obstacle_type="unresolved")]
        self.assertEqual(worker.daily(PROFILE, self.request, True, date=DAY)["outcome"], "insufficient_evidence")
        self.assertFalse(self.cards)

    def test_stalled_or_failed_scan_cannot_submit(self):
        for response in [(200, json.dumps(dict(BOUNDS, trajectories=[], next_cursor="5"))), (503, "busy")]:
            def interrupted(route, **kwargs):
                if route == "trajectories":
                    return response
                return self.request(route, **kwargs)
            with self.assertRaises(ValueError):
                worker.daily(PROFILE, interrupted, True, date=DAY)
        self.assertFalse(self.cards)


if __name__ == "__main__":
    main()
