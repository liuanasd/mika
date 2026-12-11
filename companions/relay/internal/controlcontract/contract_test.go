package controlcontract

import (
	"os"
	"path/filepath"
	"strconv"
	"strings"
	"testing"
)

func fixture(t *testing.T) string {
	t.Helper()
	dir, err := os.Getwd()
	if err != nil {
		t.Fatal(err)
	}
	for {
		path := filepath.Join(dir, "docs", "mika-v1.2", "fixtures", "control-contract-v2.tsv")
		if b, err := os.ReadFile(path); err == nil {
			return string(b)
		}
		parent := filepath.Dir(dir)
		if parent == dir {
			t.Fatal("missing shared ICD fixture")
		}
		dir = parent
	}
}

func TestSharedFixtures(t *testing.T) {
	seen := map[string]bool{}
	for _, line := range strings.Split(fixture(t), "\n") {
		line = strings.TrimSuffix(line, "\r")
		if line == "" || strings.HasPrefix(line, "#") {
			continue
		}
		c := strings.Split(line, "\t")
		if len(c) != 4 {
			t.Fatalf("invalid row %q", line)
		}
		key := c[0] + "/" + c[1]
		if seen[key] {
			t.Fatalf("duplicate case %s", key)
		}
		seen[key] = true
		t.Run(key, func(t *testing.T) {
			a := strings.Split(c[2], ",")
			integer := func(s string) int64 {
				n, err := strconv.ParseInt(s, 10, 64)
				if err != nil {
					t.Fatal(err)
				}
				return n
			}
			boolean := func(s string) bool {
				b, err := strconv.ParseBool(s)
				if err != nil {
					t.Fatal(err)
				}
				return b
			}
			var actual string
			switch c[0] {
			case "preflight":
				actual = string(preflight(t, c[2]))
			case "lease":
				if n, ok := ConservativeDeadline(integer(a[0]), integer(a[1])); ok {
					actual = strconv.FormatInt(n, 10)
				} else {
					actual = "null"
				}
			case "version":
				offered, required := RequiredCapabilities(), RequiredCapabilities()
				switch a[3] {
				case "full":
				case "missing":
					offered = []string{"fence_v1", "unknown_v1"}
				case "optional":
					offered = append(offered, "future_optional")
				case "unknown":
					offered = append(offered, "future_required")
					required = []string{"future_required"}
				default:
					t.Fatal("unknown version fixture")
				}
				actual = strconv.FormatBool(Compatible(int(integer(a[0])), int(integer(a[1])), int(integer(a[2])), offered, required))
			case "stop":
				actual = strconv.FormatBool(CanAdvanceStop(Stop(a[0]), Stop(a[1]), boolean(a[2]), boolean(a[3])))
			case "action":
				actual = strconv.FormatBool(CanAdvanceAction(Action(a[0]), Action(a[1]), Proof(a[2])))
			default:
				t.Fatalf("unknown fixture group %s", c[0])
			}
			if actual != c[3] {
				t.Fatalf("expected %s actual %s", c[3], actual)
			}
		})
	}
	if len(seen) == 0 {
		t.Fatal("empty fixture")
	}
}

func preflight(t *testing.T, input string) Check {
	t.Helper()
	f := Fence{"tenant-a", "device-a", "task-a", "boot-a", 2, 2, 2, 2, 2, 2, 2, 2, "obs-a", strings.Repeat("a", 64)}
	s := LocalState{f, true, Open, Running, AIOwned, true, false, 1000, 2000}
	p := f
	switch input {
	case "none":
	case "tenant":
		p.TenantID = "tenant-b"
	case "device":
		p.DeviceID = "device-b"
	case "task":
		p.TaskID = "task-b"
	case "boot":
		p.BootID = "boot-b"
	case "service":
		p.ServiceEpoch = 1
	case "lease":
		p.LeaseEpoch = 1
	case "revision":
		p.TaskRevision = 1
	case "auth":
		p.AuthEpoch = 1
	case "stop_epoch":
		p.StopEpoch = 1
	case "policy":
		p.PolicyEpoch = 1
	case "inference":
		p.InferenceEpoch = 1
	case "privacy":
		p.PrivacyEpoch = 1
	case "observation":
		p.ObservationID = "obs-b"
	case "scope":
		p.ScopeDigest = strings.Repeat("b", 64)
	case "zero":
		p.LeaseEpoch = 0
	case "overflow":
		p.LeaseEpoch = MaxCounter + 1
	case "legacy":
		p.TenantID = "default"
	case "bad_scope":
		p.ScopeDigest = "bad"
	case "version":
		s.Compatible = false
	case "requested":
		s.Stop = StopRequested
	case "fenced":
		s.Stop = StopFenced
	case "confirmed":
		s.Stop = StopConfirmed
	case "offline":
		s.ControlLive = false
	case "expired":
		s.NowElapsedMS = 2000
	case "clock":
		s.NowElapsedMS = -1
	case "waiting":
		s.Phase = WaitUnlock
	case "manual":
		s.Device = HumanOwned
	case "pending":
		s.UnresolvedAction = true
	default:
		t.Fatalf("unknown preflight fixture: %s", input)
	}
	return CheckPreflight(s, p)
}
