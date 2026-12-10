import contextlib, hashlib, importlib.util, json, pathlib, sqlite3, subprocess, sys, tempfile, unittest
HERE=pathlib.Path(__file__).resolve().parent
spec=importlib.util.spec_from_file_location("audit",str(HERE/"export_audit_pack.py"));audit=importlib.util.module_from_spec(spec);spec.loader.exec_module(audit)
SCHEMA="""
CREATE TABLE control_workflows(id,version,active);
CREATE TABLE control_tasks(id,workflow_id,status,step_count,claimed_at,created_at,input,device_id);
CREATE TABLE control_feedback(task_id,stored_at,error_code,worker_status,report);
CREATE TABLE control_candidates(id,workflow_id,kind,status,base_version,source_task,created_at,payload);
CREATE TABLE completion_specs(id,workflow_id,app_package,page_anchor,version,status,spec_json,source_cand_id,created_at);
CREATE TABLE error_taxonomy(id,workflow_id,app_package,page_anchor,version,status,error_code,category,action_policy,hint_text,source_cand_id,created_at);
CREATE TABLE exception_playbooks(id,workflow_id,app_package,page_anchor,version,status,exception_type,recovery_action,recovery_hint,priority,source_cand_id,created_at);
CREATE TABLE golden_trajectories(id,workflow_id,app_package,page_anchor,version,status,trajectory_json,source_cand_id,created_at);
"""
A="task_"+"A"*25; B="task_"+"B"*25; C="task_"+"C"*25
XA="cand_"+"D"*24; XB="cand_"+"E"*24; SECRET="private-chat account@example.org 18855551111 sk-test-NOT-A-REAL-KEY"
class TestAudit(unittest.TestCase):
 def setUp(self):
  self.tmp=tempfile.TemporaryDirectory();self.path=pathlib.Path(self.tmp.name)/"audit seed.db"
  with contextlib.closing(sqlite3.connect(self.path)) as d:
   d.executescript(SCHEMA)
   for w in ("sample","unrelated","empty"):d.execute("insert into control_workflows values(?,3,1)",(w,))
   for i,w,v,k,start,tm in [(A,"sample","VERIFIED_DONE",3,90,1),(B,"sample","FALSE_DONE",2,200,2),(C,"unrelated","FAILED",4,300,3)]:
    d.execute("insert into control_tasks values(?,?,?,?,?,?,?,?)",(i,w,v,k,start,tm,SECRET,SECRET))
   for i,t,n,r in [(A,101,100,0.5),(B,230,0,0)]:
    report={"diagnostics":{"total_prompt_tokens":n,"image_steps_ratio":r,"llm_steps":4 if i==A else 1},"checkpoints":[SECRET],"actions":[{"tool":"phone_observe","code":"OK","params":SECRET},{"tool":SECRET,"code":SECRET}],"nodes":[{"label":SECRET}],"chat":SECRET}
    d.execute("insert into control_feedback values(?,?,?,?,?)",(i,t,SECRET,"distilled",json.dumps(report)))
   d.execute("insert into control_candidates values(?,?,?,'candidate',3,?,1,?)",(XA,"sample","l2_rule",A,SECRET))
   d.execute("insert into control_candidates values(?,?,?,'candidate',3,?,2,?)",(XB,"unrelated","trajectory_fragment",C,SECRET))
   d.execute("insert into error_taxonomy values(?,?,'test.pkg',?,1,'active',?,'contract','stop_report',?,NULL,1)",(SECRET,"sample",SECRET,SECRET,SECRET))
   d.execute("insert into exception_playbooks values(?,?,'test.pkg',?,5,'canary','captcha','need_human',?,1,NULL,1)",(SECRET,"sample",SECRET,SECRET))
   d.execute("insert into completion_specs values(?,?,'test.pkg',?,2,'stale',?,NULL,1)",(SECRET,"sample",SECRET,SECRET))
   d.execute("insert into golden_trajectories values(?,?,'test.pkg',?,1,'candidate',?,?,1)",("gt1","sample","anchor-x","{}",XA))
   d.commit()
 def tearDown(self):self.tmp.cleanup()
 def runcli(self,*args):
  return subprocess.run([sys.executable,str(HERE/"export_audit_pack.py"),"--db",str(self.path),*args],capture_output=True,text=True)
 def test_cli_uses_exact_workflow_and_complete_rollup(self):
  raw=self.runcli("--workflow","sample","--limit","20","--compact");self.assertEqual(raw.returncode,0);o=json.loads(raw.stdout)
  self.assertEqual(set(o),set("workflow_id exported_at window_stats current_active_rules pending_candidates pending_typed_assets sanitized_traces".split()))
  z=o["window_stats"]; self.assertEqual((z["total_runs"],z["verified_done"],z["false_done"],z["avg_steps"],z["avg_latency_sec"],z["avg_prompt_tokens"],z["image_step_ratio"]),(2,1,1,2.5,20.5,50,0.4))
  self.assertEqual([t["task_id"] for t in o["sanitized_traces"]],[B,A]);self.assertEqual([c["id"] for c in o["pending_candidates"]],[XA]);self.assertNotIn(XB,raw.stdout);self.assertNotIn(C,raw.stdout)
 def test_strict_allowlist_even_approved_free_text_and_raw_fields(self):
  r=self.runcli("--workflow","sample","--compact");self.assertEqual(r.returncode,0)
  for denied in [SECRET,"18855551111","example.org","sk-test","private-chat","test.pkg", "fingerprint","spec_json"]:self.assertNotIn(denied,r.stdout)
  s=json.loads(r.stdout);self.assertEqual(s["sanitized_traces"][0]["actions"],[["phone_observe","OK"],["OTHER","OTHER"]])
  rr=s["current_active_rules"];self.assertEqual(rr["completion_specs"],[]);self.assertEqual(rr["error_taxonomy"][0]["hint_text"],"停止并报告。")
  self.assertEqual(rr["exception_playbooks"][0]["recovery_action"],"need_human");self.assertEqual(rr["error_taxonomy"][0]["scope_ref"],rr["exception_playbooks"][0]["scope_ref"])
 def test_window_limit_nonmatching_and_missing_values(self):
  r=self.runcli("--workflow","sample","--limit","1"); self.assertEqual(json.loads(r.stdout)["window_stats"]["total_runs"],1)
  r=self.runcli("--workflow","empty");self.assertIsNone(json.loads(r.stdout)["window_stats"]["avg_latency_sec"])
  for args in [("--workflow","absent"),("--workflow","sample","--limit","0"),("--workflow","sample","--limit","201")]:
   a=self.runcli(*args);self.assertNotEqual(a.returncode,0);self.assertEqual(a.stdout,"")
 def test_db_read_only_binary_and_unknowns(self):
  before=hashlib.sha256(self.path.read_bytes()).digest();ret=self.runcli("--workflow","sample");self.assertEqual(ret.returncode,0)
  with contextlib.closing(audit.open_ro(self.path)) as c:
   with self.assertRaises(sqlite3.OperationalError):c.execute("DELETE FROM control_tasks")
   self.assertEqual(c.execute("pragma query_only").fetchone()[0],1)
  self.assertIn("mode=ro", pathlib.Path(self.path).resolve(strict=True).as_uri()+"?mode=ro")
  self.assertEqual(hashlib.sha256(self.path.read_bytes()).digest(),before)
  missing=self.path.parent/'missing.db'
  with self.assertRaises(FileNotFoundError):audit.open_ro(missing)
  self.assertFalse(missing.exists())
 def test_feedback_missing_and_malformed_stay_unknown(self):
  with contextlib.closing(sqlite3.connect(self.path)) as d:
   d.execute("DELETE FROM control_feedback WHERE task_id=?",(A,));d.execute("UPDATE control_feedback SET report=? WHERE task_id=?",("truncated private msg",B));d.commit()
  ret=self.runcli("--workflow","sample");self.assertEqual(ret.returncode,0);o=json.loads(ret.stdout)
  self.assertEqual(o["window_stats"]["prompt_samples"],0);self.assertIsNone(o["window_stats"]["avg_prompt_tokens"])
  self.assertEqual(o["window_stats"]["latency_samples"],1);self.assertIsNone(o["window_stats"]["image_step_ratio"]);self.assertNotIn("truncated",ret.stdout)
if __name__=="__main__":unittest.main(verbosity=2)
