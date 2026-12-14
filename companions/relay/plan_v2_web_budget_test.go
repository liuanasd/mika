package main

import (
	"compress/gzip"
	"context"
	"io"
	"net/http"
	"strings"
	"sync/atomic"
	"testing"
	"time"
)

const (
	vc89StackConfig = `{"version":2,"backend":"public_tech"}`
	vc89HelpConfig  = `{"version":1,"backend":"android_help"}`
	vc89Question    = `{"quota_remaining":5,"items":[{"question_id":17,"answer_count":1,"title":"Manage storage","link":"https://android.stackexchange.com/questions/17"}]}`
	vc89Answer      = `{"quota_remaining":4,"items":[{"question_id":17,"answer_id":26,"body":"Open Settings > Storage"}]}`
	vc89Index       = `<a href="/android/answer/12345">Free up space</a>`
	vc89Article     = `<article><h1>Free up space</h1><strong>Storage</strong></article>`
)

// A real HTTPS fixture for every search hop, with an isolated ranking reply.
// Two two-hop lookups use the entire allowance. The selected second follow-up
// must never cause a fifth GET or a spurious evidence record.
func TestVC89WebSharedPhysicalBudget(t *testing.T) {
	s, f, n := newSearchTest(t, vc89StackConfig, func(w http.ResponseWriter, r *http.Request) {
		w.Header().Set("Content-Type", "application/json")
		switch r.Host + r.URL.Path {
		case "api.stackexchange.com/2.3/search/advanced":
			if r.URL.Query().Get("q") != "android storage space" {
				t.Error("extra search after fourth GET")
			}
			io.WriteString(w, vc89Question)
		case "api.stackexchange.com/2.3/questions/17/answers":
			io.WriteString(w, vc89Answer)
		case "support.google.com/android/topic/7651524":
			w.Header().Set("Content-Type", "text/html")
			io.WriteString(w, vc89Index)
		case "support.google.com/android/answer/12345":
			w.Header().Set("Content-Type", "text/html")
			io.WriteString(w, vc89Article)
		default:
			t.Error("unknown hop")
		}
	})
	modelCalls := 0
	up := &stepUpstream{web: s, url: localModelEndpoint, client: &http.Client{Transport: v33ReplyTransport(func(r *http.Request) (*http.Response, error) {
		modelCalls++
		return &http.Response{StatusCode: 200, Header: make(http.Header), Body: io.NopCloser(strings.NewReader(`{"choices":[{"message":{"content":"{\"checks\":[1,2]}"}}]}`))}, nil
	})}}
	tr := &planV2Trace{Revision: 1, webConfig: s.config()}
	parent := modelRequest{planV2: true, planStep: 1, Model: "main", knowledge: f, routes: &planV2Routes{primary: planV2Capabilities{name: "main", window: 8192, output: 1024}}}
	q := planV2TechQuery{topic: "storage", platform: "android", subgoals: []string{"downloads"}}
	if !up.research(context.Background(), time.Now().Add(30*time.Second), f, tr, 1, q, parent, true, true) {
		t.Fatal("research did not reach ranking")
	}
	if modelCalls != 1 || n.Load() != 4 || len(tr.Web) != 2 || tr.Web[0].HTTPRequests != 2 || tr.Web[1].HTTPRequests != 2 || !tr.Web[1].HTTPBudgetExhausted {
		t.Fatalf("model=%d HTTP=%d ledger=%+v", modelCalls, n.Load(), tr.Web)
	}
	report := tr.Web[0].Research
	if report == nil || report.HTTPRequests != 4 || report.Lookups != 2 || report.Sources != 2 {
		t.Fatalf("bad per-hop evidence: %+v", report)
	}
}

func TestVC89WebBudgetRetryAndAlternate(t *testing.T) {
	for _, tc := range []struct {
		name                       string
		priorStep, prior, expected int
	}{
		{"partial-new-provider", 1, 3, 1},
		{"already-spent", 1, 4, 0},
		{"different-step", 2, 4, 2},
	} {
		t.Run(tc.name, func(t *testing.T) {
			s, f, n := newSearchTest(t, testSearxCfg, func(w http.ResponseWriter, r *http.Request) {
				if r.Host == "search.example.org" {
					w.Header().Set("Content-Type", "application/json")
					io.WriteString(w, `{"results":[{"title":"Storage space","url":"https://support.google.com/android/answer/12345"}]}`)
					return
				}
				w.Header().Set("Content-Type", "text/html")
				io.WriteString(w, vc89Article)
			})
			tr := &planV2Trace{Revision: 1, webConfig: s.config(), Web: []planV2WebEvidence{{Backend: "public_tech", Step: tc.priorStep, Revision: 1, HTTPRequests: tc.prior}}}
			up := &stepUpstream{web: s}
			up.research(context.Background(), time.Now().Add(25*time.Second), f, tr, 1, planV2TechQuery{topic: "storage"}, modelRequest{}, false, false)
			if int(n.Load()) != tc.expected {
				t.Fatalf("wrong HTTP count: %d", n.Load())
			}
			if tc.expected == 0 {
				if len(tr.Web) != 1 {
					t.Fatal("expired previous budget added a query")
				}
				return
			}
			e := tr.Web[1]
			if e.HTTPRequests != tc.expected || e.HTTPBudgetExhausted != (tc.expected == 1) || (e.Status == "found") != (tc.expected == 2) {
				t.Fatalf("unexpected budget result: %+v", e)
			}
		})
	}
}

func TestVC89WebLegacyResponseCaps(t *testing.T) {
	for _, tc := range []struct {
		name, cfg      string
		oversize, gzip bool
	}{
		{"help-exact", vc89HelpConfig, false, false},
		{"help-chunked", vc89HelpConfig, true, false},
		{"help-gzip", vc89HelpConfig, true, true},
		{"stack-exact", vc89StackConfig, false, false},
		{"stack-chunked", vc89StackConfig, true, false},
		{"stack-gzip", vc89StackConfig, true, true},
	} {
		t.Run(tc.name, func(t *testing.T) {
			s, f, n := newSearchTest(t, tc.cfg, func(w http.ResponseWriter, r *http.Request) {
				body := vc89Article
				w.Header().Set("Content-Type", "text/html")
				if tc.cfg == vc89StackConfig {
					w.Header().Set("Content-Type", "application/json")
					if r.URL.Path == "/2.3/search/advanced" {
						io.WriteString(w, vc89Question)
						return
					}
					body = vc89Answer
				} else if r.URL.Path == "/android/topic/7651524" {
					io.WriteString(w, vc89Index)
					return
				}
				body += strings.Repeat(" ", maxWebDecodeBytes-len(body))
				if tc.oversize {
					body += " "
				}
				if tc.gzip {
					w.Header().Set("Content-Encoding", "gzip")
					z := gzip.NewWriter(w)
					io.WriteString(z, body)
					z.Close()
				} else {
					w.(http.Flusher).Flush()
					io.WriteString(w, body)
				}
			})
			q := planV2TechQuery{topic: "storage"}
			// No unrelated publisher fallback in this direct Stack assertion.
			if tc.cfg == vc89StackConfig {
				q.app = "google_files"
			}
			tr := &planV2Trace{Revision: 1, webConfig: s.config()}
			(&stepUpstream{web: s}).research(context.Background(), time.Now().Add(25*time.Second), f, tr, 1, q, modelRequest{}, false, false)
			if n.Load() != 2 || len(tr.Web) != 1 {
				t.Fatalf("unexpected calls: %d", n.Load())
			}
			e := tr.Web[0]
			if e.HTTPRequests != 2 || e.ResponseOversized != tc.oversize || (e.Status == "found") == tc.oversize || validDigest(e.SourceSHA256) == tc.oversize || (len(e.publicLabels()) > 0) == tc.oversize {
				t.Fatalf("wrong response evidence: %+v", e)
			}
		})
	}
}

func TestVC89WebBudgetSerialAndFailedRequests(t *testing.T) {
	entered, release := make(chan struct{}), make(chan struct{})
	var first atomic.Bool
	s, f, n := newSearchTest(t, testDuckCfg, func(w http.ResponseWriter, r *http.Request) {
		if first.CompareAndSwap(false, true) {
			close(entered)
			<-release
		}
		w.WriteHeader(http.StatusBadGateway)
	})
	ctx, cancel := context.WithTimeout(context.Background(), 4*time.Second)
	defer cancel()
	get := func() { s.publicGET(ctx, f, s.config(), duckSearchEndpoint+"?q=storage+space", "text/html") }
	done := make(chan struct{})
	go func() { get(); close(done) }()
	select {
	case <-entered:
	case <-ctx.Done():
		close(release)
		t.Fatal("first GET did not enter")
	}
	get()
	close(release)
	<-done
	if n.Load() != 1 || f.web.snapshot().used != 1 {
		t.Fatal("concurrent GET admitted")
	}
	for range 5 {
		get()
	}
	if n.Load() != 4 || f.web.snapshot().used != 4 {
		t.Fatalf("failed attempts not metered: %d", n.Load())
	}
}

func TestVC89WebExecutorReserve(t *testing.T) {
	up := &stepUpstream{}
	cutoff := time.Now().Add(20 * time.Second)
	first := false
	up.researchGroup(context.Background(), cutoff, &planV2Trace{}, planV2TechQuery{topic: "storage"}, modelRequest{}, false, false, func(_ publicCheck, until time.Time) bool {
		first = true
		if !until.Equal(cutoff.Add(-10 * time.Second)) {
			t.Fatal("initial search reset original execution reserve")
		}
		return false
	})
	if !first {
		t.Fatal("lookup did not run")
	}
}

func TestVC89WebStackFallbackAndSharedCooldown(t *testing.T) {
	for _, throttle := range []bool{false, true} {
		s, f, n := newSearchTest(t, vc89StackConfig, func(w http.ResponseWriter, r *http.Request) {
			if r.Host == "api.stackexchange.com" {
				if throttle {
					w.Header().Set("Retry-After", "120")
					w.WriteHeader(429)
				} else {
					w.Header().Set("Content-Type", "application/json")
					io.WriteString(w, `{"items":[],"quota_remaining":3}`)
				}
				return
			}
			w.Header().Set("Content-Type", "text/html")
			if r.URL.Path == "/android/topic/7651524" {
				io.WriteString(w, vc89Index)
			} else {
				io.WriteString(w, vc89Article)
			}
		})
		tr := runSearchTest(t, s, f)
		if len(tr.Web) != 1 {
			t.Fatal("missing ledger entry")
		}
		e := tr.Web[0]
		if throttle {
			if n.Load() != 1 || e.HTTPRequests != 1 || time.Until(s.next) < 119*time.Second || e.Fallback != "" || e.Status == "found" {
				t.Fatalf("throttle ignored: %+v", e)
			}
		} else if n.Load() != 3 || e.HTTPRequests != 3 || e.SearchStatus != "no_match" || e.Fallback != "android_help" || e.Status != "found" {
			t.Fatalf("fallback evidence lost: %+v", e)
		}
	}
}
