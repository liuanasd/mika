package main

import (
	"bytes"
	"context"
	"encoding/json"
	"fmt"
	"io"
	"net/http"
	"strings"
	"sync/atomic"
	"testing"
)

func TestTerminalEvidenceRejectsOpenOnlyFalseDone(t *testing.T) {
	verdict, missing := verifyTerminalEvidence([]GoalSubItem{
		{ID: "submit_resumes", RequiredCount: 5, VerifiedCount: 0},
	})
	if verdict != stateFalse || len(missing) != 1 || missing[0] != "submit_resumes" {
		t.Fatalf("expected FALSE_DONE with missing submit_resumes, got %s %v", verdict, missing)
	}
}

func TestTerminalEvidenceRespectsCancelledSubgoal(t *testing.T) {
	verdict, missing := verifyTerminalEvidence([]GoalSubItem{
		{ID: "sub1", RequiredCount: 3, VerifiedCount: 3},
		{ID: "sub2", RequiredCount: 2, VerifiedCount: 0, Cancelled: true},
	})
	if verdict != stateVerified || len(missing) != 0 {
		t.Fatalf("expected VERIFIED_DONE, got %s %v", verdict, missing)
	}
}

func TestCountedEffectOnlyForExplicitWriteRequests(t *testing.T) {
	for _, positive := range []string{
		"在 Demo 发送3条消息", "投递五份简历", "帮我新建 ３ 个文件夹", "删除十条通知", "请上传至少12张图片",
		"请发出3条消息", "发3封邮件", "先读标题再发送3条消息",
		"递交两份表单", "逐一回复5条消息", "给3个人分别回复", "把这三条留言依次答复",
		"Please reply to three messages", "submit 10 applications", "send five emails",
		"先查看标题，然后发送两条消息", "不要发消息，改成提交 5 份表单", "Please send 3 messages", "check the homepage then apply to 5 jobs",
	} {
		if !explicitCountedWrite(positive) {
			t.Errorf("missed count requirement: %q", positive)
		}
	}
	for _, negative := range []string{
		"只看3条消息", "查询已发送3条消息", "告诉我是否投递5份", "发送3条消息是什么意思？", "不要发送3条消息",
		"请勿在 Demo 投递5份", "只查标题，禁止发送三条消息", "“先看，再发送3条消息”是什么含义", "在 Demo 搜索「提交5份」",
		"发送0条消息", "请发送０条消息", "发送零条消息", "send 0 messages", "send zero messages",
		"请帮我开发3个模块", "请触发3次刷新", "在 Demo 展示发送3条消息的教程",
		"在 Demo 检查是否已经提交5份", "Don’t send 3 messages", "她说发送三条消息",
		"在 Demo 发送消息", "如何发送3条消息", "看开发3个模块的进度", "do not send 3 messages",
		"search for \"send 3 messages\"", "Read 3 messages", "show how to send 5 emails", "check 3 files",
	} {
		if explicitCountedWrite(negative) {
			t.Errorf("not a counted write request: %q", negative)
		}
	}
}

func TestCountedEffectRevisionSemantics(t *testing.T) {
	for _, tc := range []struct {
		change string
		need   bool
	}{
		{"只发1条就行", true},
		{"改成2条", true},
		{"改为0条", true}, // cannot prove prior effects did not happen
		{"另外检查首页", true},
		{"取消删除，其他照旧", true},
		{"不要再提交表单，继续发送2条消息", true},
		{"改成只读标题，投递要求不变", true},
		{"改为只看首页，然后回复三条消息", true},
		{"改成只看首页并提交三份表单", true},
		{"改成只查标题", false},
		{"取消之前所有要求，只看标题", false},
		{"instead only read the heading", false},
	} {
		tree := planV2GoalTree{Original: "在 Demo 发送3条消息", Revisions: []planV2Revision{{Instruction: tc.change}}}
		run := planV2Run{Session: &planV2Session{Tree: tree}}
		if got := run.needsOutcomeProof(&planV2Input{}); got != tc.need {
			t.Errorf("%q requires count proof = %v", tc.change, got)
		}
	}
}

// Exercise the handset entry point, real registration, preflight, encrypted
// checkpoint and SQLite feedback. Only the two model replies and public
// screen observations are synthetic. No external action is performed.
func TestPlanV2CountedEffectTerminalHTTP(t *testing.T) {
	const missing = "TERMINAL_EVIDENCE_INCOMPLETE"
	for _, tc := range []struct {
		name, goal, revision, wantCode string
	}{
		{"explicit", "在 Demo 发送3条消息", "", missing},
		{"steered", "在 Demo 看看首页", "改成在 Demo 发送3条消息", missing},
		{"legacy", "在 Demo 投递5份简历", "", missing},
		{"reduced", "在 Demo 回复3条消息", "改成2条", missing},
		{"mixed_revision", "在 Demo 发送3条消息", "改成只读标题，然后提交两份表单", missing},
		{"read", "读取当前页面标题", "", ""},
		{"quote_and_forbid", "读标题，搜索“发送3条消息”，不要发送3条消息", "", ""},
		{"switch_to_read", "发送3条消息", "改成只看首页标题", ""},
		{"changed_proof", "读取当前页面标题", "", "UNVERIFIED"},
		{"outward_direct", "打开 Demo 投递简历", "", missing},
		{"outward_revised", "在 Demo 读取首页", "改为给对方发消息", missing},
		{"outward_read", "打开 Demo 查看投递简历的记录", "", ""},
		{"outward_forbid", "打开 Demo，只读标题，不要发送消息", "", ""},
		{"outward_switch", "在 Demo 发送消息", "改成只读投递简历记录", ""},
	} {
		t.Run(tc.name, func(t *testing.T) {
			t.Setenv("MIKA_PLAN_V2_MAX_STEPS", "2048")
			f := newCancelWireFixture(t)
			var calls atomic.Int32
			f.g.control.upstream.client.Transport = v33ReplyTransport(func(req *http.Request) (*http.Response, error) {
				if req.URL.String() != localModelEndpoint {
					return nil, fmt.Errorf("unexpected model destination")
				}
				a := planV2Action{Type: "open_app", Package: "org.example.demo"}
				if calls.Add(1) == 2 {
					a = planV2Action{Type: "finish", Ref: "e1", Text: "这是公共主页"}
					if tc.wantCode == missing {
						a.Text = "已发送3条消息"
						if strings.HasPrefix(tc.name, "outward_") {
							a.Text = "已经完成"
						}
					}
				}
				act, _ := json.Marshal(a)
				body, _ := json.Marshal(map[string]any{"choices": []any{map[string]any{"message": map[string]any{"content": string(act)}, "finish_reason": "stop"}}})
				return &http.Response{StatusCode: 200, Header: make(http.Header), Body: io.NopCloser(bytes.NewReader(body))}, nil
			})
			in := planV2Input{Goal: tc.goal, TaskID: "task_" + strings.Repeat("a", 32), Step: 1, GoalRevision: 1,
				Package: "com.wangzan101.mika.dev", Version: "89", FrameID: fmt.Sprintf("%032x", 1),
				Apps:         []planV2App{{Package: "org.example.demo", Label: "Demo", Signer: digest("fixture"), Version: "1"}},
				Capabilities: []string{"open_app", "observe", "fail"}}
			durable := tc.name != "legacy"
			if !durable {
				in.GoalRevision = 0
			}
			step := func(action string) planV2Output {
				t.Helper()
				response := f.post("agent/step", "v2", false, &in, 200)
				var out planV2Output
				if json.Unmarshal([]byte(response), &out) != nil || out.Type != action || !planV2ActionID.MatchString(out.ActionID) ||
					out.TaskID != in.TaskID || out.FrameID != in.FrameID || out.Step != in.Step || planV2CP.MatchString(out.CheckpointID) != durable {
					t.Fatalf("step %d: %s", in.Step, response)
				}
				in.GoalRevision, in.CheckpointID = out.GoalRevision, out.CheckpointID
				in.Step++
				in.FrameID = fmt.Sprintf("%032x", in.Step)
				in.Receipt = &planV2Receipt{ActionID: out.ActionID, Result: "APPLIED"}
				return out
			}
			open := step("open_app")
			f.post("tasks/state", "v2", false, map[string]string{"state": "STATUS", "task_id": in.TaskID, "action_id": open.ActionID}, 200)
			in.Package, in.Version, in.RevisionNote = open.Package, "1", tc.revision
			in.Capabilities = []string{"finish", "observe", "fail"}
			in.Controls = []planV2Node{{Ref: "e1", Role: "TextView", Resource: "org.example.demo:id/title", Text: "公共主页"}}
			step("finish")
			if tc.revision != "" && in.GoalRevision != 2 {
				t.Fatal("revision lost")
			}
			in.RevisionNote, in.Receipt.Result = "", "VERIFIED"
			if tc.name == "changed_proof" {
				in.Controls[0].Text = "不同的内容"
			}
			want := stateVerified
			if tc.wantCode != "" {
				want = stateFailed
			}
			for i := 0; i < 2; i++ { // lost terminal ACK must not re-credit or repeat
				reply := f.post("agent/step", "v2", false, &in, 200)
				var out struct{ State string }
				if json.Unmarshal([]byte(reply), &out) != nil || out.State != want {
					t.Fatalf("want %s, got %s", want, reply)
				}
			}
			var status, code, actions string
			var confirmed bool
			var reports, ledger int
			err := f.g.control.store.db.QueryRow(`SELECT t.status,f.error_code,json_extract(p.trace_json,'$.Confirmed'),
 (SELECT group_concat(json_extract(value,'$.ActionType'),',') FROM json_each(p.trace_json,'$.Steps')),
 (SELECT count(*) FROM control_feedback WHERE task_id=t.id), (SELECT count(*) FROM control_plan_v2_ledger WHERE task_id=t.id)
 FROM control_tasks t JOIN control_plan_v2 p ON p.task_id=t.id JOIN control_feedback f ON f.task_id=t.id WHERE t.id=?`, in.TaskID).
				Scan(&status, &code, &confirmed, &actions, &reports, &ledger)
			if err != nil || status != want || code != tc.wantCode || confirmed != (want == stateVerified) ||
				calls.Load() != 2 || reports != 1 || actions != "open_app,finish" || durable && ledger != 2 || !durable && ledger != 0 {
				t.Fatalf("state=%s code=%s confirmed=%v calls=%d reports=%d actions=%s ledger=%d err=%v", status, code, confirmed, calls.Load(), reports, actions, ledger, err)
			}
			t.Logf("revision=%d actions=%s state=%s confirmed=%v code=%s", in.GoalRevision, actions, status, confirmed, code)
		})
	}
}

func TestCountedWriteSurvivesHandoffAndExtraNotes(t *testing.T) {
	h := newSessionHarness(t, "2")
	first := h.issue("open_app")
	h.status(first.Pending.ID, 200)
	h.in.RevisionNote = "提交3份表单"
	h.issue("observe")
	h.in.RevisionNote = "顺便看标题"
	h.in.Capabilities = append(h.in.Capabilities, "finish")
	end := h.issue("finish")
	if end.Trace.SessionEpoch != 2 || end.Trace.Revision != 3 {
		t.Fatal("fixture did not cross the checkpoint boundary")
	}
	// A bare legacy counter is not bound to this goal or revision.
	if _, err := h.c.store.db.Exec(`UPDATE control_user_tasks SET goal_tree_json='{"subgoals":[{"id":"other","required_count":3,"verified_count":3}]}'`); err != nil {
		t.Fatal(err)
	}
	h.in.Receipt.Result = "VERIFIED"
	run, err := h.reserve()
	if err != nil || run.Trace.Confirmed || run.Trace.State != stateFailed || run.Trace.FailureCode != "TERMINAL_EVIDENCE_INCOMPLETE" ||
		h.scalar("SELECT status FROM control_user_tasks") != stateFailed || h.scalar("SELECT count(*) FROM control_plan_v2_ledger") != "3" {
		t.Fatalf("handoff lost goal or credited unrelated counts: %s %s %v", run.Trace.State, run.Trace.FailureCode, err)
	}
}

// APPLIED proves only that Android accepted an action, not delivery.
// Even three distinct checked tap receipts plus a matching page label
// must not substitute for three independent business outcomes.
func TestCountedWriteDoesNotCreditTapReceipts(t *testing.T) {
	h := newSessionHarness(t, "2048")
	h.in.Goal = "回复3条消息"
	open := h.issue("open_app")
	h.status(open.Pending.ID, 200)
	for i := 0; i < 3; i++ {
		h.in.Controls[0].Clickable = true
		h.in.Capabilities = append(h.in.Capabilities, "tap")
		tap := h.issue("tap")
		h.status(tap.Pending.ID, 200)
	}
	h.in.Controls[0].Text = "已回复3条消息"
	h.in.Capabilities = append(h.in.Capabilities, "finish")
	h.issue("finish")
	h.in.Controls[0].Text = "已回复3条消息"
	h.in.Receipt.Result = "VERIFIED"
	run, err := h.reserve()
	if err != nil || run.Trace.Confirmed || run.Trace.State != stateFailed || run.Trace.FailureCode != "TERMINAL_EVIDENCE_INCOMPLETE" ||
		h.scalar(`SELECT count(*) FROM control_plan_v2_ledger WHERE json_extract(receipt_json,'$.ActionType')='tap' AND json_extract(receipt_json,'$.Result')='APPLIED'`) != "3" {
		t.Fatalf("credited native taps: %s %s %v", run.Trace.State, run.Trace.FailureCode, err)
	}
}

// A fresh observation after a tap (including a navigation tap) is not an
// independent delivery receipt, even if the new page claims success.
func TestSingleOutwardNeedsDeliveryNotTap(t *testing.T) {
	h := newSessionHarness(t, "2048")
	h.in.Goal = "请提交申请"
	open := h.issue("open_app")
	h.status(open.Pending.ID, 200)
	h.in.Controls[0].Clickable = true
	h.in.Capabilities = append(h.in.Capabilities, "tap")
	tap := h.issue("tap")
	h.status(tap.Pending.ID, 200)
	h.in.Controls[0].Text = "申请已提交"
	h.in.Capabilities = append(h.in.Capabilities, "finish")
	h.issue("finish")
	h.in.Controls[0].Text = "申请已提交"
	h.in.Receipt.Result = "VERIFIED"
	run, err := h.reserve()
	if err != nil || run.Trace.Confirmed || run.Trace.State != stateFailed || run.Trace.FailureCode != "TERMINAL_EVIDENCE_INCOMPLETE" ||
		h.scalar(`SELECT count(*) FROM control_plan_v2_ledger WHERE json_extract(receipt_json,'$.ActionType')='tap' AND json_extract(receipt_json,'$.Result')='APPLIED'`) != "1" {
		t.Fatalf("credited native tap: %s %s %v", run.Trace.State, run.Trace.FailureCode, err)
	}
}

func TestExplicitDeliveryOnlyForDirectOutwardInstructions(t *testing.T) {
	for _, goal := range []string{
		"在 Demo 发送消息", "打开 Demo 投递简历", "帮我在 Demo 发简历", "打开应用并发送我的简历", "请提交表单",
		"先读标题再发送简历", "请给 Demo 发消息", "给对方打个招呼", "打开 Demo，然后给对方发消息", "改为提交申请", "请发送消息“公开示例”",
		"Please send a message.", "submit my application", "Open Demo and send my resume",
	} {
		if !explicitDelivery(goal) || explicitCountedWrite(goal) {
			t.Errorf("missed distinct unquantified delivery case %q", goal)
		}
	}
	for _, goal := range []string{
		"打开 Demo", "只读标题", "打开 Demo 查看投递简历的记录", "查询我是否投递简历", "查看已发消息",
		"不要给对方发消息", "请在 Demo 禁止投递简历", "只看首页，别提交申请", "打开 Demo 发送消息页面",
		"在 Demo 搜索「给对方打招呼」", "解释发送消息", "帮我写草稿", "请帮我开发消息", "模拟提交表单",
		"先不要发送消息", "已提交申请", "提交申请吗？", "发送3条消息", "Check how to submit a form",
		"Do not send a message", "Open Drafts", "please draft a message", "read the message",
	} {
		if explicitDelivery(goal) {
			t.Errorf("not an explicit delivery request %q", goal)
		}
	}
}

func TestUnquantifiedDeliveryRevisionAndLegacyScope(t *testing.T) {
	in := &planV2Input{Goal: "打开 Demo 发送消息"}
	if !(&planV2Run{}).needsOutcomeProof(in) {
		t.Fatal("missing legacy scope gate")
	}
	for _, tc := range []struct {
		change string
		want   bool
	}{
		{"改成只读标题", false}, {"改成只看投递简历记录", false}, {"改为只查已发送消息", false},
		{"另外读标题", true}, {"改成只读标题并提交申请", true}, {"改成只看首页，保留发送要求", true},
	} {
		tree := planV2GoalTree{Original: in.Goal, Revisions: []planV2Revision{{Instruction: tc.change}}}
		run := planV2Run{Session: &planV2Session{Tree: tree}}
		if run.needsOutcomeProof(&planV2Input{Goal: "读标题"}) != tc.want {
			t.Errorf("wrong scope for %q", tc.change)
		}
	}
}

// These are the C05-2 counting semantics AFTER evidence admission. An
// overfulfilled item cannot subsidize another. Cancellation removes the
// obligation, not just its denominator, and contributes no credit.
func TestTerminalEvidencePerGoalCounting(t *testing.T) {
	for _, tc := range []struct {
		name    string
		items   []GoalSubItem
		verdict string
		missing string
	}{
		{"no_transfer", []GoalSubItem{{ID: "a", RequiredCount: 2, VerifiedCount: 4}, {ID: "b", RequiredCount: 3, VerifiedCount: 2}}, statePartial, "b"},
		{"cancelled_only_credit", []GoalSubItem{{ID: "a", VerifiedCount: 1, Cancelled: true}, {ID: "b", RequiredCount: 2, VerifiedCount: 1}, {ID: "c"}}, stateFalse, "b,c"},
		{"cancelled_no_debt", []GoalSubItem{{ID: "a", VerifiedCount: 1}, {ID: "b", RequiredCount: 2, VerifiedCount: 2}, {ID: "c", RequiredCount: 5, Cancelled: true}}, stateVerified, ""},
	} {
		t.Run(tc.name, func(t *testing.T) {
			got, missing := verifyTerminalEvidence(tc.items)
			if got != tc.verdict || strings.Join(missing, ",") != tc.missing {
				t.Fatalf("state=%s missing=%v", got, missing)
			}
		})
	}
}

// Strict field decoding matters: json.Unmarshal into a struct silently
// accepts case aliases, duplicate keys (last wins), and null scalar fields.
func TestTerminalEvidenceRejectsAmbiguousStoredGoals(t *testing.T) {
	db := openTestControlDB(t)
	for _, doc := range []string{
		`{"subgoals":[{"id":"a","required_count":3,"verified_count":0}],"subgoals":[]}`,
		`{"Subgoals":[{"id":"a","verified_count":1}]}`,
		`{"subgoals":[{"id":"a","verified_count":0,"verified_\u0063ount":3}]}`,
		`{"subgoals":[{"id":"a","required_count":3,"Required_Count":1,"verified_count":1}]}`,
		`{"subgoals":[{"id":"a","required_count":null,"verified_count":1}]}`,
		`{"subgoals":[{"id":"a","cancelled":null,"verified_count":1}]}`,
		`{"subgoals":[{"id":" ","verified_count":1}]}`,
	} {
		if _, err := db.Exec(`INSERT OR REPLACE INTO control_user_tasks(user_task_id,device_id,tenant_id,active_session_id,goal_tree_json,created_at,updated_at) VALUES('ut-c05','d','t','s',?,1,1)`, doc); err != nil {
			t.Fatal(err)
		}
		if got, err := terminalEvidenceVerdict(context.Background(), db, "ut-c05"); err == nil || got != "" {
			t.Errorf("ambiguous evidence admitted as %q", got)
		}
	}
}

// Actual reservation -> consumed launch -> rollover -> revised goal -> valid
// independent title readback. No action or object proves the extra M03 items.
// Compare the same healthy device flow without any quantitative obligations.
func TestTerminalEvidenceUnsignedCountersCannotCompleteLiveRun(t *testing.T) {
	for _, tc := range []struct{ name, document, want string }{
		{"untracked_read", `{}`, stateVerified},
		{"empty_read", `{"subgoals":[]}`, stateVerified},
		{"bare_counts", `{"subgoals":[{"id":"a","verified_count":1},{"id":"b","required_count":3,"verified_count":3}]}`, stateFailed},
		{"bare_partial", `{"subgoals":[{"id":"a","verified_count":1},{"id":"b","required_count":3,"verified_count":0}]}`, stateFailed},
		{"bare_cancel", `{"subgoals":[{"id":"a","verified_count":1},{"id":"b","required_count":3,"cancelled":true}]}`, stateFailed},
	} {
		t.Run(tc.name, func(t *testing.T) {
			h := newSessionHarness(t, "2")
			open := h.issue("open_app")
			h.status(open.Pending.ID, 200)
			h.issue("observe")
			h.in.RevisionNote = "另核对第二项"
			h.in.Capabilities = append(h.in.Capabilities, "finish")
			end := h.issue("finish")
			if end.Trace.SessionEpoch != 2 || end.Trace.Revision != 2 || end.Pending.Proof == "" {
				t.Fatal("missing live checkpoint, revision or readback")
			}
			res, err := h.c.store.db.Exec(`UPDATE control_user_tasks SET goal_tree_json=? WHERE user_task_id=? AND user_goal_revision=2`, tc.document, h.in.TaskID)
			if err != nil {
				t.Fatal(err)
			}
			if n, err := res.RowsAffected(); err != nil || n != 1 {
				t.Fatal("M03 row not found")
			}
			h.in.Receipt.Result = "VERIFIED"
			for retry := 0; retry < 2; retry++ {
				run, err := h.reserve()
				if err != nil || run.Trace.State != tc.want || run.Trace.Confirmed != (tc.want == stateVerified) ||
					(tc.want == stateFailed && run.Trace.FailureCode != "TERMINAL_EVIDENCE_INCOMPLETE") {
					t.Fatalf("attempt=%d state=%q confirmed=%t code=%q err=%v", retry, run.Trace.State, run.Trace.Confirmed, run.Trace.FailureCode, err)
				}
			}
			if h.scalar("SELECT status FROM control_user_tasks") != tc.want || h.scalar("SELECT count(*) FROM control_plan_v2_ledger") != "3" ||
				h.scalar("SELECT count(*) FROM control_feedback") != "1" {
				t.Fatal("terminal retry changed the ledger")
			}
		})
	}
}

// A bad second entry must roll the entire terminal receipt back, not credit
// the first item. Other tasks' damaged records must not block an honest read.
func TestTerminalEvidenceMixedRecordsStayIsolated(t *testing.T) {
	h := newSessionHarness(t, "2")
	first := h.issue("open_app")
	h.status(first.Pending.ID, 200)
	h.issue("observe")
	h.in.Capabilities = append(h.in.Capabilities, "finish")
	end := h.issue("finish")
	h.in.Receipt.Result = "VERIFIED"
	if end.Trace.SessionEpoch != 2 || end.Pending.Proof == "" {
		t.Fatal("no rollover or independent title proof")
	}
	db := h.c.store.db
	mixed := `{"subgoals":[{"id":"a","verified_count":1},{"id":"b","required_count":5,"cancelled":false,"cancelled":true}]}`
	if _, err := db.Exec(`UPDATE control_user_tasks SET goal_tree_json=? WHERE user_task_id=?`, mixed, h.in.TaskID); err != nil {
		t.Fatal(err)
	}
	if _, err := h.reserve(); err == nil || h.scalar("SELECT status FROM control_tasks") != stateRunning ||
		h.scalar("SELECT count(*) FROM control_plan_v2_ledger") != "2" || h.scalar("SELECT count(*) FROM control_feedback") != "0" {
		t.Fatal("mixed record consumed the pending receipt")
	}
	if _, err := db.Exec(`INSERT INTO control_user_tasks(user_task_id,device_id,tenant_id,active_session_id,goal_tree_json,created_at,updated_at)
   VALUES('unrelated','other-device','other-tenant','other-session',?,1,1)`, mixed); err != nil {
		t.Fatal(err)
	}
	// Restore only the read task's original empty M03 projection.
	if _, err := db.Exec(`UPDATE control_user_tasks SET goal_tree_json='{}' WHERE user_task_id=?`, h.in.TaskID); err != nil {
		t.Fatal(err)
	}
	run, err := h.reserve()
	if err != nil || !run.Trace.Confirmed || run.Trace.State != stateVerified || h.scalar("SELECT count(*) FROM control_plan_v2_ledger") != "3" ||
		h.scalar("SELECT count(*) FROM control_feedback") != "1" {
		t.Fatalf("unrelated corrupt record interfered with real read: %v %q", err, run.Trace.State)
	}
}
