package main

import (
	"context"
	"database/sql"
	"encoding/json"
	"net/http"
	"strings"
	"time"
	"unicode"
)

const appAliasSchema = `
CREATE TABLE IF NOT EXISTS control_app_aliases (
 alias_norm TEXT NOT NULL,
 package_name TEXT NOT NULL,
 source TEXT NOT NULL CHECK(source IN ('seed','llm','user_confirmed')),
 hits INTEGER NOT NULL DEFAULT 1,
 failures INTEGER NOT NULL DEFAULT 0,
 confidence INTEGER NOT NULL DEFAULT 70,
 updated_at INTEGER NOT NULL,
 PRIMARY KEY(alias_norm, package_name)
);
CREATE INDEX IF NOT EXISTS app_alias_lookup ON control_app_aliases(alias_norm, confidence DESC);
`

// planV2RuntimeConfig is delivered by Relay in /api/v1/auth/device and /api/v1/agent/step
// so Android adopts server-side tuning (retries, catalog size, explore fence, demo capture)
// immediately without requiring a client APK rebuild.
type planV2RuntimeConfig struct {
	ConfigVersion       int                      `json:"config_version"`
	MaxLocalRetries     int                      `json:"max_local_retries"`
	PreferL2Vision      bool                     `json:"prefer_l2_vision"`
	AppCatalogLimit     int                      `json:"app_catalog_limit"`
	ExploreReadOnly     bool                     `json:"explore_readonly_fence"`
	DemoCaptureEnabled  bool                     `json:"demo_capture_enabled"`
	MaxConsecutiveWaits int                      `json:"max_consecutive_waits"`
	AntiBan             *planV2AntiBanProfile    `json:"anti_ban_profile,omitempty"`
	Perception          *planV2PerceptionProfile `json:"perception_profile,omitempty"`
}

func defaultPlanV2RuntimeConfig() planV2RuntimeConfig {
	ab := defaultPlanV2AntiBanProfile()
	perc := defaultPlanV2PerceptionProfile()
	return planV2RuntimeConfig{
		ConfigVersion:       2,
		MaxLocalRetries:     24,
		PreferL2Vision:      true,
		AppCatalogLimit:     80,
		ExploreReadOnly:     true,
		DemoCaptureEnabled:  true,
		MaxConsecutiveWaits: 3,
		AntiBan:             &ab,
		Perception:          &perc,
	}
}

type planV2CatalogApp struct {
	Package string `json:"package_name"`
	Label   string `json:"label"`
}

type planV2PendingAlias struct {
	Alias   string `json:"alias"`
	Package string `json:"package_name"`
	Source  string `json:"source"`
}

// Built-in deterministic seed map covering high-frequency CN/EN/abbreviation aliases.
// Zero network cost, zero memory bloat; user/LLM confirmed entries extend this in SQLite.
var seedAppAliases = map[string][]string{
	"wechat":    {"com.tencent.mm"},
	"wx":        {"com.tencent.mm"},
	"微信":        {"com.tencent.mm"},
	"xhs":       {"com.xingin.xhs"},
	"xiaohongshu": {"com.xingin.xhs"},
	"rednote":   {"com.xingin.xhs"},
	"小红书":       {"com.xingin.xhs"},
	"b站":        {"tv.danmaku.bili"},
	"bilibili":  {"tv.danmaku.bili"},
	"哔哩哔哩":      {"tv.danmaku.bili"},
	"amap":      {"com.autonavi.minimap"},
	"gaode":     {"com.autonavi.minimap"},
	"高德":        {"com.autonavi.minimap"},
	"高德地图":      {"com.autonavi.minimap"},
	"boss":      {"com.hpbr.bosszhipin"},
	"boss直聘":    {"com.hpbr.bosszhipin"},
	"直聘":        {"com.hpbr.bosszhipin"},
	"douyin":    {"com.ss.android.ugc.aweme"},
	"tiktok":    {"com.ss.android.ugc.aweme", "com.zhiliaoapp.musically"},
	"抖音":        {"com.ss.android.ugc.aweme"},
	"taobao":    {"com.taobao.taobao"},
	"tb":        {"com.taobao.taobao"},
	"淘宝":        {"com.taobao.taobao"},
	"jd":        {"com.jingdong.app.mall"},
	"jingdong":  {"com.jingdong.app.mall"},
	"京东":        {"com.jingdong.app.mall"},
	"pdd":       {"com.xunmeng.pinduoduo"},
	"拼多多":       {"com.xunmeng.pinduoduo"},
	"meituan":   {"com.sankuai.meituan"},
	"美团":        {"com.sankuai.meituan"},
	"eleme":     {"me.ele"},
	"饿了么":       {"me.ele"},
	"feishu":    {"com.ss.android.lark"},
	"lark":      {"com.ss.android.lark"},
	"飞书":        {"com.ss.android.lark"},
	"dingtalk":  {"com.alibaba.android.rimet"},
	"钉钉":        {"com.alibaba.android.rimet"},
	"qq":        {"com.tencent.mobileqq"},
	"zhihu":     {"com.zhihu.android"},
	"知乎":        {"com.zhihu.android"},
	"weibo":     {"com.sina.weibo"},
	"微博":        {"com.sina.weibo"},
	"didi":      {"com.sdu.didi.psnger"},
	"滴滴":        {"com.sdu.didi.psnger"},
	"ctrip":     {"ctrip.android.view"},
	"trip":      {"ctrip.android.view"},
	"携程":        {"ctrip.android.view"},
	"netease":   {"com.netease.cloudmusic"},
	"网易云":       {"com.netease.cloudmusic"},
	"网易云音乐":     {"com.netease.cloudmusic"},
	"qqmusic":   {"com.tencent.qqmusic"},
	"qq音乐":      {"com.tencent.qqmusic"},
	"kugou":     {"com.kugou.android"},
	"酷狗":        {"com.kugou.android"},
	"baidu":     {"com.baidu.searchbox"},
	"百度":        {"com.baidu.searchbox"},
	"baidumap":  {"com.baidu.BaiduMap"},
	"百度地图":      {"com.baidu.BaiduMap"},
	"xianyu":    {"com.taobao.idlefish"},
	"闲鱼":        {"com.taobao.idlefish"},
	"quark":     {"com.quark.browser"},
	"夸克":        {"com.quark.browser"},
	"capcut":    {"com.lemon.lv", "com.lemon.lvoverseas"},
	"剪映":        {"com.lemon.lv"},
	"alipay":    {"com.eg.android.AlipayGphone"},
	"zfb":       {"com.eg.android.AlipayGphone"},
	"支付宝":       {"com.eg.android.AlipayGphone"},
	"settings":  {"com.android.settings"},
	"设置":        {"com.android.settings"},
	"系统设置":      {"com.android.settings"},
	"camera":    {"com.android.camera", "com.vivo.camera"},
	"相机":        {"com.android.camera", "com.vivo.camera"},
	"chrome":    {"com.android.chrome"},
	"browser":   {"com.android.browser", "com.vivo.browser", "com.android.chrome"},
	"浏览器":       {"com.vivo.browser", "com.android.browser", "com.android.chrome"},
	"notes":     {"com.vivo.notes", "com.miui.notes"},
	"便签":        {"com.vivo.notes", "com.miui.notes"},
	"备忘录":       {"com.vivo.notes", "com.miui.notes"},
	"clock":     {"com.android.deskclock", "com.vivo.clock"},
	"闹钟":        {"com.android.deskclock", "com.vivo.clock"},
	"时钟":        {"com.android.deskclock", "com.vivo.clock"},
	"calendar":  {"com.bbk.calendar", "com.android.calendar"},
	"日历":        {"com.bbk.calendar", "com.android.calendar"},
}

func normAliasToken(s string) string {
	var b strings.Builder
	for _, r := range strings.ToLower(strings.TrimSpace(s)) {
		if unicode.IsSpace(r) || unicode.IsPunct(r) || unicode.IsSymbol(r) {
			continue
		}
		b.WriteRune(r)
	}
	return b.String()
}

// extractGoalAliasCandidates pulls short candidate alias substrings from a user goal
// (ASCII tokens >= 2 chars, mixed tokens like "b站", and 2..6-char CJK windows).
func extractGoalAliasCandidates(goal string) []string {
	low := strings.ToLower(strings.TrimSpace(goal))
	if low == "" {
		return nil
	}
	seen := map[string]bool{}
	var out []string
	add := func(s string) {
		s = normAliasToken(s)
		if len([]rune(s)) < 2 || len([]rune(s)) > 20 || seen[s] {
			return
		}
		seen[s] = true
		out = append(out, s)
	}
	// 1. ASCII / alphanumeric tokens (e.g. wechat, xhs, amap, boss, jd, pdd)
	var cur []rune
	for _, r := range low {
		if (r >= 'a' && r <= 'z') || (r >= '0' && r <= '9') {
			cur = append(cur, r)
		} else {
			if len(cur) >= 2 {
				add(string(cur))
			}
			cur = cur[:0]
		}
	}
	if len(cur) >= 2 {
		add(string(cur))
	}
	// 2. Mixed/CJK windows (e.g. "b站", "小红书", "网易云", "boss直聘")
	folded := []rune(normAliasToken(low))
	for i := 0; i < len(folded); i++ {
		for w := 2; w <= 6 && i+w <= len(folded); w++ {
			add(string(folded[i : i+w]))
		}
	}
	return out
}

func sanitizeCatalogApps(raw []planV2CatalogApp, allowSensitive bool) []planV2CatalogApp {
	if len(raw) == 0 {
		return nil
	}
	limit := min(len(raw), 100)
	seen := map[string]bool{}
	out := make([]planV2CatalogApp, 0, limit)
	for _, item := range raw {
		if len(out) >= limit {
			break
		}
		pkg := strings.TrimSpace(item.Package)
		label := strings.TrimSpace(item.Label)
		if pkg == "" || label == "" || seen[pkg] || !packagePattern.MatchString(pkg) || len(pkg) > 160 || planV2Dashboard(pkg) {
			continue
		}
		if !allowSensitive && (trainingSensitivePkg.MatchString(pkg) || planV2LiveProtected.MatchString(label)) {
			continue
		}
		if !boundedText(label, 96) {
			continue
		}
		seen[pkg] = true
		out = append(out, planV2CatalogApp{Package: pkg, Label: label})
	}
	return out
}

// resolveFuzzyApp runs a 3-tier funnel strictly within the device's installed catalog:
//   Tier 1: Seed CN/EN/abbreviation map + direct label/subsequence hit
//   Tier 2: SQLite control_app_aliases deterministic cache
//   Tier 3: Lightweight LLM semantic match (MaxTokens=64) when Tier 1 & 2 miss
// Returns (matchedApp, aliasUsed, source, matched).
func (c *controlPlane) resolveFuzzyApp(
	ctx context.Context,
	goal string,
	catalog []planV2CatalogApp,
	allowLLM bool,
) (planV2CatalogApp, string, string, bool) {
	if len(catalog) == 0 || strings.TrimSpace(goal) == "" {
		return planV2CatalogApp{}, "", "", false
	}
	byPkg := make(map[string]planV2CatalogApp, len(catalog))
	for _, a := range catalog {
		byPkg[a.Package] = a
	}
	tokens := extractGoalAliasCandidates(goal)
	if len(tokens) == 0 {
		return planV2CatalogApp{}, "", "", false
	}

	// Tier 1a: Exact / contained label match against installed catalog.
	goalNorm := normAliasToken(goal)
	var bestLabel planV2CatalogApp
	bestLen := 0
	for _, a := range catalog {
		ln := normAliasToken(a.Label)
		if len([]rune(ln)) >= 2 && strings.Contains(goalNorm, ln) && len(ln) > bestLen {
			bestLabel = a
			bestLen = len(ln)
		}
	}
	if bestLen > 0 {
		return bestLabel, normAliasToken(bestLabel.Label), "seed", true
	}

	// Tier 1b: Built-in CN/EN/abbreviation seed dictionary.
	for _, tok := range tokens {
		if pkgs, ok := seedAppAliases[tok]; ok {
			for _, pkg := range pkgs {
				if app, installed := byPkg[pkg]; installed {
					return app, tok, "seed", true
				}
			}
		}
	}

	// Tier 2: Persistent SQLite alias table (control_app_aliases).
	if c != nil && c.store != nil && c.store.db != nil {
		for _, tok := range tokens {
			var pkg string
			var conf int
			err := c.store.db.QueryRowContext(ctx, `SELECT package_name, confidence FROM control_app_aliases
 WHERE alias_norm=? AND confidence>=55 AND failures<3 ORDER BY confidence DESC, hits DESC LIMIT 1`, tok).Scan(&pkg, &conf)
			if err == nil {
				if app, installed := byPkg[pkg]; installed {
					return app, tok, "cache", true
				}
			}
		}
	}

	// Tier 3: Lightweight LLM semantic fallback over the installed catalog (only when missed).
	if !allowLLM || c == nil || c.upstream == nil || c.upstream.gateway == nil {
		return planV2CatalogApp{}, "", "", false
	}
	routes := c.upstream.gateway.snapshot()
	if routes == nil || routes.primary.name == "" {
		return planV2CatalogApp{}, "", "", false
	}
	list := make([]string, 0, min(len(catalog), 60))
	for i, a := range catalog {
		if i >= 60 {
			break
		}
		list = append(list, a.Package+"="+a.Label)
	}
	reqPayload, _ := json.Marshal(map[string]any{
		"goal":           goal,
		"installed_apps": list,
	})
	sys := `你是 Android 应用语义匹配器。根据用户目标，从 installed_apps 中选出最匹配的一个已安装应用（支持中英文互译、简称、拼音、昵称）。如果目标没有明确或隐含指向列表中的某个应用，返回 {"package_name":"","alias":""}。仅返回一行 JSON：{"package_name":"com.xxx","alias":"用户称呼"}。`
	req := modelRequest{
		planV2:    true,
		routes:    routes,
		Model:     routes.primary.name,
		MaxTokens: 64,
		Messages: []modelMessage{
			stringMessage("system", sys),
			stringMessage("user", string(reqPayload)),
		},
	}
	callCtx, cancel := context.WithTimeout(ctx, 8*time.Second)
	defer cancel()
	resp, err := c.upstream.chatPhoneStep(callCtx, req, time.Now().Add(8*time.Second))
	if err != nil || len(resp.Choices) == 0 {
		return planV2CatalogApp{}, "", "", false
	}
	var raw string
	if json.Unmarshal(resp.Choices[0].Message.Content, &raw) != nil {
		return planV2CatalogApp{}, "", "", false
	}
	raw = strings.TrimSpace(raw)
	raw = strings.TrimSuffix(strings.TrimPrefix(raw, "```json\n"), "```")
	raw = strings.TrimSuffix(strings.TrimPrefix(raw, "```"), "```")
	var parsed struct {
		Package string `json:"package_name"`
		Alias   string `json:"alias"`
	}
	if json.Unmarshal([]byte(strings.TrimSpace(raw)), &parsed) != nil || parsed.Package == "" {
		return planV2CatalogApp{}, "", "", false
	}
	app, installed := byPkg[parsed.Package]
	if !installed {
		return planV2CatalogApp{}, "", "", false
	}
	alias := normAliasToken(parsed.Alias)
	if alias == "" {
		alias = tokens[0]
	}
	return app, alias, "llm", true
}

// crystallizeAppAlias persists a verified alias -> package_name mapping into SQLite
// after an open_app action succeeds, promoting repeated hits to deterministic rules.
func (c *controlPlane) crystallizeAppAlias(ctx context.Context, tx *sql.Tx, alias, pkg, source string) error {
	alias = normAliasToken(alias)
	if tx == nil || len([]rune(alias)) < 2 || len([]rune(alias)) > 24 || !packagePattern.MatchString(pkg) || planV2Dashboard(pkg) {
		return nil
	}
	if source != "seed" && source != "llm" && source != "user_confirmed" {
		source = "llm"
	}
	initConf := 72
	if source == "user_confirmed" || source == "seed" {
		initConf = 90
	}
	now := c.now().Unix()
	_, err := tx.ExecContext(ctx, `INSERT INTO control_app_aliases(alias_norm,package_name,source,hits,failures,confidence,updated_at)
 VALUES(?,?,?,1,0,?,?)
 ON CONFLICT(alias_norm,package_name) DO UPDATE SET
  hits=hits+1,
  confidence=MIN(98, confidence+6),
  source=CASE WHEN excluded.source='user_confirmed' THEN 'user_confirmed' ELSE source END,
  updated_at=excluded.updated_at`, alias, pkg, source, initConf, now)
	return err
}

// serveResolveApp handles POST /api/v1/apps/resolve for standalone fuzzy app resolution.
func (c *controlPlane) serveResolveApp(w http.ResponseWriter, r *http.Request, id controlIdentity) {
	var req struct {
		Goal          string             `json:"goal"`
		InstalledApps []planV2CatalogApp `json:"installed_apps"`
	}
	if !decodeControl(w, r, 32<<10, &req) {
		return
	}
	if !boundedText(req.Goal, 512) || strings.TrimSpace(req.Goal) == "" {
		controlError(w, http.StatusBadRequest, "INVALID_GOAL")
		return
	}
	allowSens := strings.Contains(strings.ToLower(r.Header.Get(safetyOverrideHeader)), "s1") &&
		strings.Contains(strings.ToLower(r.Header.Get(safetyOverrideHeader)), "s2") &&
		strings.Contains(strings.ToLower(r.Header.Get(safetyOverrideHeader)), "s3")
	catalog := sanitizeCatalogApps(req.InstalledApps, allowSens)
	app, alias, source, ok := c.resolveFuzzyApp(r.Context(), req.Goal, catalog, true)
	if !ok {
		writeJSON(w, http.StatusOK, map[string]any{"matched": false})
		return
	}
	writeJSON(w, http.StatusOK, map[string]any{
		"matched":      true,
		"package_name": app.Package,
		"label":        app.Label,
		"alias":        alias,
		"source":       source,
	})
}
