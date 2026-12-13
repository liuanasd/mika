package main

import (
	"context"
	"crypto/ecdsa"
	"crypto/elliptic"
	"crypto/rand"
	"crypto/x509"
	"encoding/json"
	"fmt"
	"os"
	"path/filepath"
	"testing"
	"time"
)

// govSeed builds a fully legitimate R7 governance chain so knowledge can originate
// as a fresh candidate and be promoted to active/canary through real scoped review.
// No trigger, crypto check or scope invariant is weakened: a real P256 key, the
// operator head witness sidecar, dual consent (distill+private_reuse), signed
// decision ACKs, distilled feedback and sealed page shapes are all materialized.
type govSeed struct {
	s      *controlStore
	ctx    context.Context
	t      *testing.T
	now    int64
	tenant string
	uid    string
	did    string
	pkg    string
	anchor string
	wf     string
	appver string
	kid    string
	n      int
}

func newGovSeed(t *testing.T, s *controlStore) *govSeed {
	g := &govSeed{s: s, ctx: context.Background(), t: t, now: time.Now().Unix(),
		tenant: "tntqa", uid: "u1", did: "d1", pkg: "com.android.settings",
		wf: "system_device_info", appver: "1.0"}
	g.anchor = g.pkg + ":id/model"
	dir := t.TempDir(); wd := filepath.Join(dir, "w"); os.Mkdir(wd, 0700)
	hp := filepath.Join(wd, "knowledge.head")
	var gen int64; var marker string
	s.db.QueryRowContext(g.ctx, "SELECT generation,marker FROM control_knowledge_head WHERE singleton=1").Scan(&gen, &marker)
	os.WriteFile(hp, []byte(knowledgeHeadLine(gen, marker)), 0600)
	old := knowledgeHeadPath; knowledgeHeadPath = hp; t.Cleanup(func() { knowledgeHeadPath = old })
	tok, fp := digest("tok"), digest("fp")
	g.must("user", exec(s, g.ctx, "INSERT INTO control_users(id,tenant_id) VALUES(?,?)", g.uid, g.tenant))
	g.must("dev", exec(s, g.ctx, "INSERT INTO control_devices(id,user_id,tenant_id,token_hash,fingerprint_hash,revoked) VALUES(?,?,?,?,?,0)", g.did, g.uid, g.tenant, tok, fp))
	key, _ := ecdsa.GenerateKey(elliptic.P256(), rand.Reader)
	der, _ := x509.MarshalPKIXPublicKey(&key.PublicKey)
	body, _ := json.Marshal([]string{"mika/knowledge/binding/v1", g.tenant, g.uid, g.did, tok, fp})
	binding, att := digest(string(body)), digest(string(der)); g.kid = att
	g.must("key", exec(s, g.ctx, `INSERT INTO control_knowledge_device_keys(key_id,tenant_id,user_id,device_id,spki_der,binding_hash,attestation_digest,key_policy,attested_at,expires_at,revoked_at) VALUES(?,?,?,?,?,?,?,?,?,?,NULL)`, g.kid, g.tenant, g.uid, g.did, der, binding, att, "p256_hw_strong_biometric_per_use_v1", g.now-300, g.now+86400))
	g.must("wf", exec(s, g.ctx, "INSERT INTO control_workflows(id,version,contract,active) VALUES(?,?,?,0)", g.wf, 1, "{}"))
	return g
}

func exec(s *controlStore, ctx context.Context, q string, a ...any) error {
	_, e := s.db.ExecContext(ctx, q, a...); return e
}
func (g *govSeed) must(label string, e error) { if e != nil { g.t.Fatalf("%s: %v", label, e) } }
func (g *govSeed) id(prefix string) string { g.n++; return digest(fmt.Sprintf("%s-%d", prefix, g.n)) }

func (g *govSeed) grant(task, purpose, receipt string) {
	issued, expires := g.now-160, g.now+3600
	g.must("consent", exec(g.s, g.ctx, "INSERT INTO control_knowledge_consents(receipt_id,purpose,terms_version,task_id,tenant_id,user_id,device_id,workflow_id,workflow_version,task_key,app_package,app_version,epoch,issued_at,expires_at) VALUES(?,?,1,?,?,?,?,?,?, '',?,?,1,?,?)", receipt, purpose, task, g.tenant, g.uid, g.did, g.wf, 1, g.pkg, g.appver, issued, expires))
	dec := digest(task + purpose)[:32]
	g.must("ack", exec(g.s, g.ctx, "INSERT INTO control_knowledge_decision_acks(decision_id,key_id,request_digest,task_id,purpose,epoch,expires_at) VALUES(?,?,?,?,?,1,?)", dec, g.kid, digest("rd"+task+purpose), task, purpose, expires))
	g.must("dec", exec(g.s, g.ctx, "INSERT INTO control_knowledge_decisions(decision_id,task_id,purpose,choice,epoch,receipt_id,key_id,scope_digest,proof_digest,request_hash,claim_epoch,decided_at) VALUES(?,?,?,'grant',1,?,?,?,?,?,?,?)", dec, task, purpose, receipt, g.kid, digest("sc"+task+purpose), digest("pf"+task+purpose), digest("req"+task), 0, issued))
}

// sourceTask creates a FAILED source task with dual consent, distilled feedback and
// a sealed page shape tied to its finished first step (l2_rule/general_avoidance origin).
func (g *govSeed) sourceTask() (task, distill, reuse, shapeH string) { return g.sourceTaskStatus("FAILED") }

func (g *govSeed) sourceTaskStatus(status string) (task, distill, reuse, shapeH string) {
	task = g.id("src"); distill = g.id("rcptD"); reuse = g.id("rcptR"); shapeH = digest("shape:" + g.anchor)
	rh := digest("req" + task)
	// Create directly in the terminal origin status (no RUNNING): the per-device
	// active-task mutex allows only one RUNNING task, and the live consumer is RUNNING.
	g.must("task", exec(g.s, g.ctx, "INSERT INTO control_tasks(id,device_id,request_id,request_hash,workflow_id,workflow_version,input,status,created_at,quota_day,tenant_id) VALUES(?,?,?,?,?,?,?,?,?,?,?)", task, g.did, "rq"+task, rh, g.wf, 1, "{}", status, g.now-200, "2026-12-14", g.tenant))
	g.must("claim", exec(g.s, g.ctx, "INSERT INTO control_v1_claim_receipts(task_id,binding_hash,state_epoch,invalidated) VALUES(?,?,1,0)", task, digest("claim"+task)))
	g.must("nv", exec(g.s, g.ctx, "INSERT INTO control_knowledge_native_versions(task_id,first_step_id,claim_binding,app_version) VALUES(?,?,?,?)", task, "s1", digest("claim"+task), g.appver))
	g.must("step", exec(g.s, g.ctx, "INSERT INTO control_steps(task_id,step_id,request_hash,response,started_at,finished) VALUES(?,?,?,?,?,1)", task, "s1", rh, []byte(`{"ok":true}`), g.now-150))
	g.grant(task, "distill", distill); g.grant(task, "private_reuse", reuse)
	// Page shape is sealed while its step is still unfinished, then the step finishes
	// so the reviewable view can tie the shape to a finished observation.
	g.must("step2", exec(g.s, g.ctx, "INSERT INTO control_steps(task_id,step_id,request_hash,response,started_at,finished) VALUES(?,?,?,?,?,0)", task, "s2", rh, []byte(`{}`), g.now-140))
	g.must("shape", exec(g.s, g.ctx, "INSERT INTO control_knowledge_page_shapes(task_id,step_id,shape_hash,resource_ids) VALUES(?,?,?,?)", task, "s2", shapeH, fmt.Sprintf("[%q]", knowledgeMember(task, "s2", g.anchor))))
	g.must("fin", exec(g.s, g.ctx, "UPDATE control_steps SET finished=1, response=? WHERE task_id=? AND step_id='s2'", []byte(`{"ok":true}`), task))
	g.must("fb", exec(g.s, g.ctx, "INSERT INTO control_feedback(task_id,status,package_name,target_app_version,error_code,report,stored_at,worker_status) VALUES(?,?,?,?,?,?,?, 'distilled')", task, status, g.pkg, g.appver, "captcha", "{}", g.now-120))
	return
}

// approve promotes a fresh candidate knowledge row to stage through real scoped review.
// insertFn inserts the row at status='candidate' with source_cand_id=cand.
func (g *govSeed) approve(table, id, kind string, version int, stage string, insertFn func(cand string)) {
	srcStatus := "FAILED"
	if kind == "trajectory_fragment" || kind == "workflow_proposal" {
		srcStatus = "VERIFIED_DONE"
	}
	source, distill, reuse, _ := g.sourceTaskStatus(srcStatus)
	cand := g.id("cand")
	g.must("cand", exec(g.s, g.ctx, "INSERT INTO control_candidates(id,workflow_id,base_version,kind,payload,signature,status,created_at,source_task,tenant_id,task_key,app_package,page_anchor) VALUES(?,?,1,?,'{}','','candidate',?,?,?, '',?,?)", cand, g.wf, kind, g.now-100, source, g.tenant, g.pkg, g.anchor))
	insertFn(cand)
	g.must("lineage", exec(g.s, g.ctx, "INSERT INTO control_knowledge_lineage(candidate_id,receipt_id,feedback_at,report_hash,candidate_hash,created_at,expires_at) VALUES(?,?,?,?,?,?,?)", cand, distill, g.now-120, digest("report"+cand), digest("ch"+cand), g.now-100, g.now+3600))
	g.must("review", exec(g.s, g.ctx, "INSERT INTO control_knowledge_reviews(review_ref,asset_type,asset_id,asset_version,candidate_id,receipt_id,stage,reviewed_at,expires_at) VALUES(?,?,?,?,?,?,?,?,?)", g.id("rev"), table, id, version, cand, reuse, stage, g.now-50, g.now+3600))
	g.must("approve", exec(g.s, g.ctx, "UPDATE "+table+" SET status=?, approved_at=? WHERE id=?", stage, g.now-50, id))
}

func (g *govSeed) errorTaxonomy(id, code, hint, policy string, version int, stage string) {
	g.approve("error_taxonomy", id, "l2_rule", version, stage, func(cand string) {
		g.must("et", exec(g.s, g.ctx, "INSERT INTO error_taxonomy(id,workflow_id,app_package,page_anchor,error_code,category,fingerprint_json,action_policy,hint_text,version,status,source_cand_id,tenant_id) VALUES(?,?,?,?,?,'execution','{}',?,?,?,'candidate',?,?)", id, g.wf, g.pkg, g.anchor, code, policy, hint, version, cand, g.tenant))
	})
}

func (g *govSeed) playbook(id, action, hint string, priority, version int, stage string) {
	g.approve("exception_playbooks", id, "general_avoidance", version, stage, func(cand string) {
		g.must("pb", exec(g.s, g.ctx, "INSERT INTO exception_playbooks(id,workflow_id,app_package,page_anchor,exception_type,fingerprint_json,recovery_action,recovery_hint,priority,version,status,source_cand_id,tenant_id) VALUES(?,?,?,?,?,'{}',?,?,?,?, 'candidate',?,?)", id, g.wf, g.pkg, g.anchor, id, action, hint, priority, version, cand, g.tenant))
	})
}

func (g *govSeed) goldenTrajectory(id, hint string, version int, stage string, anchors ...string) {
	if len(anchors) == 0 {
		anchors = []string{g.anchor}
	}
	body, _ := json.Marshal(map[string]any{"kind": "trajectory_fragment", "hint": hint, "anchor_ids": anchors})
	g.approve("golden_trajectories", id, "trajectory_fragment", version, stage, func(cand string) {
		g.must("gt", exec(g.s, g.ctx, "INSERT INTO golden_trajectories(id,workflow_id,app_package,page_anchor,version,status,trajectory_json,source_cand_id,tenant_id,task_key) VALUES(?,?,?,?,?, 'candidate',?,?,?, '')", id, g.wf, g.pkg, g.anchor, version, string(body), cand, g.tenant))
	})
}

// liveTask creates a RUNNING consuming task with private_reuse consent and a current
// unfinished page shape, returning the contract + step input that scopedAdviceFor needs.
func (g *govSeed) liveTask(shapeH string) (workflowContract, stepInput) {
	task := g.id("run"); rh := digest("req" + task)
	g.must("rtask", exec(g.s, g.ctx, "INSERT INTO control_tasks(id,device_id,request_id,request_hash,workflow_id,workflow_version,input,status,created_at,quota_day,tenant_id) VALUES(?,?,?,?,?,?,?,?,?,?,?)", task, g.did, "rq"+task, rh, g.wf, 1, "{}", "RUNNING", g.now-200, "2026-12-14", g.tenant))
	g.must("rclaim", exec(g.s, g.ctx, "INSERT INTO control_v1_claim_receipts(task_id,binding_hash,state_epoch,invalidated) VALUES(?,?,1,0)", task, digest("claim"+task)))
	g.must("rnv", exec(g.s, g.ctx, "INSERT INTO control_knowledge_native_versions(task_id,first_step_id,claim_binding,app_version) VALUES(?,?,?,?)", task, "s1", digest("claim"+task), g.appver))
	g.must("rstep", exec(g.s, g.ctx, "INSERT INTO control_steps(task_id,step_id,request_hash,response,started_at,finished) VALUES(?,?,?,?,?,1)", task, "s1", rh, []byte(`{"ok":true}`), g.now-150))
	g.grant(task, "private_reuse", g.id("rcptRun"))
	g.must("rstep2", exec(g.s, g.ctx, "INSERT INTO control_steps(task_id,step_id,request_hash,response,started_at,finished) VALUES(?,?,?,?,?,0)", task, "s2", rh, []byte(`{}`), g.now-40))
	g.must("rshape", exec(g.s, g.ctx, "INSERT INTO control_knowledge_page_shapes(task_id,step_id,shape_hash,resource_ids) VALUES(?,?,?,?)", task, "s2", shapeH, fmt.Sprintf("[%q]", knowledgeMember(task, "s2", g.anchor))))
	var c workflowContract
	c.ID = g.wf; c.Version = 1; c.Scope.AllowedPackages = []string{g.pkg}; c.Pre.TargetPackage = g.pkg
	c.Completion.Post.Package = g.pkg; c.Completion.Post.Resources = []string{g.anchor}
	ms := withTool("phone_observe", "a", "{}", fmt.Sprintf(`{"ok":true,"currentApp":%q,"snapshotId":"p1","elements":[{"resourceId":%q}]}`, g.pkg, g.anchor))
	return c, stepInput{Messages: ms, TaskID: task, AppVersion: g.appver}
}
