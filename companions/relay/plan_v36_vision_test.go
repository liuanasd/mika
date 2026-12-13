package main

import (
	"bytes"
	"context"
	"database/sql"
	"encoding/base64"
	"encoding/json"
	"image"
	"image/jpeg"
	"io"
	"net/http"
	"strings"
	"testing"
)

func fixtureV36Image(t *testing.T) planV2Input {
	t.Helper()
	var b bytes.Buffer
	if err := jpeg.Encode(&b, image.NewGray(image.Rect(0, 0, 96, 64)), nil); err != nil {
		t.Fatal(err)
	}
	in := planV2Input{Package: "org.example.demo", Goal: "open public help", Step: 2,
		Capabilities: []string{"tap", "long_press", "swipe", "finish", "observe", "fail"},
		Controls: []planV2Node{
			{Ref: "e1", Role: "OcrText", Text: "Help", Bounds: []int{15, 10, 100, 100}, Clickable: true, Scrollable: true},
			{Ref: "e2", Role: "VisualRegion", Bounds: []int{140, 120, 300, 210}, Clickable: true, Scrollable: true},
		}}
	in.Level = "L2"
	in.Image = transientJPEG(base64.StdEncoding.EncodeToString(b.Bytes()))
	if code := in.validateObservation(); code != "" {
		t.Fatal(code)
	}
	return in
}

func TestV36GroundingNeverUsesRawCoordinates(t *testing.T) {
	in := fixtureV36Image(t)
	view := planV2View(&in, 80)
	run := &planV2Run{Offered: &view}
	plane := &controlPlane{}
	if view.Image != "" || in.Controls[1].canProve() {
		t.Fatal("projection retained pixels or icon evidence")
	}
	for _, raw := range []string{
		`{"action_type":"tap","x":220,"y":165}`,
		`{"action_type":"long_press","x":220,"y":165}`,
		`{"action_type":"swipe","x":220,"y":165,"direction":"left"}`,
	} {
		a, err := decodePlanV2ReplyForFrame(responseV36(t, raw), &view)
		if err != nil || a.Ref != "e2" || !a.grounded || plane.checkPlanV2Action(&in, run, a) != "" {
			t.Fatal("missing projected icon", err)
		}
		wire, _ := json.Marshal(a)
		if bytes.Contains(wire, []byte(`"x"`)) || bytes.Contains(wire, []byte(`"y"`)) || !bytes.Contains(wire, []byte(`"target_ref":"e2"`)) {
			t.Fatal("changed device wire")
		}
		if _, err = parsePlanV2Action(raw); err == nil {
			t.Fatal("coordinate injection into text grammar")
		}
	}
	if plane.checkPlanV2Action(&in, run, planV2Action{Type: "tap", Ref: "e2"}) == "" {
		t.Fatal("direct ref bypass")
	}
	for _, raw := range []string{
		`{"action_type":"tap","target_ref":"e2"}`,
		`{"action_type":"tap","target_ref":"e1","x":220,"y":165}`,
		`{"action_type":"tap","x":220}`,
		`{"action_type":"tap","x":220,"x":230,"y":165}`,
		`{"action_type":"tap","x":220.0,"y":165}`,
		`{"action_type":"tap","x":-1,"y":165}`,
		`{"action_type":"tap","x":1001,"y":165}`,
		`{"action_type":"tap","x":999,"y":165}`,
		`{"action_type":"observe","x":220,"y":165}`,
	} {
		if _, err := parsePlanV2ActionForFrame(raw, &view); err == nil {
			t.Fatalf("accepted %s", raw)
		}
	}
	only := in.ocrOnly()
	if only.Level != "L3" || only.Image != "" || len(only.Controls) != 1 || len(in.Controls) != 2 || only.validateObservation() != "" {
		t.Fatal("OCR fallback lost evidence or retained icon")
	}
	if _, err := parsePlanV2ActionForFrame(`{"action_type":"tap","x":55,"y":55}`, &only); err == nil {
		t.Fatal("nonphysical frame issued coordinates")
	}
	in.Controls[0].Bounds = []int{20, 40, 320, 240}
	if in.groundVisiblePoint(220, 165) != "" {
		t.Fatal("accepted ambiguous coordinate")
	}
	in.Controls[1].Bounds = []int{10, 10, 600, 610}
	if code := in.validateObservation(); code != "INVALID_VISUAL_REGION" {
		t.Fatal("oversize region", code)
	}
	in.Level, in.Image = "L3", ""
	if in.validateObservation() == "" {
		t.Fatal("L3 accepted visual region")
	}
}

func TestV36UnlabeledFrameAfterVisionWithdrawal(t *testing.T) {
	// After reservation the current config snapshot may no longer have
	// image support. No network call, screenshot replay or speculative tap.
	in := fixtureV36Image(t)
	in.Controls = in.Controls[1:]
	if code := in.validateObservation(); code != "" {
		t.Fatal(code)
	}
	c := &controlPlane{store: &controlStore{}, upstream: &stepUpstream{}}
	run := &planV2Run{}
	action, e := c.proposeV2(context.Background(), nil, controlIdentity{}, &in, run)
	if e != nil || action.Type != "fail" || action.Reason != "USER_INPUT_NEEDED" || action.Ref != "" || in.Image != "" || run.Offered.Image != "" {
		t.Fatal("unlabeled frame did not hand off", e)
	}
}

func TestV36StreamImageAndFailover(t *testing.T) {
	in := fixtureV36Image(t)
	db, e := sql.Open("sqlite", ":memory:")
	if e != nil {
		t.Fatal(e)
	}
	defer db.Close()
	n, fences := 0, 0
	spec := modelRequest{planV2: true, Model: "primary", MaxTokens: 768,
		knowledge: &stepKnowledgeFence{db: db, current: func(context.Context, *sql.Tx) bool { fences++; return true }},
		routes: &planV2Routes{
			primary: planV2Capabilities{name: "primary", vision: true, window: 8192, output: 1024},
			backup:  planV2Capabilities{name: "backup", vision: true, window: 8192, output: 1024},
		},
		Messages: []modelMessage{stringMessage("system", "Answer briefly"), stringMessage("user", "Describe this public symbol")}}
	imageBytes := []byte(in.Image)
	envelope, e := planV2GatewayBody(spec.withVision(spec.routes.primary, in.Image))
	if e != nil || bytes.Contains(envelope, imageBytes) {
		t.Fatal("pixels entered envelope", e)
	}
	if _, e := visionWire(envelope, "invalid"); e == nil {
		t.Fatal("invalid input JPEG")
	}
	if _, e := visionWire(append(envelope, envelope...), in.Image); e == nil {
		t.Fatal("ambiguous framing")
	}
	u := &stepUpstream{url: localModelEndpoint, client: &http.Client{Transport: v33ReplyTransport(func(r *http.Request) (*http.Response, error) {
		body, err := io.ReadAll(r.Body)
		if err != nil || r.GetBody != nil || int64(len(body)) != r.ContentLength || bytes.Count(body, imageBytes) != 1 || !json.Valid(body) {
			t.Fatal("unexpected streaming body")
		}
		n++
		if n == 1 && bytes.Contains(body, []byte(`"model":"primary"`)) {
			return &http.Response{StatusCode: 415, Header: make(http.Header), Body: io.NopCloser(strings.NewReader(`{}`))}, nil
		}
		if n != 2 || !bytes.Contains(body, []byte(`"model":"backup"`)) {
			t.Fatal("unexpected route")
		}
		return &http.Response{StatusCode: 200, Header: make(http.Header), Body: io.NopCloser(strings.NewReader(`{"choices":[{"message":{"content":"{\"answer\":\"Help\"}"}}]}`))}, nil
	})}}
	reply, e := u.answerScreen(context.Background(), spec, in.perceptionV33)
	if e != nil || len(reply.Choices) != 1 || n != 2 || fences != 2 {
		t.Fatalf("backup: %d, fences: %d, err: %v", n, fences, e)
	}
	spec.routes.primary.vision = false
	spec.routes.backup.vision = false
	if _, e = u.answerScreen(context.Background(), spec, in.perceptionV33); !visionRecoverable(e) || n != 2 {
		t.Fatal("OCR-only failed")
	}
	text, e := planV2GatewayBody(spec)
	if e != nil || bytes.Contains(text, imageBytes) || bytes.Contains(text, []byte("image_url")) {
		t.Fatal("frame escaped physical call")
	}
}
