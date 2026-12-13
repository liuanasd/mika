package main

import (
	"encoding/json"
	"strings"
	"testing"
)

func TestV33ConversationLimits(t *testing.T) {
	q := conversationInput{ID: strings.Repeat("a", 32), Question: "你好", History: []conversationTurn{{"assistant", "你好"}}}
	if !q.valid() {
		t.Fatal("valid input rejected")
	}
	q.History[0].Role = "system"
	if q.valid() {
		t.Fatal("role escalation")
	}
	q.History = nil
	q.Question = strings.Repeat("好", 513)
	if q.valid() {
		t.Fatal("unbounded question")
	}
}
func TestV33ConversationResponseAuthority(t *testing.T) {
	for content, want := range map[string]bool{
		`{"goal_status":"DEVICE_REQUIRED"}`:                                                true,
		`{"goal_status":"COMPLETED","final_message":"你好"}`:                                 true,
		`{"goal_status":"DEVICE_REQUIRED","final_message":"done"}`:                         false,
		`{"goal_status":"COMPLETED","final_message":"hi","action_type":"tap"}`:             false,
		`{"goal_status":"DEVICE_REQUIRED","goal_status":"COMPLETED","final_message":"hi"}`: false,
		`{"goal_status":"VERIFIED_DONE","final_message":"done"}`:                           false,
	} {
		var response modelResponse
		payload, _ := json.Marshal(content)
		if err := json.Unmarshal([]byte(`{"choices":[{"message":{"content":`+string(payload)+`}}]}`), &response); err != nil {
			t.Fatal(err)
		}
		if _, _, ok := conversationReply(response); ok != want {
			t.Fatalf("unexpected authority for %s", content)
		}
	}
}
