package main

import (
	"encoding/json"
	"log"
	"os"
	"strings"
	"sync"
	"time"
)

const defaultRuntimePolicyPath = "/etc/mika-relay-3a/runtime-policy.json"

// planV2AntiBanProfile carries server-owned humanization, pacing, cooldown, and
// dynamic keyword lists so anti-ban tuning takes effect on Android immediately
// without rebuilding or reinstalling the APK.
type planV2AntiBanProfile struct {
	BrowsePaceMinMs     int64    `json:"browse_pace_min_ms"`
	BrowsePaceMaxMs     int64    `json:"browse_pace_max_ms"`
	HesitationProbPct   int      `json:"hesitation_prob_pct"`
	HesitationMinMs     int64    `json:"hesitation_min_ms"`
	HesitationMaxMs     int64    `json:"hesitation_max_ms"`
	DeliveryReadMinMs   int64    `json:"delivery_read_min_ms"`
	DeliveryReadMaxMs   int64    `json:"delivery_read_max_ms"`
	PostDeliveryMinMs   int64    `json:"post_delivery_min_ms"`
	PostDeliveryMaxMs   int64    `json:"post_delivery_max_ms"`
	BatchSize           int      `json:"batch_size"`
	BatchRestMinMs      int64    `json:"batch_rest_min_ms"`
	BatchRestMaxMs      int64    `json:"batch_rest_max_ms"`
	HourlySoftCap       int      `json:"hourly_soft_cap"`
	SwipeDurMinMs                 int64    `json:"swipe_dur_min_ms"`
	SwipeDurMaxMs                 int64    `json:"swipe_dur_max_ms"`
	ExtraRiskKeywords             []string `json:"extra_risk_keywords,omitempty"`
	ExtraDeliveryLabels           []string `json:"extra_delivery_labels,omitempty"`
	HighRiskPackages              []string `json:"high_risk_packages,omitempty"`
	RequireJDScrollBeforeDelivery bool     `json:"require_jd_scroll_before_delivery"`
	SkipDetailDwellMinMs          int64    `json:"skip_detail_dwell_min_ms"`
	SkipDetailDwellMaxMs          int64    `json:"skip_detail_dwell_max_ms"`
	CooldownLockHoursOnRisk       int      `json:"cooldown_lock_hours_on_risk"`
}

// planV2PerceptionProfile carries server-owned capture and touch-routing hints.
type planV2PerceptionProfile struct {
	L2MaxBytes         int  `json:"l2_max_bytes"`
	PreferShellTouch   bool `json:"prefer_shell_touch"`
	PreferShellCapture bool `json:"prefer_shell_capture"`
}

func defaultPlanV2AntiBanProfile() planV2AntiBanProfile {
	return planV2AntiBanProfile{
		BrowsePaceMinMs:               1200,
		BrowsePaceMaxMs:               3200,
		HesitationProbPct:             15,
		HesitationMinMs:               3500,
		HesitationMaxMs:               5800,
		DeliveryReadMinMs:             5500,
		DeliveryReadMaxMs:             11500,
		PostDeliveryMinMs:             35000,
		PostDeliveryMaxMs:             85000,
		BatchSize:                     3,
		BatchRestMinMs:                80000,
		BatchRestMaxMs:                160000,
		HourlySoftCap:                 15,
		SwipeDurMinMs:                 320,
		SwipeDurMaxMs:                 660,
		HighRiskPackages:              []string{"com.hpbr.bosszhipin"},
		RequireJDScrollBeforeDelivery: true,
		SkipDetailDwellMinMs:          4500,
		SkipDetailDwellMaxMs:          8500,
		CooldownLockHoursOnRisk:       24,
	}
}

func defaultPlanV2PerceptionProfile() planV2PerceptionProfile {
	return planV2PerceptionProfile{
		L2MaxBytes:         80 * 1024,
		PreferShellTouch:   true,
		PreferShellCapture: true,
	}
}

type runtimePolicyOverride struct {
	ConfigVersion       *int                        `json:"config_version"`
	MaxLocalRetries     *int                        `json:"max_local_retries"`
	PreferL2Vision      *bool                       `json:"prefer_l2_vision"`
	AppCatalogLimit     *int                        `json:"app_catalog_limit"`
	ExploreReadOnly     *bool                       `json:"explore_readonly_fence"`
	DemoCaptureEnabled  *bool                       `json:"demo_capture_enabled"`
	MaxConsecutiveWaits *int                        `json:"max_consecutive_waits"`
	AntiBan             *runtimeAntiBanOverride     `json:"anti_ban_profile"`
	Perception          *runtimePerceptionOverride  `json:"perception_profile"`
}

type runtimeAntiBanOverride struct {
	BrowsePaceMinMs     *int64   `json:"browse_pace_min_ms"`
	BrowsePaceMaxMs     *int64   `json:"browse_pace_max_ms"`
	HesitationProbPct   *int     `json:"hesitation_prob_pct"`
	HesitationMinMs     *int64   `json:"hesitation_min_ms"`
	HesitationMaxMs     *int64   `json:"hesitation_max_ms"`
	DeliveryReadMinMs   *int64   `json:"delivery_read_min_ms"`
	DeliveryReadMaxMs   *int64   `json:"delivery_read_max_ms"`
	PostDeliveryMinMs   *int64   `json:"post_delivery_min_ms"`
	PostDeliveryMaxMs   *int64   `json:"post_delivery_max_ms"`
	BatchSize           *int     `json:"batch_size"`
	BatchRestMinMs      *int64   `json:"batch_rest_min_ms"`
	BatchRestMaxMs      *int64   `json:"batch_rest_max_ms"`
	HourlySoftCap       *int     `json:"hourly_soft_cap"`
	SwipeDurMinMs                 *int64   `json:"swipe_dur_min_ms"`
	SwipeDurMaxMs                 *int64   `json:"swipe_dur_max_ms"`
	ExtraRiskKeywords             []string `json:"extra_risk_keywords"`
	ExtraDeliveryLabels           []string `json:"extra_delivery_labels"`
	HighRiskPackages              []string `json:"high_risk_packages"`
	RequireJDScrollBeforeDelivery *bool    `json:"require_jd_scroll_before_delivery"`
	SkipDetailDwellMinMs          *int64   `json:"skip_detail_dwell_min_ms"`
	SkipDetailDwellMaxMs          *int64   `json:"skip_detail_dwell_max_ms"`
	CooldownLockHoursOnRisk       *int     `json:"cooldown_lock_hours_on_risk"`
}

type runtimePerceptionOverride struct {
	L2MaxBytes         *int  `json:"l2_max_bytes"`
	PreferShellTouch   *bool `json:"prefer_shell_touch"`
	PreferShellCapture *bool `json:"prefer_shell_capture"`
}

type runtimePolicyStore struct {
	mu          sync.Mutex
	path        string
	lastCheck   time.Time
	lastModTime time.Time
	lastSize    int64
	loaded      bool
	cached      planV2RuntimeConfig
}

var globalRuntimePolicy = &runtimePolicyStore{}

func runtimePolicyPath() string {
	if p := strings.TrimSpace(os.Getenv("MIKA_RUNTIME_POLICY_FILE")); p != "" {
		return p
	}
	return defaultRuntimePolicyPath
}

func clampInt(v, lo, hi int) int {
	if v < lo {
		return lo
	}
	if v > hi {
		return hi
	}
	return v
}

func clampInt64(v, lo, hi int64) int64 {
	if v < lo {
		return lo
	}
	if v > hi {
		return hi
	}
	return v
}

func sanitizeKeywords(list []string, maxItems, maxLen int) []string {
	if len(list) == 0 {
		return nil
	}
	out := make([]string, 0, min(len(list), maxItems))
	seen := make(map[string]struct{}, len(list))
	for _, raw := range list {
		s := strings.TrimSpace(raw)
		if s == "" || len([]rune(s)) > maxLen {
			continue
		}
		if _, dup := seen[s]; dup {
			continue
		}
		seen[s] = struct{}{}
		out = append(out, s)
		if len(out) >= maxItems {
			break
		}
	}
	return out
}

func applyRuntimePolicyBytes(base planV2RuntimeConfig, raw []byte) (planV2RuntimeConfig, error) {
	var ov runtimePolicyOverride
	if err := json.Unmarshal(raw, &ov); err != nil {
		return base, err
	}
	cfg := base
	if ov.ConfigVersion != nil {
		cfg.ConfigVersion = clampInt(*ov.ConfigVersion, 1, 100000)
	}
	if ov.MaxLocalRetries != nil {
		cfg.MaxLocalRetries = clampInt(*ov.MaxLocalRetries, 4, 60)
	}
	if ov.PreferL2Vision != nil {
		cfg.PreferL2Vision = *ov.PreferL2Vision
	}
	if ov.AppCatalogLimit != nil {
		cfg.AppCatalogLimit = clampInt(*ov.AppCatalogLimit, 10, 120)
	}
	if ov.ExploreReadOnly != nil {
		cfg.ExploreReadOnly = *ov.ExploreReadOnly
	}
	if ov.DemoCaptureEnabled != nil {
		cfg.DemoCaptureEnabled = *ov.DemoCaptureEnabled
	}
	if ov.MaxConsecutiveWaits != nil {
		cfg.MaxConsecutiveWaits = clampInt(*ov.MaxConsecutiveWaits, 1, 6)
	}
	ab := defaultPlanV2AntiBanProfile()
	if cfg.AntiBan != nil {
		ab = *cfg.AntiBan
	}
	if ov.AntiBan != nil {
		a := ov.AntiBan
		if a.BrowsePaceMinMs != nil {
			ab.BrowsePaceMinMs = clampInt64(*a.BrowsePaceMinMs, 200, 10000)
		}
		if a.BrowsePaceMaxMs != nil {
			ab.BrowsePaceMaxMs = clampInt64(*a.BrowsePaceMaxMs, ab.BrowsePaceMinMs, 15000)
		}
		if ab.BrowsePaceMaxMs < ab.BrowsePaceMinMs {
			ab.BrowsePaceMaxMs = ab.BrowsePaceMinMs
		}
		if a.HesitationProbPct != nil {
			ab.HesitationProbPct = clampInt(*a.HesitationProbPct, 0, 60)
		}
		if a.HesitationMinMs != nil {
			ab.HesitationMinMs = clampInt64(*a.HesitationMinMs, 500, 15000)
		}
		if a.HesitationMaxMs != nil {
			ab.HesitationMaxMs = clampInt64(*a.HesitationMaxMs, ab.HesitationMinMs, 20000)
		}
		if ab.HesitationMaxMs < ab.HesitationMinMs {
			ab.HesitationMaxMs = ab.HesitationMinMs
		}
		if a.DeliveryReadMinMs != nil {
			ab.DeliveryReadMinMs = clampInt64(*a.DeliveryReadMinMs, 1000, 30000)
		}
		if a.DeliveryReadMaxMs != nil {
			ab.DeliveryReadMaxMs = clampInt64(*a.DeliveryReadMaxMs, ab.DeliveryReadMinMs, 45000)
		}
		if ab.DeliveryReadMaxMs < ab.DeliveryReadMinMs {
			ab.DeliveryReadMaxMs = ab.DeliveryReadMinMs
		}
		if a.PostDeliveryMinMs != nil {
			ab.PostDeliveryMinMs = clampInt64(*a.PostDeliveryMinMs, 5000, 180000)
		}
		if a.PostDeliveryMaxMs != nil {
			ab.PostDeliveryMaxMs = clampInt64(*a.PostDeliveryMaxMs, ab.PostDeliveryMinMs, 300000)
		}
		if ab.PostDeliveryMaxMs < ab.PostDeliveryMinMs {
			ab.PostDeliveryMaxMs = ab.PostDeliveryMinMs
		}
		if a.BatchSize != nil {
			ab.BatchSize = clampInt(*a.BatchSize, 2, 20)
		}
		if a.BatchRestMinMs != nil {
			ab.BatchRestMinMs = clampInt64(*a.BatchRestMinMs, 15000, 300000)
		}
		if a.BatchRestMaxMs != nil {
			ab.BatchRestMaxMs = clampInt64(*a.BatchRestMaxMs, ab.BatchRestMinMs, 600000)
		}
		if ab.BatchRestMaxMs < ab.BatchRestMinMs {
			ab.BatchRestMaxMs = ab.BatchRestMinMs
		}
		if a.HourlySoftCap != nil {
			ab.HourlySoftCap = clampInt(*a.HourlySoftCap, 5, 100)
		}
		if a.SwipeDurMinMs != nil {
			ab.SwipeDurMinMs = clampInt64(*a.SwipeDurMinMs, 160, 1200)
		}
		if a.SwipeDurMaxMs != nil {
			ab.SwipeDurMaxMs = clampInt64(*a.SwipeDurMaxMs, ab.SwipeDurMinMs, 2000)
		}
		if ab.SwipeDurMaxMs < ab.SwipeDurMinMs {
			ab.SwipeDurMaxMs = ab.SwipeDurMinMs
		}
		ab.ExtraRiskKeywords = sanitizeKeywords(a.ExtraRiskKeywords, 24, 32)
		ab.ExtraDeliveryLabels = sanitizeKeywords(a.ExtraDeliveryLabels, 16, 24)
		if len(a.HighRiskPackages) > 0 {
			ab.HighRiskPackages = sanitizeKeywords(a.HighRiskPackages, 32, 96)
		}
		if a.RequireJDScrollBeforeDelivery != nil {
			ab.RequireJDScrollBeforeDelivery = *a.RequireJDScrollBeforeDelivery
		}
		if a.SkipDetailDwellMinMs != nil {
			ab.SkipDetailDwellMinMs = clampInt64(*a.SkipDetailDwellMinMs, 1000, 20000)
		}
		if a.SkipDetailDwellMaxMs != nil {
			ab.SkipDetailDwellMaxMs = clampInt64(*a.SkipDetailDwellMaxMs, ab.SkipDetailDwellMinMs, 30000)
		}
		if ab.SkipDetailDwellMaxMs < ab.SkipDetailDwellMinMs {
			ab.SkipDetailDwellMaxMs = ab.SkipDetailDwellMinMs
		}
		if a.CooldownLockHoursOnRisk != nil {
			ab.CooldownLockHoursOnRisk = clampInt(*a.CooldownLockHoursOnRisk, 1, 168)
		}
	}
	cfg.AntiBan = &ab

	perc := defaultPlanV2PerceptionProfile()
	if cfg.Perception != nil {
		perc = *cfg.Perception
	}
	if ov.Perception != nil {
		if ov.Perception.L2MaxBytes != nil {
			perc.L2MaxBytes = clampInt(*ov.Perception.L2MaxBytes, 32*1024, 160*1024)
		}
		if ov.Perception.PreferShellTouch != nil {
			perc.PreferShellTouch = *ov.Perception.PreferShellTouch
		}
		if ov.Perception.PreferShellCapture != nil {
			perc.PreferShellCapture = *ov.Perception.PreferShellCapture
		}
	}
	cfg.Perception = &perc
	return cfg, nil
}

// currentPlanV2RuntimeConfig returns the live runtime config, hot-reloading from
// /etc/mika-relay-3a/runtime-policy.json (or MIKA_RUNTIME_POLICY_FILE) whenever
// its mtime/size changes (stat throttled to at most once every 5s).
func currentPlanV2RuntimeConfig() planV2RuntimeConfig {
	return globalRuntimePolicy.get(runtimePolicyPath(), time.Now())
}

func (s *runtimePolicyStore) get(path string, now time.Time) planV2RuntimeConfig {
	s.mu.Lock()
	defer s.mu.Unlock()
	if s.path != path {
		s.path = path
		s.loaded = false
		s.lastCheck = time.Time{}
		s.lastModTime = time.Time{}
		s.lastSize = 0
	}
	if s.loaded && now.Sub(s.lastCheck) < 5*time.Second {
		return cloneRuntimeConfig(s.cached)
	}
	s.lastCheck = now
	fi, err := os.Stat(path)
	if err != nil {
		if !s.loaded {
			s.cached = defaultPlanV2RuntimeConfig()
			s.loaded = true
		}
		return cloneRuntimeConfig(s.cached)
	}
	if s.loaded && fi.ModTime().Equal(s.lastModTime) && fi.Size() == s.lastSize {
		return cloneRuntimeConfig(s.cached)
	}
	if fi.Size() > 64*1024 {
		log.Printf("runtime_policy state=ignored reason=file_too_large path=%s size=%d", path, fi.Size())
		if !s.loaded {
			s.cached = defaultPlanV2RuntimeConfig()
			s.loaded = true
		}
		return cloneRuntimeConfig(s.cached)
	}
	raw, err := os.ReadFile(path)
	if err != nil {
		if !s.loaded {
			s.cached = defaultPlanV2RuntimeConfig()
			s.loaded = true
		}
		return cloneRuntimeConfig(s.cached)
	}
	parsed, err := applyRuntimePolicyBytes(defaultPlanV2RuntimeConfig(), raw)
	if err != nil {
		log.Printf("runtime_policy state=parse_error path=%s err=%v", path, err)
		if !s.loaded {
			s.cached = defaultPlanV2RuntimeConfig()
			s.loaded = true
		}
		return cloneRuntimeConfig(s.cached)
	}
	s.cached = parsed
	s.lastModTime = fi.ModTime()
	s.lastSize = fi.Size()
	s.loaded = true
	log.Printf("runtime_policy state=reloaded path=%s config_version=%d post_delivery_ms=%d..%d batch=%d cap=%d",
		path, parsed.ConfigVersion, parsed.AntiBan.PostDeliveryMinMs, parsed.AntiBan.PostDeliveryMaxMs,
		parsed.AntiBan.BatchSize, parsed.AntiBan.HourlySoftCap)
	return cloneRuntimeConfig(s.cached)
}

func cloneRuntimeConfig(in planV2RuntimeConfig) planV2RuntimeConfig {
	out := in
	if in.AntiBan != nil {
		ab := *in.AntiBan
		if len(in.AntiBan.ExtraRiskKeywords) > 0 {
			ab.ExtraRiskKeywords = append([]string(nil), in.AntiBan.ExtraRiskKeywords...)
		}
		if len(in.AntiBan.ExtraDeliveryLabels) > 0 {
			ab.ExtraDeliveryLabels = append([]string(nil), in.AntiBan.ExtraDeliveryLabels...)
		}
		if len(in.AntiBan.HighRiskPackages) > 0 {
			ab.HighRiskPackages = append([]string(nil), in.AntiBan.HighRiskPackages...)
		}
		out.AntiBan = &ab
	}
	if in.Perception != nil {
		p := *in.Perception
		out.Perception = &p
	}
	return out
}

func isHighRiskPackage(cfg planV2RuntimeConfig, pkg string) bool {
	if pkg == "" || cfg.AntiBan == nil {
		return false
	}
	for _, p := range cfg.AntiBan.HighRiskPackages {
		if strings.EqualFold(strings.TrimSpace(p), strings.TrimSpace(pkg)) {
			return true
		}
	}
	return false
}
