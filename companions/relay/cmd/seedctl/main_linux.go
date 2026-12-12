//go:build linux

// seedctl is an offline, root-managed release tool. It never opens the control
// database, starts a server, calls a model or modifies Relay configuration.
package main

import (
	"flag"
	"fmt"
	"os"

	"github.com/wangzan101/Mika/companions/relay/internal/seedpublic"
)

func main() {
	if len(os.Args) < 2 {
		fmt.Fprintln(os.Stderr, "usage: seedctl verify|import|status|publish|rollback|revoke [--dir ABSOLUTE_PATH] [options]")
		os.Exit(2)
	}
	c := seedpublic.Change{Operation: os.Args[1]}
	f := flag.NewFlagSet("seedctl", flag.ExitOnError)
	f.StringVar(&c.Directory, "dir", "", "administrator-provisioned local seed directory")
	f.StringVar(&c.Bundle, "bundle", "", "absolute canonical seed candidate file (verify/import only)")
	f.StringVar(&c.SHA, "sha256", "", "independently approved whole-bundle SHA-256 (verify/import only)")
	f.StringVar(&c.Source, "source", "", "source key (manual changes only)")
	f.StringVar(&c.ID, "id", "", "exact version ID (manual changes only)")
	f.StringVar(&c.Review, "review", "", "unique signed-off review evidence SHA-256 (manual changes only)")
	f.Parse(os.Args[2:])
	if f.NArg() != 0 {
		f.Usage()
		os.Exit(2)
	}
	out, err := seedpublic.Admin(c)
	if err != nil {
		fmt.Fprintln(os.Stderr, err)
		os.Exit(1)
	}
	fmt.Println(string(out))
}
