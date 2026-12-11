package controlcontract

import (
	"os"
	"path/filepath"
	"strings"
	"testing"
)

func TestSafetyPolicyFixtures(t *testing.T) {
	dir, err := os.Getwd()
	if err != nil {
		t.Fatal(err)
	}
	var data []byte
	for {
		data, err = os.ReadFile(filepath.Join(dir, "docs", "mika-v1.2", "fixtures", "safety-policy-v1.tsv"))
		if err == nil {
			break
		}
		next := filepath.Dir(dir)
		if next == dir {
			t.Fatal("missing fixture")
		}
		dir = next
	}
	seen := map[string]bool{}
	for _, line := range strings.Split(string(data), "\n") {
		line = strings.TrimSuffix(line, "\r")
		if line == "" || strings.HasPrefix(line, "#") {
			continue
		}
		c := strings.Split(line, "\t")
		if len(c) != 4 || seen[c[0]+"/"+c[1]] {
			t.Fatal("invalid fixture")
		}
		seen[c[0]+"/"+c[1]] = true
		t.Run(c[0]+"/"+c[1], func(t *testing.T) {
			a := strings.Split(c[2], ",")
			var actual string
			switch c[0] {
			case "prompt":
				if a[1] != "true" && a[1] != "false" {
					t.Fatal("invalid bool")
				}
				actual = "false"
				if MayPlace(a[0], a[1] == "true", a[2]) {
					actual = "true"
				}
			case "policy":
				actual = safetyCandidateFixture(t, a[0], a[1], a[2])
			default:
				t.Fatal("unknown fixture group")
			}
			if actual != c[3] {
				t.Fatalf("expected %s actual %s", c[3], actual)
			}
		})
	}
	if len(seen) == 0 {
		t.Fatal("empty fixture")
	}
	t.Logf("shared safety fixtures: %d", len(seen))
}

func safetyCandidateFixture(t *testing.T, tool, v, mutation string) string {
	m := ScopeManifest{"tenant-a", "device-a", "task-a", 2, 2, 2, strings.Repeat("a", 64), []string{"com.android.settings"}, []string{"BACK", "OBSERVE", "OPEN_APP", "SCROLL", "SEMANTIC_CLICK"}}
	digest := func(m ScopeManifest) string {
		d, ok := ScopeDigest(m)
		if !ok {
			t.Fatal("bad manifest")
		}
		return d
	}
	p := Fence{"tenant-a", "device-a", "task-a", "boot-a", 2, 2, 2, 2, 2, 2, 2, 2, "obs-a", digest(m)}
	l := LocalState{p, true, Open, Running, AIOwned, true, false, 1000, 2000}
	effect := "REVIEWED_NAVIGATION"
	if v == "OBSERVE" {
		effect = "REVIEWED_READ"
	}
	f := SafetyFacts{"CLOUD_MODEL", "REVIEWED_NATIVE", "REVIEWED_SAFE", effect, "com.android.settings", "com.android.settings", true, true, true, &l, &p, &m}
	key, x, _ := strings.Cut(mutation, ":")
	switch key {
	case "none":
	case "origin":
		f.Origin = x
	case "binding":
		f.Binding = x
	case "page":
		f.Page = x
	case "effect":
		f.Effect = x
	case "current":
		f.CurrentPackage = x
	case "target":
		f.TargetPackage = x
	case "unverified":
		f.TargetVerified = false
	case "args":
		f.ExactArguments = false
	case "edge":
		f.NavigationEdgeReviewed = false
	case "no_local":
		f.Local = nil
	case "no_proposal":
		f.Proposal = nil
	case "no_manifest":
		f.Manifest = nil
	case "scope_tenant":
		m.TenantID = "tenant-b"
	case "scope_revision":
		m.TaskRevision = 3
	case "scope_auth":
		m.AuthEpoch = 3
	case "scope_policy":
		m.PolicyEpoch = 3
	case "scope_digest":
		p.ScopeDigest = strings.Repeat("b", 64)
	case "scope_wider":
		m.Packages = []string{"com.android.settings", "com.other"}
		p.ScopeDigest = digest(m)
		l.Fence = p
	case "scope_verb":
		m.AllowedVerbs = []string{"BACK"}
		p.ScopeDigest = digest(m)
		l.Fence = p
	case "stale":
		l.Fence.ObservationID = "obs-b"
	case "privacy":
		l.Fence.PrivacyEpoch = 3
	case "inference":
		l.Fence.InferenceEpoch = 3
	case "boot":
		l.Fence.BootID = "boot-b"
	case "lease_epoch":
		l.Fence.LeaseEpoch = 3
	case "stopped":
		l.Stop = StopRequested
	case "offline":
		l.ControlLive = false
	case "expired":
		l.NowElapsedMS = 2000
	case "manual":
		l.Device = HumanOwned
	case "pending":
		l.UnresolvedAction = true
	case "version":
		l.Compatible = false
	case "waiting":
		l.Phase = WaitReconcile
	case "empty":
		f = SafetyFacts{}
	default:
		t.Fatal("unknown mutation")
	}
	return ScreenCandidate(tool, v, f)
}

func TestSafetyInvalidGoValues(t *testing.T) {
	if MayPlace("invented", true, "SYSTEM_POLICY") || MayPlace("COMPILED_POLICY", true, "invented") {
		t.Fatal("invalid prompt enum accepted")
	}
	if ScreenCandidate("phone_observe", "OBSERVE", SafetyFacts{}) == "CANDIDATE_ONLY" {
		t.Fatal("zero facts accepted")
	}
	for _, mutation := range []string{"origin:invented", "binding:invented", "page:invented", "effect:invented"} {
		if safetyCandidateFixture(t, "phone_observe", "OBSERVE", mutation) == "CANDIDATE_ONLY" {
			t.Fatal("invalid fact accepted")
		}
	}
}
