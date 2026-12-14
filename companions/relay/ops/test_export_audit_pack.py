"""Read-only, tenant- and purpose-bound export against live SQL views."""
from contextlib import closing
import hashlib
import json
import sqlite3
import unittest

if __package__:
    from . import export_audit_pack as audit
    from .test_manage_cloud_rules import (ANCHOR, OTHER, PACKAGE, SECRET, TENANT, WORKFLOW,
                                          PrivateKnowledgeCase, sha, witness)
else:
    import export_audit_pack as audit
    from test_manage_cloud_rules import (ANCHOR, OTHER, PACKAGE, SECRET, TENANT, WORKFLOW,
                                         PrivateKnowledgeCase, sha, witness)

A, B, C, D, E = ("task_" + c * 25 for c in "ABCDE")
XA, XB, XC, XD, XE = ("cand_" + c * 24 for c in "ABCDE")
GT = "gt_" + "F" * 24


class TestAudit(PrivateKnowledgeCase):
    def setUp(self):
        super().setUp()
        with self.database() as db:
            self.enroll_fixture(db, OTHER)
            self.source(db, A, audit=True, steps=3, latency=11)
            self.source(db, B, "FALSE_DONE", audit=True, order=1, latency=30, tokens=0, ratio=0, llm=1)
            # Every exclusion has real lineage. Distinguish workflow, tenant
            # and consent mismatches from an empty/unreviewable source.
            self.source(db, C, "FAILED", workflow="general_explore", audit=True, order=2)
            self.source(db, D, tenant=OTHER, audit=True, order=3)
            self.source(db, E, "FAILED", audit=False, order=4)
            self.seal(db, self.candidate(db, A, XA, "trajectory_fragment", golden=GT))
            self.seal(db, self.candidate(db, C, XC, "l2_rule"))
            self.seal(db, self.candidate(db, D, XD, "trajectory_fragment",
                                         golden="gt_" + "G" * 24, version=2))
            self.seal(db, self.candidate(db, E, XE, "l2_rule"))
            lineage = self.candidate(db, B, XB, "l2_rule")
            db.execute("""INSERT INTO error_taxonomy
                (id,workflow_id,app_package,page_anchor,version,error_code,category,fingerprint_json,
                 action_policy,hint_text,source_cand_id,tenant_id,created_at)
                VALUES('err',?,?,?,1,?,'contract',?,'stop_report',?,?,?,?)""",
                       (WORKFLOW, PACKAGE, ANCHOR, SECRET, json.dumps({"fingerprint": SECRET}),
                        SECRET, XB, TENANT, self.now - 30))
            db.execute("""INSERT INTO exception_playbooks
                (id,workflow_id,app_package,page_anchor,version,exception_type,fingerprint_json,
                 recovery_action,recovery_hint,priority,source_cand_id,tenant_id,created_at)
                VALUES('play',?,?,?,5,'captcha','{}','need_human',?,1,?,?,?)""",
                       (WORKFLOW, PACKAGE, ANCHOR, SECRET, XB, TENANT, self.now - 30))
            db.execute("""INSERT INTO completion_specs
                (id,workflow_id,app_package,page_anchor,version,status,spec_json,tenant_id)
                VALUES('spec',?,?,?,2,'stale',?,?)""",
                       (WORKFLOW, PACKAGE, ANCHOR, json.dumps({"private": SECRET}), TENANT))
            self.seal(db, lineage)
        # No hand-written live_reviews or hardcoded active statuses: consume
        # two distinct review receipts through the real operator CLI.
        self.accepted(self.promote("err", "active", "--force", table="error_taxonomy"), "active")
        self.accepted(self.promote("play", "canary", table="exception_playbooks"), "canary")

    def runcli(self, *args, workflow=WORKFLOW, tenant=TENANT):
        return self.cli("export_audit_pack.py", "--workflow", workflow, "--tenant", tenant, *args)

    def exported(self, *args, **kwargs):
        result = self.runcli(*args, **kwargs)
        self.assertEqual(result.returncode, 0, result.stderr)
        return json.loads(result.stdout)

    def refused(self, reason, *args, **kwargs):
        result = self.runcli(*args, **kwargs)
        self.assertEqual(result.returncode, 2)
        self.assertEqual(result.stdout, "")
        self.assertEqual(result.stderr.strip(), "audit pack unavailable: " + reason)

    def test_cli_uses_exact_workflow_and_complete_rollup(self):
        result = self.exported("--limit", "20", "--compact")
        self.assertEqual(set(result), {"workflow_id", "exported_at", "window_stats", "current_active_rules",
                                      "pending_candidates", "pending_typed_assets", "sanitized_traces"})
        self.assertEqual(result["workflow_id"], WORKFLOW)
        self.assertEqual(result["current_active_rules"]["workflow_contract_versions"], [3])
        stats = result["window_stats"]
        self.assertEqual((stats["total_runs"], stats["verified_done"], stats["false_done"], stats["avg_steps"],
                          stats["avg_latency_sec"], stats["avg_prompt_tokens"], stats["image_step_ratio"]),
                         (2, 1, 1, 2.5, 20.5, 50, 0.4))
        self.assertEqual([item["task_id"] for item in result["sanitized_traces"]], [B, A])
        self.assertEqual([item["id"] for item in result["pending_candidates"]], [XA, XB])
        self.assertEqual([item["id"] for item in result["pending_typed_assets"]], [GT])
        for denied in (C, D, E, XC, XD, XE):
            self.assertNotIn(denied, json.dumps(result))
        self.assertEqual([t["task_id"] for t in self.exported(tenant=OTHER)["sanitized_traces"]], [D])
        self.assertEqual([t["task_id"] for t in self.exported(workflow="general_explore")["sanitized_traces"]], [C])

    def test_strict_allowlist_even_approved_free_text_and_raw_fields(self):
        result = self.runcli("--compact")
        self.assertEqual(result.returncode, 0, result.stderr)
        for denied in (SECRET, "18855551111", "example.org", "sk-test", "private-chat", PACKAGE, ANCHOR,
                       "fingerprint", "spec_json", TENANT, sha(A + "audit_export")):
            self.assertNotIn(denied, result.stdout)
        data = json.loads(result.stdout)
        self.assertEqual(data["sanitized_traces"][0]["actions"], [["phone_observe", "OK"], ["OTHER", "OTHER"]])
        rules = data["current_active_rules"]
        self.assertEqual(rules["completion_specs"], [])
        self.assertEqual(rules["error_taxonomy"][0]["hint_text"], "停止并报告。")
        self.assertEqual(rules["exception_playbooks"][0]["recovery_action"], "need_human")
        self.assertEqual(rules["error_taxonomy"][0]["scope_ref"], rules["exception_playbooks"][0]["scope_ref"])

    def test_window_limit_nonmatching_and_missing_values(self):
        one = self.exported("--limit", "1")
        self.assertEqual(one["window_stats"]["total_runs"], 1)
        self.assertEqual(one["sanitized_traces"][0]["task_id"], B)
        self.refused("LookupError", workflow="absent")
        for n in ("0", "201"):
            self.refused("ValueError", "--limit", n)
        with self.database() as db:
            db.execute("DELETE FROM control_feedback WHERE task_id IN (?,?)", (A, B))
            witness.require_witness(db)
        stats = self.exported()["window_stats"]
        self.assertEqual(stats["total_runs"], 0)
        self.assertIsNone(stats["avg_latency_sec"])

    def test_db_read_only_binary_and_unknowns(self):
        before = hashlib.sha256(self.path.read_bytes()).digest()
        head = self.head.read_bytes()
        self.exported()
        with closing(audit.open_ro(self.path)) as db:
            with self.assertRaisesRegex(sqlite3.OperationalError, "readonly"):
                db.execute("DELETE FROM control_settings")
            self.assertEqual(db.execute("PRAGMA query_only").fetchone()[0], 1)
            db.execute("PRAGMA query_only=OFF")
            with self.assertRaisesRegex(sqlite3.OperationalError, "readonly"):
                db.execute("DELETE FROM control_settings")  # URI mode=ro is independent
        self.assertEqual(hashlib.sha256(self.path.read_bytes()).digest(), before)
        self.assertEqual(self.head.read_bytes(), head)
        missing = self.path.parent / "missing.db"
        with self.assertRaises(FileNotFoundError):
            audit.open_ro(missing)
        self.assertFalse(missing.exists())

    def test_feedback_missing_and_malformed_stay_unknown(self):
        with self.database() as db:
            db.execute("DELETE FROM control_feedback WHERE task_id=?", (A,))
            db.execute("UPDATE control_feedback SET report=? WHERE task_id=?", ("truncated private msg", B))
            witness.require_witness(db)
        data = self.exported()
        stats = data["window_stats"]
        self.assertEqual(stats["prompt_samples"], 0)
        self.assertIsNone(stats["avg_prompt_tokens"])
        self.assertEqual(stats["latency_samples"], 1)
        self.assertIsNone(stats["image_step_ratio"])
        self.assertNotIn("truncated", json.dumps(data))
        self.assertEqual(data["pending_candidates"], [])
        self.assertEqual(data["current_active_rules"]["error_taxonomy"], [])

    def test_private_reuse_is_not_export_permission(self):
        for tenant in ("default", "global", ""):
            self.refused("ValueError", tenant=tenant)
        self.refused("LookupError", tenant="tenant_unrelated")
        for task in (B, A):
            with self.database() as db:
                db.execute("""INSERT INTO control_knowledge_revocations(subject_type,subject_id,reason)
                              VALUES('consent',?,'operator')""", (sha(task + "audit_export"),))
                witness.require_witness(db)
                # Revoking audit alone must not destroy the independently
                # permitted private source or the active review.
                self.assertEqual(db.execute("SELECT count(*) FROM control_knowledge_live_reviews "
                                            "WHERE source_task=?", (B,)).fetchone()[0], 2)
            if task == B:
                remaining = self.exported()
                self.assertEqual([t["task_id"] for t in remaining["sanitized_traces"]], [A])
                self.assertEqual(remaining["current_active_rules"]["error_taxonomy"], [])
                self.assertEqual(remaining["current_active_rules"]["exception_playbooks"], [])
                self.assertEqual([p["id"] for p in remaining["pending_candidates"]], [XA])
        self.refused("LookupError")

    def test_stale_external_witness_refuses_export(self):
        self.head.with_name("knowledge.head.next").touch(mode=0o600)
        self.refused("ValueError")


if __name__ == "__main__":
    unittest.main(verbosity=2)
