package controlcontract

import (
	"os"
	"path/filepath"
	"strconv"
	"strings"
	"testing"
)

func refsFixture(t *testing.T) string {
	t.Helper()
	d, e := os.Getwd()
	if e != nil {
		t.Fatal(e)
	}
	for {
		if b, e := os.ReadFile(filepath.Join(d, "docs", "mika-v1.2", "fixtures", "control-refs-v2.tsv")); e == nil {
			return string(b)
		}
		p := filepath.Dir(d)
		if p == d {
			t.Fatal("missing refs fixture")
		}
		d = p
	}
}
func TestSharedReferences(t *testing.T) {
	seen := map[string]bool{}
	for _, line := range strings.Split(refsFixture(t), "\n") {
		line = strings.TrimSuffix(line, "\r")
		if line == "" || strings.HasPrefix(line, "#") {
			continue
		}
		c := strings.Split(line, "\t")
		if len(c) != 4 {
			t.Fatal("bad row")
		}
		key := c[0] + "/" + c[1]
		if seen[key] {
			t.Fatal("duplicate row")
		}
		seen[key] = true
		t.Run(key, func(t *testing.T) {
			a := strings.Split(c[2], ",")
			n := func(s string) int64 {
				v, e := strconv.ParseInt(s, 10, 64)
				if e != nil {
					t.Fatal(e)
				}
				return v
			}
			b := func(s string) bool {
				v, e := strconv.ParseBool(s)
				if e != nil {
					t.Fatal(e)
				}
				return v
			}
			cur := func(i int) Cursor { return Cursor{n(a[i]), a[i+1]} }
			offer := func(s string) []string {
				if b(s) {
					return []string{RefsCapability}
				}
				return nil
			}
			got := ""
			switch c[0] {
			case "wire":
				got = checkWire(t, []byte(c[2]))
			case "match":
				x := strings.Split(c[2], "|")
				m := ScopeManifest{"tenant-a", "device-a", "task-a", 3, 4, 6, strings.Repeat("a", 64), []string{"com.a", "com.b"}, []string{"OBSERVE", "BACK"}}
				got = strconv.FormatBool(MatchesProposal([]byte(x[0]), []byte(x[1]), []byte(x[2]), m, x[3]))
			case "direction":
				got = strconv.FormatBool(AllowsDirection(WireKind(a[0]), Peer(a[1]), b(a[2])))
			case "select":
				got = strconv.FormatBool(SelectRefs(offer(a[0]), offer(a[1])))
			case "profile":
				caps := func(s string) []string {
					if s == "" {
						return nil
					}
					return strings.Split(s, "|")
				}
				got = string(NegotiateProfile(caps(a[0]), caps(a[1]), caps(a[2]), caps(a[3])))
			case "scope":
				s := strings.Split(c[2], ";")
				got = "null"
				if v, ok := ScopeDigest(ScopeManifest{s[0], "device-a", "task-a", n(s[3]), n(s[4]), n(s[5]), s[6], strings.Split(s[1], "|"), strings.Split(s[2], "|")}); ok {
					got = v
				}
			case "event":
				var stored *string
				if a[4] != "-" {
					stored = &a[4]
				}
				got = string(ClassifyEvent(cur(0), n(a[2]), a[3], stored))
			case "prefix":
				got = "null"
				if v, ok := NextPrefix(cur(0), n(a[2]), a[3]); ok {
					got = v.Prefix
				}
			case "ack_cursor":
				got = strconv.FormatBool(AcceptsAck(cur(0), n(a[2]), cur(3), a[5]))
			default:
				t.Fatal("unknown group")
			}
			if got != c[3] {
				t.Fatalf("expected %s got %s", c[3], got)
			}
		})
	}
	if len(seen) == 0 {
		t.Fatal("empty fixtures")
	}
	t.Logf("refs fixtures: %d", len(seen))
}
