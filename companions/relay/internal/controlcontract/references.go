package controlcontract

import (
	"crypto/sha256"
	"encoding/hex"
	"regexp"
	"sort"
	"strconv"
	"strings"
)

const RefsCapability = "refs_v1"
const EmptyPrefix = "0000000000000000000000000000000000000000000000000000000000000000"

var refVerbs = []string{"OBSERVE", "OPEN_APP", "SEMANTIC_CLICK", "SCROLL", "BACK"}
var packagePattern = regexp.MustCompile(`^[A-Za-z][A-Za-z0-9_]*(\.[A-Za-z][A-Za-z0-9_]*)+$`)

func refSHA(s string) string    { h := sha256.Sum256([]byte(s)); return hex.EncodeToString(h[:]) }
func validCounter(n int64) bool { return n >= 1 && n <= MaxCounter }

type Peer string

const (
	DevicePeer Peer = "DEVICE"
	CloudPeer  Peer = "CLOUD"
)

func AllowsDirection(kind WireKind, sender Peer, refsSelected bool) bool {
	if sender != DevicePeer && sender != CloudPeer {
		return false
	}
	switch kind {
	case Hello, HelloAck, WireError:
		return true
	case LeaseRequest, CommandAck, ActionReceipt:
		return sender == DevicePeer
	case LeaseGrant, Command:
		return sender == CloudPeer
	case ObservationRef:
		return refsSelected && sender == DevicePeer
	case StepProposal, RevisionRef, EventAck:
		return refsSelected && sender == CloudPeer
	}
	return false
}
func SelectRefs(localOffered, peerOffered []string) bool {
	return contains(localOffered, RefsCapability) && contains(peerOffered, RefsCapability)
}

type Profile string

const (
	BaseOnly     Profile = "BASE_ONLY"
	RefsSelected Profile = "REFS_SELECTED"
	Incompatible Profile = "INCOMPATIBLE"
)

// Both HELLOs must have passed wire validation; ACK must equal the selected set.
func NegotiateProfile(localOffered, localRequired, peerOffered, peerRequired []string) Profile {
	selected := RequiredCapabilities()
	if SelectRefs(localOffered, peerOffered) {
		selected = append(selected, RefsCapability)
	}
	for _, v := range selected {
		if !contains(localOffered, v) || !contains(peerOffered, v) {
			return Incompatible
		}
	}
	for _, required := range [][]string{localRequired, peerRequired} {
		for _, v := range required {
			if !contains(selected, v) {
				return Incompatible
			}
		}
	}
	if contains(selected, RefsCapability) {
		return RefsSelected
	}
	return BaseOnly
}

type ScopeManifest struct {
	TenantID, DeviceID, TaskID           string
	TaskRevision, AuthEpoch, PolicyEpoch int64
	AcceptanceDigest                     string
	Packages, AllowedVerbs               []string
}

func uniqueSorted(xs []string, valid func(string) bool, max int) (string, bool) {
	if len(xs) < 1 || len(xs) > max {
		return "", false
	}
	out := append([]string(nil), xs...)
	sort.Strings(out)
	for i, x := range out {
		if !valid(x) || (i > 0 && out[i-1] == x) {
			return "", false
		}
	}
	return strings.Join(out, ","), true
}

// For an already authorized manifest. A digest is not an execution permit.
func ScopeDigest(m ScopeManifest) (string, bool) {
	for _, id := range []string{m.TenantID, m.DeviceID, m.TaskID} {
		if !idPattern.MatchString(id) {
			return "", false
		}
	}
	if m.TenantID == "default" || m.TenantID == "global" || !validCounter(m.TaskRevision) || !validCounter(m.AuthEpoch) || !validCounter(m.PolicyEpoch) || !digestPattern.MatchString(m.AcceptanceDigest) {
		return "", false
	}
	p, ok := uniqueSorted(m.Packages, func(s string) bool { return len(s) <= 96 && packagePattern.MatchString(s) }, 32)
	if !ok {
		return "", false
	}
	v, ok := uniqueSorted(m.AllowedVerbs, func(s string) bool { return contains(refVerbs, s) }, len(refVerbs))
	if !ok {
		return "", false
	}
	return refSHA(strings.Join([]string{"mika-scope-v1", m.TenantID, m.DeviceID, m.TaskID, strconv.FormatInt(m.TaskRevision, 10), strconv.FormatInt(m.AuthEpoch, 10), strconv.FormatInt(m.PolicyEpoch, 10), m.AcceptanceDigest, p, v}, "\n")), true
}

type Cursor struct {
	Seq    int64
	Prefix string
}

func (c Cursor) Valid() bool {
	return c.Seq >= 0 && c.Seq <= MaxCounter && digestPattern.MatchString(c.Prefix) && ((c.Seq == 0) == (c.Prefix == EmptyPrefix))
}

type EventDecision string

const (
	EventNext      EventDecision = "NEXT"
	EventDuplicate EventDecision = "DUPLICATE"
	EventGap       EventDecision = "GAP"
	EventConflict  EventDecision = "CONFLICT"
	EventLookup    EventDecision = "LOOKUP_REQUIRED"
	EventInvalid   EventDecision = "INVALID"
)

// storedHash is a trusted durable lookup, never an incoming claim.
func ClassifyEvent(c Cursor, seq int64, eventHash string, storedHash *string) EventDecision {
	if !c.Valid() || !validCounter(seq) || !digestPattern.MatchString(eventHash) || (storedHash != nil && !digestPattern.MatchString(*storedHash)) {
		return EventInvalid
	}
	if seq <= c.Seq {
		if storedHash == nil {
			return EventLookup
		}
		if *storedHash == eventHash {
			return EventDuplicate
		}
		return EventConflict
	}
	if storedHash != nil {
		return EventConflict
	}
	if seq == c.Seq+1 {
		return EventNext
	}
	return EventGap
}
func NextPrefix(c Cursor, seq int64, eventHash string) (Cursor, bool) {
	if ClassifyEvent(c, seq, eventHash, nil) != EventNext {
		return Cursor{}, false
	}
	return Cursor{seq, refSHA("mika-event-v1\n" + c.Prefix + "\n" + strconv.FormatInt(seq, 10) + "\n" + eventHash)}, true
}

// expectedPrefix comes from the sender's durable prefix at ack.Seq.
func AcceptsAck(prior Cursor, sentThrough int64, ack Cursor, expectedPrefix string) bool {
	return prior.Valid() && ack.Valid() && sentThrough >= prior.Seq && sentThrough <= MaxCounter && ack.Seq >= prior.Seq && ack.Seq <= sentThrough && digestPattern.MatchString(expectedPrefix) && ack.Prefix == expectedPrefix && (ack.Seq != prior.Seq || ack.Prefix == prior.Prefix)
}
