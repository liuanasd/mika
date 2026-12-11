package controlcontract

// Restricted ASCII JSON profile. Accepted wire shape is not authentication or authorization.
import (
	"bytes"
	"crypto/sha256"
	"encoding/hex"
	"encoding/json"
	"io"
	"reflect"
	"regexp"
	"strconv"
)

const MaxWireBytes = 16384

type WireKind string

const (
	Hello          WireKind = "HELLO"
	HelloAck       WireKind = "HELLO_ACK"
	LeaseRequest   WireKind = "LEASE_REQUEST"
	LeaseGrant     WireKind = "LEASE_GRANT"
	Command        WireKind = "COMMAND"
	CommandAck     WireKind = "COMMAND_ACK"
	ActionReceipt  WireKind = "ACTION_RECEIPT"
	WireError      WireKind = "ERROR"
	ObservationRef WireKind = "OBSERVATION_REF"
	StepProposal   WireKind = "STEP_PROPOSAL"
	RevisionRef    WireKind = "REVISION_REF"
	EventAck       WireKind = "EVENT_ACK"
)

type WireCode string

const (
	WireSize       WireCode = "E_WIRE_SIZE"
	WireSyntax     WireCode = "E_WIRE_SYNTAX"
	WireSchema     WireCode = "E_WIRE_SCHEMA"
	WireVersion    WireCode = "E_VERSION"
	WireCapability WireCode = "E_CAPABILITY"
)

var wireCodes = []string{"E_WIRE_SIZE", "E_WIRE_SYNTAX", "E_WIRE_SCHEMA", "E_VERSION", "E_CAPABILITY", "E_AUTH", "E_SCOPE",
	"E_STALE_FENCE", "E_STOPPED", "E_CONTROL_OFFLINE", "E_LEASE", "E_NOT_RUNNING", "E_DEVICE_CONTROL", "E_ACTION_PENDING",
	"E_ACTION_UNKNOWN", "E_REPLAY_CONFLICT", "E_PRIVACY_BLOCKED", "E_PERMISSION_LOST", "E_STORAGE_UNAVAILABLE",
	"E_RATE_LIMITED", "E_WAIT_MODEL", "E_BLOCKED_PLATFORM", "E_WAIT_UNLOCK", "E_WAIT_CAPTURE_CONSENT"}

type WireEnvelope struct {
	Kind                              WireKind
	MessageID, Canonical, ContentHash string
}

// A non-empty error code means no envelope. No untrusted content is included in errors.
func DecodeWire(raw []byte) (WireEnvelope, WireCode) {
	if len(raw) == 0 || len(raw) > MaxWireBytes {
		return WireEnvelope{}, WireSize
	}
	for _, b := range raw {
		if (b < 32 || b > 126) && b != 9 && b != 10 && b != 13 || b == 92 {
			return WireEnvelope{}, WireSyntax
		}
	}
	d := json.NewDecoder(bytes.NewReader(raw))
	d.UseNumber()
	v, ok := wireValue(d, 0)
	if !ok {
		return WireEnvelope{}, WireSyntax
	}
	if _, err := d.Token(); err != io.EOF {
		return WireEnvelope{}, WireSyntax
	}
	root, ok := v.(map[string]any)
	if !ok || !exact(root, "protocol_major", "protocol_minor", "kind", "message_id", "payload") {
		return WireEnvelope{}, WireSchema
	}
	major, mok := number(root, "protocol_major", 0, 65535)
	minor, nok := number(root, "protocol_minor", 0, 65535)
	if !mok || !nok {
		return WireEnvelope{}, WireSchema
	}
	if major != Major || minor != Minor {
		return WireEnvelope{}, WireVersion
	}
	kind, ok := root["kind"].(string)
	if !ok || !idField(root, "message_id") {
		return WireEnvelope{}, WireSchema
	}
	p, ok := root["payload"].(map[string]any)
	if !ok {
		return WireEnvelope{}, WireSchema
	}
	if code := validateWire(WireKind(kind), p); code != "" {
		return WireEnvelope{}, code
	}
	canonical, err := json.Marshal(root)
	if err != nil {
		return WireEnvelope{}, WireSchema
	}
	h := sha256.Sum256(canonical)
	return WireEnvelope{WireKind(kind), root["message_id"].(string), string(canonical), hex.EncodeToString(h[:])}, ""
}

// MatchesProposal checks reference equality only. Inputs must be authenticated/trusted records;
// targetPackage must be resolved by the trusted local locator, not the model.
func MatchesProposal(proposal, observation, revision []byte, manifest ScopeManifest, targetPackage string) bool {
	payload := func(raw []byte, kind WireKind) map[string]any {
		e, code := DecodeWire(raw)
		if code != "" || e.Kind != kind {
			return nil
		}
		d := json.NewDecoder(bytes.NewReader([]byte(e.Canonical)))
		d.UseNumber()
		v, ok := wireValue(d, 0)
		if !ok {
			return nil
		}
		return v.(map[string]any)["payload"].(map[string]any)
	}
	p, o, r := payload(proposal, StepProposal), payload(observation, ObservationRef), payload(revision, RevisionRef)
	if p == nil || o == nil || r == nil {
		return false
	}
	f := p["fence"].(map[string]any)
	rs := r["scope"].(map[string]any)
	digest, ok := ScopeDigest(manifest)
	if !ok {
		return false
	}
	if !reflect.DeepEqual(f, o["fence"]) || p["geometry_revision"] != o["geometry_revision"] || p["observation_digest"] != o["observation_digest"] || p["revision_digest"] != r["revision_digest"] {
		return false
	}
	for _, k := range scopeKeys {
		if k != "lease_epoch" && f[k] != rs[k] {
			return false
		}
	}
	if rs["lease_epoch"] != int64(0) && rs["lease_epoch"] != f["lease_epoch"] {
		return false
	}
	return f["scope_digest"] == digest && f["tenant_id"] == manifest.TenantID && f["device_id"] == manifest.DeviceID && f["task_id"] == manifest.TaskID && f["task_revision"] == manifest.TaskRevision && f["auth_epoch"] == manifest.AuthEpoch && f["policy_epoch"] == manifest.PolicyEpoch && r["acceptance_digest"] == manifest.AcceptanceDigest && contains(manifest.AllowedVerbs, p["verb"].(string)) && contains(manifest.Packages, targetPackage)
}

var unsignedNumber = regexp.MustCompile(`^(0|[1-9][0-9]*)$`)

func wireValue(d *json.Decoder, depth int) (any, bool) {
	if depth > 5 {
		return nil, false
	}
	t, e := d.Token()
	if e != nil {
		return nil, false
	}
	switch x := t.(type) {
	case json.Delim:
		switch x {
		case '{':
			m := map[string]any{}
			for d.More() {
				if len(m) >= 32 {
					return nil, false
				}
				k, e := d.Token()
				s, ok := k.(string)
				if e != nil || !ok || len(s) > 96 {
					return nil, false
				}
				if _, exists := m[s]; exists {
					return nil, false
				}
				v, ok := wireValue(d, depth+1)
				if !ok {
					return nil, false
				}
				m[s] = v
			}
			end, e := d.Token()
			return m, e == nil && end == json.Delim('}')
		case '[':
			a := []any{}
			for d.More() {
				if len(a) >= 32 {
					return nil, false
				}
				v, ok := wireValue(d, depth+1)
				if !ok {
					return nil, false
				}
				a = append(a, v)
			}
			end, e := d.Token()
			return a, e == nil && end == json.Delim(']')
		}
	case string:
		if len(x) <= 96 {
			return x, true
		}
	case json.Number:
		if unsignedNumber.MatchString(string(x)) {
			n, e := strconv.ParseInt(string(x), 10, 64)
			if e == nil && n <= MaxCounter {
				return n, true
			}
		}
	}
	return nil, false
}
func exact(m map[string]any, keys ...string) bool {
	if len(m) != len(keys) {
		return false
	}
	for _, k := range keys {
		if _, ok := m[k]; !ok {
			return false
		}
	}
	return true
}
func number(m map[string]any, k string, min, max int64) (int64, bool) {
	n, ok := m[k].(int64)
	return n, ok && n >= min && n <= max
}
func counter(m map[string]any, k string) bool { _, ok := number(m, k, 1, MaxCounter); return ok }
func idField(m map[string]any, k string) bool {
	s, ok := m[k].(string)
	return ok && idPattern.MatchString(s)
}
func hashField(m map[string]any, k string) bool {
	s, ok := m[k].(string)
	return ok && digestPattern.MatchString(s)
}
func one(m map[string]any, k string, allowed ...string) (string, bool) {
	s, ok := m[k].(string)
	return s, ok && contains(allowed, s)
}

var capPattern = regexp.MustCompile(`^[a-z][a-z0-9_]{0,63}$`)

func caps(m map[string]any, k string) ([]string, bool) {
	a, ok := m[k].([]any)
	if !ok || len(a) > 32 {
		return nil, false
	}
	out := []string{}
	for _, v := range a {
		s, ok := v.(string)
		if !ok || !capPattern.MatchString(s) || contains(out, s) {
			return nil, false
		}
		out = append(out, s)
	}
	return out, true
}

var scopeKeys = []string{"tenant_id", "device_id", "task_id", "boot_id", "service_epoch", "lease_epoch", "task_revision", "auth_epoch", "stop_epoch"}
var commands = []string{"STOP", "PAUSE", "REVISE", "RESUME"}

func scope(m map[string]any, claim, allowZero bool) bool {
	if !exact(m, scopeKeys...) {
		return false
	}
	for _, k := range []string{"tenant_id", "device_id", "task_id", "boot_id"} {
		if !idField(m, k) {
			return false
		}
	}
	if m["tenant_id"] == "default" || m["tenant_id"] == "global" {
		return false
	}
	for _, k := range []string{"service_epoch", "task_revision", "auth_epoch", "stop_epoch"} {
		if !counter(m, k) {
			return false
		}
	}
	if claim {
		_, ok := number(m, "lease_epoch", 0, 0)
		return ok
	}
	if allowZero {
		_, ok := number(m, "lease_epoch", 0, MaxCounter)
		return ok
	}
	return counter(m, "lease_epoch")
}
func scopeField(p map[string]any, claim, allowZero bool) bool {
	m, ok := p["scope"].(map[string]any)
	return ok && scope(m, claim, allowZero)
}
func fenceField(p map[string]any) bool {
	f, ok := p["fence"].(map[string]any)
	return ok && validFenceMap(f)
}
func validFenceMap(f map[string]any) bool {
	s := map[string]any{}
	fk := append(append([]string{}, scopeKeys...), "policy_epoch", "inference_epoch", "privacy_epoch", "observation_id", "scope_digest")
	if !exact(f, fk...) {
		return false
	}
	for _, k := range scopeKeys {
		s[k] = f[k]
	}
	return scope(s, false, false) && counter(f, "policy_epoch") && counter(f, "inference_epoch") && counter(f, "privacy_epoch") && idField(f, "observation_id") && hashField(f, "scope_digest")
}
func validateWire(kind WireKind, p map[string]any) WireCode {
	switch kind {
	case Hello:
		if !exact(p, "boot_id", "min_minor", "max_minor", "offered", "required") || !idField(p, "boot_id") {
			return WireSchema
		}
		min, m := number(p, "min_minor", 0, 65535)
		max, n := number(p, "max_minor", 0, 65535)
		o, a := caps(p, "offered")
		r, b := caps(p, "required")
		if !m || !n || !a || !b {
			return WireSchema
		}
		if min > max || min > Minor || max < Minor {
			return WireVersion
		}
		baseRequired := []string{}
		for _, v := range r {
			if !contains(o, v) {
				return WireCapability
			}
			if v != RefsCapability {
				baseRequired = append(baseRequired, v)
			}
		}
		if !Compatible(Major, int(min), int(max), o, baseRequired) {
			return WireCapability
		}
	case HelloAck:
		if !exact(p, "hello_id", "hello_digest", "selected", "boot_id") || !idField(p, "hello_id") || !hashField(p, "hello_digest") || !idField(p, "boot_id") {
			return WireSchema
		}
		s, ok := caps(p, "selected")
		if !ok {
			return WireSchema
		}
		base := RequiredCapabilities()
		if len(s) != len(base) && !(len(s) == len(base)+1 && contains(s, RefsCapability)) {
			return WireCapability
		}
		for _, v := range base {
			if !contains(s, v) {
				return WireCapability
			}
		}
	case LeaseRequest:
		mode, ok := one(p, "mode", "CLAIM", "RENEW")
		if !ok || !exact(p, "scope", "mode") || !scopeField(p, mode == "CLAIM", false) {
			return WireSchema
		}
	case LeaseGrant:
		_, ok := number(p, "ttl_ms", 1, MaxLeaseMS)
		if !ok || !exact(p, "scope", "request_id", "request_digest", "ttl_ms") || !scopeField(p, false, false) || !idField(p, "request_id") || !hashField(p, "request_digest") {
			return WireSchema
		}
	case Command:
		command, ok := one(p, "command", commands...)
		if !ok || !scopeField(p, false, true) {
			return WireSchema
		}
		keys := []string{"scope", "command"}
		if command == "STOP" || command == "REVISE" {
			keys = append(keys, "change_to")
			s := p["scope"].(map[string]any)
			field := "stop_epoch"
			if command == "REVISE" {
				field = "task_revision"
				keys = append(keys, "revision_ref")
				if !idField(p, "revision_ref") {
					return WireSchema
				}
			}
			prior, _ := number(s, field, 1, MaxCounter)
			next, ok := number(p, "change_to", 1, MaxCounter)
			if !ok || next <= prior {
				return WireSchema
			}
		}
		if !exact(p, keys...) {
			return WireSchema
		}
	case CommandAck:
		command, ok := one(p, "command", commands...)
		if !ok || !exact(p, "scope", "command", "command_id", "command_digest", "device_seq", "stage") || !scopeField(p, false, true) || !idField(p, "command_id") || !hashField(p, "command_digest") || !counter(p, "device_seq") {
			return WireSchema
		}
		stages := []string{"RECEIVED_DURABLE", "APPLIED"}
		if command == "STOP" {
			stages = []string{"RECEIVED_DURABLE", "FENCED", "CONFIRMED"}
		}
		if _, ok := one(p, "stage", stages...); !ok {
			return WireSchema
		}
	case ActionReceipt:
		state, ok := one(p, "state", string(Prepared), string(PossiblyDispatched), string(Unknown), string(NotDispatched), string(VerifiedEffect), string(VerifiedNoEffect))
		if !ok {
			return WireSchema
		}
		keys := []string{"fence", "action_id", "device_seq", "state", "record_ref"}
		if state == string(NotDispatched) || state == string(VerifiedEffect) || state == string(VerifiedNoEffect) {
			keys = append(keys, "evidence_ref")
			if !idField(p, "evidence_ref") {
				return WireSchema
			}
		}
		f, ok := p["fence"].(map[string]any)
		if !ok || !exact(p, keys...) || !idField(p, "action_id") || !counter(p, "device_seq") || !idField(p, "record_ref") {
			return WireSchema
		}
		if !validFenceMap(f) {
			return WireSchema
		}
	case ObservationRef:
		if !exact(p, "fence", "geometry_revision", "record_ref", "observation_digest") || !fenceField(p) || !counter(p, "geometry_revision") || !idField(p, "record_ref") || !hashField(p, "observation_digest") {
			return WireSchema
		}
	case StepProposal:
		if !exact(p, "fence", "geometry_revision", "step_id", "proposal_id", "observation_digest", "revision_digest", "verb", "target_ref") || !fenceField(p) || !counter(p, "geometry_revision") || !idField(p, "step_id") || !idField(p, "proposal_id") || !hashField(p, "observation_digest") || !hashField(p, "revision_digest") || !idField(p, "target_ref") {
			return WireSchema
		}
		if _, ok := one(p, "verb", refVerbs...); !ok {
			return WireSchema
		}
	case RevisionRef:
		if !exact(p, "scope", "revision_ref", "revision_digest", "acceptance_digest") || !scopeField(p, false, true) || !idField(p, "revision_ref") || !hashField(p, "revision_digest") || !hashField(p, "acceptance_digest") {
			return WireSchema
		}
	case EventAck:
		seq, ok := number(p, "through_seq", 0, MaxCounter)
		if !ok || !exact(p, "tenant_id", "device_id", "boot_id", "service_epoch", "through_seq", "prefix_digest") || !idField(p, "tenant_id") || p["tenant_id"] == "default" || p["tenant_id"] == "global" || !idField(p, "device_id") || !idField(p, "boot_id") || !counter(p, "service_epoch") || !hashField(p, "prefix_digest") || ((seq == 0) != (p["prefix_digest"] == EmptyPrefix)) {
			return WireSchema
		}

	case WireError:
		if !exact(p, "related_id", "code") || !idField(p, "related_id") {
			return WireSchema
		}
		if _, ok := one(p, "code", wireCodes...); !ok {
			return WireSchema
		}
	default:
		return WireSchema
	}
	return ""
}

// Trusted transaction facts only. Never construct these inputs from an incoming envelope.
type PhaseCause string

const (
	Admitted             PhaseCause = "ADMITTED"
	Hold                 PhaseCause = "HOLD"
	UserReadmitted       PhaseCause = "USER_READMITTED"
	ReconcileRequired    PhaseCause = "RECONCILE_REQUIRED"
	ReconciledReadmitted PhaseCause = "RECONCILED_READMITTED"
	CompletionVerified   PhaseCause = "COMPLETION_VERIFIED"
	TerminalFailure      PhaseCause = "TERMINAL_FAILURE"
	PlatformBlocked      PhaseCause = "PLATFORM_BLOCKED"
	StopConfirmedCause   PhaseCause = "STOP_CONFIRMED"
)

func waitPhase(p Phase) bool {
	switch p {
	case WaitControl, WaitModel, WaitUnlock, WaitCaptureConsent, WaitUser, WaitPermission:
		return true
	}
	return false
}
func CanAdvancePhase(from, to Phase, cause PhaseCause, stop Stop, unresolved bool) bool {
	if from == to {
		return false
	}
	switch from {
	case Queued, Running, WaitReconcile, WaitControl, WaitModel, WaitUnlock, WaitCaptureConsent, WaitUser, WaitPermission:
	default:
		return false
	}
	if to == Cancelled {
		return stop == StopConfirmed && cause == StopConfirmedCause
	}
	if stop != Open {
		return false
	}
	if to == WaitReconcile {
		return unresolved && cause == ReconcileRequired
	}
	if unresolved {
		return false
	}
	switch to {
	case Running:
		switch from {
		case WaitReconcile:
			return cause == ReconciledReadmitted
		case WaitUser, WaitPermission:
			return cause == UserReadmitted
		default:
			return (from == Queued || waitPhase(from)) && cause == Admitted
		}
	case Succeeded:
		return from == Running && cause == CompletionVerified
	case Failed:
		return cause == TerminalFailure
	case BlockedPlatform:
		return cause == PlatformBlocked
	}
	return waitPhase(to) && (from == Queued || from == Running) && cause == Hold
}

// CanAdvanceAck checks ordering only; durable facts and command identity are external.
type AckStage string

const (
	AckNone      AckStage = "NONE"
	AckReceived  AckStage = "RECEIVED_DURABLE"
	AckApplied   AckStage = "APPLIED"
	AckFenced    AckStage = "FENCED"
	AckConfirmed AckStage = "CONFIRMED"
)

func CanAdvanceAck(command string, from, to AckStage) bool {
	if !contains(commands, command) {
		return false
	}
	switch from {
	case AckNone:
		return to == AckReceived
	case AckReceived:
		if command == "STOP" {
			return to == AckFenced
		}
		return to == AckApplied
	case AckFenced:
		return command == "STOP" && to == AckConfirmed
	}
	return false
}
