package main

import (
	"encoding/json"
	"net/http/httptest"
	"strings"
	"testing"
)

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
	in := &planV2Input{AllowVisionRegion: true, perceptionV33: perceptionV33{Level: "L2"}, Package: "com.android.settings",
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

func TestVisionRegionNegotiation(t *testing.T) {
	const raw = `{"action_type":"tap","vision_region":{"display_id":0,"x_min":155,"y_min":125,"x_max":280,"y_max":200,"confidence":0.9}}`
	for _, tc := range []struct {
		name    string
		values  []string
		enabled bool
	}{
		{"legacy", nil, false}, {"invalid", []string{"v2"}, false}, {"duplicate", []string{"v1", "v1"}, false},
		{"joined", []string{"v1, v1"}, false}, {"on", []string{"v1"}, true},
	} {
		t.Run(tc.name, func(t *testing.T) {
			in := fixtureV36Image(t)
			req := httptest.NewRequest("POST", "/api/v1/agent/step", nil)
			for _, v := range tc.values {
				req.Header.Add(visionRegionHeader, v)
			}
			w := httptest.NewRecorder()
			in.negotiateVisionRegion(w, req)
			if in.AllowVisionRegion != tc.enabled || (w.Header().Get(visionRegionHeader) == "v1") != tc.enabled || in.validateObservation() != "" {
				t.Fatal("wrong request/response negotiation")
			}
			wireIn, err := json.Marshal(in)
			if err != nil || strings.Contains(string(wireIn), "vision_region") {
				t.Fatal("capability not wire-compatible")
			}
			view := planV2View(&in, 80)
			run := &planV2Run{Offered: &view}
			plane := &controlPlane{}
			for _, compact := range []bool{false, true} {
				prompt := planV2GrammarWithSyntax(&view, run.Trace, planV36VisionSyntax, compact, true)
				if strings.Contains(prompt, "vision_region") != tc.enabled {
					t.Fatal("negotiation mismatch in image prompt")
				}
				if tc.enabled {
					for _, required := range []string{"vision_region_v1", `"vision_region":{"display_id":0`, `"x_min"`, `"y_min"`, `"x_max"`, `"y_max"`, `"confidence"`, "[0,1000]", "tap or long_press", "never pixels"} {
						if !strings.Contains(prompt, required) {
							t.Fatal("missing prompt contract", required)
						}
					}
				}
			}
			if strings.Contains(planV2Grammar(&view, run.Trace), "vision_region") {
				t.Fatal("box leaked into text-only grammar")
			}
			var action planV2Action
			for _, typ := range []string{"tap", "long_press"} {
				a, err := decodePlanV2ReplyForFrame(responseV36(t, strings.Replace(raw, "tap", typ, 1)), &view)
				if !tc.enabled {
					if err == nil || a.VisionRegion != nil {
						t.Fatal("unnegotiated region accepted")
					}
					continue
				}
				if err != nil || a.Ref != "e2" || !a.grounded || a.VisionRegion == nil || plane.checkPlanV2Action(&in, run, a) != "" {
					t.Fatal("negotiated action was not grounded", err)
				}
				action = a
			}
			if !tc.enabled {
				// Existing clients still get only the ref, not model coordinates.
				var err error
				action, err = decodePlanV2ReplyForFrame(responseV36(t, `{"action_type":"tap","x":205,"y":170}`), &view)
				if err != nil || action.Ref != "e2" || plane.checkPlanV2Action(&in, run, action) != "" {
					t.Fatal("legacy point failed", err)
				}
			}
			wire, err := json.Marshal(planV2Output{planV2Action: action})
			if err != nil || strings.Contains(string(wire), `"vision_region"`) != tc.enabled || !strings.Contains(string(wire), `"target_ref":"e2"`) {
				t.Fatal("wrong device envelope", string(wire), err)
			}
			ocr := in.ocrOnly()
			if ocr.AllowVisionRegion || ocr.validateObservation() != "" || strings.Contains(planV2Grammar(&ocr, run.Trace), "vision_region") {
				t.Fatal("OCR retained image contract")
			}
			if _, err := parsePlanV2ActionForFrame(raw, &ocr); err == nil {
				t.Fatal("OCR accepted region")
			}
			downgrade := httptest.NewRecorder()
			ocr.negotiateVisionRegion(downgrade, req)
			if ocr.AllowVisionRegion || downgrade.Header().Get(visionRegionHeader) != "" {
				t.Fatal("OCR accepted image negotiation")
			}
			ocr.AllowVisionRegion = true
			if ocr.validateObservation() == "" {
				t.Fatal("accepted L3 opt-in")
			}
		})
	}
}

func TestVisionRegionMalformedOrAmbiguousNeverDispatches(t *testing.T) {
	in := fixtureV36Image(t)
	in.AllowVisionRegion = true
	view := planV2View(&in, 80)
	const raw = `{"action_type":"tap","vision_region":{"display_id":0,"x_min":155,"y_min":125,"x_max":280,"y_max":200,"confidence":0.9}}`
	for _, change := range [][2]string{
		{`"tap"`, `"swipe","direction":"left"`}, {`"tap"`, `"observe"`},
		{`"tap"`, `"tap","x":220,"y":165`}, {`"tap"`, `"tap","target_ref":"e2"`},
		{`"display_id":0,`, ""}, {`"display_id":0`, `"display_id":1`}, {`"display_id":0`, `"display_id":0,"extra":1`},
		{`"x_min":155`, `"x_min":150,"x_min":155`}, {"155", "155.1"}, {"155", `"155"`},
		{"155", "139"}, {"200", "212"}, {"0.9", "1.1"}, {"0.9", "null"},
	} {
		if _, err := parsePlanV2ActionForFrame(strings.Replace(raw, change[0], change[1], 1), &view); err == nil {
			t.Fatal("invalid box accepted", change)
		}
	}
	action, err := parsePlanV2ActionForFrame(raw, &view)
	if err != nil {
		t.Fatal(err)
	}
	run := &planV2Run{Offered: &view}
	plane := &controlPlane{}
	in.AllowVisionRegion = false
	if plane.checkPlanV2Action(&in, run, action) == "" {
		t.Fatal("unnegotiated output admitted")
	}
	in.AllowVisionRegion, view.AllowVisionRegion = true, false
	if plane.checkPlanV2Action(&in, run, action) == "" {
		t.Fatal("unnegotiated projection admitted")
	}
	view.AllowVisionRegion = true
	// Another target covers the selected point but not the original node's
	// center. It was outside the model projection and must still prevent dispatch.
	in.Controls = append(in.Controls, planV2Node{Ref: "e3", Role: "OcrText", Bounds: []int{210, 158, 219, 164}})
	if plane.checkPlanV2Action(&in, run, action) == "" {
		t.Fatal("ambiguous full frame admitted")
	}
}

func TestVisionRegionNeverExtendsStrictRequestJSON(t *testing.T) {
	// An extension body must not silently opt in when a proxy strips headers.
	for _, tc := range []struct {
		body     string
		accepted bool
	}{
		{`{"perception_level":"L2","image_base64":"AQI="}`, true},
		{`{"perception_level":"L2","image_base64":"AQI=","vision_region_v1":true}`, false},
	} {
		r := httptest.NewRequest("POST", "/api/v1/agent/step", strings.NewReader(tc.body))
		r.Header.Set("Content-Type", "application/json")
		r.Header.Set(visionRegionHeader, "v1")
		var in planV2Input
		if decodeControl(httptest.NewRecorder(), r, visionRequestLimit, &in) != tc.accepted || in.AllowVisionRegion {
			t.Fatal("request JSON changed the capability")
		}
	}
}
