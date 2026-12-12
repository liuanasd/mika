package main

import (
	"context"
	"database/sql"
	"encoding/json"
	"errors"
	"net/http"
)

// Private to one Relay turn. V1 has a server-side claim, not an attested
// handset boot/lease epoch. Never serialize these fields to the model or app.
type stepScope struct {
	bodyHash, requestHash           string
	claimedAt, deadline, stateEpoch int64
	count                           int
	generalRead, humanRead          bool
	legacyAnswer                    bool
}

var (
	errStepIdentity = errors.New("step credential no longer bound")
	errStepChanged  = errors.New("step no longer current")
	errStepExpired  = errors.New("step claim expired")
)

func stepScopeError(err error) (int, string) {
	switch {
	case errors.Is(err, errStepIdentity):
		return http.StatusUnauthorized, "AUTHENTICATION_REQUIRED"
	case errors.Is(err, errStepChanged):
		return http.StatusConflict, "TASK_NOT_RUNNING"
	case errors.Is(err, errStepExpired):
		return http.StatusConflict, "TASK_DURATION_EXCEEDED"
	case errors.Is(err, errObservedMismatch):
		return http.StatusConflict, "OBSERVED_PROPOSAL_NOT_CONFIRMED"
	default:
		return http.StatusServiceUnavailable, "CONTROL_STORAGE_UNAVAILABLE"
	}
}

// Recompute from authoritative rows. Only the final scoped digest is stored
// in control_steps.request_hash. A body-only legacy cache cannot prove scope.
func (c *controlPlane) stepScopeTx(ctx context.Context, tx *sql.Tx, r *http.Request, id controlIdentity, taskID, bodyHash string, deadline int64) (stepScope, error) {
	s := stepScope{bodyHash: bodyHash, deadline: deadline}
	epoch, err := claimReceiptTx(ctx, tx, r, id, taskID, false)
	if err != nil {
		return s, err
	}
	s.stateEpoch = epoch
	var claim, workflow, taskHash, key, pkg, mode, forbids, signer string
	var version int
	err = tx.QueryRowContext(ctx, `SELECT COALESCE(t.claim_id,''),t.claimed_at,t.workflow_id,t.workflow_version,t.request_hash,t.step_count,
		COALESCE(g.task_key,''),COALESCE(g.app_package,''),COALESCE(g.action,''),COALESCE(g.forbid_json,''),
		COALESCE(g.resume_read,0),COALESCE(h.resume_observe_pending,0)
		FROM control_tasks t LEFT JOIN control_general_routes g ON g.task_id=t.id
		LEFT JOIN control_human_holds h ON h.task_id=t.id
		WHERE t.id=? AND t.device_id=? AND t.tenant_id=? AND t.status=? AND t.claimed_at IS NOT NULL
		AND (h.task_id IS NULL OR (h.resolved_at IS NOT NULL AND h.circuit_broken=0))
		AND (t.workflow_id<>? OR (g.task_id IS NOT NULL AND g.anchor=''))`,
		taskID, id.id, id.tenant, stateRunning, generalID).
		Scan(&claim, &s.claimedAt, &workflow, &version, &taskHash, &s.count, &key, &pkg, &mode, &forbids, &s.generalRead, &s.humanRead)
	if errors.Is(err, sql.ErrNoRows) {
		return s, errStepChanged
	}
	if err != nil {
		return s, err
	}
	if !workflowIDPattern.MatchString(claim) || (s.generalRead && workflow != generalID) {
		return s, errStepChanged
	}
	if now := c.now().Unix(); now < s.claimedAt || now >= deadline {
		return s, errStepExpired
	}
	if mode == scopedGeneralProfile {
		signer, err = scopedTaskSigner(ctx, tx, taskID, pkg)
		if errors.Is(err, errGeneralAction) {
			return s, errStepChanged
		}
		if err != nil {
			return s, err
		}
	}
	wire, err := json.Marshal([]any{"step-scope-v1", id.tenant, id.id, digest(bearer(r)),
		digest(r.Header.Get("X-Mika-Device-Fingerprint")), taskID, claim, s.claimedAt,
		workflow, version, taskHash, key, pkg, mode, forbids, signer, s.stateEpoch, bodyHash})
	if err != nil {
		return s, err
	}
	s.requestHash = digest(string(wire))
	return s, nil
}

// The credential, claim, grant, fences and exact latest step share one DB
// snapshot. Recheck after inference and again before releasing a stored result.
func (c *controlPlane) checkStepTx(ctx context.Context, tx *sql.Tx, r *http.Request, id controlIdentity, in stepInput, want stepScope, finished bool) error {
	bound, err := liveControlDeviceBinding(ctx, tx, r, id)
	if err != nil {
		return err
	}
	if !bound {
		return errStepIdentity
	}
	got, err := c.stepScopeTx(ctx, tx, r, id, in.TaskID, want.bodyHash, want.deadline)
	if err != nil {
		return err
	}
	if got.requestHash != want.requestHash || got.count != want.count || got.generalRead || got.humanRead != want.humanRead {
		return errStepChanged
	}
	var current bool
	err = tx.QueryRowContext(ctx, `SELECT EXISTS(SELECT 1 FROM control_steps
		WHERE task_id=? AND step_id=? AND request_hash=? AND finished=?
		AND (finished=0 OR length(response)>0)
		AND rowid=(SELECT MAX(rowid) FROM control_steps WHERE task_id=?))`,
		in.TaskID, in.StepID, want.requestHash, finished, in.TaskID).Scan(&current)
	if err != nil {
		return err
	}
	if !current {
		return errStepChanged
	}
	return nil
}

// Proposal persistence cannot get a separate, weaker authorization window.
// In particular both current and cached responses use this same final gate.
func (c *controlPlane) releaseStep(ctx context.Context, r *http.Request, id controlIdentity, in stepInput, want stepScope, proposal generalResultProposal, isProposal, isFinal bool) error {
	tx, err := c.store.db.BeginTx(ctx, nil)
	if err != nil {
		return err
	}
	defer tx.Rollback()
	if err = c.checkStepTx(ctx, tx, r, id, in, want, true); err != nil {
		return err
	}
	if want.legacyAnswer {
		if isProposal || isFinal {
			return errObservedMismatch
		}
		if err = recordLegacyIssueTx(ctx, tx, in, want.stateEpoch); err != nil {
			return err
		}
	} else if isFinal {
		if isProposal {
			return errObservedMismatch
		}
		if err = recordObservedIssueTx(ctx, tx, c.store, in, want.stateEpoch); err != nil {
			return err
		}
	} else if isProposal {
		if err = recordGeneralResultProposalTx(ctx, tx, c.store, in.TaskID, in.StepID, settingsPkg, proposal.resource, digest(proposal.value)); err != nil {
			return err
		}
	}
	return tx.Commit()
}
