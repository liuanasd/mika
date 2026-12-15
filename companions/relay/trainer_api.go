package main

import (
	"bytes"
	"context"
	"crypto/hmac"
	"crypto/sha256"
	"crypto/subtle"
	"encoding/hex"
	"encoding/json"
	"io"
	"mime"
	"net/http"
	"net/netip"
	"net/url"
	"regexp"
	"strings"
	"time"
	"unicode/utf8"
)

const trainerMaxBody = 8 << 10

var trainerBearerPattern = regexp.MustCompile("^mktr_[0-9a-f]{64}$")

func trainerLocalRequest(r *http.Request) bool {
	peer, err := netip.ParseAddrPort(r.RemoteAddr)
	if err != nil || !peer.Addr().Unmap().IsLoopback() {
		return false
	}
	for k := range r.Header {
		k = strings.ToLower(k)
		if k == "forwarded" || strings.HasPrefix(k, "x-forwarded-") || k == "x-real-ip" || k == "via" {
			return false
		}
	}
	return true
}

func trainerUnauthorized(w http.ResponseWriter) {
	w.Header().Set("WWW-Authenticate", `Bearer realm="mika-trainer"`)
	controlError(w, http.StatusUnauthorized, "TRAINER_AUTH_REQUIRED")
}

// Never fall back to owner, device, model, cookie, or legacy proxy credentials.
// Use the same Linux descriptor/owner/mode checks as the private model config,
// but deliberately NO last-good cache: removing the file must revoke access.
type trainerAccess uint8

const (
	trainerDenied trainerAccess = iota
	trainerOperator
	trainerSubmitter
	trainerReviewer
)

// A one-way grant for the offline daily job or the independent reviewer.
// Provision the derived secret outside Relay. Rotation revokes all grants.
func trainerScopedKey(master []byte, prefix string) []byte {
	h := hmac.New(sha256.New, master)
	h.Write([]byte("mika/trainer/v3.6/" + prefix))
	return []byte(prefix + hex.EncodeToString(h.Sum(nil)))
}

func (c *controlPlane) trainerAccess(r *http.Request) trainerAccess {
	h := r.Header.Values("Authorization")
	if len(h) != 1 || len(r.Header.Values("Origin")) != 0 || len(r.Header.Values("Cookie")) != 0 ||
		len(h[0]) != 7+69 || !strings.EqualFold(h[0][:7], "Bearer ") ||
		c.trainerTokenFile == "" {
		return trainerDenied
	}
	raw, e := readPlanV2Gateway(c.trainerTokenFile)
	if e != nil {
		return trainerDenied
	}
	defer clear(raw)
	key := bytes.TrimSuffix(raw, []byte("\n"))
	if !trainerBearerPattern.Match(key) || matches(string(key), c.ownerHash) ||
		(c.upstream != nil && subtle.ConstantTimeCompare(key, []byte(c.upstream.key)) == 1) {
		return trainerDenied
	}
	sent := []byte(h[0][7:])
	switch string(sent[:5]) {
	case "mktr_":
		if subtle.ConstantTimeCompare(key, sent) == 1 {
			return trainerOperator
		}
	case "mkdr_", "mkrv_":
		want := trainerScopedKey(key, string(sent[:5]))
		defer clear(want)
		if subtle.ConstantTimeCompare(want, sent) == 1 {
			if string(sent[:5]) == "mkdr_" {
				return trainerSubmitter
			}
			return trainerReviewer
		}
	}
	return trainerDenied
}

// This prefilter only narrows authority. The exact-field, duplicate-key
// rejecting mutation grammar still processes the original bytes afterwards.
func (a trainerAccess) allowsMutation(kind string, body []byte) bool {
	if a == trainerOperator {
		return true
	}
	var fields map[string]json.RawMessage
	var value string
	if json.Unmarshal(body, &fields) != nil {
		return false
	}
	switch a {
	case trainerSubmitter:
		return (kind == "knowledge" || kind == "strategies") && json.Unmarshal(fields["status"], &value) == nil && value == "pending_review"
	case trainerReviewer:
		return kind == "evaluations" && json.Unmarshal(fields["operation"], &value) == nil && (value == "approve" || value == "reject")
	}
	return false
}

func (c *controlPlane) serveTrainer(w http.ResponseWriter, r *http.Request) {
	access := c.trainerAccess(r)
	if access == trainerDenied {
		trainerUnauthorized(w)
		return
	}
	kind := strings.TrimPrefix(r.URL.Path, "/api/v1/trainer/")
	if r.URL.Path == "/trainer/spot-check" {
		kind = "spot-check"
	}
	if kind == "spot-check" {
		if r.Method != http.MethodGet && r.Method != http.MethodPost {
			w.Header().Set("Allow", "GET, POST")
			controlError(w, 405, "METHOD_NOT_ALLOWED")
			return
		}
		c.serveTrainerSpotCheck(w, r, access)
		return
	}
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
		if access == trainerReviewer && kind != "metrics" {
			controlError(w, 403, "TRAINER_SCOPE")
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
	if c.trainerAccess(r) != access {
		trainerUnauthorized(w)
		return
	}
	if !access.allowsMutation(kind, body) {
		controlError(w, 403, "TRAINER_SCOPE")
		return
	}
	ctx, cancel := context.WithTimeout(r.Context(), 1500*time.Millisecond)
	defer cancel()
	var result any
	var status int
	if op := strategyReviewAction(body); kind == "evaluations" && op != "" {
		if access != trainerOperator {
			controlError(w, 403, "TRAINER_SCOPE")
			return
		}
		key := []byte(r.Header.Get("Authorization")[len("Bearer "):])
		defer clear(key)
		result, status = c.reviewStrategy(ctx, op, body, key)
	} else {
		result, status = c.trainerMutation(ctx, kind, body)
	}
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
