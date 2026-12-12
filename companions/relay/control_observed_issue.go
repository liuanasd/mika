package main

import (
	"context"
	"database/sql"
	"encoding/json"
	"errors"
)

// A proposal alone is not a final reply. This row means the exact model
// answer was eligible for release; it does NOT assert transport delivery,
// Android execution or user acceptance. No screen value, prompt or credential.
const observedIssueSchema = `
CREATE TABLE IF NOT EXISTS control_observed_final_issues (
 task_id TEXT NOT NULL REFERENCES control_v1_claim_receipts(task_id) ON DELETE CASCADE,
 answer_step_id TEXT NOT NULL, proposal_step_id TEXT,
 target_version TEXT NOT NULL, state_epoch INTEGER NOT NULL CHECK(state_epoch>0),
 PRIMARY KEY(task_id,answer_step_id),
 FOREIGN KEY(task_id,answer_step_id) REFERENCES control_steps(task_id,step_id) ON DELETE CASCADE,
 FOREIGN KEY(task_id,proposal_step_id) REFERENCES control_general_result_proposals(task_id,step_id) ON DELETE CASCADE,
 CHECK(answer_step_id<>proposal_step_id)
);
`

// Explicit device-info contracts did not have a proposal tool. Preserve
// their checkpoint/postcondition verifier and additionally require an
// issued text turn in this claim epoch. A legacy issue cannot substitute
// for an observed_v2 proposal: it deliberately has a NULL proposal ID.
func recordLegacyIssueTx(ctx context.Context, tx *sql.Tx, in stepInput, epoch int64) error {
	if in.AppVersion == "" || !safeVersion(in.AppVersion) || epoch <= 0 {
		return errObservedMismatch
	}
	_, err := tx.ExecContext(ctx, `INSERT INTO control_observed_final_issues
		(task_id,answer_step_id,target_version,state_epoch)
		VALUES(?,?,?,?) ON CONFLICT(task_id,answer_step_id) DO NOTHING`,
		in.TaskID, in.StepID, in.AppVersion, epoch)
	if err != nil {
		return err
	}
	return requireLegacyIssueTx(ctx, tx, in.TaskID, in.AppVersion, epoch)
}

func requireLegacyIssueTx(ctx context.Context, tx *sql.Tx, taskID, version string, epoch int64) error {
	var ok bool
	err := tx.QueryRowContext(ctx, `SELECT EXISTS (
		SELECT 1 FROM control_observed_final_issues i JOIN control_steps s
		ON s.task_id=i.task_id AND s.step_id=i.answer_step_id
		WHERE i.task_id=? AND i.proposal_step_id IS NULL AND i.target_version=? AND i.state_epoch=?
		AND s.finished=1 AND length(s.response)>0
		AND s.rowid=(SELECT MAX(rowid) FROM control_steps WHERE task_id=i.task_id)
	)`, taskID, version, epoch).Scan(&ok)
	if err != nil {
		return err
	}
	if !ok {
		return errObservedMismatch
	}
	return nil
}

// The caller already checked that this is the latest, authenticated, finished
// step. Bind its *stored* projection to the immediate native ACK again, in the
// same snapshot. Releasing a cached answer must satisfy the same predicate.
func recordObservedIssueTx(ctx context.Context, tx *sql.Tx, store *controlStore, in stepInput, epoch int64) error {
	if in.AppVersion == "" || !safeVersion(in.AppVersion) || epoch <= 0 {
		return errObservedMismatch
	}
	prior, err := previousGeneralProposal(ctx, tx, store, in)
	if errors.Is(err, errGeneralAck) || err == nil && prior.value == "" {
		return errObservedMismatch
	}
	if err != nil {
		return err
	}
	var raw []byte
	var proposal string
	err = tx.QueryRowContext(ctx, `SELECT a.response,p.step_id
		FROM control_steps a JOIN control_steps p ON p.task_id=a.task_id
		WHERE a.task_id=? AND a.step_id=? AND a.finished=1 AND p.finished=1
		AND p.rowid=(SELECT MAX(rowid) FROM control_steps WHERE task_id=a.task_id AND rowid<a.rowid)`,
		in.TaskID, in.StepID).Scan(&raw, &proposal)
	if errors.Is(err, sql.ErrNoRows) {
		return errObservedMismatch
	}
	if err != nil {
		return err
	}
	n := store.aead.NonceSize()
	if len(raw) <= n {
		return errObservedMismatch
	}
	clear, err := store.aead.Open(nil, raw[:n], raw[n:], stepAAD(in))
	var answer modelResponse
	if err != nil || json.Unmarshal(clear, &answer) != nil || len(answer.Choices) != 1 ||
		len(answer.Choices[0].Message.ToolCalls) != 0 || !emittedObservedScalar(answer.Choices[0].Message.Content, prior.value) {
		return errObservedMismatch
	}
	_, err = tx.ExecContext(ctx, `INSERT INTO control_observed_final_issues
		(task_id,answer_step_id,proposal_step_id,target_version,state_epoch)
		VALUES(?,?,?,?,?) ON CONFLICT(task_id,answer_step_id) DO NOTHING`,
		in.TaskID, in.StepID, proposal, in.AppVersion, epoch)
	if err != nil {
		return err
	}
	return requireObservedIssueTx(ctx, tx, in.TaskID, proposal, in.AppVersion, epoch)
}

// Pin source observation -> proposal -> terminal reply, without skipping
// failed/unfinished turns. A later step or any intervening pause invalidates
// the affirmative result. An exact duplicate after VERIFIED_DONE is checked
// against the epoch immediately before that terminal state transition.
func requireObservedIssueTx(ctx context.Context, tx *sql.Tx, taskID, proposal, version string, epoch int64) error {
	var ok bool
	err := tx.QueryRowContext(ctx, `SELECT EXISTS (
		SELECT 1 FROM control_observed_final_issues i
		JOIN control_steps a ON a.task_id=i.task_id AND a.step_id=i.answer_step_id
		JOIN control_steps p ON p.task_id=i.task_id AND p.step_id=i.proposal_step_id
		JOIN control_general_result_proposals r ON r.task_id=p.task_id AND r.step_id=p.step_id
		JOIN control_general_observation_atoms v ON v.task_id=r.task_id AND v.step_id=r.step_id
			AND v.app_package=r.app_package AND v.resource_id=r.resource_id
		JOIN control_steps s ON s.task_id=v.task_id AND s.step_id=v.source_step_id
		WHERE i.task_id=? AND i.proposal_step_id=? AND i.target_version=? AND i.state_epoch=?
		AND s.finished=1 AND p.finished=1 AND a.finished=1
		AND length(s.response)>0 AND length(p.response)>0 AND length(a.response)>0
		AND a.rowid=(SELECT MAX(rowid) FROM control_steps WHERE task_id=i.task_id)
		AND p.rowid=(SELECT MAX(rowid) FROM control_steps WHERE task_id=i.task_id AND rowid<a.rowid)
		AND s.rowid=(SELECT MAX(rowid) FROM control_steps WHERE task_id=i.task_id AND rowid<p.rowid)
	)`, taskID, proposal, version, epoch).Scan(&ok)
	if err != nil {
		return err
	}
	if !ok {
		return errObservedMismatch
	}
	return nil
}
