package main

import (
	"bytes"
	"encoding/base64"
	"encoding/json"
	"image"
	"image/jpeg"
	"testing"
)

func TestV33QuestionOnlyImage(t *testing.T) {
	var jpegBytes bytes.Buffer
	if err := jpeg.Encode(&jpegBytes, image.NewGray(image.Rect(0, 0, 16, 16)), nil); err != nil {
		t.Fatal(err)
	}
	in := planV2Input{Package: "example.app"}
	in.Level = "L2"
	in.Image = transientJPEG(base64.StdEncoding.EncodeToString(jpegBytes.Bytes()))
	if !validQuestionFrame(&in) || in.validateObservation() == "" {
		t.Fatal("textless frame must never authorize an action")
	}
	raw, e := json.Marshal(in)
	if e != nil || bytes.Contains(raw, []byte(in.Image)) {
		t.Fatal("image serialized")
	}
	in.Level = "L3"
	if validQuestionFrame(&in) {
		t.Fatal("unexpected L3 image")
	}
	in.Level = "L2"
	in.Image = "invalid"
	if validQuestionFrame(&in) {
		t.Fatal("accepted malformed JPEG")
	}
}

func TestV33OCRContract(t *testing.T) {
	in := planV2Input{Package: "example.app", Capabilities: []string{"tap", "swipe", "long_press"}, Controls: []planV2Node{{Ref: "e1", Role: "OcrText", Text: "Help", Clickable: true, Scrollable: true, Bounds: []int{10, 10, 200, 200}}}}
	in.Level = "L3"
	if code := in.validateObservation(); code != "" {
		t.Fatal(code)
	}
	in.Controls[0].Bounds[3] = 1001
	if in.validateObservation() == "" {
		t.Fatal("invalid bounds")
	}
	in.Controls[0].Bounds[3] = 200
	in.Level = "L1"
	if in.validateObservation() == "" {
		t.Fatal("legacy gesture escalation")
	}
}

func TestV33Routes(t *testing.T) {
	cfg := planV2Routes{primary: planV2Capabilities{name: "text"}, backup: planV2Capabilities{name: "backup", vision: true}}
	if got := cfg.visionProfiles(); len(got) != 1 || got[0].name != "backup" {
		t.Fatal("nonvision alias")
	}
	cfg.visual = []planV2Capabilities{{name: "first", vision: true}, {name: "second", vision: true}}
	if got := cfg.visionProfiles(); len(got) != 2 || got[1].name != "second" {
		t.Fatal("vision alias order and cap")
	}
}
