package main

import "testing"

// P0-2 navigation tuning is delivered from the Relay environment. A typo or out-of-range
// value must fall back to the shipped default, never remove a safety limit.
func TestTuningIntBounds(t *testing.T) {
	t.Setenv("MIKA_TEST_INT", "")
	if got := tuningInt("MIKA_TEST_INT", 3, 0, 10); got != 3 {
		t.Fatalf("unset default: got %d want 3", got)
	}
	t.Setenv("MIKA_TEST_INT", "5")
	if got := tuningInt("MIKA_TEST_INT", 3, 0, 10); got != 5 {
		t.Fatalf("valid: got %d want 5", got)
	}
	t.Setenv("MIKA_TEST_INT", "99")
	if got := tuningInt("MIKA_TEST_INT", 3, 0, 10); got != 3 {
		t.Fatalf("over bound: got %d want 3", got)
	}
	t.Setenv("MIKA_TEST_INT", "-1")
	if got := tuningInt("MIKA_TEST_INT", 3, 0, 10); got != 3 {
		t.Fatalf("under bound: got %d want 3", got)
	}
	t.Setenv("MIKA_TEST_INT", "abc")
	if got := tuningInt("MIKA_TEST_INT", 3, 0, 10); got != 3 {
		t.Fatalf("invalid: got %d want 3", got)
	}
}

func TestTuningBool(t *testing.T) {
	t.Setenv("MIKA_TEST_BOOL", "")
	if !tuningBool("MIKA_TEST_BOOL", true) {
		t.Fatal("unset should keep default true")
	}
	t.Setenv("MIKA_TEST_BOOL", "off")
	if tuningBool("MIKA_TEST_BOOL", true) {
		t.Fatal("off should be false")
	}
	t.Setenv("MIKA_TEST_BOOL", "1")
	if !tuningBool("MIKA_TEST_BOOL", false) {
		t.Fatal("1 should be true")
	}
	t.Setenv("MIKA_TEST_BOOL", "maybe")
	if !tuningBool("MIKA_TEST_BOOL", true) {
		t.Fatal("invalid should keep default true")
	}
}