package controlcontract

import (
	"encoding/hex"
	"os"
	"path/filepath"
	"strconv"
	"strings"
	"testing"
)

func wireFixture(t *testing.T) string {
	t.Helper()
	dir, err := os.Getwd()
	if err != nil {
		t.Fatal(err)
	}
	for {
		if b, e := os.ReadFile(filepath.Join(dir, "docs", "mika-v1.2", "fixtures", "control-wire-v2.tsv")); e == nil {
			return string(b)
		}
		p := filepath.Dir(dir)
		if p == dir {
			t.Fatal("missing wire fixture")
		}
		dir = p
	}
}
func checkWire(t *testing.T, raw []byte) string {
	t.Helper()
	e, code := DecodeWire(raw)
	if code != "" {
		return string(code)
	}
	round, c := DecodeWire([]byte(e.Canonical))
	if c != "" || round != e {
		t.Fatal("canonical round trip failed")
	}
	return "OK:" + e.ContentHash
}
func TestSharedWireFixtures(t *testing.T) {
	seen := map[string]bool{}
	for _, line := range strings.Split(wireFixture(t), "\n") {
		line = strings.TrimSuffix(line, "\r")
		if line == "" || strings.HasPrefix(line, "#") {
			continue
		}
		c := strings.Split(line, "\t")
		if len(c) != 4 {
			t.Fatal("bad fixture row")
		}
		key := c[0] + "/" + c[1]
		if seen[key] {
			t.Fatal("duplicate fixture")
		}
		seen[key] = true
		t.Run(key, func(t *testing.T) {
			var got string
			switch c[0] {
			case "wire":
				got = checkWire(t, []byte(c[2]))
			case "bytes":
				b, e := hex.DecodeString(c[2])
				if e != nil {
					t.Fatal(e)
				}
				got = checkWire(t, b)
			case "size":
				a := strings.SplitN(c[2], ":", 2)
				n, e := strconv.Atoi(a[0])
				if e != nil || n < len(a[1]) {
					t.Fatal("bad size fixture")
				}
				got = checkWire(t, []byte(a[1]+strings.Repeat(" ", n-len(a[1]))))
			case "phase":
				a := strings.Split(c[2], ",")
				b, e := strconv.ParseBool(a[4])
				if e != nil {
					t.Fatal(e)
				}
				got = strconv.FormatBool(CanAdvancePhase(Phase(a[0]), Phase(a[1]), PhaseCause(a[2]), Stop(a[3]), b))
			case "ack":
				a := strings.Split(c[2], ",")
				got = strconv.FormatBool(CanAdvanceAck(a[0], AckStage(a[1]), AckStage(a[2])))
			default:
				t.Fatal("unknown fixture group")
			}
			if got != c[3] {
				t.Fatalf("expected %s actual %s", c[3], got)
			}
		})
	}
	if len(seen) == 0 {
		t.Fatal("empty fixtures")
	}
	t.Logf("wire fixtures: %d", len(seen))
}
