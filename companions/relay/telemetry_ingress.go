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
	runUploadBodyMax     = 4 << 20
	feedbackBodyMax      = 64 << 10
	telemetryWait        = 350 * time.Millisecond
	telemetryReadBudget  = 60 * time.Second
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

// Stream the envelope by top-level field. No decoder-wide copy of the complete
// object in addition to run/events/metrics. A single field still costs up to
// the existing per-request limit; arbitrary field order remains supported.
type storedRunFields struct {
	id, run, events, metrics string
}

func decodeRunFields(w http.ResponseWriter, r *http.Request) (storedRunFields, bool) {
	var out storedRunFields
	if typ, _, _ := strings.Cut(r.Header.Get("Content-Type"), ";"); typ != "application/json" {
		controlError(w, http.StatusUnsupportedMediaType, "JSON_REQUIRED")
		return out, false
	}
	dec := json.NewDecoder(http.MaxBytesReader(w, r.Body, runUploadBodyMax))
	if err := readRunFields(dec, &out); err != nil {
		telemetryJSONError(w, err)
		return storedRunFields{}, false
	}
	return out, true
}

func readRunFields(dec *json.Decoder, out *storedRunFields) error {
	token, err := dec.Token()
	if err != nil {
		return err
	}
	if token != json.Delim('{') {
		return errInvalidRunJSON
	}
	for dec.More() {
		key, err := dec.Token()
		if err != nil {
			return err
		}
		name, ok := key.(string)
		if !ok {
			return errInvalidRunJSON
		}
		switch {
		case strings.EqualFold(name, "run_id"):
			if err := dec.Decode(&out.id); err != nil {
				return err
			}
		case strings.EqualFold(name, "events"):
			if err := dec.Decode(&out.events); err != nil {
				return err
			}
			out.events = scrubUpload(out.events)
		case strings.EqualFold(name, "run"), strings.EqualFold(name, "metrics"):
			var raw json.RawMessage
			if err := dec.Decode(&raw); err != nil {
				return err
			}
			if strings.EqualFold(name, "run") {
				out.run = scrubUpload(string(raw))
			} else if string(raw) == "null" {
				out.metrics = ""
			} else {
				out.metrics = scrubUpload(string(raw))
			}
		default:
			return errInvalidRunJSON
		}
	}
	token, err = dec.Token()
	if err != nil {
		return err
	}
	if token != json.Delim('}') {
		return errInvalidRunJSON
	}
	_, err = dec.Token()
	if err == io.EOF {
		return nil
	}
	if err != nil {
		return err
	}
	return errInvalidRunJSON
}
