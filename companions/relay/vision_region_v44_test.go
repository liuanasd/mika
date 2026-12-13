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
