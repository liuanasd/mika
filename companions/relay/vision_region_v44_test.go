package main

import "testing"

func TestValidateVisionRegionV1AcceptsValidBox(t *testing.T) {
	if err := validateVisionRegionV1(VisionRegionV1{DisplayID: 2, XMin: 100, YMin: 200, XMax: 300, YMax: 400, Confidence: 0.85}); err != nil {
		t.Fatalf("expected valid region, got %v", err)
	}
}

func TestValidateVisionRegionV1RejectsOutOfBoundsAndLowConfidence(t *testing.T) {
	if err := validateVisionRegionV1(VisionRegionV1{DisplayID: 0, XMin: 500, YMin: 100, XMax: 400, YMax: 200, Confidence: 0.9}); err == nil {
		t.Fatalf("expected error for inverted x bounds")
	}
	if err := validateVisionRegionV1(VisionRegionV1{DisplayID: 0, XMin: 10, YMin: 10, XMax: 50, YMax: 50, Confidence: 0.2}); err == nil {
		t.Fatalf("expected error for low confidence")
	}
}

func TestParseVisionRegionReplacesRawPointAndForwardsBox(t *testing.T) {
	in := &planV2Input{perceptionV33: perceptionV33{Level: "L2"}, Package: "com.android.settings",
		Controls: []planV2Node{{Ref: "r1", Role: "VisualRegion", Bounds: []int{200, 300, 400, 500}}}}
	raw := `{"action_type":"tap","vision_region":{"display_id":0,"x_min":220,"y_min":320,"x_max":380,"y_max":480,"confidence":0.9},"thought_summary":"ok"}`
	a, err := parsePlanV2ActionForFrame(raw, in)
	if err != nil || a.Ref != "r1" || a.VisionRegion == nil || a.grounded != true {
		t.Fatalf("region tap not grounded: %v ref=%q region=%v", err, a.Ref, a.VisionRegion)
	}
	bad := `{"action_type":"tap","vision_region":{"display_id":0,"x_min":900,"y_min":320,"x_max":1200,"y_max":480,"confidence":0.9},"thought_summary":"ok"}`
	if _, err := parsePlanV2ActionForFrame(bad, in); err == nil {
		t.Fatal("out-of-bounds region must be rejected")
	}
	low := `{"action_type":"tap","vision_region":{"display_id":0,"x_min":220,"y_min":320,"x_max":380,"y_max":480,"confidence":0.1},"thought_summary":"ok"}`
	if _, err := parsePlanV2ActionForFrame(low, in); err == nil {
		t.Fatal("low-confidence region must be rejected")
	}
}
