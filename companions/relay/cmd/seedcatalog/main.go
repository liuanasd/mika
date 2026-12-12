// seedcatalog is an offline auditor. Input is stdin only. No DB, file,
// device, subprocess, network, keyring or model access.
package main

import (
	"encoding/json"
	"errors"
	"io"
	"os"

	"github.com/wangzan101/Mika/companions/relay/internal/seedcatalog"
)

func main() {
	if err := run(os.Args[1:], os.Stdin, os.Stdout); err != nil {
		// Do not echo input, path, arbitrary argument or parser diagnostics.
		_, _ = io.WriteString(os.Stderr, "seed review refused; no release\n")
		os.Exit(1)
	}
}

func emit(w io.Writer, j seedcatalog.Journal) error {
	b, err := j.Encode()
	if err != nil {
		return err
	}
	n, err := w.Write(b)
	if err == nil && n != len(b) {
		return io.ErrShortWrite
	}
	return err
}

func run(args []string, in io.Reader, out io.Writer) error {
	switch {
	case len(args) == 1 && args[0] == "base":
		return json.NewEncoder(out).Encode(seedcatalog.Baseline())
	case len(args) == 1 && args[0] == "bootstrap":
		if err := seedcatalog.MatchManifest(in); err != nil {
			return err
		}
		return emit(out, seedcatalog.Genesis())
	case len(args) == 2 && args[0] == "verify":
		if err := seedcatalog.MatchArtifact(args[1], in); err != nil {
			return err
		}
		_, err := io.WriteString(out, "PIN_MATCH_ONLY\n")
		return err
	case len(args) == 2 && args[0] == "inspect":
		current, err := seedcatalog.Open(in, args[1])
		if err != nil {
			return err
		}
		view, err := current.Snapshot()
		if err != nil {
			return err
		}
		return json.NewEncoder(out).Encode(view)
	case len(args) == 3 && args[0] == "propose":
		current, err := seedcatalog.Open(in, args[1])
		if err != nil {
			return err
		}
		next, err := current.Propose(args[2])
		if err != nil {
			return err
		}
		return emit(out, next)
	default:
		return errors.New("unsupported command")
	}
}
