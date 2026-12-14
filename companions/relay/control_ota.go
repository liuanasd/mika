package main

import (
	"encoding/json"
	"errors"
	"net/http"
	"os"
	"path/filepath"
	"regexp"
	"strings"
	"time"
)

const apkPrefix = "/api/v1/app/apk/"

// Both public routes read the same committed manifest. The mirror is an exact
// HTTP route, not a static file handler for the Relay data directory.
const otaMirrorPath = "/mika-relay/ota/latest.json"

var apkNamePattern = regexp.MustCompile(`^[A-Za-z0-9][A-Za-z0-9_.-]{0,96}\.apk$`)

type apkMetadata struct {
	Version     int    `json:"versionCode"`
	VersionName string `json:"versionName"`
	MinVersion  int    `json:"min_supported_versionCode"`
	Notes       string `json:"release_notes"`
	Filename    string `json:"filename,omitempty"`
	URL         string `json:"apk_download_url,omitempty"`
	SHA256      string `json:"sha256"`
	Size        int64  `json:"size"`
}

func (c *controlPlane) apkMetadata() (apkMetadata, error) {
	var meta apkMetadata
	if c.otaDir == "" {
		return meta, errors.New("OTA not configured")
	}
	path := filepath.Join(c.otaDir, "latest.json")
	info, err := os.Stat(path)
	if err != nil || info.Size() > 8192 {
		return meta, errors.New("OTA metadata unavailable")
	}
	raw, err := os.ReadFile(path)
	if err != nil {
		return meta, err
	}
	if json.Unmarshal(raw, &meta) != nil || meta.Version < meta.MinVersion || meta.MinVersion < 1 ||
		!apkNamePattern.MatchString(meta.Filename) || !fingerprintPattern.MatchString(meta.SHA256) ||
		!boundedText(meta.VersionName, 24) || meta.VersionName == "" || !boundedText(meta.Notes, 4000) || meta.Size < 1 {
		return meta, errors.New("invalid OTA metadata")
	}
	info, err = os.Lstat(filepath.Join(c.otaDir, meta.Filename))
	if err != nil || !info.Mode().IsRegular() || info.Size() != meta.Size {
		return meta, errors.New("OTA release unavailable")
	}
	meta.URL = c.publicURL + apkPrefix + meta.Filename
	return meta, nil
}

func (c *controlPlane) latestAPK(w http.ResponseWriter) {
	meta, err := c.apkMetadata()
	if err != nil {
		controlError(w, http.StatusNotFound, "RELEASE_NOT_PUBLISHED")
		return
	}
	meta.Filename = ""
	writeJSON(w, http.StatusOK, meta)
}

func (c *controlPlane) serveAPK(w http.ResponseWriter, r *http.Request) {
	meta, err := c.apkMetadata()
	if err != nil || strings.TrimPrefix(r.URL.Path, apkPrefix) != meta.Filename || r.URL.RawQuery != "" {
		controlError(w, http.StatusNotFound, "RELEASE_NOT_PUBLISHED")
		return
	}
	file, err := os.Open(filepath.Join(c.otaDir, meta.Filename))
	if err != nil {
		controlError(w, http.StatusNotFound, "RELEASE_NOT_PUBLISHED")
		return
	}
	defer file.Close()
	info, err := file.Stat()
	if err != nil || !info.Mode().IsRegular() || info.Size() != meta.Size {
		controlError(w, http.StatusNotFound, "RELEASE_NOT_PUBLISHED")
		return
	}
	_ = http.NewResponseController(w).SetWriteDeadline(time.Now().Add(15 * time.Minute))
	w.Header().Set("Content-Type", "application/vnd.android.package-archive")
	w.Header().Set("Content-Disposition", "attachment; filename="+meta.Filename)
	w.Header().Set("ETag", "\""+meta.SHA256+"\"")
	http.ServeContent(w, r, meta.Filename, info.ModTime(), file)
}
