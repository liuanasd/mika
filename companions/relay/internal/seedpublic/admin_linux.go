//go:build linux

package seedpublic

import (
	"bytes"
	"encoding/json"
	"fmt"
	"os"
	"path/filepath"
	"sort"
	"syscall"
	"time"
)

// Only linked by cmd/seedctl. There is intentionally no HTTP management API.
type Change struct {
	Operation, Directory, Bundle, SHA, Source, ID, Review string
}

// Independent intake pins, outside the untrusted package. Updating them
// requires review and rebuilding only the offline administration utility,
// never the live Relay or APK. An intake pin is NOT approval for publication.
var admissionPins = map[string]string{
	"5b61ddea8d0ec9aa7e1b41a38e0ff45d7ef478a5e520d7c3fb539a0418c2d074": "beb91ae4c7bea47c563848acc251f09f76df1fe1cfcc6ae8b396a5b702ec5345",
}

func intake(c Change) (bundle, error) {
	b, err := readFile(c.Bundle, 0, maxBundle)
	if err != nil {
		return bundle{}, fmt.Errorf("unreadable or oversized bundle")
	}
	v, err := parse(b, c.SHA)
	if err != nil || len(v.Sources) != 1 || admissionPins[c.SHA] != v.Sources[0].SHA {
		return bundle{}, fmt.Errorf("package pin, canonical schema or admission gate mismatch")
	}
	return v, nil
}

type event struct {
	Operation string  `json:"operation"`
	At        int64   `json:"at"`
	Proof     string  `json:"proof_sha256"`
	Bundle    *bundle `json:"bundle,omitempty"`
	Name      string  `json:"source,omitempty"`
	ID        string  `json:"id,omitempty"`
}

type journal struct {
	Schema string  `json:"schema"`
	Events []event `json:"events"`
}

const ledgerSchema = "mika.seed.journal.v2"

type version struct {
	ID     string `json:"id"`
	Source source `json:"source"`
	Bundle string `json:"import_sha256"`
	State  string `json:"state"`
	Proof  string `json:"review_sha256,omitempty"`
	At     int64  `json:"reviewed_at,omitempty"`
}

type index struct {
	versions map[string]*version
	live     map[string]*version
	proofs   map[string]bool
	epoch    uint64
	updated  int64
}

func (i *index) add(e event) error {
	if e.At < i.updated || e.At <= 0 || !validHash(e.Proof, 64) || i.proofs[e.Proof] {
		return refused
	}
	i.updated = e.At
	i.proofs[e.Proof] = true
	if e.Operation == "import" {
		if e.Bundle == nil || e.Name != "" || e.ID != "" {
			return refused
		}
		b, err := parse(encode(e.Bundle), e.Proof)
		if err != nil {
			return err
		}
		for _, src := range b.Sources {
			id := src.id()
			if prev := i.versions[id]; prev != nil {
				if prev.State == "revoked" || !bytes.Equal(encode(prev.Source), encode(src)) {
					return refused
				}
				continue
			}
			i.versions[id] = &version{ID: id, Source: src, Bundle: e.Proof, State: "candidate"}
		}
		return nil
	}
	v := i.versions[e.ID]
	if e.Bundle != nil || v == nil || e.Name != v.Source.Name || v.State == "revoked" || e.Proof == e.ID || e.Proof == v.Source.SHA {
		return refused
	}
	// Never implicitly reactivate an older revision on expiry or withdrawal.
	switch e.Operation {
	case "publish":
		if v.State != "candidate" && !(v.State == "active" && e.At-v.At >= authorityLifetime) {
			return refused
		}
	case "rollback":
		if v.State != "superseded" {
			return refused
		}
	case "revoke":
		if i.live[e.Name] == v {
			delete(i.live, e.Name)
		}
		v.State, v.Proof, v.At = "revoked", e.Proof, e.At
		i.epoch++
		return nil
	default:
		return refused
	}
	if old := i.live[e.Name]; old != nil {
		old.State = "superseded"
	}
	v.State, v.Proof, v.At = "active", e.Proof, e.At
	i.live[e.Name] = v
	i.epoch++
	return nil
}

func (i *index) snapshot() []byte {
	s := snapshot{Schema: publishedSchema, Epoch: i.epoch, Published: []publication{}}
	for _, v := range i.live {
		s.Published = append(s.Published, publication{v.Source, v.Proof, v.At})
	}
	sort.Slice(s.Published, func(a, b int) bool { return s.Published[a].Source.Name < s.Published[b].Source.Name })
	return encode(s)
}

func load(dir string, initial bool) (journal, *index, error) {
	j := journal{Schema: ledgerSchema}
	i := &index{versions: map[string]*version{}, live: map[string]*version{}, proofs: map[string]bool{}}
	if !missing(dir, fenceName) {
		return j, nil, refused
	}
	if initial && missing(dir, registryName) && missing(dir, headName) && missing(dir, liveName) {
		// Bootstrap only a dedicated empty directory, never recover a partial restore.
		files, err := os.ReadDir(dir)
		if err != nil || len(files) != 0 {
			return j, nil, refused
		}
		return j, i, nil
	}
	reg, err := readFile(filepath.Join(dir, registryName), 0600, maxRegistry)
	if err != nil || !decode(reg, &j) || j.Schema != ledgerSchema || len(j.Events) == 0 {
		return j, nil, refused
	}
	for _, e := range j.Events {
		if i.add(e) != nil {
			return j, nil, refused
		}
	}
	live, err := readPublished(dir)
	if err != nil || !bytes.Equal(live, i.snapshot()) {
		return j, nil, refused
	}
	h, err := readHead(dir)
	if err != nil || !bytes.Equal(h, seal(reg, live)) {
		return j, nil, refused
	}
	return j, i, nil
}

func syncFile(filename string, b []byte, gid int, mode os.FileMode) error {
	f, err := os.OpenFile(filename, os.O_WRONLY|os.O_EXCL|os.O_CREATE, 0600)
	if err != nil {
		return err
	}
	defer f.Close()
	if err = f.Chown(0, gid); err != nil {
		return err
	}
	if err = f.Chmod(mode); err != nil {
		return err
	}
	if _, err = f.Write(b); err != nil {
		return err
	}
	return f.Sync()
}

// Once .updating is durable, interruption at any later stage disables lookup
// until offline reconciliation. Never auto-repair a missing/reverted head.
func store(dir *os.File, j journal, i *index) error {
	root := dir.Name()
	info, err := dir.Stat()
	if err != nil {
		return err
	}
	gid := int(info.Sys().(*syscall.Stat_t).Gid)
	reg, live := encode(j), i.snapshot()
	if len(reg) == 0 || len(reg) > maxRegistry || len(live) == 0 || len(live) > maxBundle {
		return refused
	}
	head := seal(reg, live)
	marker := filepath.Join(root, fenceName)
	if err = syncFile(marker, head, 0, 0600); err != nil {
		return err
	}
	if err = dir.Sync(); err != nil {
		return err
	}
	for _, part := range []struct {
		name string
		body []byte
		gid  int
		mode os.FileMode
	}{
		{registryName, reg, 0, 0600}, {liveName, live, gid, 0640}, {headName, head, gid, 0640},
	} {
		dest := filepath.Join(root, part.name)
		if err = syncFile(dest+".next", part.body, part.gid, part.mode); err != nil {
			return err
		}
		if err = os.Rename(dest+".next", dest); err != nil {
			return err
		}
	}
	if err = dir.Sync(); err != nil {
		return err
	}
	if err = os.Remove(marker); err != nil {
		return err
	}
	return dir.Sync()
}

func Admin(c Change) ([]byte, error) {
	if c.Operation == "verify" {
		if c.Directory+c.Source+c.ID+c.Review != "" {
			return nil, refused
		}
		v, err := intake(c)
		if err != nil {
			return nil, err
		}
		return json.Marshal(map[string]any{"operation": "verify", "changed": false, "bundle_sha256": c.SHA,
			"namespace": v.Namespace, "id": v.Sources[0].id(), "source": v.Sources[0], "state": v.State, "published": v.Published})
	}
	if os.Geteuid() != 0 || checkDir(c.Directory) != nil {
		return nil, fmt.Errorf("root-owned protected absolute directory required")
	}
	dir, err := os.Open(c.Directory)
	if err != nil {
		return nil, refused
	}
	defer dir.Close()
	if syscall.Flock(int(dir.Fd()), syscall.LOCK_EX|syscall.LOCK_NB) != nil {
		return nil, fmt.Errorf("seed administration busy")
	}
	j, i, err := load(c.Directory, c.Operation == "import")
	if err != nil {
		return nil, fmt.Errorf("invalid ledger, seal or update fence")
	}
	now := time.Now().Unix()
	if now < i.updated {
		return nil, refused
	}
	e := event{Operation: c.Operation, At: now, Name: c.Source, ID: c.ID, Proof: c.Review}
	change := true
	switch c.Operation {
	case "status":
		if c.Source+c.ID+c.Review+c.Bundle+c.SHA != "" {
			return nil, refused
		}
		change = false
	case "import":
		if c.Source+c.ID+c.Review != "" {
			return nil, refused
		}
		v, err := intake(c)
		if err != nil {
			return nil, err
		}
		e.Bundle, e.Proof = &v, c.SHA
		// An exact repeat is a no-op, never a promotion or reinstatement.
		if i.proofs[c.SHA] {
			for _, s := range v.Sources {
				old := i.versions[s.id()]
				if old == nil || old.State == "revoked" || !bytes.Equal(encode(old.Source), encode(s)) {
					return nil, refused
				}
			}
			change = false
		}
	case "publish", "rollback", "revoke":
		if c.Bundle+c.SHA != "" {
			return nil, refused
		}
		if v := i.versions[c.ID]; c.Operation != "revoke" && (v == nil || admissionPins[v.Bundle] != v.Source.SHA) {
			return nil, refused
		}
	default:
		return nil, refused
	}
	if change {
		if err = i.add(e); err != nil {
			return nil, err
		}
		j.Events = append(j.Events, e)
		if err = store(dir, j, i); err != nil {
			return nil, fmt.Errorf("seed write incomplete; inspect fence and journal before reuse")
		}
		j, i, err = load(c.Directory, false)
		if err != nil {
			return nil, fmt.Errorf("post-write verification failed")
		}
	}
	all := make([]version, 0, len(i.versions))
	active := 0
	for _, v := range i.versions {
		item := *v
		if item.State == "active" {
			if now-item.At >= authorityLifetime {
				item.State = "expired"
			} else {
				active++
			}
		}
		all = append(all, item)
	}
	sort.Slice(all, func(a, b int) bool { return all[a].ID < all[b].ID })
	return json.Marshal(map[string]any{"namespace": namespace, "operation": c.Operation, "changed": change,
		"events": len(j.Events), "registry_sha256": sha(encode(j)), "published_sha256": sha(i.snapshot()),
		"active": active, "versions": all})
}
