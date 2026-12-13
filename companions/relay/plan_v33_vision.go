package main

import (
	"bytes"
	"context"
	"encoding/base64"
	"encoding/json"
	"errors"
	"image/jpeg"
	"slices"
	"strings"
)

const visionBase64Limit = 160 << 10
const visionRequestLimit = (96 << 10) + visionBase64Limit

// Opaque on any accidental whole-input serialization. Only visionContent
// below can put this ephemeral request field in a provider payload.
type transientJPEG string

func (transientJPEG) MarshalJSON() ([]byte, error) { return []byte("null"), nil }
func (transientJPEG) String() string               { return "[image omitted]" }

type perceptionV33 struct {
	Level string        `json:"perception_level,omitempty"`
	Image transientJPEG `json:"image_base64,omitempty"`
}

func (p perceptionV33) visual() bool { return p.Level == "L2" || p.Level == "L3" }
func validVisionJPEG(s transientJPEG) bool {
	if len(s) == 0 || len(s) > visionBase64Limit || strings.ContainsAny(string(s), "\n\r") {
		return false
	}
	data, e := base64.StdEncoding.Strict().DecodeString(string(s))
	if e != nil || len(data) > 120<<10 || !bytes.HasSuffix(data, []byte{0xff, 0xd9}) {
		return false
	}
	// Device must re-encode a sanitized capture, never pass through EXIF,
	// comments, arbitrary APP metadata, or appended images.
	for i := 0; i < len(data)-1; i++ {
		if data[i] != 0xff {
			continue
		}
		m := data[i+1]
		if m == 0xfe || m >= 0xe1 && m <= 0xef || m == 0xd9 && i != len(data)-2 || m == 0xd8 && i != 0 {
			return false
		}
	}
	cfg, err := jpeg.DecodeConfig(bytes.NewReader(data))
	return err == nil && min(cfg.Width, cfg.Height) > 0 && min(cfg.Width, cfg.Height) <= 720 && max(cfg.Width, cfg.Height) <= 2048
}

func (in *planV2Input) validateV33() string {
	if !in.visual() {
		if in.Level != "" && in.Level != "L1" || in.Image != "" || slices.Contains(in.Capabilities, "long_press") || slices.Contains(in.Capabilities, "swipe") {
			return "INVALID_PERCEPTION"
		}
		for _, n := range in.Controls {
			if n.Bounds != nil || n.Role == "OcrText" {
				return "INVALID_PERCEPTION"
			}
		}
		return ""
	}
	for _, cap := range in.Capabilities {
		switch cap {
		case "open_app", "tap", "long_press", "swipe", "back", "finish", "wait", "observe", "fail":
		default:
			return "INVALID_PERCEPTION"
		}
	}
	if planV2Dashboard(in.Package) || in.Burst != nil || len(in.Controls) == 0 || len(in.Controls) > 80 || in.Level == "L2" && !validVisionJPEG(in.Image) || in.Level == "L3" && in.Image != "" {
		return "INVALID_PERCEPTION"
	}
	for _, n := range in.Controls {
		b := n.Bounds
		if n.Role != "OcrText" || n.Resource != "" || n.Surface != "" || n.Checked != nil || n.Editable || n.Hint != "" || n.RowRef != "" ||
			!n.Clickable || !n.Scrollable || strings.TrimSpace(n.Text) == "" || len(b) != 4 || b[0] < 0 || b[1] < 0 || b[2] > 1000 || b[3] > 1000 || b[0] >= b[2] || b[1] >= b[3] {
			return "INVALID_OCR_CONTROL"
		}
	}
	return ""
}

func (r *planV2Routes) visionProfiles() []planV2Capabilities {
	if r == nil {
		return nil
	}
	var out []planV2Capabilities
	for _, p := range append(slices.Clone(r.visual), r.primary, r.backup) {
		if p.name != "" && p.vision {
			out = append(out, p)
		}
		if len(out) == 2 {
			break
		}
	}
	return out
}

func visionContent(text json.RawMessage, img transientJPEG) json.RawMessage {
	// Base64 is validated on ingress and is JSON-safe. No client-supplied URL.
	out := make([]byte, 0, len(text)+len(img)+128)
	out = append(out, `[{"type":"text","text":`...)
	out = append(out, text...)
	out = append(out, `},{"type":"image_url","image_url":{"url":"data:image/jpeg;base64,`...)
	out = append(out, img...)
	return append(out, `"}}]`...)
}

// Scope the image to just this physical call, not model context, tools,
// projected history, proofs or fallback routes. Reserve visual token space.
func (s modelRequest) withVision(p planV2Capabilities, frame transientJPEG) modelRequest {
	p.window -= 1536
	s.routes = &planV2Routes{primary: p}
	s.Model = p.name
	s.visionFrame = frame
	return s
}

func visionRecoverable(err error) bool {
	return errors.Is(err, errPlanUnavailable) || errors.Is(err, errPlanCapability) || errors.Is(err, errPlanBudget) ||
		errors.Is(err, errPlanContext) || errors.Is(err, errEmptyOutput) || errors.Is(err, errPlanReply) ||
		errors.Is(err, errUpstreamRateLimit) || errors.Is(err, errUpstreamTimeout) || errors.Is(err, context.DeadlineExceeded)
}
func signalOCR(ctx context.Context) {
	planV2Signal{"识别屏幕", "正在使用当前屏幕上已识别的文字继续。", ""}.emit(ctx)
}
