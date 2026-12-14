package main

import (
	"context"
	"database/sql"
	"encoding/json"
	"strconv"
)

// The private review queue contains the candidate itself, not a second copy.
// No task identity, scoped trial, device trace, URL or review prose is exported.
type trainerDraft struct {
	trainerAsset
	Kind          string `json:"kind"`
	Status        string `json:"status"`
	SubmittedAt   int64  `json:"submitted_at"`
	ContentDigest string `json:"content_digest"`
}

// Read exactly the same closed fields for the review page and inside the
// approval transaction. The database row, not the reviewer, supplies them.
// Array order and domain are versioned; no mutable queue cursor, request
// metadata, credential, witness, user task or trace belongs in this hash.
const trainerReviewColumns = `a.rowid,a.asset_id,a.version,a.kind,a.package_name,a.rom_family,a.android_api,
 a.app_version,a.scope,a.intent,a.hint,a.route,a.status,a.created_at`

func (a *trainerDraft) scan(row interface{ Scan(...any) error }, cursor *int64) error {
	if err := row.Scan(cursor, &a.ID, &a.Version, &a.Kind, &a.Package, &a.ROM, &a.AndroidAPI, &a.AppVersion,
		&a.Scope, &a.Intent, &a.Hint, &a.Route, &a.Status, &a.SubmittedAt); err != nil {
		return err
	}
	if !a.valid(a.Kind) || a.Status != "pending_review" {
		return errInvalidRunJSON
	}
	raw, err := json.Marshal([]any{"mika-trainer-review-v1", a.ID, a.Version, a.Kind, a.Package, a.ROM, a.AndroidAPI,
		a.AppVersion, a.Scope, a.Intent, a.Hint, a.Route, a.Status, a.SubmittedAt})
	if err != nil {
		return err
	}
	a.ContentDigest = digest(string(raw))
	return nil
}

func trainerPending(ctx context.Context, tx *sql.Tx, kind string, cursor int64, limit int) (any, error) {
	rows, err := tx.QueryContext(ctx, `SELECT `+trainerReviewColumns+` FROM control_trainer_assets a
 WHERE a.status='pending_review' AND a.rowid<? AND (?='' OR a.kind=?)
 AND NOT EXISTS(SELECT 1 FROM control_trainer_strategy_limits l WHERE l.asset_id=a.asset_id AND l.version=a.version)
 ORDER BY a.rowid DESC LIMIT ?`, cursor, kind, kind, limit+1)
	if err != nil {
		return nil, err
	}
	defer rows.Close()
	out := make(map[string]any)
	drafts := make([]trainerDraft, 0, limit)
	var last int64
	for rows.Next() {
		if len(drafts) == limit {
			out["next_cursor"] = strconv.FormatInt(last, 10)
			break
		}
		var a trainerDraft
		if err := a.scan(rows, &last); err != nil {
			return nil, err
		}
		drafts = append(drafts, a)
	}
	out["pending_review"] = drafts
	return out, rows.Err()
}

func trainerRetireTrial(ctx context.Context, tx *sql.Tx, id, appVersion, binding string) error {
	_, err := tx.ExecContext(ctx, `UPDATE control_trainer_assets SET status='superseded' WHERE asset_id=? AND app_version=? AND status='canary'
 AND COALESCE((SELECT l.scope_mac FROM control_trainer_strategy_limits l WHERE l.asset_id=control_trainer_assets.asset_id AND l.version=control_trainer_assets.version),'')=?`, id, appVersion, binding)
	return err
}

// Act only on the exact immutable version reviewed. The queue is serialized
// with normal Trainer writes, so a new version cannot race or revive a rejection.
func trainerDecide(ctx context.Context, tx *sql.Tx, v trainerEval, score int, now int64) (any, int) {
	next := "rejected"
	if v.Operation == "approve" {
		next = "canary"
		var a trainerDraft
		var cursor int64
		err := a.scan(tx.QueryRowContext(ctx, `SELECT `+trainerReviewColumns+` FROM control_trainer_assets a
 WHERE a.asset_id=? AND a.version=? AND a.status='pending_review'
 AND NOT EXISTS(SELECT 1 FROM control_trainer_assets b WHERE b.asset_id=a.asset_id AND b.version>a.version)
 AND NOT EXISTS(SELECT 1 FROM control_trainer_strategy_limits l WHERE l.asset_id=a.asset_id AND l.version=a.version)`, v.ID, v.Version), &cursor)
		if err == sql.ErrNoRows || score != 60 {
			return nil, 409
		}
		if err != nil {
			return nil, 503
		}
		// Historical non-daily callers may still approve by version only.
		// Never silently downgrade a supplied digest or a daily proposal.
		if v.ContentDigest != nil && *v.ContentDigest != a.ContentDigest || v.ContentDigest == nil && trainerDaily(v.ID) {
			return nil, 409
		}
		if trainerRetireTrial(ctx, tx, v.ID, a.AppVersion, "") != nil {
			return nil, 503
		}
	}
	res, err := tx.ExecContext(ctx, `UPDATE control_trainer_assets SET status=?
 WHERE asset_id=? AND version=? AND status='pending_review'`, next, v.ID, v.Version)
	if err != nil {
		return nil, 503
	}
	if n, e := res.RowsAffected(); e != nil || n != 1 {
		return nil, 409
	}
	if trainerEvent(ctx, tx, v.ID, v.Version, v.Operation, "pending_review", next, score, now, "", 0) != nil || tx.Commit() != nil {
		return nil, 503
	}
	return trainerMutationReply(v.ID, v.Version, next, score, false), 200
}
