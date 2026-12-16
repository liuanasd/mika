package main

import (
	"bytes"
	"context"
	"encoding/base64"
	"encoding/json"
	"errors"
	"image/jpeg"
	"io"
	"math"
	"slices"
	"strings"
)

const visionBase64Limit = 160 << 10
const visionRequestLimit = (96 << 10) + visionBase64Limit

// errVisionImageLimit signals that an upstream model rejected a multi-image
// payload (e.g. HTTP 400/413 too many images / payload too large), allowing
// proposeV2 to step down the attached image window (5 -> 3 -> 2 -> 1) without
// ever dropping multi-turn text history.
var errVisionImageLimit = errors.Join(errPlanCapability, errors.New("upstream multi-image limit"))

// Opaque on any accidental whole-input serialization. Only visionWire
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
	defer clear(data)
	if e != nil || len(data) > 120<<10 || !bytes.HasSuffix(data, []byte{0xff, 0xd9}) {
		return false
	}
	// Device must re-encode a sanitized capture, never pass through EXIF,
	// comments, arbitrary APP metadata, or appended images.
	// Allow standard Android Skia wide-color APP2 ("ICC_PROFILE\x00") segments
	// while still strictly rejecting EXIF (0xE1), COM (0xFE), APP3..APP15,
	// and embedded SOI/EOI markers.
	for i := 0; i < len(data)-1; i++ {
		if data[i] != 0xff {
			continue
		}
		m := data[i+1]
		if m == 0xe2 && i+16 < len(data) && bytes.Equal(data[i+4:i+16], []byte("ICC_PROFILE\x00")) {
			segLen := int(data[i+2])<<8 | int(data[i+3])
			if segLen >= 14 && i+2+segLen < len(data) {
				i += 1 + segLen
				continue
			}
		}
		if m == 0xfe || m >= 0xe1 && m <= 0xef || m == 0xd9 && i != len(data)-2 || m == 0xd8 && i != 0 {
			return false
		}
	}
	cfg, err := jpeg.DecodeConfig(bytes.NewReader(data))
	return err == nil && min(cfg.Width, cfg.Height) > 0 && min(cfg.Width, cfg.Height) <= 720 && max(cfg.Width, cfg.Height) <= 2048
}

// The offered projection deliberately omits pixels. The physical L2 call
// supplies its frame to the decoder; text-only calls always supply nil.
func (in *planV2Input) visionRegionEnabled() bool {
	return in != nil && in.AllowVisionRegion && in.Level == "L2"
}

func (in *planV2Input) validateV33() string {
	if in.AllowVisionRegion && in.Level != "L2" {
		return "INVALID_PERCEPTION"
	}
	if !in.visual() {
		if in.Level != "" && in.Level != "L1" || in.Image != "" {
			return "INVALID_PERCEPTION"
		}
		for _, n := range in.Controls {
			if n.Role == "OcrText" || n.Role == "VisualRegion" {
				return "INVALID_PERCEPTION"
			}
			// L1 controls (VC94+) may carry normalized bounds_1000 for reliable coordinate fallback.
			if len(n.Bounds) != 0 && (len(n.Bounds) != 4 || n.Bounds[0] < 0 || n.Bounds[1] < 0 ||
				n.Bounds[2] > 1000 || n.Bounds[3] > 1000 || n.Bounds[0] >= n.Bounds[2] || n.Bounds[1] >= n.Bounds[3]) {
				return "INVALID_PERCEPTION"
			}
		}
		return ""
	}
	fullGestures := slices.Contains(in.Capabilities, "drag") || slices.Contains(in.Capabilities, "multi_touch")
	for _, cap := range in.Capabilities {
		switch cap {
		case "open_app", "tap", "double_tap", "long_press", "swipe", "drag", "multi_touch", "input_text", "scroll", "back", "home", "finish", "wait", "observe", "fail":
		default:
			return "INVALID_PERCEPTION"
		}
	}
	isTerminalReceipt := in.Receipt != nil && (in.Receipt.Result == "VERIFIED" || in.Receipt.Result == "FAILED" || in.Receipt.Result == "HELD" || in.Receipt.Result == "UNKNOWN")
	pureVisionL2 := in.Level == "L2" && fullGestures && validVisionJPEG(in.Image)
	if planV2Dashboard(in.Package) || in.Burst != nil || len(in.Controls) > 80 ||
		(len(in.Controls) == 0 && !pureVisionL2 && !isTerminalReceipt) ||
		(in.Level == "L2" && !validVisionJPEG(in.Image)) ||
		(in.Level == "L3" && in.Image != "") {
		return "INVALID_PERCEPTION"
	}
	regions := 0
	for _, n := range in.Controls {
		b := n.Bounds
		ocr := n.Role == "OcrText" && strings.TrimSpace(n.Text) != ""
		region := n.Role == "VisualRegion" && in.Level == "L2" && n.Text == ""
		if region {
			if len(b) != 4 || b[0] < 0 || b[1] < 0 || b[2] > 1000 || b[3] > 1000 || b[0] >= b[2] || b[1] >= b[3] {
				return "INVALID_VISUAL_REGION"
			}
			regions++
			if regions > 12 || b[2]-b[0] > 510 || b[3]-b[1] > 510 {
				return "INVALID_VISUAL_REGION"
			}
			continue
		}
		if in.Level == "L2" && fullGestures {
			// Hybrid L2 frame (VC95+): allow BOTH native controls (including EditText / ScrollView /
			// TextView with normalized bounds_1000) AND OCR text boxes alongside the real screenshot.
			if len(b) != 0 && (len(b) != 4 || b[0] < 0 || b[1] < 0 || b[2] > 1000 || b[3] > 1000 || b[0] >= b[2] || b[1] >= b[3]) {
				return "INVALID_OCR_CONTROL"
			}
			continue
		}
		if !ocr || n.Resource != "" || n.Surface != "" || n.Checked != nil || n.Editable || n.Hint != "" || n.RowRef != "" ||
			!n.Clickable || !n.Scrollable || len(b) != 4 || b[0] < 0 || b[1] < 0 || b[2] > 1000 || b[3] > 1000 || b[0] >= b[2] || b[1] >= b[3] {
			return "INVALID_OCR_CONTROL"
		}
	}
	return ""
}

const planV36VisionSyntax = "Return one bare JSON object in plain text content (never tool_calls) with action_type, listed arguments and thought_summary. For tap, double_tap, long_press and swipe emit normalized integer x,y (0..1000, top-left 0,0, bottom-right 1000,1000). For drag emit x1,y1,x2,y2 (0..1000) and optional duration_ms. For multi_touch emit strokes:[{points:[{x,y}],start_ms,duration_ms}]. For finish, copy target_ref from valid_target_refs.finish if present, or on pure-vision frames omit target_ref and report the verified screen result in text."

const planVisionRegionSyntax = `Return one bare JSON object in plain text content (never tool_calls) with action_type, listed arguments and thought_summary.
vision_region_v1: for tap or long_press on a clearly visible target, use
"vision_region":{"display_id":0,"x_min":150,"y_min":130,"x_max":250,"y_max":190,"confidence":0.9} OR normalized integer x,y in [0,1000] (never pixels; top-left 0,0, bottom-right 1000,1000) directly for any visible icon/game button/canvas area.
For double_tap emit x,y; for drag emit x1,y1,x2,y2 and optional duration_ms; for multi_touch emit strokes:[{points:[{x,y}],start_ms,duration_ms}].
Swipe uses normalized integer x,y and direction. For finish, copy target_ref from valid_target_refs.finish if present, or on pure-vision frames omit target_ref and report the verified screen result in text.`

func (in *planV2Input) ocrOnly() planV2Input {
	out := *in
	out.Level, out.Image, out.AllowVisionRegion = "L3", "", false
	out.Controls = slices.DeleteFunc(slices.Clone(in.Controls), func(n planV2Node) bool { return n.Role != "OcrText" })
	return out
}

func visualGesture(typ string) bool {
	return typ == "tap" || typ == "double_tap" || typ == "long_press" || typ == "swipe" || typ == "drag" || typ == "multi_touch"
}

// Raw point coordinates never cross the device boundary. A negotiated box
// must also resolve to one exact ref, revalidated locally before dispatch.
func (in *planV2Input) groundVisiblePoint(x, y int) string {
	ref := ""
	for _, n := range in.Controls {
		b := n.Bounds
		if len(b) == 4 && (n.Role == "VisualRegion" || n.Role == "OcrText") && x >= b[0] && x < b[2] && y >= b[1] && y < b[3] {
			if ref != "" {
				return ""
			}
			ref = n.Ref
		}
	}
	return ref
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

func visionEnvelope(text json.RawMessage) json.RawMessage {
	// Marshal only an empty marker; the image itself must never enter
	// the JSON encoder's pooled buffers, persisted hints or transcripts.
	out := make([]byte, 0, len(text)+128)
	out = append(out, `[{"type":"text","text":`...)
	out = append(out, text...)
	out = append(out, `},{"type":"image_url","image_url":{"url":"data:image/jpeg;base64,`...)
	return append(out, `"}}]`...)
}

func visionWire(envelope []byte, frame transientJPEG) (io.Reader, error) {
	const marker = `"url":"data:image/jpeg;base64,"`
	if !validVisionJPEG(frame) || bytes.Count(envelope, []byte(marker)) != 1 {
		return nil, errPlanCapability
	}
	i := bytes.Index(envelope, []byte(marker)) + len(marker) - 1
	return io.MultiReader(bytes.NewReader(envelope[:i]), strings.NewReader(string(frame)), bytes.NewReader(envelope[i:])), nil
}

// visionWireMulti streams 1..N sanitized JPEG frames directly into the matching
// data-URI markers in envelope without copying base64 payloads into extra heap buffers.
func visionWireMulti(envelope []byte, frames []transientJPEG) (io.Reader, int64, error) {
	const marker = `"url":"data:image/jpeg;base64,"`
	if len(frames) == 0 || bytes.Count(envelope, []byte(marker)) != len(frames) {
		return nil, 0, errPlanCapability
	}
	readers := make([]io.Reader, 0, len(frames)*2+1)
	totalLen := int64(len(envelope))
	rest := envelope
	markerBytes := []byte(marker)
	for _, f := range frames {
		if !validVisionJPEG(f) {
			return nil, 0, errPlanCapability
		}
		idx := bytes.Index(rest, markerBytes)
		if idx < 0 {
			return nil, 0, errPlanCapability
		}
		split := idx + len(marker) - 1
		readers = append(readers, bytes.NewReader(rest[:split]), strings.NewReader(string(f)))
		totalLen += int64(len(f))
		rest = rest[split:]
	}
	readers = append(readers, bytes.NewReader(rest))
	return io.MultiReader(readers...), totalLen, nil
}

// Scope the image to just this physical call, not model context, tools,
// projected history, proofs or fallback routes. Reserve visual token space.
func (s modelRequest) withVision(p planV2Capabilities, frame transientJPEG) modelRequest {
	p.window -= 1024
	s.routes = &planV2Routes{primary: p}
	s.Model = p.name
	s.visionFrame = frame
	s.visionAttachments = nil
	return s
}

// withVisionMulti attaches up to N ordered sanitized screenshots to specific
// user message indices in s.Messages while reserving per-image token space.
func (s modelRequest) withVisionMulti(p planV2Capabilities, attachments map[int]transientJPEG) modelRequest {
	s.routes = &planV2Routes{primary: p}
	s.Model = p.name
	s.visionFrame = ""
	s.visionAttachments = attachments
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

// v4.4 C08-2: vision_region_v1 normalized [0,1000] box from the multimodal model.
// Raw model pixels are never dispatched; the box is validated here and inverse-
// mapped to physical display pixels on-device (cropRect + rotation aware).
type VisionRegionV1 struct {
	DisplayID  int     `json:"display_id"`
	XMin       int     `json:"x_min"`
	YMin       int     `json:"y_min"`
	XMax       int     `json:"x_max"`
	YMax       int     `json:"y_max"`
	Confidence float64 `json:"confidence"`
}

// Reject missing zero-valued edges/display_id as well as duplicate,
// unknown, fractional or string-valued coordinates in model output.
func readVisionRegionV1(dec *json.Decoder) (*VisionRegionV1, error) {
	var r VisionRegionV1
	integers := map[string]*int{"display_id": &r.DisplayID, "x_min": &r.XMin, "y_min": &r.YMin, "x_max": &r.XMax, "y_max": &r.YMax}
	fields := 0
	err := readRunObject(dec, func(key string) error {
		token, err := dec.Token()
		n, ok := token.(json.Number)
		if err != nil || !ok {
			return errGeneralAction
		}
		fields++
		if key == "confidence" {
			r.Confidence, err = n.Float64()
			return err
		}
		dst := integers[key]
		value, err := n.Int64()
		if dst == nil || err != nil || value < 0 || value > 1000 {
			return errGeneralAction
		}
		*dst = int(value)
		return nil
	})
	if err != nil || fields != 6 || validateVisionRegionV1(r) != nil {
		return nil, errGeneralAction
	}
	return &r, nil
}

// Only the primary display currently supplies sanitized image crops.
// Check both the projection seen by the model and the full observation.
func (in *planV2Input) groundVisibleRegion(r VisionRegionV1) string {
	if !in.visionRegionEnabled() || r.DisplayID != 0 || validateVisionRegionV1(r) != nil {
		return ""
	}
	ref := in.groundVisiblePoint((r.XMin+r.XMax)/2, (r.YMin+r.YMax)/2)
	n, ok := in.node(ref)
	if !ok || len(n.Bounds) != 4 || r.XMin < n.Bounds[0] || r.YMin < n.Bounds[1] || r.XMax > n.Bounds[2] || r.YMax > n.Bounds[3] {
		return ""
	}
	return ref
}

func validateVisionRegionV1(r VisionRegionV1) error {
	if r.DisplayID < 0 {
		return errors.New("INVALID_DISPLAY_ID")
	}
	if r.XMin < 0 || r.YMin < 0 || r.XMax > 1000 || r.YMax > 1000 || r.XMin >= r.XMax || r.YMin >= r.YMax {
		return errors.New("VISION_REGION_OUT_OF_BOUNDS")
	}
	if math.IsNaN(r.Confidence) || r.Confidence < 0.35 || r.Confidence > 1.0 {
		return errors.New("VISION_CONFIDENCE_LOW")
	}
	return nil
}
