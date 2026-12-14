package main

import (
	"encoding/json"
	"errors"
	"fmt"
	"io"
	"net/http"
	"net/url"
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

var otaGenerationPattern = regexp.MustCompile(`^[1-9][0-9]{0,9}-[a-f0-9]{64}$`)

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
	releaseDir  string // captured once so a promotion cannot mix generations
}

// Resolve the publisher's single pointer once, before reading either file.
// Only a relative generation inside a real releases directory is admissible.
// Absence of a pointer preserves VC88's layout until initial promotion.
func (c *controlPlane) otaReleaseDirectory() (dir, generation string, err error) {
	current := filepath.Join(c.otaDir, "current")
	target, err := os.Readlink(current)
	if os.IsNotExist(err) {
		return c.otaDir, "", nil
	}
	if err != nil {
		return "", "", err
	}
	generation = filepath.Base(target)
	if !otaGenerationPattern.MatchString(generation) || target != filepath.Join("releases", generation) {
		return "", "", errors.New("invalid OTA generation target")
	}
	releases := filepath.Join(c.otaDir, "releases")
	dir = filepath.Join(releases, generation)
	for _, path := range []string{releases, dir} {
		info, statErr := os.Lstat(path)
		if statErr != nil || !info.IsDir() {
			return "", "", errors.New("invalid OTA generation directory")
		}
	}
	return dir, generation, nil
}

// Explicit public URLs come only from the operator's immutable release manifest.
// The server never fetches that URL. Constrain it to the public APK route, with
// no userinfo, query, fragment, or encoded path. Legacy files derive their URL
// from the original origin as before.
func validOTADownloadURL(value, filename string) bool {
	u, err := url.Parse(value)
	return err == nil && len(value) <= 512 && u.Scheme == "https" &&
		u.Hostname() != "" && u.User == nil && u.RawQuery == "" && !u.ForceQuery &&
		u.Fragment == "" && u.RawPath == "" && u.Opaque == "" &&
		u.Path == apkPrefix+filename
}

func (c *controlPlane) apkMetadata() (apkMetadata, error) {
	var meta apkMetadata
	if c.otaDir == "" {
		return meta, errors.New("OTA not configured")
	}
	dir, generation, err := c.otaReleaseDirectory()
	if err != nil {
		return meta, err
	}
	path := filepath.Join(dir, "latest.json")
	info, err := os.Lstat(path)
	if err != nil || !info.Mode().IsRegular() || info.Size() > 8192 {
		return meta, errors.New("OTA metadata unavailable")
	}
	file, err := os.Open(path)
	if err != nil {
		return meta, err
	}
	defer file.Close()
	raw, err := io.ReadAll(io.LimitReader(file, 8193))
	if err != nil || len(raw) > 8192 {
		return meta, errors.New("OTA metadata unavailable")
	}
	if json.Unmarshal(raw, &meta) != nil || meta.Version < meta.MinVersion || meta.MinVersion < 1 ||
		!apkNamePattern.MatchString(meta.Filename) || !fingerprintPattern.MatchString(meta.SHA256) ||
		!boundedText(meta.VersionName, 24) || meta.VersionName == "" || !boundedText(meta.Notes, 4000) || meta.Size < 1 {
		return meta, errors.New("invalid OTA metadata")
	}
	info, err = os.Lstat(filepath.Join(dir, meta.Filename))
	if err != nil || !info.Mode().IsRegular() || info.Size() != meta.Size {
		return meta, errors.New("OTA release unavailable")
	}
	if generation == "" {
		meta.URL = c.publicURL + apkPrefix + meta.Filename
	} else if generation != fmt.Sprintf("%d-%s", meta.Version, meta.SHA256) || !validOTADownloadURL(meta.URL, meta.Filename) {
		return meta, errors.New("invalid OTA generation metadata")
	}
	meta.releaseDir = dir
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
	file, err := os.Open(filepath.Join(meta.releaseDir, meta.Filename))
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
