// Package seedcatalog is an offline, public-source review boundary. It deliberately
// has no Relay, model, storage, tenant, message, action or HTTP dependency.
package seedcatalog

import (
	"crypto/sha256"
	_ "embed"
	"encoding/hex"
	"encoding/json"
	"errors"
	"io"
)

// Changing a pin is a code-reviewed source update, never a network refresh.
// The file contains review metadata only. Hash exact LF bytes before parsing:
// no extra fields, alternative spellings, private rows or new source versions.
const manifestSHA = "447e7be8162c6e8fda95f708b4be4d12341e9c7a22f7e9d03fb8c9a9cadfc46b"

//go:embed sources.v1.json
var manifest string

var errRefused = errors.New("seed review refused")

type pin struct {
	SHA  string `json:"sha256"`
	Size int64  `json:"bytes"`
}

type source struct {
	Repository string `json:"repository"`
	Revision   string `json:"revision"`
	License    string `json:"license"`
}

type row struct {
	Episode string `json:"episode"`
	pin
	Steps        int   `json:"steps"`
	Typed        int   `json:"typed"`
	Answers      int   `json:"answers"`
	Terminations int   `json:"terminations"`
	Missing      []int `json:"missing"`
	Train        bool  `json:"train"`
	Reviewed     bool  `json:"reviewed"`
}

type index struct {
	Schema    string `json:"schema"`
	Namespace string `json:"namespace"`
	Prompt    struct {
		source
		LicenseFile  pin    `json:"license_file"`
		File         pin    `json:"source"`
		Path         string `json:"path"`
		Observations []struct {
			Lines   string  `json:"lines"`
			Concept Concept `json:"concept"`
		} `json:"observations"`
	} `json:"prompt"`
	Data struct {
		source
		Card        pin   `json:"card"`
		Directories pin   `json:"directories"`
		Count       int   `json:"directory_count"`
		Population  int   `json:"selected_population"`
		Episodes    []row `json:"episodes"`
	} `json:"dataset"`
}

func digest(data []byte) string {
	h := sha256.Sum256(data)
	return hex.EncodeToString(h[:])
}

func reviewed() (*index, error) {
	b := []byte(manifest)
	var x index
	if len(b) > 16<<10 || digest(b) != manifestSHA || json.Unmarshal(b, &x) != nil ||
		x.Schema != "mika.seed.review.v1" || x.Namespace != "external_public_review" ||
		x.Prompt.License != "Apache-2.0" || x.Data.License != "Apache-2.0" ||
		len(x.Prompt.Observations) != 2 || len(x.Data.Episodes) != 8 ||
		x.Data.Count < x.Data.Population || x.Data.Population < len(x.Data.Episodes) {
		return nil, errRefused
	}
	return &x, nil
}

// MatchManifest checks the exact offline metadata pack; it never parses the
// caller's stream as instructions, candidate records or an authorization.
func MatchManifest(r io.Reader) error {
	if _, err := reviewed(); err != nil {
		return err
	}
	return match(r, pin{SHA: manifestSHA, Size: int64(len(manifest))})
}

// MatchArtifact accepts bytes on a stream, never a file path or URL. Hashing is
// the only operation. Only pre-reviewed public files have corresponding slots.
func MatchArtifact(slot string, r io.Reader) error {
	x, err := reviewed()
	if err != nil {
		return err
	}
	var p pin
	switch slot {
	case "prompt":
		p = x.Prompt.File
	case "license":
		p = x.Prompt.LicenseFile
	case "card":
		p = x.Data.Card
	case "directories":
		p = x.Data.Directories
	default:
		for _, s := range x.Data.Episodes {
			if s.Episode == slot {
				p = s.pin
				break
			}
		}
	}
	return match(r, p)
}

func match(r io.Reader, p pin) error {
	if r == nil || p.Size <= 0 || p.Size > 96<<10 || len(p.SHA) != 64 {
		return errRefused
	}
	h := sha256.New()
	n, err := io.Copy(h, io.LimitReader(r, p.Size+1))
	if err != nil || n != p.Size || hex.EncodeToString(h.Sum(nil)) != p.SHA {
		return errRefused
	}
	return nil
}
