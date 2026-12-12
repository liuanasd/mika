package main

import (
	"context"
	"net/http"
	"regexp"
)

// 手机本地运行摘要以 (device_id, run_id) 为幂等键。只存端云双重白名单的
// 诊断字段；事件只能为空或固定的设置页标记，绝不从任意文本推断包名。
// 本地记录不含服务端签发的任务归属、学习授权或结单证据，仅作存档，不据此生成工作流候选。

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

var runIDPattern = regexp.MustCompile(`^[0-9]{8}-[0-9]{6}-[a-z0-9]{6}$`)

func (c *controlPlane) uploadRun(w http.ResponseWriter, r *http.Request, identity controlIdentity) {
	if !hasControlDeviceBindingHeaders(r, identity) {
		controlError(w, http.StatusUnauthorized, "AUTHENTICATION_REQUIRED")
		return
	}
	input, ok := decodeRunFields(w, r)
	if !ok {
		return
	}
	// Recheck the device after waiting for the body, in the same transaction
	// as the insert. Only an exact duplicate key is allowed to be a no-op.
	ctx := r.Context()
	tx, err := c.store.db.BeginTx(ctx, nil)
	if err != nil {
		controlStorageError(w)
		return
	}
	defer tx.Rollback()
	bound, err := liveControlDeviceBinding(ctx, tx, r, identity)
	if err != nil {
		controlStorageError(w)
		return
	}
	if !bound {
		controlError(w, http.StatusUnauthorized, "AUTHENTICATION_REQUIRED")
		return
	}
	_, err = tx.ExecContext(ctx, `INSERT INTO control_run_uploads
		(device_id,run_id,package_name,outcome,run_json,events,metrics,stored_at,worker_status)
		VALUES(?,?,?,?,?,?,?,?,'ineligible') ON CONFLICT(device_id,run_id) DO NOTHING`,
		identity.id, input.id, input.pkg, input.outcome, input.run, input.events, input.metrics, c.now().Unix())
	if err != nil || tx.Commit() != nil {
		controlStorageError(w)
		return
	}
	writeJSON(w, http.StatusOK, map[string]any{"run_id": input.id, "stored": true})
}

var (
	uploadPhone  = regexp.MustCompile(`(^|[^0-9])(1[3-9][0-9]{9})([^0-9]|$)`)
	uploadEmail  = regexp.MustCompile(`[A-Za-z0-9._%+\-]+@[A-Za-z0-9.\-]+\.[A-Za-z]{2,}`)
	uploadIDCard = regexp.MustCompile(`(^|[^0-9Xx])([0-9]{17}[0-9Xx])([^0-9Xx]|$)`)
	uploadSecret = regexp.MustCompile(`(?i)(sk-[A-Za-z0-9_\-]{16,}|Bearer\s+[A-Za-z0-9._~+/=\-]{8,}|AIza[0-9A-Za-z_\-]{30,}|gh[pousr]_[A-Za-z0-9]{20,})`)
)

// Extra rejection heuristic for other text channels. Never use pattern
// matching as the admission or persistence policy for a diagnostic upload.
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

// distillUpload consumes at most one legacy local_run per worker tick. The
// device is authenticated for upload, not for choosing a workflow or declaring
// a verified result. These rows have no server-bound task/tenant/purpose or
// independently checked outcome. Never infer those from the last active
// workflow, the app seen most often, a run ID, or the client's outcome string.
// Keep the archived record, without reading its payload or contacting Planner.
// Task-bound feedback continues through the separate optimizeNext path.
func (c *controlPlane) distillUpload(ctx context.Context) (bool, error) {
	res, err := c.store.db.ExecContext(ctx, `UPDATE control_run_uploads
		SET worker_status='ineligible'
		WHERE worker_status='pending' AND kind='local_run' AND (device_id,run_id)=(
			SELECT device_id,run_id FROM control_run_uploads
			WHERE worker_status='pending' AND kind='local_run' AND retry_at<=?
			ORDER BY stored_at,device_id,run_id LIMIT 1)`, c.now().Unix())
	if err != nil {
		return false, err
	}
	n, err := res.RowsAffected()
	return n == 1, err
}
