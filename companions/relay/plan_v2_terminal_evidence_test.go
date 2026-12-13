package main

import "testing"

func TestTerminalEvidenceRejectsOpenOnlyFalseDone(t *testing.T) {
	verdict, missing := verifyTerminalEvidence([]GoalSubItem{
		{ID: "submit_resumes", RequiredCount: 5, VerifiedCount: 0},
	})
	if verdict != stateFalse || len(missing) != 1 || missing[0] != "submit_resumes" {
		t.Fatalf("expected FALSE_DONE with missing submit_resumes, got %s %v", verdict, missing)
	}
}

func TestTerminalEvidenceRespectsCancelledSubgoal(t *testing.T) {
	verdict, missing := verifyTerminalEvidence([]GoalSubItem{
		{ID: "sub1", RequiredCount: 3, VerifiedCount: 3},
		{ID: "sub2", RequiredCount: 2, VerifiedCount: 0, Cancelled: true},
	})
	if verdict != stateVerified || len(missing) != 0 {
		t.Fatalf("expected VERIFIED_DONE, got %s %v", verdict, missing)
	}
}