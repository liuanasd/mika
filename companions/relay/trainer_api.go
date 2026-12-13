package main

import (
	"bytes"
	"context"
	"crypto/subtle"

	"io"
	"mime"
	"net/http"
	"net/url"
	"regexp"
	"strings"
	"time"
	"unicode/utf8"
)

const trainerMaxBody = 8 << 10

var trainerBearerPattern = regexp.MustCompile("^mktr_[0-9a-f]{64}$")

func trainerUnauthorized(w http.ResponseWriter) {
	w.Header().Set("WWW-Authenticate", `Bearer realm="mika-trainer"`)
	controlError(w, http.StatusUnauthorized, "TRAINER_AUTH_REQUIRED")
}

// Never fall back to owner, device, model, cookie, or legacy proxy credentials.
// Use the same Linux descriptor/owner/mode checks as the private model config,
// but deliberately NO last-good cache: removing the file must revoke access.
func (c *controlPlane) trainerAuthorized(r *http.Request) bool {
	h := r.Header.Values("Authorization")
	if len(h) != 1 || len(r.Header.Values("Origin")) != 0 || len(r.Header.Values("Cookie")) != 0 ||
		len(h[0]) != 7+69 || !strings.EqualFold(h[0][:7], "Bearer ") || !trainerBearerPattern.MatchString(h[0][7:]) ||
		c.trainerTokenFile == "" {
		return false
	}
	raw, e := readPlanV2Gateway(c.trainerTokenFile)
	if e != nil {
		return false
	}
	defer clear(raw)
	key := bytes.TrimSuffix(raw, []byte("\n"))
	if !trainerBearerPattern.Match(key) || matches(string(key), c.ownerHash) ||
		(c.upstream != nil && subtle.ConstantTimeCompare(key, []byte(c.upstream.key)) == 1) {
		return false
	}
	return subtle.ConstantTimeCompare(key, []byte(h[0][7:])) == 1
}

func (c *controlPlane) serveTrainer(w http.ResponseWriter, r *http.Request) {
	if !c.trainerAuthorized(r) {
		trainerUnauthorized(w)
		return
	}
	kind := strings.TrimPrefix(r.URL.Path, "/api/v1/trainer/")
	var method string
	switch kind {
	case "trajectories", "metrics":
		method = http.MethodGet
	case "knowledge", "strategies", "evaluations":
		method = http.MethodPost
	default:
		controlError(w, 404, "NOT_FOUND")
		return
	}
	if r.Method != method {
		w.Header().Set("Allow", method)
		controlError(w, 405, "METHOD_NOT_ALLOWED")
		return
	}
	if len(r.URL.RawQuery) > 1024 || r.URL.RawPath != "" || r.URL.ForceQuery || r.Header.Get("Content-Encoding") != "" {
		controlError(w, 400, "INVALID_REQUEST")
		return
	}
	select {
	case c.trainerLane <- struct{}{}:
		defer func() { <-c.trainerLane }()
	default:
		w.Header().Set("Retry-After", "1")
		controlError(w, 503, "TRAINER_BUSY")
		return
	}
	if method == http.MethodGet {
		q, e := url.ParseQuery(r.URL.RawQuery)
		if e != nil || r.ContentLength != 0 || len(r.TransferEncoding) != 0 || !validTrainerRead(kind, q) {
			controlError(w, 400, "INVALID_REQUEST")
			return
		}
		ctx, cancel := context.WithTimeout(r.Context(), 1500*time.Millisecond)
		defer cancel()
		data, e := c.trainerRead(ctx, kind, q)
		if e != nil || ctx.Err() != nil {
			controlError(w, 503, "TRAINER_UNAVAILABLE")
			return
		}
		writeJSON(w, 200, data)
		return
	}
	if r.URL.RawQuery != "" {
		controlError(w, 400, "INVALID_REQUEST")
		return
	}
	mt, _, err := mime.ParseMediaType(r.Header.Get("Content-Type"))
	if err != nil || mt != "application/json" || len(r.Header.Values("Content-Type")) != 1 {
		controlError(w, 415, "JSON_REQUIRED")
		return
	}
	if r.ContentLength > trainerMaxBody {
		controlError(w, 413, "REQUEST_TOO_LARGE")
		return
	}
	_ = http.NewResponseController(w).SetReadDeadline(time.Now().Add(4 * time.Second))
	body, err := io.ReadAll(http.MaxBytesReader(w, r.Body, trainerMaxBody))
	if err != nil || !objectJSON(body, trainerMaxBody) || !utf8.Valid(body) {
		controlError(w, 400, "INVALID_REQUEST")
		return
	}
	if !c.trainerAuthorized(r) {
		trainerUnauthorized(w)
		return
	}
	ctx, cancel := context.WithTimeout(r.Context(), 1500*time.Millisecond)
	defer cancel()
	result, status := c.trainerMutation(ctx, kind, body)
	if status < 200 || status >= 300 {
		if status < 400 || status >= 500 {
			controlError(w, 503, "TRAINER_UNAVAILABLE")
			return
		}
		controlError(w, status, "TRAINER_MUTATION_REJECTED")
		return
	}
	writeJSON(w, status, result)
}
