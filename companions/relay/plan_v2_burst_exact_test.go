package main

import (
	"encoding/json"
	"strings"
	"testing"
)

func TestBurstExactNavigationBindsVisibleLabelAndRejectsAmbiguity(t *testing.T) {
	c := &controlPlane{redeemKey: []byte("cpu-test-only-key")}
	in := planV2Input{
		Package: "org.example.preferences", Version: "17", Capabilities: []string{"tap"},
		Burst:    &burstObservation{ExactText: true, NavigationText: []string{"e1"}, Page: strings.Repeat("a", 64)},
		Controls: []planV2Node{{Ref: "e1", Resource: "org.example.preferences:id/title", Role: "TextView", Text: "Available storage", Clickable: true}},
	}
	action := planV2Action{Type: "tap", Ref: "e1"}
	edge := c.navEdge(&in, action)
	if edge == nil || !edge.ExactText {
		t.Fatalf("expected an exact navigation descriptor")
	}
	raw, err := json.Marshal(edge)
	if err != nil || strings.Contains(string(raw), "Available storage") {
		t.Fatalf("label must not enter persisted edge: %v", err)
	}
	in.Controls[0].Text = " Available\t storage "
	if normalized := c.navEdge(&in, action); normalized == nil || *normalized != *edge {
		t.Fatal("only whitespace should normalize")
	}
	in.Controls[0].Text = "Available Storage"
	if edited := c.navEdge(&in, action); edited == nil || edited.TargetMAC == edge.TargetMAC {
		t.Fatal("changed exact label matched historical MAC")
	}
	in.Controls[0].Text = "Available storage"
	in.Controls = append(in.Controls, planV2Node{Ref: "e2", Role: "TextView", Text: "Available storage"})
	if duplicate := c.navEdge(&in, action); duplicate != nil {
		t.Fatal("even a nonclickable duplicate is ambiguous")
	}
	in.Controls = in.Controls[:1]
	in.Burst.NavigationText = nil
	if unproven := c.navEdge(&in, action); unproven != nil {
		t.Fatal("unproven clickable node must not qualify")
	}
	in.Burst.NavigationText = []string{"e1"}
	in.Controls[0].Resource = "org.other:id/title"
	if crossScope := c.navEdge(&in, action); crossScope != nil {
		t.Fatal("foreign package resource must not qualify")
	}
}
