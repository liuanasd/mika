package main

import (
	"encoding/json"
	"testing"
)

func TestV33BlankLengthThenTemporaryAlternate(t *testing.T) {
	const conf = `{"version":1,"primary":{"model":"primary","context_tokens":16384,"output_tokens":1024,"empty_retry_output_tokens":2048,"empty_retry_reasoning_effort":"none","format":"text","output_field":"max_tokens","reasoning":false,"vision":false},"backup":{"model":"backup","context_tokens":16384,"output_tokens":1024,"empty_retry_output_tokens":2048,"format":"text","output_field":"max_tokens","reasoning":false,"vision":false}}`
	routes, ok := parsePlanV2Gateway([]byte(conf))
	if !ok {
		t.Fatal("profiles")
	}
	spec := modelRequest{Model: "primary", recoveryModel: "backup", routes: routes, knowledge: &stepKnowledgeFence{}, MaxTokens: 1024, Messages: []modelMessage{stringMessage("system", "plan"), stringMessage("user", "{}")}}
	check := func(s modelRequest, name string, limit int, effort string) {
		t.Helper()
		var b struct {
			Model  string `json:"model"`
			Limit  int    `json:"max_tokens"`
			Effort string `json:"reasoning_effort"`
		}
		raw, err := planV2GatewayBody(s)
		if err != nil || json.Unmarshal(raw, &b) != nil || b.Model != name || b.Limit != limit || b.Effort != effort {
			t.Fatalf("wrong wire settings: %+v %v", b, err)
		}
	}
	check(spec, "primary", 1024, "")
	check(spec.planV2TemporaryAlternate(), "backup", 1024, "")
	retry := spec.planV2EmptyRetry(&planV2Run{Offered: &planV2Input{}}, modelResponse{}, errEmptyLength, false)
	check(retry, "primary", 1536, "none")
	check(retry.planV2TemporaryAlternate(), "backup", 1536, "")
	routes.backup.emptyRetryOutput = 0
	check(retry.planV2TemporaryAlternate(), "backup", 1024, "")
}
