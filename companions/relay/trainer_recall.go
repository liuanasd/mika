package main

import (
	"context"
	"database/sql"
	"slices"
	"strings"
	"time"
)

// Semantic tags are retrieval keys, not task types or workflow branches.
var trainerVocabulary = map[string][]string{
	"storage":     {"存储空间", "储存空间", "可用容量", "可用空间", "剩余空间", "存储", "storage", "free space", "disk space"},
	"display":     {"显示", "屏幕", "亮度", "主题", "深色", "浅色", "旋转", "display", "theme", "brightness"},
	"network":     {"网络", "无线", "联网", "wifi", "wlan", "network"},
	"files":       {"文件", "目录", "文档", "file", "folder", "document"},
	"search":      {"搜索", "查找", "查询", "search", "find"},
	"compare":     {"对比", "比较", "汇总", "compare"},
	"recovery":    {"报错", "故障", "异常", "修复", "troubleshoot", "error"},
	"popup":       {"弹窗", "弹框", "提醒", "popup", "dialog"},
	"navigation":  {"打开", "进入", "查找", "open", "locate"},
	"recruitment": {"招聘", "投递", "岗位", "职位", "实习", "实习生", "简历", "立即沟通", "沟通", "打招呼", "boss", "直聘", "求职", "recruit", "apply", "job"},
	"input":       {"输入", "填写", "打字", "搜索框", "输入框", "type", "input"},
}
var trainerHints = map[string]string{
	"search_entry":     "可先查看当前应用内的搜索入口，核对返回项含义。",
	"row_title":        "同类控件请结合所在行标题与当前选中状态判断。",
	"verify_detail":    "以详情页当前值核对目标，不把列表入口当作结果。",
	"backtrack":        "如入口无效，回到最近分叉点并排除已试路径。",
	"public_help":      "遇陌生入口可查公开技术帮助，再对照当前界面。",
	"dismiss_optional": "区分可选提示与必要操作；非必要弹窗优先稍后处理。",
	"compare_facts":      "切换应用前保留已核实事实，按相同单位和口径对照。",
	"dedup_list":         "列表逐项处理时先核对已沟通或已完成标记，避免重复点击同一条目。",
	"tip_tap_offset":     "避坑提示：该页同类入口曾出现点击无反应，若失效请微调坐标偏移或改点父容器/文字区，勿原地反复点击。",
	"tip_popup_close":    "避坑提示：该应用易出现临时弹窗或页面跳变，优先点击右上角关闭/X 或左上角返回，勿被弹窗打断主线。",
	"tip_scroll_rebound": "避坑提示：该列表滚动易卡住或触底，无变化时加大滑动距离或改用拖动，触底后反向或切换顶部分类排查。",
	"shortcut_fast_path": "快捷路径：历史脱敏轨迹显示可沿已验证结构入口与筛选栏直接推进，减少无效往返。",
}

func trainerIntent(goal string) string {
	goal = strings.ToLower(goal)
	best, score := "", 0
	for tag, terms := range trainerVocabulary {
		n := 0
		for _, term := range terms {
			if strings.Contains(goal, term) {
				n += 1 + min(len([]rune(term)), 8)
			}
		}
		if n > score || n == score && n > 0 && tag < best {
			score, best = n, tag
		}
	}
	return best
}

type trainerContext struct {
	// Only a checked, advised proposal with a device receipt counts. A
	// selection alone is not credit. Live burst qualification is separate.
	Advised    bool   `json:",omitempty"`
	ROM, Scope string
	AndroidAPI int
	Intent     string `json:",omitempty"`
}
type trainerHit struct {
	Trial                                     *strategyTrial `json:",omitempty"`
	trialReference                            string         // transient private identifier, never persisted
	RoutedAction                              string         `json:",omitempty"` // server-only action ID, not the model or payload
	MaxSteps                                  int            `json:",omitempty"` // immutable actor-scoped strategy only
	capBinding                                string         // rederived from live trace, never persisted/wired
	ID                                        string
	Version                                   int
	Kind, Intent, Hint, Route, Status         string
	Streak                                    int
	Burst                                     bool
	Package, ROM                              string
	AndroidAPI                                int
	AppVersion, Scope, Signer, Tenant, Device string
}

// The selected asset is an immutable (ID,Version). ROM/API on trainerHit
// always describe the *observing device*, never the source of a shared hint:
// receipts, streaks and burst edge proofs must not migrate between platforms.
// Unknown device profiles may consume active third-party semantics only.
func trainerDevicePlatform(rom string, api int) (string, int) {
	if trainerROM(rom) && api >= 23 && api <= 100 {
		return rom, api
	}
	return "", 0
}

// Shared by selection and the per-attempt live authority reread. App
// compatibility is the exact attested version; there is no range manifest.
// These are public, closed-vocabulary hints, never source rows/actions.
const trainerRuntimeScope = `a.package_name=? AND a.app_version=? AND a.scope=? AND
 (a.scope='third_party' OR (a.scope='system' AND a.rom_family=? AND a.android_api=?))`

// A different installation version/system platform must not supersede a
// compatible snapshot. Retiring a newer card restores its eligible fallback.
const trainerLatestActive = `NOT EXISTS(SELECT 1 FROM control_trainer_assets b LEFT JOIN control_trainer_strategy_limits bl USING(asset_id,version)
 WHERE b.asset_id=a.asset_id AND b.version>a.version AND b.status='active' AND b.confidence>=40
 AND (bl.scope_mac IS NULL OR bl.scope_mac=?)
 AND b.kind=a.kind AND b.package_name=a.package_name AND b.app_version=a.app_version
 AND b.scope=a.scope AND b.intent=a.intent
 AND (a.scope='third_party' OR (b.rom_family=a.rom_family AND b.android_api=a.android_api)))`

func (c *controlPlane) trainerConsent(ctx context.Context, tx *sql.Tx, t *planV2Trace, purpose string) bool {
	return c.trainerConsentInternal(ctx, tx, t, purpose, true)
}

func (c *controlPlane) trainerConsentInternal(ctx context.Context, tx *sql.Tx, t *planV2Trace, purpose string, requireWitness bool) bool {
	if t == nil || t.Revision < 1 || (purpose != "distill" && purpose != "private_reuse") {
		return false
	}
	on, epoch, err := experiencePreference(ctx, tx, t.TenantID, t.DeviceID)
	if err != nil || !on {
		return false
	}
	if t.ExperienceV1 {
		gate := `EXISTS(SELECT 1 FROM control_devices d
 WHERE d.id=? AND d.tenant_id=? AND d.revoked=0) AND ` + planLearningEnabled
		if requireWitness {
			gate += ` AND ` + knowledgeHeadOK
		}
		var live bool
		return t.ExperienceOn && epoch == t.ExperienceEpoch &&
			tx.QueryRowContext(ctx, `SELECT `+gate, t.DeviceID, t.TenantID).Scan(&live) == nil && live
	}
	if epoch != 0 || t.LearningEpoch <= 0 || !(purpose == "distill" && t.LearningAllowed || purpose == "private_reuse" && t.ReuseAllowed) {
		return false
	}
	var live bool
	return tx.QueryRowContext(ctx, `SELECT EXISTS(SELECT 1 FROM control_plan_learning_live WHERE task_id=? AND purpose=?
 AND tenant_id=? AND device_id=? AND app_signer=? AND app_package=? AND app_version=? AND learning_epoch=? AND `+planLearningEnabled+`)`,
		t.TaskID, purpose, t.TenantID, t.DeviceID, t.EntrySigningDigest, t.EntryPackage, t.EntryVersion, t.LearningEpoch).Scan(&live) == nil && live
}

// Count a suffix, never a lifetime total. Revoked/expired evidence interrupts it.
func trainerStreak(ctx context.Context, tx *sql.Tx, h trainerHit) int {
	n, _ := trainerSuffix(ctx, tx, h, nil)
	return n
}

func trainerLive(ctx context.Context, tx *sql.Tx, h trainerHit) bool {
	var live bool
	return tx.QueryRowContext(ctx, `SELECT EXISTS(SELECT 1 FROM control_trainer_assets a LEFT JOIN control_trainer_strategy_limits l USING(asset_id,version)
 WHERE a.asset_id=? AND a.version=? AND kind=? AND COALESCE(l.max_steps,0)=? AND (l.scope_mac IS NULL OR l.scope_mac=?)
 AND `+trainerRuntimeScope+`
 AND intent=? AND hint=? AND route=? AND status=? AND status IN ('active','canary') AND confidence>=40 AND `+planLearningEnabled+`
 AND `+trainerLatestActive+`)`,
		h.ID, h.Version, h.Kind, h.MaxSteps, h.capBinding, h.Package, h.AppVersion, h.Scope, h.ROM, h.AndroidAPI, h.Intent, h.Hint, h.Route, h.Status, h.capBinding).Scan(&live) == nil && live
}
func (c *controlPlane) trainerBurstValid(ctx context.Context, tx *sql.Tx, h trainerHit) bool {
	rom, _ := trainerDevicePlatform(h.ROM, h.AndroidAPI)
	return rom != "" && h.Burst && h.Kind == "knowledge" && h.Status == "active" && h.Streak >= 5 && trainerLive(ctx, tx, h) && trainerStreak(ctx, tx, h) >= 5
}

func (c *controlPlane) trainerLiveHint(ctx context.Context, tx *sql.Tx, t *planV2Trace) string {
	if t.Guarded || t.HadHold || t.Unresolved != 0 || t.State != stateRunning || !c.trainerConsent(ctx, tx, t, "private_reuse") {
		return ""
	}
	hints := []string{}
	for _, h := range t.TrainerHits {
		h.capBinding = ""
		if h.Kind == "strategies" && c.trainerConsent(ctx, tx, t, "distill") {
			h.capBinding = c.trainerScopeBinding(t, h.ROM, h.AndroidAPI)
		}
		if h.Tenant != t.TenantID || h.Device != t.DeviceID || h.Package != t.EntryPackage || h.Signer != t.EntrySigningDigest || h.AppVersion != t.EntryVersion ||
			!trainerLive(ctx, tx, h) || h.Status == "canary" && (h.ROM == "" || !c.trainerConsent(ctx, tx, t, "distill")) || trainerHints[h.Hint] == "" {
			return ""
		}
		hints = append(hints, trainerHints[h.Hint])
	}
	if t.TrainerExpIntent != "" && t.EntryPackage != "" {
		expHints, expIDs := recallTrainerExperiencesWithIDs(ctx, tx, t.EntryPackage, t.TrainerExpIntent)
		hints = append(hints, expHints...)
		if len(expIDs) > 0 {
			t.RecalledExpIDs = expIDs
		}
		demoHints, demoIDs := recallMemoryDemos(ctx, tx, t.TenantID, t.DeviceID, t.EntryPackage, t.TrainerExpIntent)
		hints = append(hints, demoHints...)
		if len(demoIDs) > 0 {
			t.RecalledDemoIDs = demoIDs
		}
	}
	return strings.Join(hints, " ")
}

// Also applies to reuse-only requests (no TrainerContext), burst and terminal receipts.
func trainerCheckProfile(in *planV2Input, t *planV2Trace) bool {
	if t.TrainerContext == nil && len(t.TrainerHits) == 0 {
		return true
	}
	app, ok := in.app(t.EntryPackage)
	valid := ok && app.System != nil && app.Signer == t.EntrySigningDigest && app.Version == t.EntryVersion
	deviceROM, deviceAPI := trainerDevicePlatform(in.ROMFamily, in.AndroidAPI)
	matches := func(rom string, api int, scope string) bool {
		return valid && deviceROM == rom && deviceAPI == api && ((*app.System && scope == "system" && rom != "") || (!*app.System && scope == "third_party"))
	}
	if m := t.TrainerContext; m != nil {
		valid = matches(m.ROM, m.AndroidAPI, m.Scope)
	}
	for _, h := range t.TrainerHits {
		valid = valid && matches(h.ROM, h.AndroidAPI, h.Scope) && h.Signer == app.Signer && h.Package == app.Package && h.AppVersion == app.Version
	}
	if !valid {
		t.TrainerHits = nil
		t.TrainerContext = nil
	}
	return valid
}

const trainerSelectionDeadline = 100 * time.Millisecond

func (c *controlPlane) trainerRecall(ctx context.Context, in *planV2Input, run *planV2Run) string {
	budget := c.trainerSelectorBudget
	if budget <= 0 {
		budget = trainerSelectionDeadline
	}
	return c.trainerRecallWithin(ctx, in, run, budget)
}

// The production entry point retains its original hard budget. SQLite
// transaction tests exercise the identical selector without using host
// scheduling latency as evidence about attribution or rollback.
func (c *controlPlane) trainerRecallWithin(ctx context.Context, in *planV2Input, run *planV2Run, budget time.Duration) string {
	t := &run.Trace
	atEntry := run.Step == 1 || in.RevisionNote != ""
	record := func(code string) {
		if atEntry && t.ExperienceV1 && t.ExperienceOn {
			t.TrainerAdmission = code
		}
	}
	if !trainerCheckProfile(in, t) {
		record("profile_drift")
		return ""
	}
	if !t.ReuseAllowed && !t.LearningAllowed && !t.ExperienceOn || t.Guarded || t.HadHold || t.Unresolved != 0 || t.Revision < 1 || t.ExternalSeedEligible ||
		!trainerVersion.MatchString(t.EntryVersion) {
		switch {
		case !trainerVersion.MatchString(t.EntryVersion):
			record("entry_unbound")
		default:
			record("ineligible")
		}
		t.TrainerHits = nil
		t.TrainerContext = nil
		return ""
	}
	app, ok := in.app(t.EntryPackage)
	if !ok || app.System == nil || app.Signer != t.EntrySigningDigest || app.Version != t.EntryVersion {
		record("profile_unbound")
		t.TrainerHits = nil
		t.TrainerContext = nil
		return ""
	}
	scope := "third_party"
	rom, api := trainerDevicePlatform(in.ROMFamily, in.AndroidAPI)
	if *app.System {
		if rom == "" {
			record("rom_profile_unavailable")
			t.TrainerHits, t.TrainerContext = nil, nil
			return ""
		}
		scope = "system"
	}
	ctx, cancel := context.WithTimeout(ctx, budget)
	defer cancel()
	tx, e := c.store.db.BeginTx(ctx, nil)
	if e != nil {
		record("selector_unavailable")
		t.TrainerHits = nil
		return ""
	}
	defer tx.Rollback()
	if run.Step != 1 && in.RevisionNote == "" {
		if len(t.TrainerHits) == 0 && t.TrainerExpIntent == "" {
			return ""
		}
		if s := c.trainerLiveHint(ctx, tx, t); s != "" {
			if len(t.TrainerHits) > 0 {
				c.trialReference(ctx, tx, run)
			}
			return s
		}
		t.TrainerHits = nil
		t.TrainerExpIntent = ""
		return ""
	}
	goal := in.Goal
	if t.Revision > 1 && run.Session != nil {
		goal = in.RevisionNote
	}
	intent := trainerIntent(goal)
	distill := rom != "" && c.trainerConsent(ctx, tx, t, "distill")
	if distill {
		t.TrainerContext = &trainerContext{ROM: rom, Scope: scope, AndroidAPI: api, Intent: intent}
	}
	if !c.trainerConsent(ctx, tx, t, "private_reuse") {
		record("policy_unavailable")
		return ""
	}
	if intent == "" {
		record("intent_unclassified")
		return ""
	}
	for _, kind := range []string{"knowledge", "strategies"} {
		h := trainerHit{Kind: kind, Intent: intent, Package: app.Package, ROM: rom, AndroidAPI: api, AppVersion: app.Version, Scope: scope, Signer: app.Signer, Tenant: t.TenantID, Device: t.DeviceID}
		if kind == "strategies" && distill {
			h.capBinding = c.trainerScopeBinding(t, rom, api)
		}
		e = tx.QueryRowContext(ctx, `SELECT a.asset_id,a.version,hint,route,status,COALESCE(l.max_steps,0) FROM control_trainer_assets a LEFT JOIN control_trainer_strategy_limits l USING(asset_id,version) WHERE `+trainerRuntimeScope+`
 AND (l.scope_mac IS NULL OR l.scope_mac=?)
 AND intent=? AND kind=? AND confidence>=40 AND (status='active' OR (? AND status='canary'))
 AND `+trainerLatestActive+`
 ORDER BY (l.scope_mac IS NOT NULL) DESC,(status='canary') DESC,confidence DESC,a.version DESC,a.asset_id LIMIT 1`, h.Package, h.AppVersion, h.Scope, h.ROM, h.AndroidAPI, h.capBinding, h.Intent, h.Kind, distill, h.capBinding).
			Scan(&h.ID, &h.Version, &h.Hint, &h.Route, &h.Status, &h.MaxSteps)
		if e != nil || trainerHints[h.Hint] == "" {
			continue
		}
		if kind == "knowledge" && t.Revision == 1 && distill && h.Status == "active" {
			h.Streak = trainerStreak(ctx, tx, h)
			h.Burst = h.Streak >= 5
		}
		t.TrainerHits = append(t.TrainerHits, h)
	}
	t.TrainerExpIntent = ""
	expHints, expIDs := recallTrainerExperiencesWithIDs(ctx, tx, app.Package, intent)
	demoHints, demoIDs := recallMemoryDemos(ctx, tx, t.TenantID, t.DeviceID, app.Package, intent)
	if len(expHints) > 0 || len(demoHints) > 0 {
		t.TrainerExpIntent = intent
		t.RecalledExpIDs = expIDs
		t.RecalledDemoIDs = demoIDs
	}
	if len(t.TrainerHits) == 0 {
		if len(expHints) > 0 || len(demoHints) > 0 {
			record("hit")
			return c.trainerLiveHint(ctx, tx, t)
		}
		record("compatible_card_missing")
		return ""
	}
	s := c.trainerLiveHint(ctx, tx, t)
	if s == "" {
		record("live_check_failed")
		t.TrainerHits = nil
		if len(expHints) > 0 || len(demoHints) > 0 {
			return c.trainerLiveHint(ctx, tx, t)
		}
	} else {
		record("hit")
		c.trialReference(ctx, tx, run)
	}
	return s
}

// recallDesensitizedAppTips dynamically recalls sanitized, closed-template Tips/Shortcuts
// and L2 golden demo summaries for the CURRENT foreground app package (even after Step 1
// launches out of Mika Dashboard into a third-party app like BOSS Zhipin).
// Never exposes raw private user text or legacy control_trainer_assets (TrainerHits).
func (c *controlPlane) recallDesensitizedAppTips(ctx context.Context, in *planV2Input, run *planV2Run) {
	c.recallDesensitizedAppTipsInternal(ctx, in, run, true)
}

func (c *controlPlane) recallDesensitizedAppTipsInternal(ctx context.Context, in *planV2Input, run *planV2Run, requireWitness bool) {
	if c == nil || c.store == nil || c.store.db == nil || in == nil || run == nil {
		return
	}
	run.Trace.recalledTips = nil
	run.Trace.recalledReflections = nil
	if planV2Dashboard(in.Package) || in.Package == "" {
		return
	}
	if run.Trace.Guarded || run.Trace.HadHold || run.Trace.Unresolved != 0 {
		return
	}
	goal := in.Goal
	if run.Session != nil && run.Session.Tree.merged() != "" {
		goal = run.Session.Tree.merged()
	}
	intent := trainerIntent(goal)
	if intent == "" {
		intent = "navigation"
	}
	qctx, cancel := context.WithTimeout(ctx, 80*time.Millisecond)
	defer cancel()
	tx, err := c.store.db.BeginTx(qctx, &sql.TxOptions{ReadOnly: true})
	if err != nil {
		return
	}
	defer tx.Rollback()
	// Enforce the exact same live consent gate as trainerRecall(): opt-out = ZERO recall!
	if !c.trainerConsentInternal(qctx, tx, &run.Trace, "private_reuse", requireWitness) {
		return
	}
	// Dual-trigger precision failure reflection recall (NEVER blocked by len(TrainerHits) > 0).
	liveSig := liveFailureSignatureForRecall(&run.Trace, in)
	reflHints, reflIDs, reflSigs := recallFailureReflections(qctx, tx, in.Package, intent, liveSig)
	for _, h := range reflHints {
		if planV2Public(h, 240) {
			run.Trace.recalledReflections = append(run.Trace.recalledReflections, h)
		}
	}
	for i, id := range reflIDs {
		if !slices.Contains(run.Trace.RecalledReflectionIDs, id) {
			run.Trace.RecalledReflectionIDs = append(run.Trace.RecalledReflectionIDs, id)
			if i < len(reflSigs) {
				run.Trace.RecalledReflectionSigs = append(run.Trace.RecalledReflectionSigs, reflSigs[i])
			}
		}
	}
	if len(run.Trace.TrainerHits) > 0 {
		return
	}
	expHints, expIDs := recallTrainerExperiencesWithIDs(qctx, tx, in.Package, intent)
	demoHints, demoIDs := recallMemoryDemos(qctx, tx, run.Trace.TenantID, run.Trace.DeviceID, in.Package, intent)
	for _, h := range append(expHints, demoHints...) {
		clean := strings.TrimSpace(redactPlanV2Summary(h))
		if clean != "" && planV2Public(clean, 240) {
			run.Trace.recalledTips = append(run.Trace.recalledTips, clean)
		}
	}
	for _, id := range expIDs {
		if !slices.Contains(run.Trace.RecalledExpIDs, id) {
			run.Trace.RecalledExpIDs = append(run.Trace.RecalledExpIDs, id)
		}
	}
	for _, id := range demoIDs {
		if !slices.Contains(run.Trace.RecalledDemoIDs, id) {
			run.Trace.RecalledDemoIDs = append(run.Trace.RecalledDemoIDs, id)
		}
	}
}
