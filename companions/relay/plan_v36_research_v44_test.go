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
