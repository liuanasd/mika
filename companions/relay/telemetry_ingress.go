package main

import (
	"encoding/json"
	"errors"
	"io"
	"net"
	"net/http"
	"strings"
	"time"
)

const (
	runActiveSlots       = 1
	runWaitingSlots      = 1
	feedbackActiveSlots  = 2
	feedbackWaitingSlots = 2
	// The complete LegacyRunMetadata projection is under 2 KiB. This limit
	// includes the JSON envelope and escaped marker, not Android's local files.
	runUploadBodyMax    = 8 << 10
	feedbackBodyMax     = 64 << 10
	telemetryWait       = 350 * time.Millisecond
	telemetryReadBudget = 60 * time.Second
)

type telemetryLane struct {
	active  chan struct{}
	waiting chan struct{}
}

func newTelemetryLane(active, waiting int) telemetryLane {
	return telemetryLane{make(chan struct{}, active), make(chan struct{}, waiting)}
}

func telemetryBusy(w http.ResponseWriter) {
	w.Header().Set("Retry-After", "1")
	controlError(w, http.StatusServiceUnavailable, "TELEMETRY_INGEST_BUSY")
}

// Acquire before touching the body. Waiting handlers hold no decoded payload;
// feedback has its own capacity so a full-size history upload cannot starve it.
func (lane telemetryLane) serve(w http.ResponseWriter, r *http.Request, limit int64, handle func()) {
	if r.ContentLength > limit {
		controlError(w, http.StatusBadRequest, "INVALID_REQUEST")
		return
	}
	select {
	case lane.active <- struct{}{}:
	default:
		select {
		case lane.waiting <- struct{}{}:
		default:
			telemetryBusy(w)
			return
		}
		timer := time.NewTimer(telemetryWait)
		defer timer.Stop()
		select {
		case lane.active <- struct{}{}:
			<-lane.waiting
		case <-timer.C:
			<-lane.waiting
			telemetryBusy(w)
			return
		case <-r.Context().Done():
			<-lane.waiting
			return
		}
	}
	defer func() { <-lane.active }()
	ctl := http.NewResponseController(w)
	if err := ctl.SetReadDeadline(time.Now().Add(telemetryReadBudget)); err == nil {
		defer ctl.SetReadDeadline(time.Time{})
	}
	handle()
}

func telemetryJSONError(w http.ResponseWriter, err error) {
	var ne net.Error
	if errors.As(err, &ne) && ne.Timeout() {
		// Not a malformed run: the Android uploader must retain its local copy.
		telemetryBusy(w)
		return
	}
	controlError(w, http.StatusBadRequest, "INVALID_REQUEST")
}

var errInvalidRunJSON = errors.New("invalid run upload JSON")

// Mirror Android LegacyRunMetadata. No raw JSON, arbitrary text, package name,
// or substring-matched event may reach the diagnostic archive. Task-bound
// feedback is a separate contract and cannot be submitted through this shape.
type storedRunFields struct {
	id, run, events, metrics, pkg, outcome string
}

const runSettingsMarker = `{"type":"observed_metadata","place":{"kind":"app","name":"` + settingsPkg + `"}}`

func decodeRunFields(w http.ResponseWriter, r *http.Request) (storedRunFields, bool) {
	var out storedRunFields
	if typ, _, _ := strings.Cut(r.Header.Get("Content-Type"), ";"); typ != "application/json" {
		controlError(w, http.StatusUnsupportedMediaType, "JSON_REQUIRED")
		return out, false
	}
	dec := json.NewDecoder(http.MaxBytesReader(w, r.Body, runUploadBodyMax))
	dec.UseNumber()
	if err := readRunFields(dec, &out); err != nil {
		telemetryJSONError(w, err)
		return storedRunFields{}, false
	}
	return out, true
}

// Read exactly one object. Struct decoding alone would also accept case
// aliases and overwritten duplicate members (including escaped spellings).
func readRunObject(dec *json.Decoder, field func(string) error) error {
	token, err := dec.Token()
	if err != nil {
		return err
	}
	if token != json.Delim('{') {
		return errInvalidRunJSON
	}
	seen := map[string]bool{}
	for dec.More() {
		key, err := dec.Token()
		if err != nil {
			return err
		}
		name, ok := key.(string)
		if !ok || seen[name] {
			return errInvalidRunJSON
		}
		seen[name] = true
		if err := field(name); err != nil {
			return err
		}
	}
	token, err = dec.Token()
	if err != nil {
		return err
	}
	if token != json.Delim('}') {
		return errInvalidRunJSON
	}
	return nil
}

func readRunFields(dec *json.Decoder, out *storedRunFields) error {
	var summary, metrics map[string]any
	gotEvents := false
	err := readRunObject(dec, func(name string) error {
		switch name {
		case "run", "metrics":
			fields, err := readRunMetadata(dec, name == "metrics")
			if err != nil {
				return err
			}
			if name == "run" {
				summary = fields
			} else {
				metrics = fields
			}
		case "run_id", "events":
			v, err := dec.Token()
			if err != nil {
				return err
			}
			s, ok := v.(string)
			if !ok {
				return errInvalidRunJSON
			}
			if name == "run_id" {
				if !runIDPattern.MatchString(s) {
					return errInvalidRunJSON
				}
				out.id = s
			} else {
				gotEvents = true
				if s == runSettingsMarker {
					out.pkg, out.events = settingsPkg, runSettingsMarker
				} else if s != "" {
					return errInvalidRunJSON
				}
			}
		default:
			return errInvalidRunJSON
		}
		return nil
	})
	if err != nil {
		return err
	}
	if _, err := dec.Token(); err != io.EOF {
		if err != nil {
			return err
		}
		return errInvalidRunJSON
	}
	start, hasStart := summary["startedAtMs"].(int64)
	end, hasEnd := summary["endedAtMs"].(int64)
	if out.id == "" || !gotEvents || summary["id"] != out.id || !hasStart || !hasEnd || end < start ||
		(metrics != nil && metrics["runId"] != out.id) {
		return errInvalidRunJSON
	}
	// Persist a new encoding of checked scalars only. Never persist input bytes.
	b, err := json.Marshal(summary)
	if err != nil {
		return err
	}
	out.run = string(b)
	out.outcome, _ = summary["outcome"].(string)
	if metrics != nil {
		b, err = json.Marshal(metrics)
		if err != nil {
			return err
		}
		out.metrics = string(b)
	}
	return nil
}

func readRunMetadata(dec *json.Decoder, metrics bool) (map[string]any, error) {
	fields := map[string]any{}
	err := readRunObject(dec, func(key string) error {
		t, err := dec.Token()
		if err != nil {
			return err
		}
		switch v := t.(type) {
		case string:
			if !allowedRunString(key, v, metrics) {
				return errInvalidRunJSON
			}
			fields[key] = v
		case json.Number:
			n, err := v.Int64()
			if err != nil || n < 0 || n > runNumberLimit(key, metrics) {
				return errInvalidRunJSON
			}
			fields[key] = n
		default:
			return errInvalidRunJSON
		}
		return nil
	})
	return fields, err
}

func allowedRunString(key, v string, metrics bool) bool {
	if metrics {
		return key == "runId" && runIDPattern.MatchString(v)
	}
	switch key {
	case "id":
		return runIDPattern.MatchString(v)
	case "outcome":
		return v == "succeeded" || v == "unverified" || v == "failed" || v == "cancelled" || v == "error"
	case "judged":
		return v == "done" || v == "partial" || v == "not_possible" || v == "unknown"
	}
	return false
}

func runNumberLimit(key string, metrics bool) int64 {
	const countMax = 1<<31 - 1
	switch key {
	case "startedAtMs", "endedAtMs":
		if !metrics {
			return 9_999_999_999_999
		}
	case "steps", "inputTokens", "outputTokens", "cachedTokens":
		return countMax
	case "totalMs", "firstFeedbackMs", "modelCalls", "lightCalls", "callsWithoutUsage",
		"allCalls", "allHttpCalls", "allInputTokens", "allOutputTokens", "modelMs",
		"retryWaitMs", "observeMs", "actMs", "uiWaitMs", "settleMs", "typeMs", "paceMs",
		"readMs", "shotMs", "ocrMs", "gestureMs", "observeCalls", "actCalls":
		if metrics {
			return countMax
		}
	}
	return -1
}
