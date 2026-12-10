#!/usr/bin/env python3
import json
import sqlite3
import tempfile
import unittest
from pathlib import Path

import offline_regression as reg


SCHEMA = """
CREATE TABLE error_taxonomy (
 id TEXT PRIMARY KEY, workflow_id TEXT, app_package TEXT, page_anchor TEXT,
 error_code TEXT, category TEXT, fingerprint_json TEXT, action_policy TEXT,
 hint_text TEXT, version INT, status TEXT, approved_at INT
);
CREATE TABLE exception_playbooks (
 id TEXT PRIMARY KEY, workflow_id TEXT, app_package TEXT, page_anchor TEXT,
 exception_type TEXT, fingerprint_json TEXT, recovery_action TEXT,
 recovery_hint TEXT, priority INT, version INT, status TEXT, approved_at INT
);
CREATE TABLE golden_trajectories (
 id TEXT PRIMARY KEY, workflow_id TEXT, app_package TEXT, page_anchor TEXT,
 version INT, status TEXT, trajectory_json TEXT, approved_at INT
);
"""


class OfflineRegressionTests(unittest.TestCase):
    def setUp(self):
        self.tmp = tempfile.TemporaryDirectory()
        self.db = Path(self.tmp.name) / "t.db"
        conn = sqlite3.connect(self.db)
        conn.executescript(SCHEMA)
        conn.execute(
            "INSERT INTO error_taxonomy VALUES('e1','wf','pkg.app','pkg.app:id/a','E1','execution','{}','stop_report','h',1,'active',1)"
        )
        conn.execute(
            "INSERT INTO exception_playbooks VALUES('x1','wf','pkg.app','pkg.app:id/a','popup','{}','dismiss_tap','h',1,1,'active',1)"
        )
        conn.execute(
            "INSERT INTO golden_trajectories VALUES('g1','wf','pkg.app','pkg.app:id/a',1,'active','{\"hint\":\"ok\"}',1)"
        )
        conn.execute(
            "INSERT INTO error_taxonomy VALUES('e_cand','wf','pkg.app','pkg.app:id/a','E2','execution','{}','retry_local','h',1,'candidate',NULL)"
        )
        conn.commit()
        conn.close()
        self.snaps = Path(self.tmp.name) / "snaps.json"
        self.snaps.write_text(
            json.dumps(
                [
                    {
                        "workflow_id": "wf",
                        "app_package": "pkg.app",
                        "page_anchor": "pkg.app:id/a",
                        "ui_tree": [{"resourceId": "pkg.app:id/a", "label": "OK"}],
                    },
                    {
                        "workflow_id": "wf",
                        "app_package": "pkg.app",
                        "page_anchor": "pkg.app:id/a",
                        "ui_tree": [],
                    },
                ]
            ),
            encoding="utf-8",
        )

    def tearDown(self):
        self.tmp.cleanup()

    def test_replay_read_only_and_no_promotion(self):
        report = reg.run_regression(self.db, self.snaps)
        self.assertEqual(report["promotion"], "never")
        self.assertEqual(report["count"], 2)
        first = report["results"][0]
        self.assertEqual(len(first["error_rules"]), 1)
        self.assertEqual(first["error_rules"][0]["id"], "e1")
        self.assertEqual(len(first["exception_rules"]), 1)
        self.assertEqual(len(first["golden_rules"]), 1)
        self.assertTrue(report["results"][1]["empty_tree"])
        # candidate must not be matched
        self.assertTrue(all(r["id"] != "e_cand" for r in first["error_rules"]))

    def test_rejects_unsanitized_tree(self):
        bad = Path(self.tmp.name) / "bad.json"
        bad.write_text(
            json.dumps(
                [
                    {
                        "workflow_id": "wf",
                        "app_package": "pkg.app",
                        "page_anchor": "a",
                        "ui_tree": [{"label": "tel 13800138000"}],
                    }
                ]
            ),
            encoding="utf-8",
        )
        with self.assertRaises(ValueError):
            reg.load_snapshots(bad)


if __name__ == "__main__":
    unittest.main()
