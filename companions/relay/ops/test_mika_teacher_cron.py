"""No socket, credentials, device or production database are needed."""

from contextlib import redirect_stdout
import io
import json
from unittest import TestCase, main, mock
from urllib.parse import parse_qs

import mika_teacher_cron as worker


PROFILE = dict(package_name="org.example.reader", rom_family="OriginOS",
               android_api=36, app_version="123", scope="third_party")


def sample(ref, **changes):
    row = dict(trajectory_id=ref * 32, rom_family="OriginOS", android_api=36,
               app_version="123", status="FAILED", obstacle_type="page_cycle",
               actions=[{"from": "not-for-output"}])
    row.update(changes)
    return row


class DailyTest(TestCase):
    def setUp(self):
        self.cards = []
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
        if route == "metrics":
            self.assertEqual(values["kind"], ["knowledge"])
            return 200, json.dumps({"metrics": [{"regressions": 1}], "eligible_by_kind": {"knowledge": 3}})
        self.assertEqual(values["status"], ["FAILED"])
        if "cursor" not in values:
            return 200, '{"trajectories":[],"next_cursor":"13"}'
        self.assertEqual(values["cursor"], ["13"])
        return 200, json.dumps({"trajectories": self.samples})

    def test_default_cli_read_only_digest(self):
        args = ["mika_teacher_cron.py", "--host", "relay.example", "--submitter-token-file", "/unused"]
        for key, value in PROFILE.items():
            args.extend(["--" + key.replace("_", "-"), str(value)])
        output = io.StringIO()
        with mock.patch("sys.argv", args), mock.patch.object(worker, "load_key", return_value="fixture") as key, \
                mock.patch.object(worker, "exchange", side_effect=lambda host, port, name, secret, **kw: self.request(name, **kw)), \
                redirect_stdout(output):
            worker.main()
        key.assert_called_once_with("/unused", worker.SUBMITTER)
        self.assertFalse(self.cards)
        self.assertEqual(json.loads(output.getvalue()), {
            "dry_run": True, "eligible_knowledge": 3, "regressions": 1, "page_cycle": 2,
            "no_change": 0, "outcome": "draft_ready", "hint": "backtrack"})
        for prefix in ("mktr_", "mkrv_"):
            self.assertIsNone(worker.SUBMITTER.fullmatch((prefix + "1" * 64).encode()))

    def test_reconciliation_never_revives_rejected_draft(self):
        self.assertEqual(worker.daily(PROFILE, self.request, True)["outcome"], "pending_review")
        self.assertEqual(worker.daily(PROFILE, self.request, True)["outcome"], "already_recorded")
        self.assertEqual(self.cards[0], self.cards[1])

    def test_no_unqualified_or_duplicate_evidence(self):
        self.samples = [sample("a"), sample("a"), sample("b", app_version="124"),
                        sample("c", android_api=33), sample("d", status="VERIFIED_DONE"),
                        sample("e", obstacle_type="unresolved")]
        self.assertEqual(worker.daily(PROFILE, self.request, True)["outcome"], "insufficient_evidence")
        self.assertFalse(self.cards)

    def test_stalled_or_failed_scan_cannot_submit(self):
        for response in [(200, '{"trajectories":[],"next_cursor":"5"}'), (503, "busy")]:
            def interrupted(route, **kwargs):
                if route == "trajectories":
                    return response
                return self.request(route, **kwargs)
            with self.assertRaises(ValueError):
                worker.daily(PROFILE, interrupted, True)
        self.assertFalse(self.cards)


if __name__ == "__main__":
    main()
