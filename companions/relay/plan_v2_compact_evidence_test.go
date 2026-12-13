package main

import (
	"encoding/json"
	"strings"
	"testing"
)

func TestV2EmptyRetryEffortIsOptInAndOnlyForRecovery(t *testing.T) {
	const conf = `{"version":1,"primary":{"model":"primary","context_tokens":4096,"output_tokens":1024,"format":"text","output_field":"max_tokens","reasoning":false,"vision":false,"empty_retry_reasoning_effort":"low"},"backup":{"model":"backup","context_tokens":4096,"output_tokens":1024,"format":"text","output_field":"max_tokens","reasoning":false,"vision":false}}`
	routes, ok := parsePlanV2Gateway([]byte(conf))
	if !ok {
		t.Fatal("explicit retry capability rejected")
	}
	for _, option := range []string{`"high"`, `"medium"`, `null`, `1`} {
		if _, valid := parsePlanV2Gateway([]byte(strings.Replace(conf, `"low"`, option, 1))); valid {
			t.Fatal("non-lowering or invalid capability accepted")
		}
	}
	s := modelRequest{Model: "primary", routes: routes, knowledge: &stepKnowledgeFence{},
		MaxTokens: 1024, Messages: []modelMessage{stringMessage("system", "plan"), stringMessage("user", "{}")}}
	in := &planV2Input{}
	run := &planV2Run{Offered: in}
	effort := func(request modelRequest) string {
		b, e := planV2GatewayBody(request)
		if e != nil {
			t.Fatal(e)
		}
		var body struct {
			Effort string `json:"reasoning_effort"`
		}
		if json.Unmarshal(b, &body) != nil {
			t.Fatal("bad gateway JSON")
		}
		return body.Effort
	}
	if effort(s) != "" {
		t.Fatal("ordinary request gained effort")
	}
	retry := s.planV2EmptyRetry(run, modelResponse{}, errEmptyLength, false)
	if retry.Model != "primary" || effort(retry) != "low" || retry.compact != 1 {
		t.Fatal("first empty reply must use configured low effort on a compact same-route retry")
	}
	retry.recoveryModel = "backup"
	next := retry.planV2EmptyRetry(run, modelResponse{}, errEmptyLength, true)
	if next.Model != "backup" || effort(next) != "" {
		t.Fatal("fallback must not send effort to an unverified route")
	}
}

func TestV2CompactWebMemoryUsesOnlyBoundedPublicLabels(t *testing.T) {
	digest := strings.Repeat("a", 64)
	trace := planV2Trace{Web: []planV2WebEvidence{
		{Topic: "storage", Status: "found", SourceSHA256: digest,
			Labels: []string{"Settings", "Storage", "private.example"}},
		{Topic: "storage", Status: "found", SourceSHA256: digest,
			Labels: []string{"Settings", "Storage", "private.example"}},
		{Topic: "storage", Status: "unavailable"},
	}}
	got := trace.planV2WebMemory()
	if len(got) == 0 || len(got) > 2 || planV2WebContextBytes(got) > 128 ||
		strings.Contains(strings.Join(got, " "), "private.example") || strings.HasSuffix(got[0], "unavailable") {
		t.Fatal("projection is not bounded successful-first public memory")
	}
}
