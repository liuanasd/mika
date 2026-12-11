// Package controlcontract is an isolated ICD candidate; a match is not an execution permit.
package controlcontract

import "regexp"

const Major = 2
const Minor = 0
const MaxCounter int64 = 9_007_199_254_740_991
const MaxLeaseMS int64 = 30_000

var idPattern = regexp.MustCompile(`^[A-Za-z0-9][A-Za-z0-9._:-]{0,95}$`)
var digestPattern = regexp.MustCompile(`^[0-9a-f]{64}$`)

func RequiredCapabilities() []string { return []string{"fence_v1", "stop_v1", "unknown_v1"} }

type Fence struct {
	TenantID, DeviceID, TaskID, BootID                                        string
	ServiceEpoch, LeaseEpoch, TaskRevision, AuthEpoch, StopEpoch, PolicyEpoch int64
	InferenceEpoch, PrivacyEpoch                                              int64
	ObservationID, ScopeDigest                                                string
}

func (f Fence) Valid() bool {
	for _, id := range []string{f.TenantID, f.DeviceID, f.TaskID, f.BootID, f.ObservationID} {
		if !idPattern.MatchString(id) {
			return false
		}
	}
	if f.TenantID == "global" || f.TenantID == "default" || !digestPattern.MatchString(f.ScopeDigest) {
		return false
	}
	for _, n := range []int64{f.ServiceEpoch, f.LeaseEpoch, f.TaskRevision, f.AuthEpoch, f.StopEpoch, f.PolicyEpoch, f.InferenceEpoch, f.PrivacyEpoch} {
		if n < 1 || n > MaxCounter {
			return false
		}
	}
	return true
}

type Stop string

const (
	Open          Stop = "OPEN"
	StopRequested Stop = "STOP_REQUESTED"
	StopFenced    Stop = "STOP_FENCED"
	StopConfirmed Stop = "STOP_CONFIRMED"
)

type Phase string

const (
	Queued             Phase = "QUEUED"
	Running            Phase = "RUNNING"
	WaitControl        Phase = "WAIT_CONTROL"
	WaitModel          Phase = "WAIT_MODEL"
	WaitUnlock         Phase = "WAIT_UNLOCK"
	WaitCaptureConsent Phase = "WAIT_CAPTURE_CONSENT"
	WaitUser           Phase = "WAIT_USER"
	WaitPermission     Phase = "WAIT_PERMISSION"
	WaitReconcile      Phase = "WAIT_RECONCILE"
	BlockedPlatform    Phase = "BLOCKED_PLATFORM"
	Succeeded          Phase = "SUCCEEDED"
	Failed             Phase = "FAILED"
	Cancelled          Phase = "CANCELLED"
)

type Device string

const (
	Idle       Device = "IDLE"
	AIOwned    Device = "AI_OWNED"
	HumanOwned Device = "HUMAN_OWNED"
	Fenced     Device = "FENCED"
	Offline    Device = "OFFLINE"
)

type Check string

const (
	MatchOnly         Check = "MATCH_ONLY"
	InvalidInput      Check = "INVALID_INPUT"
	ErrVersion        Check = "E_VERSION"
	ErrStaleFence     Check = "E_STALE_FENCE"
	ErrStopped        Check = "E_STOPPED"
	ErrControlOffline Check = "E_CONTROL_OFFLINE"
	ErrLease          Check = "E_LEASE"
	ErrNotRunning     Check = "E_NOT_RUNNING"
	ErrDeviceControl  Check = "E_DEVICE_CONTROL"
	ErrActionPending  Check = "E_ACTION_PENDING"
)

type LocalState struct {
	Fence                                Fence
	Compatible                           bool
	Stop                                 Stop
	Phase                                Phase
	Device                               Device
	ControlLive, UnresolvedAction        bool
	NowElapsedMS, LeaseDeadlineElapsedMS int64
}

func contains(xs []string, x string) bool {
	for _, v := range xs {
		if v == x {
			return true
		}
	}
	return false
}

func Compatible(major, minMinor, maxMinor int, offered, required []string) bool {
	if major != Major || minMinor < 0 || minMinor > Minor || maxMinor < Minor || maxMinor > 65535 {
		return false
	}
	supported := RequiredCapabilities()
	for _, v := range supported {
		if !contains(offered, v) {
			return false
		}
	}
	for _, v := range required {
		if !contains(offered, v) || !contains(supported, v) {
			return false
		}
	}
	return true
}

func ConservativeDeadline(sentElapsedMS, ttlMS int64) (int64, bool) {
	if ttlMS < 1 || ttlMS > MaxLeaseMS || sentElapsedMS < 0 || sentElapsedMS > MaxCounter-ttlMS {
		return 0, false
	}
	return sentElapsedMS + ttlMS, true
}

// CheckPreflight only compares trusted local state with a proposal BEFORE preparing a new action.
func CheckPreflight(s LocalState, p Fence) Check {
	switch {
	case !s.Fence.Valid() || !p.Valid() || s.NowElapsedMS < 0 || s.NowElapsedMS > MaxCounter || s.LeaseDeadlineElapsedMS < 1 || s.LeaseDeadlineElapsedMS > MaxCounter:
		return InvalidInput
	case !s.Compatible:
		return ErrVersion
	case s.Fence != p:
		return ErrStaleFence
	case s.Stop != Open:
		return ErrStopped
	case !s.ControlLive:
		return ErrControlOffline
	case s.NowElapsedMS >= s.LeaseDeadlineElapsedMS:
		return ErrLease
	case s.Phase != Running:
		return ErrNotRunning
	case s.Device != AIOwned:
		return ErrDeviceControl
	case s.UnresolvedAction:
		return ErrActionPending
	default:
		return MatchOnly
	}
}

func CanAdvanceStop(from, to Stop, fenceRecorded, allInFlightClassified bool) bool {
	switch from {
	case Open:
		return to == StopRequested
	case StopRequested:
		return to == StopFenced && fenceRecorded
	case StopFenced:
		return to == StopConfirmed && fenceRecorded && allInFlightClassified
	default:
		return false
	}
}

type Action string

const (
	Prepared           Action = "PREPARED"
	PossiblyDispatched Action = "POSSIBLY_DISPATCHED"
	Unknown            Action = "UNKNOWN"
	NotDispatched      Action = "NOT_DISPATCHED"
	VerifiedEffect     Action = "VERIFIED_EFFECT"
	VerifiedNoEffect   Action = "VERIFIED_NO_EFFECT"
)

type Proof string

const (
	DurableDispatchMarker Proof = "DURABLE_DISPATCH_MARKER"
	ProvenNotDispatched   Proof = "PROVEN_NOT_DISPATCHED"
	Unclassified          Proof = "UNCLASSIFIED"
	EvidenceEffect        Proof = "EVIDENCE_EFFECT"
	EvidenceNoEffect      Proof = "EVIDENCE_NO_EFFECT"
)

func CanAdvanceAction(from, to Action, proof Proof) bool {
	switch from {
	case Prepared:
		return (to == PossiblyDispatched && proof == DurableDispatchMarker) || (to == NotDispatched && proof == ProvenNotDispatched)
	case PossiblyDispatched, Unknown:
		return (from == PossiblyDispatched && to == Unknown && proof == Unclassified) || (to == VerifiedEffect && proof == EvidenceEffect) || (to == VerifiedNoEffect && proof == EvidenceNoEffect)
	default:
		return false
	}
}
