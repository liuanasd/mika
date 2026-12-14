"""Exercise the real private rule CLI and SQL authority on disposable records.

The shared fixture starts at the operator's DB boundary, like govSeed in Go.
No device, private key, enrollment, biometric proof or issued user grant is
involved; these records are synthetic and never enter a service database.
"""
from contextlib import closing, contextmanager
import hashlib
import json
import os
from pathlib import Path
import re
import secrets
import sqlite3
import subprocess
import sys
import tempfile
import time
import unittest
from unittest.mock import patch

if __package__:
    from . import knowledge_witness as witness
else:
    import knowledge_witness as witness

HERE = Path(__file__).resolve().parent
RELAY = HERE.parent
TENANT, OTHER = "tenant_a", "tenant_b"
WORKFLOW = "system_device_info"
PACKAGE = "com.android.settings"
ANCHOR = PACKAGE + ":id/model"
SECRET = "private-chat account@example.org 18855551111 sk-test-NOT-A-REAL-KEY"
GOLDEN = "golden_trajectories"


def sha(value):
    return hashlib.sha256(value if isinstance(value, bytes) else value.encode()).hexdigest()


def install_schema(db):
    """Use Relay's real SQL, not look-alike tables for consent/review views.

    Only the Go migration glue is reproduced for the tables used by these CLIs.
    Fail on a changed trigger template, rather than testing without it.
    """
    def go_sql(source, name):
        text = (RELAY / source).read_text(encoding="utf-8")
        return text.split(f"const {name} = `", 1)[1].split("`", 1)[0]

    db.executescript(go_sql("control_store.go", "controlSchema"))
    for name in ("tenant_schema", "flywheel_schema"):
        db.executescript((RELAY / (name + ".sql")).read_text(encoding="utf-8"))
    for table in ("control_users", "control_devices", "control_tasks"):
        db.execute(f"ALTER TABLE {table} ADD COLUMN tenant_id TEXT NOT NULL DEFAULT 'default'")
    for table in (GOLDEN, "completion_specs", "error_taxonomy", "exception_playbooks"):
        db.execute(f"ALTER TABLE {table} ADD COLUMN tenant_id TEXT NOT NULL DEFAULT 'global'")
    for column in ("tenant_id", "task_key", "app_package", "page_anchor"):
        db.execute(f"ALTER TABLE control_candidates ADD COLUMN {column} TEXT NOT NULL DEFAULT ''")
    db.executescript("""
        ALTER TABLE control_candidates ADD COLUMN approved_at INTEGER;
        ALTER TABLE golden_trajectories ADD COLUMN task_key TEXT NOT NULL DEFAULT '';
        CREATE TABLE control_task_user_ratings(
          task_id TEXT PRIMARY KEY REFERENCES control_tasks(id),
          rating TEXT NOT NULL CHECK(rating IN ('completed','not_as_expected')), stored_at INTEGER NOT NULL);
    """)
    for source, name in (("control_claim_receipt.go", "claimReceiptSchema"),
                         ("control_plan_v2_store.go", "planV2Schema"),
                         ("general_observed_evidence.go", "observedResultSchema"),
                         ("general_scoped_v83.go", "scopedGeneralSchema")):
        db.executescript(go_sql(source, name))
    for name in ("control_knowledge_transport", "knowledge_validity", "knowledge_issuer",
                 "learning_v2", "control_stop_evidence"):
        db.executescript((RELAY / (name + ".sql")).read_text(encoding="utf-8"))

    source = (RELAY / "knowledge_validity.go").read_text(encoding="utf-8").split("return tx.Commit()", 1)[0]
    immutable, publish = re.findall(r"fmt\.Sprintf\(`([^`]+)`", source)
    for table in ("consents", "lineage", "reviews", "revocations", "decisions",
                  "native_versions", "publications"):
        for verb in ("UPDATE", "DELETE"):
            db.executescript(immutable.replace("%[1]s", table).replace("%[2]s", verb))
    assets = re.findall(r'\{"(\w+)", "(\w+)", "(\w+)", "([\w,]+)"\}', source)
    if {row[0] for row in assets} != {"control_candidates", GOLDEN, "error_taxonomy", "exception_playbooks"}:
        raise AssertionError("missing scoped publication migration")
    for row in assets:
        sql = publish
        for index, value in enumerate(row, 1):
            sql = sql.replace(f"%[{index}]s", value)
        db.executescript(sql)


class PrivateKnowledgeCase(unittest.TestCase):
    def setUp(self):
        tmp = tempfile.TemporaryDirectory()
        self.addCleanup(tmp.cleanup)
        root = Path(tmp.name).resolve()
        self.path = root / "private fixture.db"
        self.head = root / "witness" / "knowledge.head"
        self.head.parent.mkdir(mode=0o700)
        self.now = int(time.time())
        with self.database() as db:
            db.execute("PRAGMA journal_mode=WAL")
            install_schema(db)
            gen, marker = db.execute("SELECT generation,marker FROM control_knowledge_head").fetchone()
            self.assertEqual(gen, 0)
            with os.fdopen(os.open(self.head, os.O_CREAT | os.O_EXCL | os.O_WRONLY, 0o600), "wb") as f:
                f.write(witness._line(gen, marker))
            db.executemany("INSERT INTO control_workflows(id,version,contract,active) VALUES(?,3,'{}',1)",
                           [(WORKFLOW,), ("general_explore",)])
            self.enroll_fixture(db, TENANT)
            witness.require_witness(db)

    @contextmanager
    def database(self):
        with closing(sqlite3.connect(self.path)) as db:
            db.execute("PRAGMA foreign_keys=ON")
            # The witness module captures the path when registering callbacks.
            with patch.dict(os.environ, MIKA_KNOWLEDGE_WITNESS=str(self.head)):
                witness.bind_witness(db, writer=True)
            with db:
                yield db

    def cli(self, name, *args):
        return subprocess.run([sys.executable, str(HERE / name), "--db", str(self.path), *args],
                              env=dict(os.environ, MIKA_KNOWLEDGE_WITNESS=str(self.head)),
                              capture_output=True, text=True, timeout=15)

    def enroll_fixture(self, db, tenant):
        # Two distinct public test points G and -G on P-256. Bind the SPKI
        # and synthetic identity using production callbacks and rotation.
        x = "6b17d1f2e12c4247f8bce6e563a440f277037d812deb33a0f4a13945d898c296"
        y = 0x4fe342e2fe1a7f9b8ee7eb4a7c0f9e162bce33576b315ececbb6406837bf51f5
        if tenant == OTHER:
            y = (2**256 - 2**224 + 2**192 + 2**96 - 1) - y
        der = bytes.fromhex("3059301306072a8648ce3d020106082a8648ce3d03010703420004" + x + f"{y:064x}")
        user, device = "user_" + tenant, "dev_" + tenant
        token, fp = sha("token" + tenant), sha("fp" + tenant)
        binding = json.dumps(["mika/knowledge/binding/v1", tenant, user, device, token, fp],
                             separators=(",", ":"))
        db.execute("INSERT INTO control_tenants(id) VALUES(?)", (tenant,))
        db.execute("INSERT INTO control_users(id,tenant_id) VALUES(?,?)", (user, tenant))
        db.execute("INSERT INTO control_devices(id,user_id,tenant_id,token_hash,fingerprint_hash) "
                   "VALUES(?,?,?,?,?)", (device, user, tenant, token, fp))
        db.execute("""INSERT INTO control_knowledge_device_keys
                   (key_id,tenant_id,user_id,device_id,spki_der,binding_hash,attestation_digest,
                    key_policy,attested_at,expires_at)
                  VALUES(?,?,?,?,?,?,?,'p256_hw_strong_biometric_per_use_v1',?,?)""",
                   (sha(der), tenant, user, device, der, sha(binding), sha("fixture:" + tenant),
                    self.now - 600, self.now + 7200))

    def source(self, db, task, status="VERIFIED_DONE", *, tenant=TENANT, workflow=WORKFLOW,
               audit=False, order=0, steps=2, latency=11, tokens=100, ratio=0.5, llm=4):
        """Materialize separate purpose receipts, first step, shape and feedback."""
        user, device = "user_" + tenant, "dev_" + tenant
        key, = db.execute("SELECT key_id FROM control_knowledge_device_keys WHERE device_id=?",
                          (device,)).fetchone()
        task_key = "" if workflow == WORKFLOW else "model_check"
        created = self.now - 300 + order
        claimed, issued, expiry = created + 5, created + 2, self.now + 3600
        request, claim = sha("request:" + task), sha("claim:" + task)
        db.execute("""INSERT INTO control_tasks
            (id,device_id,request_id,request_hash,workflow_id,workflow_version,input,status,
             created_at,claimed_at,claim_id,quota_day,step_count,tenant_id)
            VALUES(?,?,?,?,?,3,?,'RUNNING',?,?,?,'fixture',?,?)""",
                   (task, device, "req_" + task, request, workflow, SECRET, created, claimed, task, steps, tenant))
        if task_key:
            db.execute("""INSERT INTO control_general_routes(task_id,task_key,app_package,anchor,action,forbid_json)
                         VALUES(?,?,?,'','','[]')""", (task, task_key, PACKAGE))
        purposes = ["distill", "private_reuse"] + (["audit_export"] if audit else [])
        for purpose in purposes:
            receipt = sha(task + purpose)
            decision = sha("decision:" + receipt)[:32]
            db.execute("""INSERT INTO control_knowledge_consents
                (receipt_id,purpose,terms_version,task_id,tenant_id,user_id,device_id,workflow_id,
                 workflow_version,task_key,app_package,app_version,epoch,issued_at,expires_at)
                VALUES(?,?,1,?,?,?,?,?,3,?,?,'1.0',1,?,?)""",
                       (receipt, purpose, task, tenant, user, device, workflow, task_key, PACKAGE, issued, expiry))
            db.execute("""INSERT INTO control_knowledge_decision_acks
                (decision_id,key_id,request_digest,task_id,purpose,epoch,expires_at) VALUES(?,?,?,?,?,1,?)""",
                       (decision, key, sha("ack:" + receipt), task, purpose, expiry))
            db.execute("""INSERT INTO control_knowledge_decisions
                (decision_id,task_id,purpose,choice,epoch,receipt_id,key_id,scope_digest,proof_digest,
                 request_hash,claim_epoch,decided_at) VALUES(?,?,?,'grant',1,?,?,?,?,?,0,?)""",
                       (decision, task, purpose, receipt, key, sha("scope:" + receipt), sha("proof:" + receipt),
                        request, issued))
        db.execute("INSERT INTO control_v1_claim_receipts(task_id,binding_hash) VALUES(?,?)", (task, claim))
        db.execute("INSERT INTO control_knowledge_native_versions VALUES(?,'s1',?,'1.0')", (task, claim))
        for i in range(1, steps + 1):
            step = f"s{i}"
            db.execute("""INSERT INTO control_steps(task_id,step_id,request_hash,started_at)
                         VALUES(?,?,?,?)""", (task, step, request, claimed + i))
            if i == steps:
                db.execute("INSERT INTO control_knowledge_page_shapes VALUES(?,?,?,?)",
                           (task, step, sha(ANCHOR), json.dumps([witness._member(task, step, ANCHOR)])))
            db.execute("UPDATE control_steps SET finished=1,response=? WHERE task_id=? AND step_id=?",
                       (b'{"ok":true}', task, step))
        db.execute("UPDATE control_tasks SET status=? WHERE id=?", (status, task))
        report = {"diagnostics": {"total_prompt_tokens": tokens, "image_steps_ratio": ratio, "llm_steps": llm},
                  "checkpoints": [SECRET], "actions": [{"tool": "phone_observe", "code": "OK", "params": SECRET},
                                                       {"tool": SECRET, "code": SECRET}],
                  "nodes": [{"label": SECRET}], "chat": SECRET}
        db.execute("""INSERT INTO control_feedback(task_id,status,package_name,target_app_version,
                      error_code,report,stored_at,worker_status) VALUES(?,?,?,'1.0',?,?,?,'distilled')""",
                   (task, status, PACKAGE, SECRET, json.dumps(report), claimed + latency))
        rows = db.execute("SELECT purpose FROM control_knowledge_current_consent WHERE task_id=?", (task,))
        self.assertCountEqual([p for p, in rows], purposes)

    def candidate(self, db, task, candidate, kind, *, golden=None, version=1, bad_hash=False):
        # Create all typed children before sealing the source, as Relay does.
        tenant, workflow, report, at = db.execute("""
            SELECT t.tenant_id,t.workflow_id,f.report,f.stored_at FROM control_tasks t
            JOIN control_feedback f ON f.task_id=t.id WHERE t.id=?""", (task,)).fetchone()
        payload = json.dumps({"hint": SECRET})
        db.execute("""INSERT INTO control_candidates
            (id,workflow_id,base_version,kind,payload,signature,status,created_at,source_task,tenant_id,
             task_key,app_package,page_anchor)
            VALUES(?,?,3,?,?,'','candidate',?,?,?,?,?,?)""",
                   (candidate, workflow, kind, payload, self.now - 30, task, tenant,
                    "" if workflow == WORKFLOW else "model_check", PACKAGE, ANCHOR))
        if golden:
            db.execute("""INSERT INTO golden_trajectories(id,workflow_id,app_package,page_anchor,
                version,trajectory_json,source_cand_id,tenant_id,created_at) VALUES(?,?,?,?,?,?,?,?,?)""",
                       (golden, workflow, PACKAGE, ANCHOR, version, payload, candidate, tenant, self.now - 30))
        return (candidate, sha(task + "distill"), at, sha(report), sha("corrupt" if bad_hash else payload),
                self.now - 30, self.now + 3500)

    def seal(self, db, lineage):
        db.execute("INSERT INTO control_knowledge_lineage VALUES(?,?,?,?,?,?,?)", lineage)
        self.assertIsNotNone(db.execute("SELECT 1 FROM control_knowledge_reviewable WHERE candidate_id=?",
                                       (lineage[0],)).fetchone())
        witness.require_witness(db)

    def promote(self, rule, target, *flags, table=GOLDEN, tenant=TENANT, ref=None):
        return self.cli("manage_cloud_rules.py", "--table", table, "promote", "--id", rule,
                        "--tenant", tenant, "--review-ref", ref if ref is not None else secrets.token_hex(32),
                        "--to", target, *flags)

    def accepted(self, result, stage):
        self.assertEqual(result.returncode, 0, result.stderr)
        row = json.loads(result.stdout)
        self.assertEqual(row["status"], stage)
        with self.database() as db:
            live = db.execute("""SELECT stage,tenant_id FROM control_knowledge_live_reviews
                                 WHERE asset_type=? AND asset_id=? AND asset_version=?""",
                              (row["table"], row["id"], row["version"])).fetchall()
            self.assertEqual(live, [(stage, TENANT)])
        return row


class TestManage(PrivateKnowledgeCase):
    def setUp(self):
        super().setUp()
        with self.database() as db:
            for version, rule in enumerate(("g_active", "g_cand"), 1):
                task = "source_" + rule
                self.source(db, task)
                self.seal(db, self.candidate(db, task, "candidate_" + rule, "trajectory_fragment",
                                            golden=rule, version=version))
        self.original_ref = secrets.token_hex(32)
        self.accepted(self.promote("g_active", "active", "--force", ref=self.original_ref), "active")

    def states(self):
        with self.database() as db:
            return dict(db.execute("SELECT id,status FROM golden_trajectories"))

    def denied(self, result, reason):
        self.assertEqual(result.returncode, 1, result.stderr)
        self.assertIn("operation refused: " + reason, result.stderr)
        self.assertEqual(result.stdout, "")
        self.assertEqual(self.states(), {"g_active": "active", "g_cand": "candidate"})
        with self.database() as db:
            self.assertEqual(db.execute("SELECT review_ref FROM control_knowledge_reviews").fetchall(),
                             [(self.original_ref,)])
            self.assertEqual(db.execute("SELECT review_ref FROM control_knowledge_publications").fetchall(),
                             [(self.original_ref,)])

    def test_candidate_to_active_requires_force(self):
        self.denied(self.promote("g_cand", "active"), "candidate cannot promote to active without canary")

    def test_candidate_canary_active_path(self):
        self.assertEqual(self.accepted(self.promote("g_cand", "canary"), "canary")["retired"], 0)
        self.assertEqual(self.states(), {"g_active": "active", "g_cand": "canary"})
        self.assertEqual(self.accepted(self.promote("g_cand", "active"), "active")["retired"], 1)
        self.assertEqual(self.states(), {"g_active": "deprecated", "g_cand": "active"})

    def test_force_skip_canary(self):
        self.accepted(self.promote("g_cand", "active", "--force"), "active")
        self.assertEqual(self.states(), {"g_active": "deprecated", "g_cand": "active"})

    def test_force_does_not_bypass_tenant_or_single_use_review(self):
        for kwargs, reason in (({"tenant": OTHER}, "review does not bind the exact tenant"),
                               ({"ref": "0" * 64}, "a distinct, opaque manual review receipt is required"),
                               ({"ref": self.original_ref}, "knowledge review conflict")):
            with self.subTest(reason=reason):
                self.denied(self.promote("g_cand", "active", "--force", **kwargs), reason)

    def test_force_cannot_revive_withdrawn_reuse(self):
        with self.database() as db:
            db.execute("""INSERT INTO control_knowledge_revocations(subject_type,subject_id,reason)
                          VALUES('consent',?,'operator')""", (sha("source_g_candprivate_reuse"),))
            witness.require_witness(db)
        self.denied(self.promote("g_cand", "active", "--force"), "source unavailable")

    def test_force_still_requires_witness_and_live_approval(self):
        with self.database() as db:
            with self.assertRaisesRegex(sqlite3.IntegrityError, "current scoped review required"):
                db.execute("""UPDATE golden_trajectories SET status='canary',approved_at=unixepoch()
                              WHERE id='g_cand'""")
        self.head.with_name("knowledge.head.next").touch(mode=0o600)
        self.denied(self.promote("g_cand", "active", "--force"), "knowledge authority unavailable")

    def test_force_rechecks_source_hash(self):
        with self.database() as db:
            self.source(db, "bad")
            self.seal(db, self.candidate(db, "bad", "bad_source", "trajectory_fragment",
                                         golden="bad_hash", version=3, bad_hash=True))
        result = self.promote("bad_hash", "active", "--force")
        self.assertEqual(result.returncode, 1, result.stderr)
        self.assertIn("operation refused: source unavailable", result.stderr)
        self.assertEqual(self.states(), {"g_active": "active", "g_cand": "candidate", "bad_hash": "candidate"})

    def test_rollback(self):
        self.accepted(self.promote("g_cand", "canary"), "canary")
        self.accepted(self.promote("g_cand", "active"), "active")
        args = ["--table", GOLDEN, "rollback", "--workflow", WORKFLOW, "--app-package", PACKAGE,
                "--page-anchor", ANCHOR, "--version", "1", "--tenant", TENANT, "--review-ref"]
        replay = self.cli("manage_cloud_rules.py", *args, self.original_ref)
        self.assertEqual(replay.returncode, 1)
        self.assertIn("operation refused: knowledge review conflict", replay.stderr)
        self.assertEqual(self.states(), {"g_active": "deprecated", "g_cand": "active"})
        self.accepted(self.cli("manage_cloud_rules.py", *args, secrets.token_hex(32)), "active")
        self.assertEqual(self.states(), {"g_active": "active", "g_cand": "deprecated"})


if __name__ == "__main__":
    unittest.main(verbosity=2)
