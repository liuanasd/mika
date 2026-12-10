import json, pathlib, sqlite3, subprocess, sys, tempfile, unittest
HERE = pathlib.Path(__file__).resolve().parent

SCHEMA = """
PRAGMA journal_mode=WAL;
CREATE TABLE completion_specs (
 id TEXT PRIMARY KEY, workflow_id TEXT NOT NULL, app_package TEXT NOT NULL, page_anchor TEXT NOT NULL,
 version INTEGER NOT NULL, status TEXT NOT NULL, spec_json TEXT NOT NULL, source_cand_id TEXT,
 created_at INTEGER NOT NULL DEFAULT 1, approved_at INTEGER,
 UNIQUE(workflow_id,app_package,page_anchor,version)
);
CREATE TABLE error_taxonomy (
 id TEXT PRIMARY KEY, workflow_id TEXT NOT NULL, app_package TEXT NOT NULL, page_anchor TEXT NOT NULL,
 error_code TEXT NOT NULL, category TEXT NOT NULL, fingerprint_json TEXT NOT NULL, action_policy TEXT NOT NULL,
 hint_text TEXT NOT NULL, version INTEGER NOT NULL, status TEXT NOT NULL, source_cand_id TEXT,
 created_at INTEGER NOT NULL DEFAULT 1, approved_at INTEGER,
 UNIQUE(workflow_id,app_package,page_anchor,error_code,version)
);
CREATE TABLE exception_playbooks (
 id TEXT PRIMARY KEY, workflow_id TEXT NOT NULL, app_package TEXT NOT NULL, page_anchor TEXT NOT NULL,
 exception_type TEXT NOT NULL, fingerprint_json TEXT NOT NULL, recovery_action TEXT NOT NULL,
 recovery_hint TEXT NOT NULL, priority INTEGER NOT NULL DEFAULT 0, version INTEGER NOT NULL,
 status TEXT NOT NULL, source_cand_id TEXT, created_at INTEGER NOT NULL DEFAULT 1, approved_at INTEGER,
 UNIQUE(workflow_id,app_package,page_anchor,exception_type,version)
);
CREATE TABLE golden_trajectories (
 id TEXT PRIMARY KEY, workflow_id TEXT NOT NULL, app_package TEXT NOT NULL, page_anchor TEXT NOT NULL,
 version INTEGER NOT NULL, status TEXT NOT NULL, trajectory_json TEXT NOT NULL, source_cand_id TEXT,
 created_at INTEGER NOT NULL DEFAULT 1, approved_at INTEGER,
 UNIQUE(workflow_id,app_package,page_anchor,version)
);
"""

class TestManage(unittest.TestCase):
    def setUp(self):
        self.tmp = tempfile.TemporaryDirectory()
        self.path = pathlib.Path(self.tmp.name) / "rules.db"
        con = sqlite3.connect(self.path)
        con.executescript(SCHEMA)
        con.execute("INSERT INTO golden_trajectories(id,workflow_id,app_package,page_anchor,version,status,trajectory_json,approved_at) VALUES('g_active','wf','pkg','anchor',1,'active','{}',10)")
        con.execute("INSERT INTO golden_trajectories(id,workflow_id,app_package,page_anchor,version,status,trajectory_json) VALUES('g_cand','wf','pkg','anchor',2,'candidate','{}')")
        con.commit(); con.close()

    def tearDown(self):
        self.tmp.cleanup()

    def runcli(self, *args):
        return subprocess.run([sys.executable, str(HERE / "manage_cloud_rules.py"), "--db", str(self.path), *args], capture_output=True, text=True)

    def test_candidate_to_active_requires_force(self):
        r = self.runcli("--table", "golden_trajectories", "promote", "--id", "g_cand", "--to", "active")
        self.assertNotEqual(r.returncode, 0)
        self.assertIn("canary", r.stderr)
        con = sqlite3.connect(self.path)
        st = con.execute("SELECT status FROM golden_trajectories WHERE id='g_cand'").fetchone()[0]
        con.close()
        self.assertEqual(st, "candidate")

    def test_candidate_canary_active_path(self):
        r = self.runcli("--table", "golden_trajectories", "promote", "--id", "g_cand", "--to", "canary")
        self.assertEqual(r.returncode, 0, r.stderr)
        self.assertEqual(json.loads(r.stdout)["status"], "canary")
        con = sqlite3.connect(self.path)
        rows = dict(con.execute("SELECT id,status FROM golden_trajectories").fetchall())
        self.assertEqual(rows["g_active"], "active")
        self.assertEqual(rows["g_cand"], "canary")
        con.close()
        r = self.runcli("--table", "golden_trajectories", "promote", "--id", "g_cand", "--to", "active")
        self.assertEqual(r.returncode, 0, r.stderr)
        con = sqlite3.connect(self.path)
        rows = dict(con.execute("SELECT id,status FROM golden_trajectories").fetchall())
        con.close()
        self.assertEqual(rows["g_cand"], "active")
        self.assertEqual(rows["g_active"], "deprecated")

    def test_force_skip_canary(self):
        r = self.runcli("--table", "golden_trajectories", "promote", "--id", "g_cand", "--to", "active", "--force")
        self.assertEqual(r.returncode, 0, r.stderr)
        self.assertEqual(json.loads(r.stdout)["status"], "active")

    def test_rollback(self):
        r = self.runcli("--table", "golden_trajectories", "promote", "--id", "g_cand", "--to", "canary")
        self.assertEqual(r.returncode, 0)
        r = self.runcli("--table", "golden_trajectories", "promote", "--id", "g_cand", "--to", "active")
        self.assertEqual(r.returncode, 0)
        r = self.runcli("--table", "golden_trajectories", "rollback", "--workflow", "wf", "--app-package", "pkg", "--page-anchor", "anchor", "--version", "1")
        self.assertEqual(r.returncode, 0, r.stderr)
        con = sqlite3.connect(self.path)
        rows = dict(con.execute("SELECT id,status FROM golden_trajectories").fetchall())
        con.close()
        self.assertEqual(rows["g_active"], "active")
        self.assertEqual(rows["g_cand"], "deprecated")

if __name__ == "__main__":
    unittest.main(verbosity=2)
