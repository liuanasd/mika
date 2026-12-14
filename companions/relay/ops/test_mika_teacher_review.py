"""Closed draft contract, no external network or real credentials."""
import json
from unittest import TestCase, main, mock
from urllib.parse import parse_qs

import mika_teacher_cron as producer
import mika_teacher_review as reviewer
from test_mika_teacher_cron import BOUNDS, DAY, PROFILE, sample


class ReviewTest(TestCase):
    def setUp(self):
        self.rows = [
            dict(producer.proposal(PROFILE, "knowledge", "page_cycle"), kind="knowledge", submitted_at=100),
            dict(producer.proposal(PROFILE, "strategies", "model"), kind="strategies", submitted_at=101),
        ]
        for row in self.rows:
            row["content_digest"] = reviewer.content_digest(row)
        self.cards = []
        self.decisions = []
        self.status = 200

    def request(self, route, query="", data=None):
        args = parse_qs(query[1:])
        echo = {}
        if "from_ts" in args or "to_ts" in args:
            for key, value in BOUNDS.items():
                self.assertEqual(args[key], [str(value)])
            echo = BOUNDS
        if route == "trajectories":
            return 200, json.dumps(dict(echo, trajectories=[sample(c, obstacle_type="model") for c in "aaab"]))
        if route == "metrics" and args.get("status") == ["pending_review"]:
            return 200, json.dumps({"pending_review": self.rows})
        if route == "metrics":
            kind = args["kind"][0]
            self.assertEqual(args["package_name"], [PROFILE["package_name"]])
            return 200, json.dumps(dict(echo, metrics=[{"regressions": 1}], eligible_by_kind={kind: 3}))
        if route == "strategies":
            self.cards.append(data)
            return 201, json.dumps(dict(asset_id=data["asset_id"], version=1, duplicate=False, status="pending_review"))
        self.assertEqual(route, "evaluations")
        expected = {"asset_id", "version", "operation"}
        if data["operation"] == "approve":
            expected.add("content_digest")
        self.assertEqual(set(data), expected)
        self.decisions.append(data)
        state = "canary" if data["operation"] == "approve" else "rejected"
        return self.status, json.dumps(dict(asset_id=data["asset_id"], version=1, confidence=60,
                                           duplicate=False, status=state))

    def test_strategy_only_submits_bounded_hypothesis(self):
        result = producer.daily(PROFILE, self.request, True, "strategies", date=DAY)
        self.assertEqual(result["model"], 2)
        self.assertEqual(result["outcome"], "pending_review")
        self.assertEqual(self.cards, [producer.proposal(PROFILE, "strategies", "model")])
        self.assertEqual(self.cards[0]["route"], "adaptive")
        self.assertNotIn("max_steps", self.cards[0])
        self.assertIn("pending_review", self.cards[0].values())

    def test_digest_has_no_app_or_raw_identifiers(self):
        snapshot = reviewer.digest(self.request)
        self.assertEqual([r["kind"] for r in snapshot["pending"]], ["knowledge", "strategies"])
        for field in ["package_name", "asset_id", "app_version", PROFILE["package_name"], "trajectory", "daily_", "content_digest"]:
            self.assertNotIn(field, json.dumps(snapshot))
        self.assertFalse(self.decisions)
        self.assertIsNone(reviewer.REVIEWER.fullmatch(b"mkdr_" + b"0" * 64))
        self.assertIsNone(reviewer.REVIEWER.fullmatch(b"mktr_" + b"0" * 64))

    def comparison(self, change=None):
        """Real producer grammar; no trajectory access or token in this fixture."""
        ticket = reviewer.digest(self.request)["pending"][0]["ticket"]
        day, previous = "2024-03-01", "2024-02-29"
        bounds = [producer.day_window(d) for d in (day, previous)]
        seen = []

        def read(route, *, query):
            args = parse_qs(query[1:])
            self.assertEqual(route, "metrics")  # no data/POST argument accepted
            if "status" in args:
                seen.append("queue")
                page = {"pending_review": self.rows}
            else:
                self.assertEqual(args["kind"], ["knowledge"])
                self.assertEqual(args["package_name"], [PROFILE["package_name"]])
                self.assertEqual(args["rom_family"], [PROFILE["rom_family"]])
                window = {k: int(args[k][0]) for k in ("from_ts", "to_ts")}
                index = bounds.index(window)
                seen.append(index)
                page = dict(window, metrics=[], eligible_by_kind={})
                if index == 0 and "cursor" not in args:
                    page["next_cursor"] = "12"
                elif index == 0:
                    self.assertEqual(args["cursor"], ["12"])
                    row = dict(kind="knowledge", asset_id="other_asset", version=3, tasks=2,
                               hits=1, regressions=1, verified=1, metered_tasks=2,
                               model_calls=6, note="do not export")
                    page.update(eligible_by_kind={"knowledge": 3}, metrics=[row, dict(
                        row, asset_id="", version=0, tasks=1, metered_tasks=0,
                        hits=0, regressions=0, model_calls=0)])
            if change:
                change(page, seen)
            return 200, json.dumps(page)

        return reviewer.compare(read, ticket, day), seen

    def test_compare_paged_cohort_does_not_score_candidate(self):
        result, seen = self.comparison()
        self.assertEqual(seen, ["queue", 0, 0, 1, "queue"])
        selected, previous = result["selected_day"], result["previous_day"]
        self.assertEqual((previous["date"], selected["date"]), ("2024-02-29", "2024-03-01"))
        self.assertEqual(previous["to_ts"], selected["from_ts"])
        self.assertEqual([selected[k] for k in ("eligible", "hits", "verified", "regressions",
                                                "metered_tasks", "model_calls", "candidate_version_rows")],
                         [3, 1, 2, 1, 2, 6, 0])
        self.assertEqual(previous["eligible"], 0)
        self.assertIsNone(previous["model_calls"])
        self.assertIsNone(result["confidence"])
        self.assertIsNone(result["candidate_effect"])
        self.assertEqual(result["holdout"], "not_attested")
        self.assertEqual(result["date_binding"], "operator_selected_unbound")
        self.assertEqual(result["comparison"], "adjacent_days_not_control_group")
        self.assertEqual(reviewer.digest(self.request)["basis"], "all_history_package_rom_kind")
        for field in ("other_asset", "do not export", "ticket", "daily_", "content_digest",
                      "asset_id", PROFILE["package_name"], PROFILE["rom_family"], "trajectory_id"):
            self.assertNotIn(field, json.dumps(result))

    def test_compare_refuses_incomplete_or_inconsistent_metrics(self):
        for problem in ("echo", "truncated", "eligible", "regressions", "boolean", "kind", "calls"):
            def corrupt(page, seen):
                if len(seen) != 3:
                    return
                row = page["metrics"][0]
                if problem == "echo":
                    del page["to_ts"]
                elif problem == "truncated":
                    page["truncated"] = True
                elif problem == "eligible":
                    page["eligible_by_kind"]["knowledge"] = 4
                elif problem == "calls":
                    row["metered_tasks"] = 0
                elif problem == "boolean":
                    row["verified"] = True
                elif problem == "kind":
                    row["kind"] = "strategies"
                else:
                    row["regressions"] = 2
            with self.subTest(problem=problem), self.assertRaises(ValueError):
                self.comparison(corrupt)

    def test_compare_requires_current_bound_queue_and_finite_scan(self):
        def withdrawn(page, seen):
            if seen.count("queue") == 2:
                page["pending_review"] = []
        with self.assertRaisesRegex(ValueError, "refresh"):
            self.comparison(withdrawn)
        def partial(page, seen):
            if seen[-1] == "queue":
                page["truncated"] = True
        with self.assertRaisesRegex(ValueError, "truncated"):
            self.comparison(partial)
        def exhaust(page, seen):
            if seen[-1] == "queue" and len(seen) < 64:
                page.update(pending_review=[], next_cursor=str(1000 - len(seen)))
        with self.assertRaisesRegex(ValueError, "comparison unavailable"):
            self.comparison(exhaust)
        del self.rows[0]["content_digest"]
        with self.assertRaisesRegex(ValueError, "refresh"):
            self.comparison()
        self.assertFalse(self.decisions)

    def test_compare_no_io_for_invalid_half_open_days_or_apply(self):
        for date in ("2024-02-30", "2024-2-3", "2099-01-01"):
            with self.subTest(date=date), self.assertRaises(ValueError):
                reviewer.compare(lambda *a, **kw: self.fail("read before validation"), "a" * 64, date)
        args = ["review", "--host", "relay.example", "--reviewer-token-file", "/unused",
                "--compare", "a" * 64, "2024-03-01", "--apply"]
        with mock.patch("sys.argv", args), mock.patch.object(reviewer, "load_key") as key, \
                mock.patch("sys.stderr"), self.assertRaises(SystemExit):
            reviewer.main()
        key.assert_not_called()

    def test_apply_binds_one_pending_version(self):
        tickets = [card["ticket"] for card in reviewer.digest(self.request)["pending"]]
        self.assertEqual(reviewer.decide(self.request, tickets[0], "approve")["outcome"], "would_review")
        self.assertFalse(self.decisions)
        self.assertEqual(reviewer.decide(self.request, tickets[0], "approve", True)["outcome"], "canary")
        self.assertEqual(reviewer.decide(self.request, tickets[1], "reject", True)["outcome"], "rejected")
        self.assertEqual([v["asset_id"] for v in self.decisions], [v["asset_id"] for v in self.rows])
        self.rows[0]["submitted_at"] += 1
        self.rows[1]["route"] = "primary"
        for ticket in tickets:
            self.assertEqual(reviewer.decide(self.request, ticket, "approve", True)["outcome"], "not_pending")
        self.assertEqual(len(self.decisions), 2)

    def test_stable_relay_digest_and_old_queue(self):
        self.assertEqual([r["content_digest"] for r in self.rows], [
            "20d776f5c57340b2633fe0cd1e90b7c83cf38f7c0239c9c7e9f3e08f4982968d",
            "a961ebc5a036e5b18e36f0a40edf2f504628e2a3afa49ffca24eb1542363da54",
        ])
        key = reviewer.digest(self.request)["pending"][1]["ticket"]
        reviewer.decide(self.request, key, "approve", True)
        self.assertEqual(self.decisions[0]["content_digest"], self.rows[1]["content_digest"])
        self.rows[1]["content_digest"] = "0" * 64
        self.assertEqual(reviewer.decide(self.request, key, "approve", True)["outcome"], "not_pending")
        self.rows[0].pop("content_digest")
        old = reviewer.digest(self.request)["pending"][0]["ticket"]
        self.assertEqual(reviewer.decide(self.request, old, "approve", True)["outcome"], "refresh_required")
        self.assertEqual(len(self.decisions), 1)
        self.assertEqual(reviewer.decide(self.request, old, "reject", True)["outcome"], "rejected")
        self.assertNotIn("content_digest", self.decisions[1])

    def test_conflict_and_busy_are_not_retried(self):
        key = reviewer.digest(self.request)["pending"][0]["ticket"]
        self.status = 409
        self.assertEqual(reviewer.decide(self.request, key, "approve", True)["outcome"], "refresh_required")
        self.status = 503
        with self.assertRaises(ValueError):
            reviewer.decide(self.request, key, "approve", True)
        self.assertEqual(len(self.decisions), 2)

    def test_closed_decision_and_non_daily_filter(self):
        valid = '{"ticket":"' + "b"*64 + '","operation":"approve"}'
        self.assertEqual(reviewer.parse_decision(valid)["operation"], "approve")
        for x in [valid.replace("approve", "active"), valid[:-1]+',"version":1}',
                  valid[:-1]+',"operation":"reject"}', valid + " " * 180, "[]"]:
            with self.assertRaises(ValueError):
                reviewer.parse_decision(x)
        self.rows[0]["asset_id"] = "operator_draft"
        self.rows[1]["scope_task_id"] = "forbidden"
        self.assertFalse(reviewer.digest(self.request)["pending"])


if __name__ == "__main__":
    main()
