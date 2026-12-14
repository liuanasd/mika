package main

import (
	"bytes"
	"encoding/base64"
	"encoding/json"
	"net/http"
	"os"
	"path/filepath"
	"strconv"
	"strings"
)

const (
	statusBannerPath = "/api/v1/resources/status-banner/v2"
	statusBannerName = "status-banner-v2.json"
	statusBannerMax  = 96 << 10
)

// Only the operator can opt in. Nothing is inferred from APK files, phone
// requests or the control DB. Use a dedicated directory outside the APK tree.
func statusBannerConfig(file, ota string) string {
	if !filepath.IsAbs(file) || filepath.Clean(file) != file || filepath.Base(file) != statusBannerName {
		return ""
	}
	if ota != "" {
		root, err := filepath.Abs(ota)
		if err != nil {
			return ""
		}
		if canonical, err := filepath.EvalSymlinks(root); err == nil {
			root = canonical
		} else if !os.IsNotExist(err) {
			return ""
		}
		rel, err := filepath.Rel(root, file)
		if err != nil || !strings.HasPrefix(rel, ".."+string(filepath.Separator)) {
			return ""
		}
	}
	return file
}

func (g *gateway) serveStatusBanner(w http.ResponseWriter, r *http.Request, origin string) {
	if g.bannerFile == "" || origin == "" || origin != g.base ||
		r.URL.Path != statusBannerPath || r.URL.RawPath != "" || r.URL.RequestURI() != statusBannerPath {
		failure(w, http.StatusNotFound, "not_found")
		return
	}
	if r.Method != http.MethodGet {
		w.Header().Set("Allow", http.MethodGet)
		failure(w, http.StatusMethodNotAllowed, "method_not_allowed")
		return
	}
	if r.ContentLength != 0 || len(r.TransferEncoding) != 0 || r.Header.Get("Range") != "" {
		failure(w, http.StatusBadRequest, "invalid_request")
		return
	}
	// No wait queue, per-client state, cache or streaming from a moving path.
	if !g.bannerRead.TryLock() {
		failure(w, http.StatusServiceUnavailable, "busy")
		return
	}
	defer g.bannerRead.Unlock()
	raw := readStatusBanner(g.bannerFile)
	if !statusBannerEnvelope(raw) {
		failure(w, http.StatusNotFound, "not_found")
		return
	}
	w.Header().Set("Content-Type", "application/json")
	w.Header().Set("Content-Length", strconv.Itoa(len(raw)))
	_, _ = w.Write(raw)
}

// Transport shape only. The APK independently verifies the signature with
// pinned public keys, manifest policy and payload; Relay supplies no trust.
func statusBannerEnvelope(raw []byte) bool {
	if len(raw) == 0 || len(raw) > statusBannerMax || bytes.IndexByte(raw, '\\') >= 0 {
		return false
	}
	d := json.NewDecoder(bytes.NewReader(raw))
	count := 0
	err := readRunObject(d, func(key string) error { // rejects duplicate names
		var max int
		switch key {
		case "manifest_b64":
			max = 16 << 10
		case "signature_b64":
			max = 64
		case "payload_b64":
			max = 48 << 10
		default:
			return os.ErrInvalid
		}
		var text string
		if d.Decode(&text) != nil || len(text) == 0 || len(text) > base64.StdEncoding.EncodedLen(max) {
			return os.ErrInvalid
		}
		// No escapes and no raw CR/LF in JSON strings; Strict also rejects
		// nonzero trailing bits, so there is only one padded RFC 4648 encoding.
		b, err := base64.StdEncoding.Strict().DecodeString(text)
		if err != nil || len(b) > max || key == "signature_b64" && len(b) != max {
			return os.ErrInvalid
		}
		count++
		return nil
	})
	return err == nil && count == 3 && len(bytes.Trim(raw[d.InputOffset():], " \t\n\r")) == 0
}
