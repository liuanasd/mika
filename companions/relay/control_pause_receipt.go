package main

import (
	"context"
	"database/sql"
	"errors"
	"net/http"
	"strconv"
)

// A receipt belongs to one existing authenticated claim. It grants no
// execution authority. No rows are backfilled for unversioned v1 clients.
const pauseReceiptSchema = `
CREATE TABLE IF NOT EXISTS control_v1_pause_receipts (
 task_id TEXT PRIMARY KEY REFERENCES control_v1_claim_receipts(task_id) ON DELETE CASCADE,
 claim_ref TEXT NOT NULL CHECK(length(claim_ref)=64),
 epoch INTEGER NOT NULL CHECK(epoch BETWEEN 1 AND 9007199254740991),
 revision INTEGER NOT NULL CHECK(revision BETWEEN 0 AND 9007199254740991),
 status TEXT NOT NULL CHECK(status IN ('RUNNING','PAUSED_FOR_HUMAN')),
 proof TEXT,
 CHECK((epoch=1 AND revision=0 AND status='RUNNING' AND proof IS NULL)
   OR (epoch>1 AND revision>0 AND proof IS NOT NULL AND length(proof)=64))
);
`

type pauseTransition struct {
	ClaimRef  string `json:"claim_ref"`
	FromEpoch int64  `json:"from_epoch"`
	Revision  int64  `json:"revision"`
	Nonce     string `json:"nonce"`
}

type pauseAck struct {
	Epoch    int64  `json:"epoch"`
	Revision int64  `json:"revision"`
	Proof    string `json:"proof"`
}

func asksPauseReceipt(r *http.Request, id controlIdentity) bool {
	h := r.Header.Values("X-Mika-Pause")
	return !id.owner && !id.cutoverOnly && id.version >= scopedGeneralMin && len(h) == 1 && h[0] == "receipt_v1"
}

func bindPauseClaimTx(ctx context.Context, tx *sql.Tx, r *http.Request, id controlIdentity, taskID, claimID string, first bool, epoch int64) (string, error) {
	wanted := asksPauseReceipt(r, id)
	if !wanted && len(r.Header.Values("X-Mika-Pause")) != 0 {
		return "", errStepChanged
	}
	ref := digest("mika/pause/claim/v1\n" + taskID + "\n" + claimID)
	if first {
		if !wanted {
			return "", nil
		}
		if epoch != 1 {
			return "", errStepChanged
		}
		_, err := tx.ExecContext(ctx, `INSERT INTO control_v1_pause_receipts(task_id,claim_ref,epoch,revision,status)
             VALUES (?,?,1,0,'RUNNING')`, taskID, ref)
		return ref, err
	}
	var saved string
	var current int64
	err := tx.QueryRowContext(ctx, `SELECT claim_ref,epoch FROM control_v1_pause_receipts WHERE task_id=?`, taskID).Scan(&saved, &current)
	if errors.Is(err, sql.ErrNoRows) && !wanted {
		return "", nil
	}
	if err != nil && !errors.Is(err, sql.ErrNoRows) {
		return "", err
	}
	// A claim retry cannot reset the negotiated epoch after a transition.
	if !wanted || current != 1 || epoch != 1 || saved != ref {
		return "", errStepChanged
	}
	return saved, nil
}

// Executed AFTER the task state update, BEFORE commit. Both writes roll
// back if the exact prior claim, status or epoch was not the expected one.
// A lost reply is reconciled by GET, never repeated as a transition.
func commitPauseTx(ctx context.Context, tx *sql.Tx, r *http.Request, id controlIdentity, taskID, old, status string, t *pauseTransition) (*pauseAck, error) {
	if t == nil {
		var bound bool
		err := tx.QueryRowContext(ctx, `SELECT EXISTS(SELECT 1 FROM control_v1_pause_receipts WHERE task_id=?)`, taskID).Scan(&bound)
		if err != nil {
			return nil, err
		}
		if bound {
			return nil, errStepChanged
		}
		return nil, nil
	}
	if old == status || t.FromEpoch < 1 || t.FromEpoch >= 9007199254740991 || t.Revision < 1 || t.Revision > 9007199254740991 ||
		!validDigest(t.ClaimRef) || !stopIncarnation.MatchString(t.Nonce) {
		return nil, errStepChanged
	}
	epoch, err := claimReceiptTx(ctx, tx, r, id, taskID, false)
	if err != nil {
		return nil, err
	}
	if epoch != t.FromEpoch+1 {
		return nil, errStepChanged
	}
	proof := digest("mika/pause/receipt/v1\n" + t.ClaimRef + "\n" + status + "\n" + strconv.FormatInt(t.FromEpoch, 10) + "\n" + strconv.FormatInt(t.Revision, 10) + "\n" + t.Nonce)
	result, err := tx.ExecContext(ctx, `UPDATE control_v1_pause_receipts SET epoch=?,revision=?,status=?,proof=?
        WHERE task_id=? AND claim_ref=? AND epoch=? AND revision<? AND status=?`,
		epoch, t.Revision, status, proof, taskID, t.ClaimRef, t.FromEpoch, t.Revision, old)
	if err != nil {
		return nil, err
	}
	n, err := result.RowsAffected()
	if err != nil {
		return nil, err
	}
	if n != 1 {
		return nil, errStepChanged
	}
	return &pauseAck{Epoch: epoch, Revision: t.Revision, Proof: proof}, nil
}

// Omitting an unavailable ACK keeps STOP/status usable but never proves
// a resume. The same transaction supplies both the status and its receipt.
func readPauseAckTx(ctx context.Context, tx *sql.Tx, r *http.Request, id controlIdentity, task controlTask) *pauseAck {
	if !asksPauseReceipt(r, id) || (task.Status != stateRunning && task.Status != stateHuman) {
		return nil
	}
	var a pauseAck
	err := tx.QueryRowContext(ctx, `SELECT epoch,revision,proof FROM control_v1_pause_receipts
        WHERE task_id=? AND status=? AND revision>0`, task.ID, task.Status).Scan(&a.Epoch, &a.Revision, &a.Proof)
	if err != nil || !validDigest(a.Proof) {
		return nil
	}
	epoch, err := claimReceiptTx(ctx, tx, r, id, task.ID, false)
	if err != nil || epoch != a.Epoch {
		return nil
	}
	return &a
}
