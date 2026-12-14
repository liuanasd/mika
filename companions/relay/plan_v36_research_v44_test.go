package main

import "testing"

func TestValidateDistinctModelsBlocksRoleImpersonation(t *testing.T) {
	if err := validateDistinctModels("qwen-max", "QWEN-MAX"); err == nil {
		t.Fatalf("expected error when primary and reviewer share same model ID")
	}
	if err := validateDistinctModels("qwen-max", "deepseek-v3"); err != nil {
		t.Fatalf("expected distinct models to pass, got %v", err)
	}
}

func TestStepBudgetYieldsForContinuation(t *testing.T) {
	if !shouldSaveAndYieldStep(4000, 4000) {
		t.Fatalf("expected yield at step budget")
	}
	if shouldSaveAndYieldStep(1200, 4000) {
		t.Fatalf("did not expect yield below step budget")
	}
}

func TestResearchReviewerRoutesToDistinctModel(t *testing.T) {
	r := &planV2Routes{primary: planV2Capabilities{name: "model-a"}, backup: planV2Capabilities{name: "model-b"}}
	if got, err := researchReviewer(modelRequest{Model: "model-a", routes: r}); err != nil || got != "model-b" {
		t.Fatalf("planner model-a must review on model-b, got %q %v", got, err)
	}
	if got, err := researchReviewer(modelRequest{Model: "model-b", routes: r}); err != nil || got != "model-a" {
		t.Fatalf("planner model-b must review on model-a, got %q %v", got, err)
	}
	if _, err := researchReviewer(modelRequest{Model: "model-a", routes: nil}); err == nil {
		t.Fatal("missing routes must not fabricate a reviewer")
	}
	same := &planV2Routes{primary: planV2Capabilities{name: "model-a"}, backup: planV2Capabilities{name: "MODEL-A"}}
	if _, err := researchReviewer(modelRequest{Model: "model-a", routes: same}); err == nil {
		t.Fatal("same model renamed in different case must not pass")
	}
	if _, err := researchReviewer(modelRequest{Model: "", routes: r}); err == nil {
		t.Fatal("empty primary must not pass")
	}
}
