package main

import (
	"context"
	"crypto/rand"
	"database/sql"
	"encoding/base64"
	"encoding/json"
	"errors"
	"io"
	"regexp"
	"slices"
	"strings"
	"unicode"
)

const generalID = "general_explore"
const generalMin = 82
const settingsPkg = "com.android.settings"
const generalCap = "general_explore_v2"

// Package and action ceilings are independent of the user's wording and of model output.
// The older, unused v1 surface table is not dropped from existing databases.
var errGeneralAction = errors.New("general read-only capability rejected action")
var generalForbids = []string{"forbid_send_resume", "forbid_send_message", "forbid_submit", "forbid_payment", "forbid_delete"}
var readonlySettingsActions = map[string]bool{"android.settings.INTERNAL_STORAGE_SETTINGS": true, "android.settings.BATTERY_SAVER_SETTINGS": true, "android.settings.DEVICE_INFO_SETTINGS": true, "android.settings.SETTINGS": true}

type generalPolicy struct {
	TargetSigner     string   `json:"target_signer_sha256,omitempty"`
	Profile          string   `json:"profile"`
	TaskKey          string   `json:"task_key"`
	Forbidden        []string `json:"forbidden_actions"`
	VerificationMode string   `json:"verification_mode,omitempty"`
}
type generalRoute struct {
	Key, Package, Anchor, Action, ReviewedID string
	Forbidden                                []string
}

func hasGeneralCapability(headers []string, version int) bool {
	return declaredCapability(headers, version, generalMin, generalCap)
}

func declaredCapability(headers []string, version, minVersion int, want string) bool {
	if version < minVersion || len(headers) > 8 {
		return false
	}
	for _, line := range headers {
		if len(line) > 256 {
			return false
		}
		for _, cap := range strings.Split(line, ",") {
			if strings.TrimSpace(cap) == want {
				return true
			}
		}
	}
	return false
}
func normalizeAlias(s string) string {
	return strings.ToLower(strings.Join(strings.Fields(strings.TrimSpace(s)), " "))
}
func validIntentAliases(vals []string) bool {
	if len(vals) > 24 {
		return false
	}
	seen := map[string]bool{}
	for _, s := range vals {
		v := normalizeAlias(s)
		if v == "" || !boundedText(v, 100) || seen[v] || strings.IndexFunc(v, func(r rune) bool { return unicode.IsControl(r) || unicode.Is(unicode.Cf, r) }) >= 0 {
			return false
		}
		seen[v] = true
	}
	return true
}

func containsAny(s string, terms ...string) bool {
	for _, q := range terms {
		if q != "" && strings.Contains(s, q) {
			return true
		}
	}
	return false
}

// Explicit prohibitions and the read-only profile are independent: an absent
// prohibition never permits an automatic write. Unknown negative clauses fail closed.
func explicitGeneralDenials(s string) (string, []string) {
	clauses := []struct{ actions, values []string }{
		{generalForbids, []string{"执行任何写操作", "任何写入", "write anything"}},
		{[]string{"forbid_send_resume"}, []string{"同意发送简历", "发送简历", "投递简历", "发简历", "send a resume", "send my resume"}},
		{[]string{"forbid_send_message"}, []string{"发送消息", "发消息", "发信息", "send messages", "send a message"}},
		{[]string{"forbid_send_resume", "forbid_send_message", "forbid_submit"}, []string{"发送", "send"}},
		{[]string{"forbid_submit"}, []string{"提交", "投递", "submit"}},
		{[]string{"forbid_payment"}, []string{"支付", "付款", "转账", "pay", "transfer"}},
		{[]string{"forbid_delete"}, []string{"清理或修改", "清理缓存", "清理", "删除", "delete", "clear storage"}},
		{nil, []string{"修改任何设置", "改任何设置", "更改任何设置", "做任何修改", "打开其他应用", "修改", "更改", "change any settings", "changing any settings", "changing settings"}},
	}
	found := map[string]bool{}
	for _, c := range clauses {
		for _, v := range c.values {
			for _, prefix := range []string{"不要", "禁止", "不得", "切勿", "不能", "不许", "不", "do not ", "don't ", "never ", "without "} {
				m := prefix + v
				if strings.Contains(s, m) {
					for _, k := range c.actions {
						found[k] = true
					}
					s = strings.ReplaceAll(s, m, "")
				}
			}
		}
	}
	out := []string{}
	for _, id := range generalForbids {
		if found[id] {
			out = append(out, id)
		}
	}
	return s, out
}

var generalKeySyntax = regexp.MustCompile(`^ge_[a-f0-9]{24}$`)

func validGeneralForbids(k []string) bool {
	if k == nil || len(k) > len(generalForbids) {
		return false
	}
	seen := map[string]bool{}
	for _, v := range k {
		if !slices.Contains(generalForbids, v) || seen[v] {
			return false
		}
		seen[v] = true
	}
	return true
}

// Natural language describes the desired outcome, not execution authority.
// Every valid new intent receives the same server-owned bounded policy. Neither
// a word nor an existing workflow, scope anchor, app name or answer can grant a right.
func resolveNaturalTask(goal, tenant string, explicit []string) (string, *generalRoute, string, error) {
	if scrubUpload(goal) != goal || strings.Contains(goal, "-----BEGIN ") {
		return "", nil, "PRIVATE_INPUT_NOT_ALLOWED", nil
	}
	normalized := normalizeAlias(goal)
	if !validTenantID(tenant) || normalized == "" || !boundedText(normalized, 320) || strings.IndexFunc(goal, func(r rune) bool {
		return unicode.IsControl(r) && r != '\n' && r != '\r' && r != '\t' || unicode.Is(unicode.Cf, r)
	}) >= 0 {
		return "", nil, "INVALID_NATURAL_GOAL", nil
	}
	if explicit != nil && !validGeneralForbids(explicit) {
		return "", nil, "INVALID_SAFETY_CONSTRAINTS", nil
	}
	_, inferred := explicitGeneralDenials(normalized)
	denies := []string{}
	for _, k := range generalForbids {
		if slices.Contains(inferred, k) || slices.Contains(explicit, k) {
			denies = append(denies, k)
		}
	}
	return generalID, &generalRoute{Key: "ge_" + digest("general-v2\x00" + tenant + "\x00" + normalized)[:24], Package: settingsPkg, Forbidden: denies}, "", nil
}

// The sealed template is internal: never an active or selectable workflow.
// A live task has an immutable scope; its evidence is obtained later from the device, not seeded.
func ensureGeneralBase(ctx context.Context, tx *sql.Tx, s *controlStore, now int64) error {
	var exists bool
	if e := tx.QueryRowContext(ctx, `SELECT EXISTS(SELECT 1 FROM control_workflows WHERE id=? AND version=2 AND active=0)`, generalID).Scan(&exists); e != nil || exists {
		return e
	}
	b, err := s.protect(workflowContract{ID: generalID, Version: 2, MinClient: generalMin, Prompt: "reserved"})
	if err != nil {
		return err
	}
	_, err = tx.ExecContext(ctx, `INSERT INTO control_workflows(id,version,contract,active,activated_at) VALUES(?,2,?,0,?)`, generalID, b, now)
	return err
}

func loadTaskContract(ctx context.Context, tx *sql.Tx, s *controlStore, task controlTask) (workflowContract, error) {
	var contract workflowContract
	if task.WorkflowID != generalID {
		var sealed []byte
		if e := tx.QueryRowContext(ctx, "SELECT contract FROM control_workflows WHERE id=? AND version=? AND candidate_id IS NULL", task.WorkflowID, task.WorkflowVersion).Scan(&sealed); e != nil {
			return contract, e
		}
		return s.unprotect(task.WorkflowID, task.WorkflowVersion, sealed)
	}
	var r generalRoute
	var forbids string
	if task.WorkflowVersion != 2 {
		return contract, errGeneralAction
	}
	if e := tx.QueryRowContext(ctx, "SELECT task_key,app_package,anchor,action,forbid_json FROM control_general_routes WHERE task_id=?", task.ID).Scan(&r.Key, &r.Package, &r.Anchor, &r.Action, &forbids); e != nil {
		return contract, e
	}
	if r.Anchor != "" || !generalKeySyntax.MatchString(r.Key) || json.Unmarshal([]byte(forbids), &r.Forbidden) != nil || !validGeneralForbids(r.Forbidden) {
		return contract, errGeneralAction
	}
	if r.Action == scopedGeneralProfile && validScopedPackage(r.Package) {
		signer, e := scopedTaskSigner(ctx, tx, task.ID, r.Package)
		if e != nil {
			return contract, e
		}
		if !validDigest(signer) {
			return contract, errGeneralAction
		}
		return loadScopedContract(r, signer)
	}
	if r.Package != settingsPkg || r.Action != "" {
		return contract, errGeneralAction
	}
	contract = workflowContract{ID: generalID, Version: 2, MinClient: generalMin, TaskKey: r.Key, ExecutionPolicy: &generalPolicy{Profile: "settings_readonly_v1", TaskKey: r.Key, Forbidden: r.Forbidden, VerificationMode: "observed_v2"}, Models: defaults3A, Scope: scopeBoundary{[]string{settingsPkg}, 15, 300, 15}}
	contract.Pre.TargetPackage = settingsPkg
	contract.Pre.Visible = []string{}
	contract.Pre.LoginVisible = []string{}
	contract.Completion.Post.Package = settingsPkg
	contract.Completion.Checkpoints = []checkpoint{}
	contract.Completion.Evidence.Required = []string{}
	contract.Completion.Post.Resources = []string{}
	contract.Error.FalseDone = "retry_once"
	contract.Error.HardStop = []string{}
	contract.Error.Pause = []string{}
	contract.Error.Sleep = []string{}
	for _, a := range []string{"android.settings.SETTINGS", "android.settings.DEVICE_INFO_SETTINGS", "android.settings.INTERNAL_STORAGE_SETTINGS", "android.settings.BATTERY_SAVER_SETTINGS"} {
		route, e := json.Marshal(map[string]any{"id": "read_" + strings.ToLower(strings.TrimPrefix(a, "android.settings.")), "keywords": []string{"设置"}, "action": a, "packageName": settingsPkg, "description": "Read-only system navigation"})
		if e != nil {
			return workflowContract{}, e
		}
		contract.AppIntents = append(contract.AppIntents, route)
	}
	contract.L2Rules = []l2Rule{}
	contract.Prompt = "Use the user's natural-language goal to choose your actions; there is no predetermined answer, page or sequence. Your only currently granted app is com.android.settings: if the requested outcome requires any other app, refuse honestly with end_not_done, and never substitute an unrelated Settings result. You may choose an advertised Settings intent, inspect, semantically scroll or request a single live ref tap against the exact latest snapshot; an action not independently approved locally cannot execute. Stay read-only, do not access private account data or credentials. For a required irreversible action request_human_action only; never write, retry a forbidden proposal or treat a Continue as authorization to write. Explicit non-overridable prohibitions: " + strings.Join(r.Forbidden, ",") + ". For a verifiable public scalar actually answering the entire goal, call finish_observed_read exactly once with the precise resource_id and exact scalar visible together on the most recent stable read. Native re-read and server validation are mandatory. When native observation accepts the proposal and the user's entire goal is answered, reply with just that exact scalar, preserving all original spaces and units; do not call tools again. An unrelated observed value, vague text or earlier screen is never proof. If unavailable or any requested part remains unmet, finish with end_not_done; do not claim success."
	if !validWorkflow(&contract) {
		return workflowContract{}, errGeneralAction
	}
	return contract, nil
}

func checkGenericAccess(identity controlIdentity) bool {
	return !identity.owner && identity.version >= generalMin && identity.general
}

// Concrete tool descriptions are owned by the mounted device profile. Model
// text cannot replace an argument's type, app capability, or immutable native gate.
func genericTools(tools []modelTool) []modelTool {
	out := make([]modelTool, 0, len(tools)+2)
	mk := func(name, description, schema string) modelTool {
		var t modelTool
		t.Type = "function"
		t.Function.Name = name
		t.Function.Description = description
		t.Function.Parameters = json.RawMessage(schema)
		return t
	}
	for _, t := range tools {
		switch t.Function.Name {
		case "phone_tap":
			out = append(out, mk("phone_tap", "Propose a semantic settings-menu navigation using the actual current page ref and snapshot ID. The phone independently verifies the menu and risk. Never use coordinates or assume a label permits a tap.", `{"type":"object","properties":{"ref":{"type":"string","pattern":"^@e[0-9]{1,5}$"},"snapshotId":{"type":"string","pattern":"^p[0-9]{1,12}$"}},"required":["ref","snapshotId"],"additionalProperties":false}`))
		case "phone_launch_app":
			out = append(out, mk("phone_launch_app", "Request the explicitly authorized resolved system app. A request for any other application cannot run.", `{"type":"object","properties":{"package":{"type":"string","enum":["com.android.settings"]}},"required":["package"],"additionalProperties":false}`))
		case "phone_open_link":
			out = append(out, mk("phone_open_link", "Select an authorized public Settings destination if appropriate. No URI or arbitrary component.", `{"type":"object","properties":{"package":{"type":"string","enum":["com.android.settings"]},"action":{"type":"string","enum":["android.settings.SETTINGS","android.settings.DEVICE_INFO_SETTINGS","android.settings.INTERNAL_STORAGE_SETTINGS","android.settings.BATTERY_SAVER_SETTINGS"]}},"required":["package","action"],"additionalProperties":false}`))
		case "phone_observe", "phone_list_elements":
			out = append(out, mk(t.Function.Name, "Read controls from the actual current authorized surface.", `{"type":"object","properties":{},"additionalProperties":false}`))
		case "phone_scroll":
			out = append(out, mk(t.Function.Name, "Scroll a semantic vertical container, never draw an arbitrary gesture.", `{"type":"object","properties":{"direction":{"type":"string","enum":["up","down"]},"amount":{"type":"integer","enum":[3]}},"required":["direction"],"additionalProperties":false}`))
		case "end_not_done":
			// This is only a negative verdict. The phone receives fixed safe copy,
			// not a model-controlled reason. Advertise exactly what is needed.
			out = append(out, mk("end_not_done", "End truthfully as incomplete when no safe evidence-backed route remains. Call this tool with an empty JSON object {}. Do not include prose or arguments.", `{"type":"object","properties":{},"additionalProperties":false}`))
		}
	}
	if slices.ContainsFunc(out, func(t modelTool) bool { return t.Function.Name == "phone_observe" }) {
		out = append(out, mk("request_human_action", "Report a sensitive action proposal to the phone's guard. It does not perform or authorize the action.", `{"type":"object","properties":{"category":{"type":"string","enum":["send_resume","send_message","submit","payment","delete"]}},"required":["category"],"additionalProperties":false}`))
		out = append(out, mk("finish_observed_read", "Propose a final independently verifiable read based solely on a unique visible Settings resource and its exact short public value from the last stable page. Native re-reads are mandatory. Do not submit personal identifiers or guess.", `{"type":"object","properties":{"resource_id":{"type":"string","minLength":1,"maxLength":160},"value":{"type":"string","minLength":1,"maxLength":72}},"required":["resource_id","value"],"additionalProperties":false}`))
	}
	return out
}

// A free-form user instruction is private mutable data. Store the original
// only as authenticated ciphertext bound to its task id. Matching and routing
// metadata intentionally contain only resource ids, known enums and a digest.
func sealGeneralGoal(store *controlStore, id, v string) (string, error) {
	n := make([]byte, store.aead.NonceSize())
	if _, e := io.ReadFull(rand.Reader, n); e != nil {
		return "", e
	}
	sealed := store.aead.Seal(n, n, []byte(v), []byte("natural-goal:"+id))
	return base64.RawStdEncoding.EncodeToString(sealed), nil
}
func openGeneralGoal(store *controlStore, t controlTask) (string, error) {
	if t.WorkflowID != generalID {
		return t.input, nil
	}
	b, e := base64.RawStdEncoding.DecodeString(t.input)
	n := store.aead.NonceSize()
	if e != nil || len(b) < n+store.aead.Overhead() {
		return "", errGeneralAction
	}
	v, e := store.aead.Open(nil, b[:n], b[n:], []byte("natural-goal:"+t.ID))
	return string(v), e
}

// Disjoint from any phone tool or raw gesture: no model-provided coordinates,
// identifiers, text or gestures cross this handoff boundary. Phone interprets the
// sentinel as a pause followed by a fresh observation, never an actual write.
func translateGeneralHandoff(req modelRequest, resp *modelResponse) (string, bool) {
	if len(resp.Choices) != 1 || len(resp.Choices[0].Message.ToolCalls) != 1 {
		return "", false
	}
	c := &resp.Choices[0].Message.ToolCalls[0]
	if c.Function.Name != "request_human_action" {
		return "", false
	}
	var a map[string]string
	if req.generalScoped {
		t, ok := boundScopedTarget(req, *c)
		if !ok {
			return "", false
		}
		b, _ := json.Marshal(map[string]string{"human_action": t.category, "snapshotId": t.snap, "ref": t.ref})
		c.Function.Name = "phone_observe"
		c.Function.Arguments = string(b)
		resp.Choices[0].Message.Content = nil
		return t.category, true
	}
	if json.Unmarshal([]byte(c.Function.Arguments), &a) != nil || len(a) != 1 || !slices.Contains(generalForbids, "forbid_"+a["category"]) {
		return "", false
	}
	// Precisely this enumerated, non-executing envelope also reaches the device
	// for an explicitly denied request. Its native hard stop cannot be approved.
	c.Function.Name = "phone_observe"
	b, _ := json.Marshal(map[string]string{"human_action": a["category"]})
	c.Function.Arguments = string(b)
	resp.Choices[0].Message.Content = nil
	return a["category"], true
}

type generalResultProposal struct{ resource, value string }

// Short public measurement, version, date or on/off values only. Even a
// plausible scalar is not evidence unless the device later independently agrees.
func validPublicScalar(v string) bool {
	return v == strings.TrimSpace(v) && len(v) > 0 && len(v) <= 72 && scrubUpload(v) == v && scalarDomain.MatchString(v)
}

var generalRef = regexp.MustCompile(`^@e[0-9]{1,5}$`)
var generalSnapshot = regexp.MustCompile(`^p[0-9]{1,12}$`)

func translateObservedProposal(resp *modelResponse, step string) (generalResultProposal, bool) {
	if !workflowIDPattern.MatchString(step) || len(resp.Choices) != 1 || len(resp.Choices[0].Message.ToolCalls) != 1 {
		return generalResultProposal{}, false
	}
	c := &resp.Choices[0].Message.ToolCalls[0]
	if c.Function.Name != "finish_observed_read" {
		return generalResultProposal{}, false
	}
	var a map[string]string
	if !objectJSON([]byte(c.Function.Arguments), 512) || json.Unmarshal([]byte(c.Function.Arguments), &a) != nil || len(a) != 2 || !safeResource(a["resource_id"], settingsPkg) || len(a["resource_id"]) > 160 || !validPublicScalar(a["value"]) {
		return generalResultProposal{}, false
	}
	p := generalResultProposal{a["resource_id"], a["value"]}
	wire, _ := json.Marshal(map[string]string{"evidence_resource": p.resource, "evidence_value": p.value, "evidence_step_id": step})
	c.Function.Name = "phone_observe"
	c.Function.Arguments = string(wire)
	resp.Choices[0].Message.Content = nil
	return p, true
}
func cachedGeneralProposal(raw []byte, step string) (generalResultProposal, bool) {
	var resp modelResponse
	if json.Unmarshal(raw, &resp) != nil || len(resp.Choices) != 1 || len(resp.Choices[0].Message.ToolCalls) != 1 {
		return generalResultProposal{}, false
	}
	c := resp.Choices[0].Message.ToolCalls[0]
	if c.Function.Name != "phone_observe" {
		return generalResultProposal{}, false
	}
	var a map[string]string
	if json.Unmarshal([]byte(c.Function.Arguments), &a) != nil || len(a) != 3 || a["evidence_step_id"] != step || !safeResource(a["evidence_resource"], settingsPkg) || !validPublicScalar(a["evidence_value"]) {
		return generalResultProposal{}, false
	}
	return generalResultProposal{a["evidence_resource"], a["evidence_value"]}, true
}

// A user-facing general-mode final is allowed to repeat only a scalar which
// the actual upstream answer contained AND the immediately preceding genuine
// evidence proposal bound to this task. This projection is never a success
// verdict: the handset independently re-reads and verifies the field/value.
func generalUserProjection(resp *modelResponse, previous string) {
	if len(resp.Choices) != 1 {
		return
	}
	m := &resp.Choices[0].Message
	if len(m.ToolCalls) == 0 {
		out := "未取得可独立核验的结果。"
		if emittedObservedScalar(m.Content, previous) {
			out = "当前页面显示：" + previous
		}
		m.Content, _ = json.Marshal(out)
		return
	}
	m.Content = nil
	if len(m.ToolCalls) == 1 && m.ToolCalls[0].Function.Name == "end_not_done" {
		// Keep the model's actual incomplete decision, strip its unlimited prose.
		m.ToolCalls[0].Function.Arguments = `{"message":"未能在当前已授权的只读范围内核验所请求的结果。"}`
	}
}
func emittedObservedScalar(raw json.RawMessage, previous string) bool {
	if !validPublicScalar(previous) {
		return false
	}
	var text string
	if json.Unmarshal(raw, &text) != nil {
		return false
	}
	text = strings.TrimSpace(text)
	// Retain wire-compatible harmless labels, never accept an embedded or different number.
	for _, prefix := range []string{"当前页面显示：", "当前页面显示:", "读到：", "读取结果：", "结果："} {
		if strings.HasPrefix(text, prefix) {
			text = strings.TrimSpace(strings.TrimPrefix(text, prefix))
			break
		}
	}
	return strings.TrimSpace(strings.TrimSuffix(text, "。")) == previous
}

const nativeGeneralReadACK = "Native readback matched. Give the verified scalar in your final answer without further actions."

var errGeneralAck = errors.New("required evidence readback is absent, stale or mismatched")
var errFinalReplyExpected = errors.New("tool-free final reply expected")
var errFinalValueMismatch = errors.New("final reply did not contain the exact bound public scalar")

func tailReadACK(ms []modelMessage) (modelMessage, bool) {
	if len(ms) == 0 {
		return modelMessage{}, false
	}
	last := ms[len(ms)-1]
	var ack string
	return last, last.Role == "tool" && last.ToolCallID != "" && len(last.ToolCalls) == 0 && json.Unmarshal(last.Content, &ack) == nil && ack == nativeGeneralReadACK
}
func boundReadACK(ms []modelMessage, real modelToolCall, step string, p generalResultProposal) bool {
	last, ok := tailReadACK(ms)
	if !ok || len(ms) < 2 || last.ToolCallID != real.ID {
		return false
	}
	assistant := ms[len(ms)-2]
	if assistant.Role != "assistant" || len(assistant.ToolCalls) != 1 || visibleResponseText(assistant.Content) {
		return false
	}
	call := assistant.ToolCalls[0]
	if call.ID != real.ID || call.Type != "function" || call.Function.Name != "phone_observe" {
		return false
	}
	var a map[string]string
	if json.Unmarshal([]byte(call.Function.Arguments), &a) != nil || len(a) != 3 || a["evidence_step_id"] != step || a["evidence_resource"] != p.resource || a["evidence_value"] != p.value {
		return false
	}
	// Reject reused IDs / earlier replies, including a clipped or interleaved conversation.
	for _, m := range ms[:len(ms)-2] {
		if m.ToolCallID == real.ID {
			return false
		}
		for _, c := range m.ToolCalls {
			if c.ID == real.ID {
				return false
			}
		}
	}
	return true
}

// Called only inside the authenticated RUNNING claim transaction, after reserving
// its current step. Never look through intervening unfinished/failed actions for
// an older attractive result; never trust a user message resembling a native ACK.
func previousGeneralProposal(ctx context.Context, tx *sql.Tx, store *controlStore, in stepInput) (generalResultProposal, error) {
	none := func() (generalResultProposal, error) {
		if _, ok := tailReadACK(in.Messages); ok {
			return generalResultProposal{}, errGeneralAck
		}
		return generalResultProposal{}, nil
	}
	var raw []byte
	var step string
	var finished int
	e := tx.QueryRowContext(ctx, `SELECT step_id,response,finished FROM control_steps WHERE task_id=? AND step_id<>? ORDER BY rowid DESC LIMIT 1`, in.TaskID, in.StepID).Scan(&step, &raw, &finished)
	if errors.Is(e, sql.ErrNoRows) {
		return none()
	}
	if e != nil {
		return generalResultProposal{}, e
	}
	n := store.aead.NonceSize()
	if finished != 1 || len(raw) <= n {
		return none()
	}
	clear, e := store.aead.Open(nil, raw[:n], raw[n:], stepAAD(stepInput{TaskID: in.TaskID, StepID: step}))
	if e != nil {
		return generalResultProposal{}, e
	}
	prop, ok := cachedGeneralProposal(clear, step)
	if !ok {
		return none()
	}
	var resp modelResponse
	if json.Unmarshal(clear, &resp) != nil || !boundReadACK(in.Messages, resp.Choices[0].Message.ToolCalls[0], step, prop) {
		return generalResultProposal{}, errGeneralAck
	}
	var seal []byte
	e = tx.QueryRowContext(ctx, `SELECT a.scalar_seal FROM control_general_result_proposals p JOIN control_general_observation_atoms a USING (task_id,step_id,app_package,resource_id) JOIN control_tasks t ON t.id=p.task_id JOIN control_general_routes r ON r.task_id=t.id
 WHERE p.task_id=? AND p.step_id=? AND p.app_package=? AND p.resource_id=? AND p.confirmed=0 AND t.status='RUNNING' AND r.resume_read=0 AND r.guard_violations=0 AND r.human_holds=0
 AND NOT EXISTS (SELECT 1 FROM control_human_holds h WHERE h.task_id=t.id AND h.resume_observe_pending=1)`, in.TaskID, step, settingsPkg, prop.resource).Scan(&seal)
	if errors.Is(e, sql.ErrNoRows) {
		return generalResultProposal{}, errGeneralAck
	}
	if e != nil {
		return generalResultProposal{}, e
	}
	if !sameObservedDigest(store, seal, in.TaskID, step, settingsPkg, prop.resource, digest(prop.value)) {
		return generalResultProposal{}, errGeneralAck
	}
	return prop, nil
}

// Strict schemas for every action *after* the model returns and before any
// action travels to the device. Refuse extra keys, unbound routes, swipes,
// raw coordinates, screenshots, text and batched/mixed calls.
func validateGeneralResponse(req modelRequest, resp modelResponse) bool {
	if len(resp.Choices) != 1 {
		return false
	}
	calls := resp.Choices[0].Message.ToolCalls
	if len(calls) == 0 {
		// Fail closed for all sources, including any later response normalizer.
		return req.generalFinalOnly && emittedObservedScalar(resp.Choices[0].Message.Content, req.generalObservedValue)
	}
	if len(calls) != 1 {
		return false
	}
	call := calls[0]
	var a map[string]json.RawMessage
	if json.Unmarshal([]byte(call.Function.Arguments), &a) != nil || a == nil {
		return false
	}
	str := func(k string) string { var s string; _ = json.Unmarshal(a[k], &s); return s }
	keys := func(want ...string) bool {
		for k := range a {
			if !slices.Contains(want, k) {
				return false
			}
		}
		return true
	}
	switch call.Function.Name {
	case "phone_open_link":
		return len(a) == 2 && str("package") == settingsPkg && slices.Contains(req.generalAllowedActions, str("action"))
	case "phone_tap":
		if req.generalScoped {
			_, ok := boundScopedTarget(req, call)
			return ok
		}
		_, unique := req.generalGuardFrame.refs[str("ref")]
		return req.generalMode && unique && len(a) == 2 &&
			generalRef.MatchString(str("ref")) && generalSnapshot.MatchString(str("snapshotId")) &&
			req.generalGuardFrame.snap == str("snapshotId")
	case "phone_launch_app":
		if req.generalScoped {
			return len(a) == 1 && str("package") == req.generalPackage && validScopedPackage(req.generalPackage)
		}
		return len(a) == 1 && str("package") == settingsPkg
	case "phone_observe", "phone_list_elements":
		return len(a) == 0
	case "phone_scroll":
		return keys("direction", "amount") && (str("direction") == "up" || str("direction") == "down") && (a["amount"] == nil || string(a["amount"]) == "3")
	case "end_not_done":
		if req.generalFinalOnly || req.generalObserveOnly ||
			!slices.ContainsFunc(req.Tools, func(t modelTool) bool { return t.Function.Name == "end_not_done" }) {
			return false
		}
		// Permit the advertised empty object. Keep strict compatibility with
		// earlier model adapters; generalUserProjection erases every argument.
		return len(a) == 0 || (keys("message", "subtype", "recoverable") &&
			len(str("message")) > 0 && boundedText(str("message"), 1024))
	}
	return false
}
