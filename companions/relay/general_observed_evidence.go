package main

import (
	"context"
	"crypto/rand"
	"crypto/subtle"
	"database/sql"
	"encoding/hex"
	"encoding/json"
	"errors"
	"fmt"
	"io"
	"regexp"
	"slices"
	"strings"
)

const observedResultSchema = `
 CREATE TABLE IF NOT EXISTS control_general_observation_atoms (
  task_id TEXT NOT NULL,step_id TEXT NOT NULL,source_step_id TEXT NOT NULL,app_package TEXT NOT NULL,
  resource_id TEXT NOT NULL,value_kind TEXT NOT NULL,scalar_seal BLOB NOT NULL,
  PRIMARY KEY(task_id,step_id,app_package,resource_id),
  FOREIGN KEY(task_id,step_id) REFERENCES control_steps(task_id,step_id) ON DELETE CASCADE,
  FOREIGN KEY(task_id,source_step_id) REFERENCES control_steps(task_id,step_id) ON DELETE CASCADE);
 CREATE TABLE IF NOT EXISTS control_general_result_proposals (
  task_id TEXT NOT NULL,step_id TEXT NOT NULL,app_package TEXT NOT NULL,resource_id TEXT NOT NULL,
  confirmed INTEGER NOT NULL DEFAULT 0 CHECK(confirmed IN (0,1)),value_kind TEXT NOT NULL DEFAULT '',stable_reads INTEGER NOT NULL DEFAULT 0,
  PRIMARY KEY(task_id,step_id), FOREIGN KEY(task_id,step_id,app_package,resource_id)
   REFERENCES control_general_observation_atoms(task_id,step_id,app_package,resource_id) ON DELETE CASCADE);
 CREATE UNIQUE INDEX IF NOT EXISTS general_one_confirmed_result ON control_general_result_proposals(task_id) WHERE confirmed=1;
`

var errObservedMismatch = errors.New("independent observed-result evidence missing or different")

type observedTerminalEvidence struct {
	StepID      string `json:"step_id"`
	AppPackage  string `json:"app_package"`
	Resource    string `json:"resource_id"`
	Kind        string `json:"value_kind"`
	StableReads int    `json:"stable_reads"`
	Matches     bool   `json:"answer_matches"`
	Digest      string `json:"value_digest,omitempty"`
}

func validDigest(v string) bool {
	if len(v) != 64 || v != strings.ToLower(v) {
		return false
	}
	_, e := hex.DecodeString(v)
	return e == nil
}
func validObservedTerminal(ev *observedTerminalEvidence, report feedbackReport) bool {
	if ev == nil {
		return false
	}
	return report.Status == stateVerified && report.Package == ev.AppPackage && report.Version != "" && safeResource(ev.Resource, ev.AppPackage) &&
		workflowIDPattern.MatchString(ev.StepID) && ev.Matches && ev.StableReads == 3 &&
		slices.Contains([]string{"quantity", "date", "version", "status"}, ev.Kind) && validDigest(ev.Digest)
}
func atomAAD(id, step, pkg, resource string) []byte {
	return []byte("general-observation-v2\x00" + id + "\x00" + step + "\x00" + pkg + "\x00" + resource)
}
func protectedAtom(s *controlStore, id, step, pkg, resource, value string) ([]byte, error) {
	n := make([]byte, s.aead.NonceSize())
	if _, e := io.ReadFull(rand.Reader, n); e != nil {
		return nil, e
	}
	return s.aead.Seal(n, n, []byte(digest(strings.TrimSpace(value))), atomAAD(id, step, pkg, resource)), nil
}
func sameObservedDigest(s *controlStore, sealed []byte, id, step, pkg, resource, actual string) bool {
	n := s.aead.NonceSize()
	if len(sealed) != n+64+s.aead.Overhead() || !validDigest(actual) {
		return false
	}
	plain, e := s.aead.Open(nil, sealed[:n], sealed[n:], atomAAD(id, step, pkg, resource))
	return e == nil && subtle.ConstantTimeCompare(plain, []byte(actual)) == 1
}

// All observed values originate in the device's allowlisted public-scalar
// projection. Independently exclude free text, editable UI and credential-like
// values. Nothing from screen name/text is stored, not even an unkeyed digest.
const observedQuantity = `(?:[0-9]{1,4}(?:\.[0-9]{1,3})?)(?: (?:B|KiB|MiB|GiB|TiB|KB|MB|GB|TB|mAh|Hz|kHz|MHz|GHz|°C|K|ms)|%)`
const observedVersion = `[0-9]{1,2}\.[0-9]{1,2}\.[0-9]{1,3}`
const observedDate = `20[0-9]{2}-[0-9]{2}-[0-9]{2}`
const observedStatus = `(?:开启|关闭|已开启|已关闭|启用|停用|启用中|已禁用|未启用|On|Off|Enabled|Disabled)`

var scalarDomain = regexp.MustCompile(`^(?:` + observedQuantity + `|` + observedVersion + `|` + observedDate + `|` + observedStatus + `)$`)
var obsVersion = regexp.MustCompile(`^` + observedVersion + `$`)
var obsDate = regexp.MustCompile(`^` + observedDate + `$`)
var obsQuantity = regexp.MustCompile(`^` + observedQuantity + `$`)
var privateObservationAnchor = regexp.MustCompile(`(?i)account|imei|meid|serial|ssid|address|credential|phone_number|identity|auth|captcha|privacy|user_name|username|password|passcode|carrier|payment|wallet|android_id|fingerprint|contact`)

func observedValueKind(v string) string {
	switch {
	case obsVersion.MatchString(v):
		return "version"
	case obsDate.MatchString(v):
		return "date"
	case obsQuantity.MatchString(v):
		return "quantity"
	default:
		return "status"
	}
}

func atomProjection(frame *observed, pkg string) map[string]string {
	out := make(map[string]string)
	counts := make(map[string]int)
	add := func(id, v string) {
		if !safeResource(id, pkg) || privateObservationAnchor.MatchString(strings.TrimPrefix(id, pkg+":id/")) {
			return
		}
		counts[id]++
		v = strings.TrimSpace(v)
		if len(v) <= 96 && scalarDomain.MatchString(v) {
			out[id] = v
		}
	}
	permitted := func(x json.RawMessage) bool { return len(x) == 0 || string(x) == "false" || string(x) == "null" }
	for _, e := range frame.Elements {
		var v string
		if permitted(e.Editable) && permitted(e.Hint) && json.Unmarshal(e.Name, &v) == nil {
			add(e.Resource, v)
		} else {
			add(e.Resource, "")
		}
	}
	for _, table := range frame.Tables {
		i, n := slices.Index(table.Cols, "resourceId"), slices.Index(table.Cols, "name")
		if i < 0 {
			continue // No resource IDs can be supplied by this table.
		}
		if len(table.Cols) > 24 {
			return nil
		}
		for column, key := range table.Cols {
			if slices.Index(table.Cols, key) != column {
				return nil
			}
		}
		editable, hint := slices.Index(table.Cols, "editable"), slices.Index(table.Cols, "hint")
		for _, row := range table.Rows {
			if len(row) != len(table.Cols) {
				return nil
			}
			var id, v string
			if json.Unmarshal(row[i], &id) != nil {
				continue
			}
			// A duplicate ID on an editable/hidden/non-scalar row is still
			// ambiguous. Count it just like a duplicate in the flat projection.
			if n >= 0 && (editable < 0 || permitted(row[editable])) && (hint < 0 || permitted(row[hint])) && json.Unmarshal(row[n], &v) == nil {
				add(id, v)
			} else {
				add(id, "")
			}
		}
	}
	for id := range out {
		if counts[id] != 1 {
			delete(out, id)
		}
	}
	return out
}
func recordObservedAtoms(ctx context.Context, tx *sql.Tx, s *controlStore, wf workflowContract, in stepInput) error {
	if wf.ExecutionPolicy == nil || wf.ExecutionPolicy.VerificationMode != "observed_v2" {
		return nil
	}
	// Just the most recent causal tool response counts. Do not resurrect a
	// matching frame from an older turn after a navigation, error or pending call.
	if len(in.Messages) < 2 {
		return nil
	}
	tool, assistant := in.Messages[len(in.Messages)-1], in.Messages[len(in.Messages)-2]
	if tool.Role != "tool" || tool.ToolCallID == "" || assistant.Role != "assistant" || len(assistant.ToolCalls) != 1 {
		return nil
	}
	var priorID string
	var prev []byte
	var finished int
	e := tx.QueryRowContext(ctx, `SELECT step_id,response,finished FROM control_steps WHERE task_id=? AND step_id!=? ORDER BY rowid DESC LIMIT 1`, in.TaskID, in.StepID).Scan(&priorID, &prev, &finished)
	if errors.Is(e, sql.ErrNoRows) {
		return nil
	}
	if e != nil {
		return e
	}
	if finished != 1 || len(prev) == 0 {
		return nil
	}
	n := s.aead.NonceSize()
	if len(prev) <= n {
		return errObservedMismatch
	}
	plain, e := s.aead.Open(nil, prev[:n], prev[n:], stepAAD(stepInput{TaskID: in.TaskID, StepID: priorID}))
	if e != nil {
		return errObservedMismatch
	}
	var prior modelResponse
	if json.Unmarshal(plain, &prior) != nil || len(prior.Choices) != 1 || len(prior.Choices[0].Message.ToolCalls) != 1 {
		return nil
	}
	call := prior.Choices[0].Message.ToolCalls[0]
	if call.ID != tool.ToolCallID || (call.Function.Name != "phone_observe" && call.Function.Name != "phone_list_elements") {
		return nil
	}
	echo := assistant.ToolCalls[0]
	if echo.Type != "function" || echo.ID != call.ID || echo.Function.Name != call.Function.Name {
		return nil
	}
	// Reject a reused provider ID just as the later readback ACK does.
	for _, prior := range in.Messages[:len(in.Messages)-2] {
		if prior.ToolCallID == call.ID || slices.ContainsFunc(prior.ToolCalls, func(c modelToolCall) bool { return c.ID == call.ID }) {
			return nil
		}
	}
	for _, args := range []string{call.Function.Arguments, echo.Function.Arguments} {
		var obj map[string]json.RawMessage
		if json.Unmarshal([]byte(args), &obj) != nil || obj == nil || len(obj) != 0 {
			return nil // Evidence/handoff sentinels are not real screen reads.
		}
	}
	var raw string
	var res observed
	if json.Unmarshal(tool.Content, &raw) != nil || len(raw) > 128<<10 || json.Unmarshal([]byte(raw), &res) != nil || !res.OK || !stable(&res) {
		return nil
	}
	frame := &res
	if res.Screen != nil {
		frame = res.Screen
	}
	if res.Switched != "" || realJSON(res.Chooser) || realJSON(res.Covered) || (res.Settled != nil && !*res.Settled) ||
		(res.Current != "" && res.Current != frame.Current) || !stable(frame) || frame.Switched != "" ||
		!generalSnapshot.MatchString(frame.Snapshot) || !scopeAllowed(wf, frame.Current) || frame.Full != nil && !*frame.Full || realJSON(frame.Base) || realJSON(frame.Chooser) || realJSON(frame.Covered) || (frame.Settled != nil && !*frame.Settled) {
		return nil
	}
	atoms := atomProjection(frame, frame.Current)
	if len(atoms) > 48 {
		return nil
	}
	for resource, value := range atoms {
		seal, e := protectedAtom(s, in.TaskID, in.StepID, frame.Current, resource, value)
		if e != nil {
			return e
		}
		if _, e = tx.ExecContext(ctx, `INSERT INTO control_general_observation_atoms(task_id,step_id,source_step_id,app_package,resource_id,value_kind,scalar_seal)VALUES(?,?,?,?,?,?,?)`, in.TaskID, in.StepID, priorID, frame.Current, resource, observedValueKind(value), seal); e != nil {
			return e
		}
	}
	return nil
}
func recordGeneralResultProposalTx(ctx context.Context, tx *sql.Tx, s *controlStore, id, step, pkg, resource, hash string) error {
	if !validDigest(hash) || !workflowIDPattern.MatchString(id) || !workflowIDPattern.MatchString(step) || !safeResource(resource, pkg) {
		return errObservedMismatch
	}
	var seal []byte
	e := tx.QueryRowContext(ctx, `SELECT a.scalar_seal FROM control_general_observation_atoms a
 JOIN control_steps s ON s.task_id=a.task_id AND s.step_id=a.step_id
 JOIN control_tasks t ON t.id=s.task_id JOIN control_general_routes r ON r.task_id=t.id
 WHERE a.task_id=? AND a.step_id=? AND a.app_package=? AND a.resource_id=? AND t.workflow_id='general_explore'
 AND t.status='RUNNING' AND r.app_package=a.app_package AND r.anchor='' AND s.finished=1 AND length(s.response)>0`, id, step, pkg, resource).Scan(&seal)
	if errors.Is(e, sql.ErrNoRows) || e == nil && !sameObservedDigest(s, seal, id, step, pkg, resource, hash) {
		return errObservedMismatch
	}
	if e != nil {
		return e
	}
	if _, e = tx.ExecContext(ctx, `INSERT INTO control_general_result_proposals(task_id,step_id,app_package,resource_id) VALUES(?,?,?,?) ON CONFLICT(task_id,step_id) DO NOTHING`, id, step, pkg, resource); e != nil {
		return e
	}
	var actual string
	if e = tx.QueryRowContext(ctx, `SELECT resource_id FROM control_general_result_proposals WHERE task_id=? AND step_id=?`, id, step).Scan(&actual); e != nil {
		return e
	}
	if actual != resource {
		return errObservedMismatch
	}
	return nil
}
func confirmObservedReceipt(ctx context.Context, tx *sql.Tx, s *controlStore, t controlTask, ev *observedTerminalEvidence, report feedbackReport) error {
	if t.WorkflowID != generalID || ev == nil || ev.AppPackage != settingsPkg || report.Code != "" ||
		!validObservedTerminal(ev, report) || report.GuardViolations == nil || *report.GuardViolations != 0 || len(report.GuardEvents) != 0 {
		return errObservedMismatch
	}
	for _, action := range report.Actions {
		if action.Code != "OK" && action.Code != "FAILED" {
			return errObservedMismatch
		}
	}
	if !slices.Contains(evidenceNodes(report, ev.AppPackage), ev.Resource) {
		return errObservedMismatch
	}
	var seal []byte
	var confirmed int
	var storedKind string
	var reads int
	e := tx.QueryRowContext(ctx, `SELECT a.scalar_seal,p.confirmed,p.value_kind,p.stable_reads FROM control_general_result_proposals p
  JOIN control_general_observation_atoms a USING(task_id,step_id,app_package,resource_id)
  JOIN control_steps s ON s.task_id=p.task_id AND s.step_id=p.step_id
  JOIN control_general_routes r ON r.task_id=p.task_id
 WHERE p.task_id=? AND p.step_id=? AND p.app_package=? AND p.resource_id=? AND a.value_kind=? AND r.anchor='' AND r.guard_violations=0 AND r.human_holds=0 AND s.finished=1 AND length(s.response)>0`, t.ID, ev.StepID, ev.AppPackage, ev.Resource, ev.Kind).Scan(&seal, &confirmed, &storedKind, &reads)
	if errors.Is(e, sql.ErrNoRows) || e == nil && !sameObservedDigest(s, seal, t.ID, ev.StepID, ev.AppPackage, ev.Resource, ev.Digest) {
		return errObservedMismatch
	}
	if e != nil {
		return e
	}
	if confirmed != 0 {
		if storedKind != ev.Kind || reads != ev.StableReads {
			return errObservedMismatch
		}
		return nil
	}
	if t.Status != stateRunning {
		return errObservedMismatch
	}
	result, e := tx.ExecContext(ctx, `UPDATE control_general_result_proposals SET confirmed=1,value_kind=?,stable_reads=? WHERE task_id=? AND step_id=? AND confirmed=0`, ev.Kind, ev.StableReads, t.ID, ev.StepID)
	if e != nil {
		return e
	}
	if n, e := result.RowsAffected(); e != nil || n != 1 {
		return fmt.Errorf("cannot confirm observed result")
	}
	return nil
}
