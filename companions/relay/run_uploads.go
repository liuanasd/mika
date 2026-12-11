package main

import (
	"context"
	"database/sql"
	"encoding/json"
	"errors"
	"net/http"
	"regexp"
	"strings"
	"time"
)

// 手机本地运行记录上传。以 (device_id, run_id) 为幂等键，重复上传只存一次。
// 本地记录没有云端工作流编号，单独存一类 local_run，并记录出现最多的应用包名。
// 候选表要求工作流编号，所以蒸馏产物挂在当前启用的工作流下，版本记为 unknown；产物停在 candidate。

const runUploadSchema = `
CREATE TABLE IF NOT EXISTS control_run_uploads (
	device_id TEXT NOT NULL, run_id TEXT NOT NULL, kind TEXT NOT NULL DEFAULT 'local_run',
	package_name TEXT NOT NULL DEFAULT '', outcome TEXT NOT NULL DEFAULT '',
	run_json TEXT NOT NULL, events TEXT NOT NULL, metrics TEXT NOT NULL DEFAULT '',
	screens_uploaded INTEGER NOT NULL DEFAULT 0,
	stored_at INTEGER NOT NULL, worker_status TEXT NOT NULL DEFAULT 'pending',
	retry_at INTEGER NOT NULL DEFAULT 0, attempts INTEGER NOT NULL DEFAULT 0,
	PRIMARY KEY (device_id, run_id)
);
`

var runIDPattern = regexp.MustCompile(`^[A-Za-z0-9_-]{1,80}$`)

func (c *controlPlane) uploadRun(w http.ResponseWriter, r *http.Request, identity controlIdentity) {
	input, ok := decodeRunFields(w, r)
	if !ok {
		return
	}
	if !runIDPattern.MatchString(input.id) || input.run == "" {
		controlError(w, http.StatusBadRequest, "INVALID_RUN_UPLOAD")
		return
	}
	pkg, outcome := summarizeRun(input.run, input.events)
	ctx := r.Context()
	_, err := c.store.db.ExecContext(ctx, `INSERT OR IGNORE INTO control_run_uploads
		(device_id,run_id,package_name,outcome,run_json,events,metrics,stored_at) VALUES(?,?,?,?,?,?,?,?)`,
		identity.id, input.id, pkg, outcome, input.run, input.events, input.metrics, c.now().Unix())
	if err != nil {
		controlError(w, http.StatusServiceUnavailable, "CONTROL_STORAGE_UNAVAILABLE")
		return
	}
	var stored int
	_ = c.store.db.QueryRowContext(ctx, "SELECT COUNT(*) FROM control_run_uploads WHERE device_id=? AND run_id=?", identity.id, input.id).Scan(&stored)
	writeJSON(w, http.StatusOK, map[string]any{"run_id": input.id, "stored": stored == 1})
}

var (
	uploadPhone  = regexp.MustCompile(`(^|[^0-9])(1[3-9][0-9]{9})([^0-9]|$)`)
	uploadEmail  = regexp.MustCompile(`[A-Za-z0-9._%+\-]+@[A-Za-z0-9.\-]+\.[A-Za-z]{2,}`)
	uploadIDCard = regexp.MustCompile(`(^|[^0-9Xx])([0-9]{17}[0-9Xx])([^0-9Xx]|$)`)
	uploadSecret = regexp.MustCompile(`(?i)(sk-[A-Za-z0-9_\-]{16,}|Bearer\s+[A-Za-z0-9._~+/=\-]{8,}|AIza[0-9A-Za-z_\-]{30,}|gh[pousr]_[A-Za-z0-9]{20,})`)
)

// scrubUpload 在云端再做一遍脱敏：密钥、令牌、手机号、邮箱、身份证号。
func scrubUpload(s string) string {
	if uploadSecret.MatchString(s) {
		s = uploadSecret.ReplaceAllString(s, "[已脱敏]")
	}
	if uploadEmail.MatchString(s) {
		s = uploadEmail.ReplaceAllString(s, "[邮箱已脱敏]")
	}
	if uploadIDCard.MatchString(s) {
		s = uploadIDCard.ReplaceAllString(s, "${1}[证件号已脱敏]${3}")
	}
	if uploadPhone.MatchString(s) {
		s = uploadPhone.ReplaceAllString(s, "${1}[手机号已脱敏]${3}")
	}
	return s
}

var packageInEvents = regexp.MustCompile(`"place"\s*:\s*\{\s*"kind"\s*:\s*"app"\s*,\s*"name"\s*:\s*"([A-Za-z][A-Za-z0-9_]*(?:\.[A-Za-z0-9_]+)+)"`)

func summarizeRun(runText, events string) (string, string) {
	var summary struct {
		Outcome string `json:"outcome"`
	}
	_ = json.Unmarshal([]byte(runText), &summary)
	counts := map[string]int{}
	best, bestN := "", 0
	for {
		idx := packageInEvents.FindStringSubmatchIndex(events)
		if idx == nil {
			break
		}
		name := events[idx[2]:idx[3]]
		events = events[idx[1]:]
		if name == "com.wangzan101.mika" {
			continue
		}
		counts[name]++
		if counts[name] > bestN {
			best, bestN = name, counts[name]
		}
	}
	return best, summary.Outcome
}

// distillUpload 把一条上传的本地记录蒸馏成 candidate。失败保留待处理并退避重试，三次后标 failed，不删除记录。
func (c *controlPlane) distillUpload(ctx context.Context) (bool, error) {
	var device, runID, pkg, outcome, runText string
	var attempts int
	err := c.store.db.QueryRowContext(ctx, `SELECT device_id,run_id,package_name,outcome,run_json,attempts
		FROM control_run_uploads WHERE worker_status='pending' AND retry_at<=? ORDER BY stored_at LIMIT 1`, c.now().Unix()).
		Scan(&device, &runID, &pkg, &outcome, &runText, &attempts)
	if errors.Is(err, sql.ErrNoRows) {
		return false, nil
	}
	if err != nil {
		return false, err
	}
	setStatus := func(status string) error {
		_, err := c.store.db.ExecContext(ctx, "UPDATE control_run_uploads SET worker_status=? WHERE device_id=? AND run_id=?", status, device, runID)
		return err
	}
	if pkg == "" || outcome == "" {
		return true, setStatus("ineligible")
	}
	var workflowID string
	var version int
	err = c.store.db.QueryRowContext(ctx, "SELECT id,version FROM control_workflows WHERE active=1 AND id!='general_explore' ORDER BY activated_at DESC LIMIT 1").Scan(&workflowID, &version)
	if errors.Is(err, sql.ErrNoRows) {
		return true, setStatus("ineligible")
	}
	if err != nil {
		return true, err
	}
	status := "FAILED"
	kind := "l2_rule"
	code := "LOCAL_RUN_" + strings.ToUpper(regexp.MustCompile(`[^A-Za-z0-9]`).ReplaceAllString(outcome, "_"))
	if outcome == "succeeded" || outcome == "success" || outcome == "done" || outcome == "completed" {
		status = stateVerified
		kind = "trajectory_fragment"
		code = ""
	}
	if len(code) > 64 {
		code = code[:64]
	}
	report := feedbackReport{TaskID: runID, Status: status, Package: pkg, Version: "unknown", Code: code}
	var summary struct {
		Steps int `json:"steps"`
	}
	_ = json.Unmarshal([]byte(runText), &summary)
	report.Diagnostics = map[string]float64{"steps": float64(summary.Steps)}
	candidate, err := c.distill(ctx, report, workflowID, version, kind, 1)
	source := "run:" + device + ":" + runID
	if err == nil {
		err = c.recordCandidate(ctx, source, candidate)
	}
	if err != nil {
		next := "pending"
		if attempts >= 3 {
			next = "failed"
		}
		_, err = c.store.db.ExecContext(ctx, "UPDATE control_run_uploads SET worker_status=?,attempts=attempts+1,retry_at=? WHERE device_id=? AND run_id=?",
			next, c.now().Add(time.Duration(attempts+1)*time.Minute).Unix(), device, runID)
		return true, err
	}
	return true, setStatus("distilled")
}
