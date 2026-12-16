package main

// Native-plan v2: the authenticated handset owns goal authorization, local
// execution and stop. The Relay cannot send executable programs, credentials,
// component names, executable URIs or screen coordinates. A task UUID
// binds the original wish. Opt-in clients can revise it only via a fenced,
// authenticated checkpoint; legacy tasks are immutable as before.

import (
	"context"
	"crypto/hmac"
	"crypto/sha256"
	"encoding/hex"
	"encoding/json"
	"errors"
	"net/http"
	"os"
	"regexp"
	"slices"
	"strconv"
	"strings"
	"time"
	"unicode"
)

const (
	planV2MaxSteps = 30
	planV2Deadline = 10 * time.Minute
	// One bounded reservation including failover and model-only corrections.
	// Stream heartbeats never extend this budget or the native TTL at issue.
	planV2InferenceBudget = 50 * time.Second
	planV2MaxCalls        = 3
	planV2TTL             = 60 * time.Second
	planV2Unknown         = "UNKNOWN"
)

// Snapshot the optional process override at task creation; a restart cannot
// shrink a live task's budget or authorize more actions on an older task.
func planV2ConfiguredSteps() int {
	n, err := strconv.Atoi(os.Getenv("MIKA_PLAN_V2_MAX_STEPS"))
	if err == nil && n > 0 && n <= planV2MaxSteps {
		return n
	}
	return planV2MaxSteps
}

func (t planV2Trace) stepLimit() int {
	if t.StepLimit < 1 || t.StepLimit > planV2SessionSteps || (!t.Durable && t.StepLimit > planV2MaxSteps) {
		return 15
	} // pre-upgrade
	return t.SessionBase + t.StepLimit
}

type planV2App struct {
	System  *bool  `json:"is_system,omitempty"`
	Package string `json:"package_name"`
	Label   string `json:"label"`
	Signer  string `json:"signing_digest"`
	Version string `json:"version_code"`
}

type planV2Node struct {
	Bounds     []int  `json:"bounds_1000,omitempty"`
	Surface    string `json:"surface,omitempty"`
	Ref        string `json:"ref"`
	Resource   string `json:"resource_id"`
	Text       string `json:"text"`
	Hint       string `json:"hint,omitempty"`
	Checked    *bool  `json:"checked,omitempty"`
	RowRef     string `json:"row_ref,omitempty"`
	Role       string `json:"role"`
	Clickable  bool   `json:"clickable"`
	Editable   bool   `json:"editable"`
	Scrollable bool   `json:"scrollable"`
}

type planV2Receipt struct {
	ActionID string            `json:"action_id"`
	Result   string            `json:"result"`
	Reason   string            `json:"reason,omitempty"`
	Resource string            `json:"target_resource,omitempty"`
	Subgoal  *subgoalReceiptV1 `json:"subgoal_receipt_v1,omitempty"`
}

type planV2Input struct {
	FolderV1 *folderWitnessV1 `json:"folder_v1,omitempty"`
	perceptionV33
	// Optional per-request extension, not an executable action or a task-wide grant.
	AllowVisionRegion bool `json:"-"`
	// Owner-controlled S1/S2/S3 live execution override negotiated via X-Mika-Safety-Override.
	// Execution may proceed when enabled; training ALWAYS strips sensitive steps/data separately.
	SafetyOverrideS1 bool `json:"-"`
	SafetyOverrideS2 bool `json:"-"`
	SafetyOverrideS3 bool `json:"-"`

	RevisionExpiry  int64              `json:"renew_until,omitempty"`
	RevisionDistill string             `json:"renew_distill,omitempty"`
	RevisionReuse   string             `json:"renew_reuse,omitempty"`
	ROMFamily       string             `json:"rom_family,omitempty"`
	AndroidAPI      int                `json:"android_api,omitempty"`
	CheckpointID    string             `json:"checkpoint_id,omitempty"`
	GoalRevision    int                `json:"goal_revision_id,omitempty"`
	RevisionNote    string             `json:"revision_note,omitempty"`
	ResumeHeld      bool               `json:"resume_held,omitempty"`
	working         *planV2WorkingView // ephemeral, never in a phone request or trace

	TaskID       string         `json:"task_id"`
	Step         int            `json:"step"`
	Goal         string         `json:"goal"`
	FrameID      string         `json:"frame_id"`
	ResumeOf     string         `json:"resume_of,omitempty"`
	Package      string         `json:"app_package"`
	Version      string         `json:"app_version"`
	Foreground   *planV2App     `json:"foreground_app,omitempty"`
	Apps         []planV2App    `json:"apps"`
	Controls     []planV2Node   `json:"controls"`
	Capabilities []string       `json:"capabilities"`
	Receipt      *planV2Receipt `json:"receipt,omitempty"`
	Learn        bool           `json:"learning_allowed"`
	Epoch        int64          `json:"learning_epoch"`
	Reuse        bool           `json:"reuse_allowed"`

	InstalledApps     []planV2CatalogApp `json:"installed_apps,omitempty"`
	UserDemoSteps     []planV2DemoStep   `json:"user_demo_steps,omitempty"`
	AntiBanCooldownMs int64              `json:"anti_ban_cooldown_ms,omitempty"`

	Burst *burstObservation `json:"burst,omitempty"`
}

type planV2TouchPoint struct {
	X int `json:"x"`
	Y int `json:"y"`
}

type planV2TouchStroke struct {
	Points     []planV2TouchPoint `json:"points"`
	StartMs    int                `json:"start_ms,omitempty"`
	DurationMs int                `json:"duration_ms"`
}

// planV2IntentBrief captures the model's structured understanding of the user's true
// intent on Step 1 (or any mid-task steering revision) before acting blindly.
type planV2IntentBrief struct {
	Mode         string `json:"mode,omitempty"`         // "readonly" | "execute"
	Target       string `json:"target,omitempty"`       // core target & filter criteria
	Prohibitions string `json:"prohibitions,omitempty"` // explicit prohibitions / dedup rules
	DoneWhen     string `json:"done_when,omitempty"`    // clear stopping condition
}

type planV2Action struct {
	// Ephemeral public display copy; not part of the executable envelope.
	grounded     bool // only set after unique L2 coordinate-to-box binding; never on the wire
	summary      string
	progressNote string             // optional Notetaker summary persisted on Relay, never echoed to device
	intentBrief  *planV2IntentBrief // optional structured intent brief parsed on Step 1 / revision
	alternates   [2]string
	Type       string              `json:"action_type"`
	Ref        string              `json:"target_ref,omitempty"`
	Package    string              `json:"package_name,omitempty"`
	Text       string              `json:"text,omitempty"`
	Direction  string              `json:"direction,omitempty"`
	Reason     string              `json:"reason,omitempty"`
	X          *int                `json:"x,omitempty"`
	Y          *int                `json:"y,omitempty"`
	X2         *int                `json:"x2,omitempty"`
	Y2         *int                `json:"y2,omitempty"`
	DurationMs int                 `json:"duration_ms,omitempty"`
	Strokes    []planV2TouchStroke `json:"strokes,omitempty"`
	// v4.4 C08-2: validated normalized box, forwarded so the device can
	// inverse-map it against its own cropRect instead of trusting pixels.
	VisionRegion *VisionRegionV1 `json:"vision_region,omitempty"`
}

type planV2Output struct {
	OutcomeMode     string     `json:"outcome_mode,omitempty"`
	SubgoalID       string     `json:"subgoal_id,omitempty"`
	FolderRoot      string     `json:"folder_root,omitempty"`
	VisionAvailable bool       `json:"vision_available,omitempty"`
	Burst           *burstWire `json:"burst,omitempty"`
	CheckpointID    string               `json:"checkpoint_id,omitempty"`
	GoalRevision    int                  `json:"goal_revision_id,omitempty"`
	ExploreMode     bool                 `json:"explore_mode,omitempty"`
	HumanPrompt     string               `json:"human_prompt,omitempty"`
	StageLabel      string               `json:"stage_label,omitempty"`
	RuntimeConfig   *planV2RuntimeConfig `json:"runtime_config,omitempty"`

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
	FolderV1         *folderProgressV1   `json:",omitempty"`
	Subgoals         []subgoalProgressV1 `json:",omitempty"`
	TrainerHits      []trainerHit        `json:",omitempty"`
	TrainerContext   *trainerContext     `json:",omitempty"`
	TrainerExpIntent string              `json:",omitempty"` // intent key used when private Tips/Shortcuts were recalled
	TrainerAdmission string              `json:",omitempty"` // closed technical reason; no prompt or UI values
	TrainerLimitStop string              `json:",omitempty"` // private diagnostic only: budget exhaustion is not an asset verdict
	ExperienceV1     bool                `json:",omitempty"`
	ExperienceOn     bool                `json:",omitempty"`
	ExperienceEpoch  int64               `json:",omitempty"`
	Web              []planV2WebEvidence `json:",omitempty"`
	webOffered       bool                // request-local; never restore tool availability from disk
	reusedWeb        bool                // exact same-revision public lookup, not a new fetch
	webConfig        planV2WebConfig
	skillNotes       []string            // request-local advisory notes from skill_web_search / skill_multi_ai_explore
	skillWebUsed     bool                // request-local guard against repeated free web search in same step
	skillMultiAIUsed bool                // request-local guard against repeated multi-AI explore in same step
	reflectionAdvice        string              // request-local on-demand Reflector breakout strategy
	recalledTips            []string            // request-local desensitized L2/L3 UI tips for current foreground app
	recalledReflections     []string            // request-local desensitized failure reflection hints for current foreground app
	ReflectorNotes          []string            `json:",omitempty"` // bounded (<=3) sanitized in-task reflector diagnostics
	ProgressNote            string              `json:",omitempty"` // Notetaker persistent progress slot across pages
	ConsecutiveNoEffect     int                 `json:",omitempty"` // consecutive Unchanged/NO_EFFECT count for on-demand Reflector
	ConsecutiveReflections  int                 `json:",omitempty"` // consecutive reflections without progress -> hard stall hold
	ConsecutiveWaits        int                 `json:",omitempty"` // hard cap on consecutive wait actions
	Explore                 *planV2ExploreState `json:",omitempty"` // safe read-only exploration budget (>= 10 steps)
	RecalledExpIDs          []string            `json:",omitempty"` // L3 control_trainer_experiences IDs recalled in this run
	RecalledDemoIDs         []string            `json:",omitempty"` // L2 control_memory_demos IDs recalled in this run
	RecalledReflectionIDs   []string            `json:",omitempty"` // L3 control_failure_reflections IDs recalled in this run
	RecalledReflectionSigs  []string            `json:",omitempty"` // failure_signature list for counterfactual attribution
	RecentTurnSummaries    []string            `json:",omitempty"` // last 3 ultra-compact sanitized turn lines (survives Relay restart)
	PendingAlias           *planV2PendingAlias `json:",omitempty"` // fuzzy app alias pending crystallization on open_app APPLIED
	UserDemos              []planV2DemoStep    `json:",omitempty"` // sanitized 1-3 step user demonstrations captured during hold

	// The authenticated wire step and ledger keys never wrap. Only the
	// existing checkpoint columns use bounded session-local counters.
	SessionBase, RevisionBase, SessionEpoch                     int               `json:",omitempty"`
	StepLimit                                                   int               `json:",omitempty"`
	PageMAC                                                     string            `json:",omitempty"`
	Unchanged                                                   bool              `json:",omitempty"`
	PageHistory                                                 []string          `json:",omitempty"`
	PagePeriod                                                  int               `json:",omitempty"`
	PageCycleSince                                              int               `json:",omitempty"`
	NavHistory                                                  []string          `json:",omitempty"`
	LinkedPins                                                  map[string]string `json:",omitempty"`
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
	Durable                                                     bool           `json:",omitempty"`
	RevisionStep                                                int            `json:",omitempty"`
	ArchivedSteps                                               int            `json:",omitempty"`
	CanLeaveHold                                                bool           `json:",omitempty"`
	HadHold                                                     bool               `json:",omitempty"`
	HadSafetyOverride                                           bool               `json:",omitempty"`
	Intent                                                      *planV2IntentBrief `json:",omitempty"`

	BurstAdmission string      `json:",omitempty"`
	BurstSample    *burstEdge  `json:",omitempty"`
	BurstRoute     *burstRoute `json:",omitempty"`
	BurstExecuted  bool        `json:",omitempty"`
	BurstBroken    bool        `json:",omitempty"`
}
type planV2TraceStep struct {
	FolderGoal                                                                           string `json:",omitempty"`
	FolderRevision                                                                       int    `json:",omitempty"`
	FolderProof                                                                          string `json:",omitempty"`
	FolderObject                                                                         string `json:",omitempty"`
	ReasonSource                                                                         string `json:",omitempty"`
	Reason                                                                               string `json:",omitempty"`
	Number                                                                               int
	ActionType, AppPackage, BeforeAnchor, PageAnchor, TargetResource, Result, EvidenceID string
	ExternalSeedRelease                                                                  string `json:",omitempty"`
	// Multi-turn sanitized conversation memory: kept ephemeral (json:"-") so raw UI
	// labels or model prose never persist into SQLite control_plan_v2.trace_json.
	UserSummary    string `json:"-"`
	ThoughtSummary string `json:"-"`
	ActionSummary  string `json:"-"`
	ProgressNote   string `json:",omitempty"`
	TapX           int    `json:",omitempty"`
	TapY           int    `json:",omitempty"`
	HasTapXY       bool   `json:",omitempty"`
	HadImage       bool   `json:",omitempty"`
}

var (
	planV2TaskID      = regexp.MustCompile(`^task_[a-f0-9]{32}$`)
	planV2Frame       = regexp.MustCompile(`^[a-f0-9]{32}$`)
	planV2ActionID    = regexp.MustCompile(`^act_[a-f0-9]{32}$`)
	planV2Ref         = regexp.MustCompile(`^e[0-9]{1,4}$`)
	planV2RowRef      = regexp.MustCompile(`^r(/(0|[1-9][0-9]?|[1-3][0-9]{2}|4[0-7][0-9]))*$`)
	planV2Role        = regexp.MustCompile(`^[A-Za-z0-9_.$-]{1,96}$`)
	planV2ActionTypes = []string{"open_app", "tap", "double_tap", "scroll", "long_press", "swipe", "drag", "multi_touch", "input_text", "back", "home", "wait", "observe", "finish", "fail"}
	// Defense in depth, not the primary firewall. The client must suppress
	// sensitive surfaces and content *before* submitting any observation.
	planV2Secret    = regexp.MustCompile(`(?i)-----BEGIN |[0-9][0-9 -]{11,}[0-9]|(?:密码|口令|验证码|助记词|私钥|password|otp|card number|token|api[-_ ]?key)\s*[:=：]\s*\S`)
	planV2Protected = regexp.MustCompile(`(?i)转账|支付|付款|汇款|信用卡|银行卡|密码|口令|登录验证|身份认证|验证码|助记词|私钥|人脸识别|安全绑定|实名认证|借款|贷款|买入|卖出|提现|入金|充值|password|passcode|pay(?:ment| now)|transfer funds|wire money|seed phrase|private key|bank card|security code`)
	// Live screen / control blocking is strictly scoped to genuine S1/S2 surfaces
	// (credentials, OTP/biometrics, real payments/transfers). Persistence-only
	// anchor redaction (privateObservationAnchor) must never drop ordinary live
	// controls or reject L2 screenshots as PROTECTED_SCREEN.
	planV2LiveProtected = regexp.MustCompile(`(?i)转账|支付|付款|汇款|信用卡|银行卡|密码|口令|登录验证|验证码|校验码|动态码|助记词|私钥|人脸识别|指纹验证|生物认证|提现|借款|贷款|password|passcode|passwd|pay(?:ment| now)|transfer funds|wire money|seed phrase|private key|bank card|credit card|security code|verification code|(?:^|[^a-z])(?:otp|cvv|cvc|2fa|mfa)(?:$|[^a-z])`)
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

func (a planV2App) valid() bool {
	return packagePattern.MatchString(a.Package) && len(a.Package) <= 160 && !planV2Dashboard(a.Package) &&
		planV2Public(a.Label, 96) && validDigest(a.Signer) && a.Signer != strings.Repeat("0", 64) &&
		safeVersion(a.Version) && len(a.Version) <= 32
}

// The device may observe a second, linked foreground window on launch,
// redirect or navigation. This card never augments the launch inventory.
func (in *planV2Input) foregroundApp() (planV2App, bool) {
	if a, ok := in.app(in.Package); ok {
		return a, true
	}
	if a := in.Foreground; a != nil && a.Package == in.Package {
		return *a, true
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

// nodeAtPoint reverse-maps a pure-vision normalized [0..1000] coordinate (x, y)
// to the smallest enclosing control box in in.Controls for P0-1 safety & explore checks.
func (in *planV2Input) nodeAtPoint(x, y int) (planV2Node, bool) {
	if in == nil || x < 0 || x > 1000 || y < 0 || y > 1000 {
		return planV2Node{}, false
	}
	bestArea := int(^uint(0) >> 1)
	var best planV2Node
	found := false
	for _, n := range in.Controls {
		if len(n.Bounds) != 4 {
			continue
		}
		x1, y1, x2, y2 := n.Bounds[0], n.Bounds[1], n.Bounds[2], n.Bounds[3]
		if x >= x1 && x <= x2 && y >= y1 && y <= y2 {
			area := max(1, (x2-x1)*(y2-y1))
			if area < bestArea {
				bestArea = area
				best = n
				found = true
			}
		}
	}
	return best, found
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
	if in.FolderV1 != nil {
		if !in.validFolder() {
			return "INVALID_FOLDER_WITNESS"
		}
		return ""
	}
	if !in.validCheckpoint() {
		return "INVALID_PLAN_CHECKPOINT"
	}
	if in.ResumeOf != "" && (!planV2Frame.MatchString(in.ResumeOf) || in.FrameID == in.ResumeOf || in.negative()) {
		return "INVALID_RESUME_FRAME"
	}
	if !planV2TaskID.MatchString(in.TaskID) || !planV2Frame.MatchString(in.FrameID) ||
		in.Step < 1 || in.Step > 1<<31-1 || (in.Step == 1 && in.Receipt != nil) ||
		(in.Step > 1 && in.Receipt == nil && in.CheckpointID == "") ||
		len(in.Capabilities) > len(planV2ActionTypes) ||
		in.AntiBanCooldownMs < 0 || in.AntiBanCooldownMs > 600_000 {
		return "INVALID_PLAN_FRAME"
	}
	if r := in.Receipt; r != nil {
		if !planV2ActionID.MatchString(r.ActionID) || (!in.negative() && r.Result != "APPLIED" && r.Result != "NO_CHANGE" && r.Result != "VERIFIED") || !r.Subgoal.valid() {
			return "INVALID_PLAN_RECEIPT"
		}
		// A local stop/hold must be reportable without exposing an untrusted
		// foreground app or sending its controls, label or any user text.
		if in.negative() {
			return ""
		}
	}
	if len(in.Apps) < 1 || strings.TrimSpace(in.Goal) == "" || !boundedText(in.Goal, 1024) ||
		(!in.allowSensitiveExecution() && !planV2Public(in.Goal, 1024)) {
		return "INVALID_PLAN_GOAL"
	}
	packages := map[string]bool{}
	for _, a := range in.Apps {
		if packages[a.Package] || !a.valid() {
			return "INVALID_PLAN_APP"
		}
		packages[a.Package] = true
	}
	if a := in.Foreground; a != nil {
		if a.Package != in.Package || a.Version != in.Version || !a.valid() {
			return "INVALID_FOREGROUND_APP"
		}
		if known, ok := in.app(in.Package); ok && (known.Signer != a.Signer || known.Version != a.Version) {
			return "APP_FRAME_CHANGED"
		}
	}
	if !safeVersion(in.Version) || len(in.Version) > 32 {
		return "INVALID_APP_VERSION"
	}
	if planV2Dashboard(in.Package) {
		if len(in.Controls) != 0 {
			return "INVALID_DASHBOARD_FRAME"
		}
	} else if a, ok := in.foregroundApp(); !ok || a.Version != in.Version {
		return "APP_FRAME_CHANGED"
	}
	caps := map[string]bool{}
	for _, cap := range in.Capabilities {
		if !slices.Contains(planV2ActionTypes, cap) || caps[cap] {
			return "INVALID_PLAN_CAPABILITY"
		}
		caps[cap] = true
	}
	return in.validateObservation()
}
func (in *planV2Input) validateObservation() string {
	refs := map[string]bool{}
	filtered := in.Controls[:0]
	hardProtectedDropped := false
	for _, n := range in.Controls {
		if !planV2Ref.MatchString(n.Ref) || refs[n.Ref] || !planV2Role.MatchString(n.Role) || !boundedText(n.Text, 160) || !boundedText(n.Hint, 96) || (!n.Editable && n.Hint != "") || len(n.Resource) > 160 {
			return "INVALID_PLAN_CONTROL"
		}
		refs[n.Ref] = true
		switch n.Surface {
		case "":
		case "heading", "disabled":
			if n.Clickable || n.Editable || n.Scrollable {
				return "INVALID_PLAN_CONTROL"
			}
		case "toolbar_action", "row_action":
			if !n.Clickable || n.Editable || n.Scrollable {
				return "INVALID_PLAN_CONTROL"
			}
		default:
			return "INVALID_PLAN_CONTROL"
		}
		// Evidence-only child path, not an action selector or model input.
		if n.RowRef != "" && (n.Checked == nil || len(n.RowRef) >= 128 || !planV2RowRef.MatchString(n.RowRef)) {
			return "INVALID_PLAN_CONTROL"
		}
		_, resourceName, _ := strings.Cut(n.Resource, ":id/")
		if !in.allowSensitiveExecution() {
			if planV2LiveProtected.MatchString(n.Text + " " + n.Hint + " " + resourceName) {
				hardProtectedDropped = true
				continue
			}
			if !planV2Public(n.Text, 160) || !planV2Public(n.Hint, 96) {
				// Scrub non-public contact/number snippets cleanly without killing the visual frame.
				continue
			}
		}
		if !resourcePattern.MatchString(n.Resource) || (!in.allowSensitiveExecution() && !planV2Public(n.Resource, 160)) {
			n.Resource = ""
		}
		// Scrubbed ordinary field text is transient planning context, not evidence.
		filtered = append(filtered, n)
	}
	if hardProtectedDropped && in.visual() && !in.allowSensitiveExecution() {
		return "PROTECTED_SCREEN"
	}
	in.Controls = filtered
	return in.validateV33()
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

// Bound decoded frames before body allocation across planner and questions.
var (
	visionIngress     = make(chan struct{}, 1)
	visionIngressWait = 2500 * time.Millisecond
)

const visionRegionHeader = "X-Mika-Vision-Region"
const safetyOverrideHeader = "X-Mika-Safety-Override"

func (in *planV2Input) parseSafetyOverride(r *http.Request) {
	raw := strings.ToLower(strings.TrimSpace(r.Header.Get(safetyOverrideHeader)))
	if raw == "" {
		return
	}
	for _, part := range strings.Split(raw, ",") {
		switch strings.TrimSpace(part) {
		case "s1":
			in.SafetyOverrideS1 = true
		case "s2":
			in.SafetyOverrideS2 = true
		case "s3":
			in.SafetyOverrideS3 = true
		}
	}
}

func (in *planV2Input) allowSensitiveExecution() bool {
	return in.SafetyOverrideS1 && in.SafetyOverrideS2 && in.SafetyOverrideS3
}

func (in *planV2Input) hasAnySafetyOverride() bool {
	return in.SafetyOverrideS1 || in.SafetyOverrideS2 || in.SafetyOverrideS3
}

// HTTP-only negotiation: older relays strictly reject new JSON fields.
// Only a single exact offer on a validated physical L2 step can be echoed.
func (in *planV2Input) negotiateVisionRegion(w http.ResponseWriter, r *http.Request) {
	values := r.Header.Values(visionRegionHeader)
	in.AllowVisionRegion = len(values) == 1 && values[0] == "v1" && in.Level == "L2" && in.Image != ""
	if in.AllowVisionRegion {
		w.Header().Set(visionRegionHeader, "v1")
	}
}

func (c *controlPlane) planV2Step(w http.ResponseWriter, r *http.Request, id controlIdentity) {
	if len(r.Header.Values("X-Mika-Conversation")) != 0 {
		c.conversationV33(w, r, id)
		return
	}
	limit := int64(96 << 10)
	if values := r.Header.Values("X-Mika-Perception"); len(values) > 0 {
		if len(values) != 1 || values[0] != "L2" {
			controlError(w, 400, "INVALID_PERCEPTION")
			return
		}
		if c.upstream == nil || len(c.upstream.gateway.snapshot().visionProfiles()) == 0 {
			controlError(w, 409, "OCR_NEEDED")
			return
		}
		timer := time.NewTimer(visionIngressWait)
		select {
		case visionIngress <- struct{}{}:
			timer.Stop()
			defer func() { <-visionIngress }()
		case <-r.Context().Done():
			timer.Stop()
			return
		case <-timer.C:
			controlError(w, 409, "OCR_NEEDED")
			return
		}
		limit = visionRequestLimit
	}
	var in planV2Input
	if len(r.Header.Values("X-Mika-Screen-Question")) > 0 {
		c.screenQuestion(w, r, id, limit)
		return
	}
	if !decodeControl(w, r, limit, &in) {
		return
	}
	in.parseSafetyOverride(r)
	if (in.Level == "L2") != (limit == visionRequestLimit) {
		controlError(w, 400, "INVALID_PERCEPTION")
		return
	}
	if code := in.validate(); code != "" {
		controlError(w, http.StatusBadRequest, code)
		return
	}
	if in.negative() && (in.visual() || in.Image != "" || len(in.Controls) != 0) {
		controlError(w, 400, "INVALID_PLAN_FRAME")
		return
	}
	if in.Level == "L2" && (c.upstream == nil || len(c.upstream.gateway.snapshot().visionProfiles()) == 0) {
		controlError(w, 409, "OCR_NEEDED")
		return
	}
	// Settle an existing receipt even if the planner has gone offline.
	if in.FolderV1 == nil && c.upstream == nil && in.Step == 1 && in.ResumeOf == "" {
		controlError(w, http.StatusServiceUnavailable, "MODEL_UNAVAILABLE")
		return
	}
	ctx, disconnect := context.WithCancel(r.Context())
	defer disconnect()
	run, err := c.reservePlanV2(ctx, r, id, &in)
	if err != nil {
		planV2WriteError(w, err)
		return
	}
	if in.hasAnySafetyOverride() {
		run.Trace.HadSafetyOverride = true
	}
	in.negotiateVisionRegion(w, r)
	// Only negotiate a stream after authentication, validation and reservation.
	// These failures and all status/stop requests retain their JSON wire format.
	reply := newPlanV2ReplyWriter(w, r, in.Step)
	if run.Trace.State != stateRunning {
		status := planV2Status(in.TaskID, in.Step, run.Trace.State)
		run.addPlanV2Checkpoint(status, c.now())
		if in.grouped() {
			status["outcome_mode"] = groupedFolders
		}
		reply.result(status, run.Trace.State, "")
		return
	}
	var out planV2Output
	if c.upstream != nil {
		out.VisionAvailable = len(c.upstream.gateway.snapshot().visionProfiles()) > 0
	}
	if run.Session != nil {
		out.CheckpointID = run.Session.ID
		out.GoalRevision = run.Trace.Revision
	}
	out.TaskID = in.TaskID
	out.FrameID = in.FrameID
	out.Step = in.Step
	out.TTL = planV2TTL.Milliseconds()
	out.ActionID = run.Pending.ID
	out.Learning = run.Trace.LearningAllowed
	out.Reuse = run.Trace.ReuseAllowed
	cfg := currentPlanV2RuntimeConfig()
	out.RuntimeConfig = &cfg
	if run.Trace.Explore != nil && run.Trace.Explore.Active {
		out.ExploreMode = true
	}
	if in.Step == 1 && (out.Learning || out.Reuse) {
		out.Receipts = planV2Receipts(ctx, c.store.db, run.Trace)
	}
	inference, cancel := context.WithTimeout(ctx, planV2InferenceBudget)
	defer cancel()
	if in.FolderV1 != nil {
		// A typed user gesture is NOT a model tool. Do not send this
		// capability or its signed evidence to any inference route.
		out.Type, out.FolderRoot = folderAction, in.FolderV1.Root
		if in.grouped() {
			out.OutcomeMode = groupedFolders
			out.SubgoalID, _ = run.Trace.FolderV1.Batch.outcomes()
		}
	} else if c.upstream == nil {
		err = planV2Error{503, "MODEL_UNAVAILABLE"}
	} else {
		inference = context.WithValue(inference, planV2MeterKey{}, run.Trace.Metrics)
		out.planV2Action, err = reply.withProgress(inference, disconnect, &run.Trace, func(call context.Context) (planV2Action, error) {
			if action, ok := c.continueBurst(call, &in, &run); ok {
				return action, nil
			}
			return c.proposeV2(call, r, id, &in, &run)
		})
	}
	finish, stop := context.WithTimeout(context.WithoutCancel(ctx), 3*time.Second)
	defer stop()
	if ctx.Err() != nil && err == nil {
		// The request or its progress stream was abandoned *before*
		// issue. Never save provisional targets as a native proposal.
		p := run.Pending
		run.Pending = planV2Pending{ID: p.ID, Before: p.Before, RetiredFrames: p.RetiredFrames, Checkpoint: p.Checkpoint}
		err = context.Canceled
	}
	if e := c.issuePlanV2(finish, r, id, &in, &run, &out, err); e != nil {
		var wait int64
		if cp := run.Pending.Checkpoint; cp != nil && cp.Cause != "" {
			wait = max(int64(1), (cp.ReadyAt-c.now().UnixMilli()+999)/1000)
			// When a durable checkpoint was persisted for bounded replan on a transient
			// 422 proposal/reply glitch, return HTTP 503 + Retry-After so every client
			// cleanly enters checkpoint recovery instead of aborting on 422.
			var pe planV2Error
			if errors.As(e, &pe) && pe.status == http.StatusUnprocessableEntity {
				e = planV2Error{http.StatusServiceUnavailable, pe.code}
			}
		}
		reply.failure(e, wait)
		return
	}
	reply.result(out, stateRunning, out.Type)
}

type planV2Error struct {
	status int
	code   string
}

func (e planV2Error) Error() string { return e.code }

func planV2PublicError(err error) planV2Error {
	var p planV2Error
	if errors.As(err, &p) {
		return p
	}
	return planV2Error{http.StatusServiceUnavailable, "CONTROL_STORAGE_UNAVAILABLE"}
}

func planV2WriteError(w http.ResponseWriter, err error) {
	p := planV2PublicError(err)
	controlError(w, p.status, p.code)
}

func planV2Status(task string, step int, state string) map[string]any {
	return map[string]any{"task_id": task, "step": step, "state": state}
}
