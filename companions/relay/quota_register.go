package main

import (
	"database/sql"
	"errors"
	"net/http"
)

// 免费额度 + 邀请码增额。
// 新设备不用邀请码即可登记，拿到默认免费额度；邀请码改为给已登记设备增加额度，每个码只能用一次。
// 额度记在 control_users.daily_quota 上，按天只重新计算当天已用次数，所以邀请码加上的额度每天都保留。

func (c *controlPlane) register(w http.ResponseWriter, r *http.Request) {
	var input struct {
		Fingerprint string `json:"device_fingerprint"`
		Version     int    `json:"client_version_code"`
	}
	if !decodeControl(w, r, 2048, &input) {
		return
	}
	if !fingerprintPattern.MatchString(input.Fingerprint) || r.Header.Get("Origin") != "" {
		controlError(w, http.StatusBadRequest, "INVALID_REGISTRATION")
		return
	}
	if input.Version < c.minVersion() {
		controlError(w, http.StatusUpgradeRequired, "CLIENT_UPDATE_REQUIRED")
		return
	}
	fingerprint := digest(input.Fingerprint)
	// 新设备的令牌随机生成，只在首次登记时返回一次，不能由指纹推导。
	token := secret()
	ctx := r.Context()
	tx, err := c.store.db.BeginTx(ctx, nil)
	if err != nil {
		controlError(w, http.StatusServiceUnavailable, "CONTROL_STORAGE_UNAVAILABLE")
		return
	}
	defer tx.Rollback()
	var deviceID string
	var quota int
	var revoked int
	err = tx.QueryRowContext(ctx, `SELECT d.id,u.daily_quota,d.revoked FROM control_devices d
		JOIN control_users u ON u.id=d.user_id WHERE d.fingerprint_hash=?`, fingerprint).Scan(&deviceID, &quota, &revoked)
	switch {
	case err == nil:
		if revoked != 0 {
			controlError(w, http.StatusForbidden, "DEVICE_REVOKED")
			return
		}
		// 同一指纹已登记：不换令牌，也不返回令牌，避免凭指纹取走设备。
		// 手机丢失令牌时，由管理端处理，登记接口不补发。
		_ = tx.Rollback()
		controlError(w, http.StatusConflict, "DEVICE_ALREADY_REGISTERED")
		return
	case errors.Is(err, sql.ErrNoRows):
		deviceID = "dev_" + secret()[:22]
		userID := "usr_" + secret()[:22]
		quota = defaultDailyQuota
		_, err = tx.ExecContext(ctx, "INSERT INTO control_users(id,daily_quota,tenant_id) VALUES(?,?,'default')", userID, quota)
		if err == nil {
			_, err = tx.ExecContext(ctx, "INSERT INTO control_devices(id,user_id,fingerprint_hash,token_hash,tenant_id) VALUES(?,?,?,?,'default')",
				deviceID, userID, fingerprint, digest(token))
		}
	}
	if err != nil {
		controlError(w, http.StatusServiceUnavailable, "CONTROL_STORAGE_UNAVAILABLE")
		return
	}
	remaining, err := c.remaining(ctx, tx, deviceID, quota)
	if err != nil || tx.Commit() != nil {
		controlError(w, http.StatusServiceUnavailable, "CONTROL_STORAGE_UNAVAILABLE")
		return
	}
	writeJSON(w, http.StatusOK, map[string]any{"device_id": deviceID, "device_token": token, "daily_quota": quota, "remaining_tasks": remaining})
}

func (c *controlPlane) topup(w http.ResponseWriter, r *http.Request, identity controlIdentity) {
	var input struct {
		Code string `json:"invite_code"`
	}
	if !decodeControl(w, r, 1024, &input) {
		return
	}
	if len(input.Code) != 24 || !workflowIDPattern.MatchString(input.Code) {
		controlError(w, http.StatusBadRequest, "INVALID_INVITE")
		return
	}
	ctx := r.Context()
	tx, err := c.store.db.BeginTx(ctx, nil)
	if err != nil {
		controlError(w, http.StatusServiceUnavailable, "CONTROL_STORAGE_UNAVAILABLE")
		return
	}
	defer tx.Rollback()
	var redeemed sql.NullString
	var add int
	err = tx.QueryRowContext(ctx, "SELECT redeemed_device,daily_quota FROM control_invites WHERE code_hash=? AND expires_at>?",
		digest(input.Code), c.now().Unix()).Scan(&redeemed, &add)
	if errors.Is(err, sql.ErrNoRows) {
		controlError(w, http.StatusForbidden, "INVITE_UNAVAILABLE")
		return
	}
	if err != nil {
		controlError(w, http.StatusServiceUnavailable, "CONTROL_STORAGE_UNAVAILABLE")
		return
	}
	if redeemed.Valid {
		controlError(w, http.StatusConflict, "INVITE_ALREADY_USED")
		return
	}
	var quota int
	if err = tx.QueryRowContext(ctx, "SELECT u.daily_quota FROM control_devices d JOIN control_users u ON u.id=d.user_id WHERE d.id=?",
		identity.id).Scan(&quota); err == nil {
		quota = quota + add
		_, err = tx.ExecContext(ctx, "UPDATE control_users SET daily_quota=? WHERE id=(SELECT user_id FROM control_devices WHERE id=?)", quota, identity.id)
	}
	if err == nil {
		_, err = tx.ExecContext(ctx, "UPDATE control_invites SET redeemed_device=? WHERE code_hash=? AND redeemed_device IS NULL", identity.id, digest(input.Code))
	}
	if err != nil {
		controlError(w, http.StatusServiceUnavailable, "CONTROL_STORAGE_UNAVAILABLE")
		return
	}
	remaining, err := c.remaining(ctx, tx, identity.id, quota)
	if err != nil || tx.Commit() != nil {
		controlError(w, http.StatusServiceUnavailable, "CONTROL_STORAGE_UNAVAILABLE")
		return
	}
	writeJSON(w, http.StatusOK, map[string]any{"device_id": identity.id, "daily_quota": quota, "remaining_tasks": remaining, "added": add})
}
