#!/usr/bin/env python3
import sqlite3
import tempfile
import unittest
from pathlib import Path

import storage_maintenance as sm


class StorageMaintenanceTests(unittest.TestCase):
    def setUp(self):
        self.tmp = tempfile.TemporaryDirectory()
        self.db = Path(self.tmp.name) / "c.db"
        conn = sqlite3.connect(self.db)
        conn.executescript(
            """
            CREATE TABLE control_steps(task_id TEXT, step_id TEXT, request_hash TEXT, response BLOB, started_at INT, finished INT);
            CREATE TABLE control_feedback(task_id TEXT PRIMARY KEY, status TEXT, package_name TEXT, target_app_version TEXT, error_code TEXT, report TEXT, stored_at INT, worker_status TEXT, retry_at INT, attempts INT);
            CREATE TABLE control_alert_records(id TEXT PRIMARY KEY, kind TEXT, task_id TEXT, payload_json TEXT, created_at INT);
            CREATE TABLE control_candidates(id TEXT PRIMARY KEY, payload TEXT);
            CREATE TABLE golden_trajectories(id TEXT PRIMARY KEY, trajectory_json TEXT);
            """
        )
        now = 1_700_000_000
        old = now - 20 * 86400
        recent = now - 2 * 86400
        conn.execute("INSERT INTO control_steps VALUES('t1','s1','h','raw',?,1)", (old,))
        conn.execute("INSERT INTO control_steps VALUES('t2','s2','h','raw',?,1)", (recent,))
        conn.execute(
            "INSERT INTO control_feedback VALUES('t1','FAILED','p','1','E','report',?,'distilled',0,1)",
            (old,),
        )
        conn.execute(
            "INSERT INTO control_alert_records VALUES('a1','NEED_HUMAN','t1','{}',?)",
            (old,),
        )
        conn.execute("INSERT INTO control_candidates VALUES('c1','keep')")
        conn.execute("INSERT INTO golden_trajectories VALUES('g1','keep')")
        conn.commit()
        conn.close()
        self.now = now

    def tearDown(self):
        self.tmp.cleanup()

    def test_dry_run_default(self):
        report = sm.run(self.db, apply=False, now=self.now)
        self.assertTrue(report["dry_run"])
        deletes = {d["table"]: d["count"] for d in report["plan"]["deletes"]}
        self.assertEqual(deletes.get("control_steps"), 1)
        self.assertEqual(deletes.get("control_feedback"), 1)
        self.assertEqual(deletes.get("control_alert_records"), 1)
        conn = sqlite3.connect(self.db)
        self.assertEqual(conn.execute("SELECT COUNT(*) FROM control_steps").fetchone()[0], 2)
        conn.close()

    def test_apply_keeps_distilled_and_golden(self):
        report = sm.run(self.db, apply=True, vacuum=False, now=self.now)
        self.assertFalse(report["dry_run"])
        conn = sqlite3.connect(self.db)
        self.assertEqual(conn.execute("SELECT COUNT(*) FROM control_steps").fetchone()[0], 1)
        self.assertEqual(conn.execute("SELECT COUNT(*) FROM control_feedback").fetchone()[0], 0)
        self.assertEqual(conn.execute("SELECT COUNT(*) FROM control_alert_records").fetchone()[0], 0)
        self.assertEqual(conn.execute("SELECT COUNT(*) FROM control_candidates").fetchone()[0], 1)
        self.assertEqual(conn.execute("SELECT COUNT(*) FROM golden_trajectories").fetchone()[0], 1)
        conn.close()
        kept = {x.get("table"): x for x in report["apply"]["deleted"]}
        self.assertEqual(kept["control_candidates"]["kept"], 1)
        self.assertEqual(kept["golden_trajectories"]["kept"], 1)


if __name__ == "__main__":
    unittest.main()
