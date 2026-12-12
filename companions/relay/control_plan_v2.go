package main

// Native-plan v2: the authenticated handset owns goal authorization, local
// execution and stop. The Relay cannot send executable programs, credentials,
// component names, URIs, arbitrary text or screen coordinates. A task UUID
// denotes one immutable goal revision; an edit cancels it and starts a new UUID.

import (
	"context"
	"crypto/hmac"
	"crypto/sha256"
	"encoding/hex"
	"encoding/json"
	"errors"
	"net/http"
	"regexp"
	"slices"
	"strconv"
	"strings"
	"time"
	"unicode"
)

const (
	planV2MaxSteps = 15
	planV2Deadline = 5 * time.Minute
	planV2TTL      = 15 * time.Second
	planV2Unknown  = "UNKNOWN"
)

type planV2App struct {
	Package string `json:"package_name"`
	Label   string `json:"label"`
	Signer  string `json:"signing_digest"`
	Version string `json:"version_code"`
}

type planV2Node struct {
	Ref        string `json:"ref"`
	Resource   string `json:"resource_id"`
	Text       string `json:"text"`
	Role       string `json:"role"`
	Clickable  bool   `json:"clickable"`
	Editable   bool   `json:"editable"`
	Scrollable bool   `json:"scrollable"`
}

type planV2Receipt struct {
	ActionID string `json:"action_id"`
	Result   string `json:"result"`
	Reason   string `json:"reason,omitempty"`
	Resource string `json:"target_resource,omitempty"`
}

type planV2Input struct {
	TaskID       string         `json:"task_id"`
	Step         int            `json:"step"`
	Goal         string         `json:"goal"`
	FrameID      string         `json:"frame_id"`
	ResumeOf     string         `json:"resume_of,omitempty"`
	Package      string         `json:"app_package"`
	Version      string         `json:"app_version"`
	Apps         []planV2App    `json:"apps"`
	Controls     []planV2Node   `json:"controls"`
	Capabilities []string       `json:"capabilities"`
	Receipt      *planV2Receipt `json:"receipt,omitempty"`
	Learn        bool           `json:"learning_allowed"`
	Epoch        int64          `json:"learning_epoch"`
	Reuse        bool           `json:"reuse_allowed"`
}

type planV2Action struct {
	Type      string `json:"action_type"`
	Ref       string `json:"target_ref,omitempty"`
	Package   string `json:"package_name,omitempty"`
	Text      string `json:"text,omitempty"`
	Direction string `json:"direction,omitempty"`
	Reason    string `json:"reason,omitempty"`
}

type planV2Output struct {
	TaskID   string           `json:"task_id"`
	Step     int              `json:"step"`
	FrameID  string           `json:"frame_id"`
	ActionID string           `json:"action_id"`
	TTL      int64            `json:"ttl_ms"`
	Learning bool             `json:"learning_allowed"`
	Reuse    bool             `json:"reuse_allowed"`
	Receipts []map[string]any `json:"knowledge_receipts,omitempty"`
	planV2Action
}

// This is also the learning boundary. No prompts, free text, model prose,
// widget labels, input values, account, frame contents or app inventory.
type planV2Trace struct {
	TaskID, TenantID, DeviceID, TaskKey                         string
	EntryPackage, EntryAnchor, EntryVersion, EntrySigningDigest string
	AppPackage, PageAnchor, AppVersion, SigningDigest           string
	State, FailureCode                                          string
	Revision, Unresolved                                        int
	LearningAllowed, ReuseAllowed, Confirmed, Guarded           bool
	LearningEpoch                                               int64
	Steps                                                       []planV2TraceStep
	ExternalSeedEligible                                        bool           `json:",omitempty"`
	Metrics                                                     *planV2Metrics `json:",omitempty"`
}
type planV2TraceStep struct {
	Number                                                                               int
	ActionType, AppPackage, BeforeAnchor, PageAnchor, TargetResource, Result, EvidenceID string
	ExternalSeedRelease                                                                  string `json:",omitempty"`
}

var (
	planV2TaskID      = regexp.MustCompile(`^task_[a-f0-9]{32}$`)
	planV2Frame       = regexp.MustCompile(`^[a-f0-9]{32}$`)
	planV2ActionID    = regexp.MustCompile(`^act_[a-f0-9]{32}$`)
	planV2Ref         = regexp.MustCompile(`^e[0-9]{1,4}$`)
	planV2Role        = regexp.MustCompile(`^[A-Za-z0-9_.$-]{1,96}$`)
	planV2ActionTypes = []string{"open_app", "tap", "scroll", "input_text", "back", "wait", "observe", "finish", "fail"}
	// Defense in depth, not the primary firewall. The client must suppress
	// sensitive surfaces and content *before* submitting any observation.
	planV2Secret    = regexp.MustCompile(`(?i)-----BEGIN |[0-9][0-9 -]{11,}[0-9]|(?:密码|口令|验证码|助记词|私钥|password|otp|card number|token|api[-_ ]?key)\s*[:=：]\s*\S`)
	planV2Protected = regexp.MustCompile(`(?i)转账|支付|付款|汇款|信用卡|银行卡|密码|口令|登录验证|身份认证|验证码|助记词|私钥|人脸识别|安全绑定|实名认证|借款|贷款|买入|卖出|提现|入金|充值|password|passcode|pay(?:ment| now)|transfer funds|wire money|seed phrase|private key|bank card|security code`)
)

func planV2Public(s string, max int) bool {
	return boundedText(s, max) && scrubUpload(s) == s && !planV2Secret.MatchString(s) &&
		strings.IndexFunc(s, func(r rune) bool {
			return (unicode.IsControl(r) && r != '\n' && r != '\t' && r != '\r') || unicode.Is(unicode.Cf, r)
		}) < 0
}

func planV2Dashboard(p string) bool {
	return p == "com.wangzan101.mika.dev" || p == "com.wangzan101.mika"
}

func (in *planV2Input) app(p string) (planV2App, bool) {
	for _, a := range in.Apps {
		if a.Package == p {
			return a, true
		}
	}
	return planV2App{}, false
}

func (in *planV2Input) node(ref string) (planV2Node, bool) {
	for _, n := range in.Controls {
		if n.Ref == ref {
			return n, true
		}
	}
	return planV2Node{}, false
}

func (in *planV2Input) negative() bool {
	return in.Receipt != nil && slices.Contains([]string{"HELD", "REJECTED", "CANCELLED", "UNKNOWN", "FAILED"}, in.Receipt.Result)
}

// Only stable, non-private identifiers are permitted to persist. Framework
// ids and ephemeral refs remain useful for planning but are not app anchors.
func planV2Resource(pkg, res string) string {
	if safeResource(res, pkg) && len(res) <= 160 && !privateObservationAnchor.MatchString(strings.TrimPrefix(res, pkg+":id/")) && scrubUpload(res) == res {
		return res
	}
	return ""
}

func (in *planV2Input) anchor() string {
	for _, n := range in.Controls {
		if id := planV2Resource(in.Package, n.Resource); id != "" {
			return id
		}
	}
	return ""
}

func (in *planV2Input) validate() string {
	if in.ResumeOf != "" && (!planV2Frame.MatchString(in.ResumeOf) || in.FrameID == in.ResumeOf || in.negative()) {
		return "INVALID_RESUME_FRAME"
	}
	if !planV2TaskID.MatchString(in.TaskID) || !planV2Frame.MatchString(in.FrameID) ||
		in.Step < 1 || in.Step > planV2MaxSteps+1 || (in.Step == 1) != (in.Receipt == nil) ||
		len(in.Controls) > 80 || len(in.Apps) > 8 || len(in.Capabilities) > len(planV2ActionTypes) {
		return "INVALID_PLAN_FRAME"
	}
	if r := in.Receipt; r != nil {
		if !planV2ActionID.MatchString(r.ActionID) || (!in.negative() && r.Result != "APPLIED" && r.Result != "VERIFIED") {
			return "INVALID_PLAN_RECEIPT"
		}
		// A local stop/hold must be reportable without exposing an untrusted
		// foreground app or sending its controls, label or any user text.
		if in.negative() {
			return ""
		}
	}
	if len(in.Apps) < 1 || strings.TrimSpace(in.Goal) == "" || !planV2Public(in.Goal, 320) || planV2Protected.MatchString(in.Goal) {
		return "INVALID_PLAN_GOAL"
	}
	packages := map[string]bool{}
	for _, a := range in.Apps {
		if !packagePattern.MatchString(a.Package) || len(a.Package) > 160 || planV2Dashboard(a.Package) ||
			packages[a.Package] || !planV2Public(a.Label, 96) || !validDigest(a.Signer) || a.Signer == strings.Repeat("0", 64) ||
			!safeVersion(a.Version) || len(a.Version) > 32 {
			return "INVALID_PLAN_APP"
		}
		packages[a.Package] = true
	}
	if !safeVersion(in.Version) || len(in.Version) > 32 {
		return "INVALID_APP_VERSION"
	}
	if planV2Dashboard(in.Package) {
		if len(in.Controls) != 0 {
			return "INVALID_DASHBOARD_FRAME"
		}
	} else if a, ok := in.app(in.Package); !ok || a.Version != in.Version {
		return "APP_FRAME_CHANGED"
	}
	caps := map[string]bool{}
	for _, cap := range in.Capabilities {
		if !slices.Contains(planV2ActionTypes, cap) || caps[cap] {
			return "INVALID_PLAN_CAPABILITY"
		}
		caps[cap] = true
	}
	refs := map[string]bool{}
	filtered := in.Controls[:0]
	for _, n := range in.Controls {
		if !planV2Ref.MatchString(n.Ref) || refs[n.Ref] || !planV2Role.MatchString(n.Role) || !boundedText(n.Text, 160) || len(n.Resource) > 160 {
			return "INVALID_PLAN_CONTROL"
		}
		refs[n.Ref] = true
		_, resourceName, _ := strings.Cut(n.Resource, ":id/")
		if !planV2Public(n.Text, 160) || privateObservationAnchor.MatchString(resourceName) || planV2Protected.MatchString(n.Text) {
			continue
		}
		if !resourcePattern.MatchString(n.Resource) || !planV2Public(n.Resource, 160) {
			n.Resource = ""
		}
		// Input contents are never evidence or context. Only an empty field
		// capability and its reference can be used for a verbatim user span.
		if n.Editable {
			n.Text = ""
		}
		filtered = append(filtered, n)
	}
	in.Controls = filtered
	return ""
}

// Keyed fingerprints prevent dictionary recovery of short labels or goals
// using a copy of the database. They are never exposed as user credentials.
func (c *controlPlane) planV2MAC(scope string, values ...any) string {
	b, _ := json.Marshal(values)
	h := hmac.New(sha256.New, c.redeemKey)
	h.Write([]byte("mika/plan/v2/" + scope + "\x00"))
	h.Write(b)
	return hex.EncodeToString(h.Sum(nil))
}

func (c *controlPlane) planV2Step(w http.ResponseWriter, r *http.Request, id controlIdentity) {
	var in planV2Input
	if !decodeControl(w, r, 48<<10, &in) {
		return
	}
	if code := in.validate(); code != "" {
		controlError(w, http.StatusBadRequest, code)
		return
	}
	// A cold, unconfigured service must not charge a new quota slot. Once
	// a task exists, settle receipts even if the provider is unavailable.
	if c.upstream == nil && in.Step == 1 && in.ResumeOf == "" {
		controlError(w, http.StatusServiceUnavailable, "MODEL_UNAVAILABLE")
		return
	}
	ctx := r.Context()
	run, err := c.reservePlanV2(ctx, r, id, &in)
	if err != nil {
		planV2WriteError(w, err)
		return
	}
	if run.Trace.State != stateRunning {
		if run.NewTerminal && run.Trace.LearningAllowed {
			// planV2Learn only submits to the bounded background lane, never
			// performs network I/O on the request or holds the control transaction.
			_ = planV2Learn(context.WithoutCancel(ctx), c.store.db, run.Trace)
		}
		writeJSON(w, http.StatusOK, planV2Status(in.TaskID, in.Step, run.Trace.State))
		return
	}
	var out planV2Output
	out.TaskID = in.TaskID
	out.FrameID = in.FrameID
	out.Step = in.Step
	out.TTL = planV2TTL.Milliseconds()
	out.ActionID = run.Pending.ID
	out.Learning = run.Trace.LearningAllowed
	out.Reuse = run.Trace.ReuseAllowed
	if in.Step == 1 && (out.Learning || out.Reuse) {
		out.Receipts = planV2Receipts(ctx, c.store.db, run.Trace)
	}
	inference, cancel := context.WithTimeout(ctx, stepRecoveryBudget)
	defer cancel()
	if c.upstream == nil {
		err = planV2Error{503, "MODEL_UNAVAILABLE"}
	} else {
		inference = context.WithValue(inference, planV2MeterKey{}, run.Trace.Metrics)
		out.planV2Action, err = c.proposeV2(inference, r, id, &in, &run)
	}
	finish, stop := context.WithTimeout(context.WithoutCancel(ctx), 3*time.Second)
	defer stop()
	if ctx.Err() != nil && err == nil {
		// The model completed but this request was abandoned *before*
		// issue. Never save provisional targets as a native proposal.
		p := run.Pending
		run.Pending = planV2Pending{ID: p.ID, Before: p.Before, EnteredText: p.EnteredText,
			OldLabels: p.OldLabels, RetiredFrames: p.RetiredFrames, Checkpoint: p.Checkpoint}
		err = context.Canceled
	}
	if e := c.issuePlanV2(finish, r, id, &in, &run, &out, err); e != nil {
		if cp := run.Pending.Checkpoint; cp != nil && cp.Cause != "" {
			wait := max(int64(1), (cp.ReadyAt-c.now().UnixMilli()+999)/1000)
			w.Header().Set("Retry-After", strconv.FormatInt(wait, 10))
		}
		planV2WriteError(w, e)
		return
	}
	writeJSON(w, http.StatusOK, out)
}

type planV2Error struct {
	status int
	code   string
}

func (e planV2Error) Error() string { return e.code }
func planV2WriteError(w http.ResponseWriter, err error) {
	var p planV2Error
	if errors.As(err, &p) {
		controlError(w, p.status, p.code)
		return
	}
	controlStorageError(w)
}
func planV2Status(task string, step int, state string) map[string]any {
	return map[string]any{"task_id": task, "step": step, "state": state}
}
