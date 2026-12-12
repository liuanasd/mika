//go:build !linux

package fs

import "errors"

// The host filesystem boundary requires Linux openat2. Never substitute a
// validation followed by unprotected absolute-path I/O on another platform.
var errUnsupported = errors.New("sandbox workspaces require Linux openat2")

func PrepareBase(string) (string, error)                 { return "", errUnsupported }
func PrepareSession(string, string) (string, error)      { return "", errUnsupported }
func ReadFile(string, string) ([]byte, error)            { return nil, errUnsupported }
func CreateFile(string, string, []byte) (string, error)  { return "", errUnsupported }
func WriteFile(string, string, []byte) (string, error)   { return "", errUnsupported }
func ListFiles(string, string, int) ([]FileEntry, error) { return nil, errUnsupported }
func RemoveSession(string, string) error                 { return errUnsupported }
func ResolveSafePath(string, string) (string, error)     { return "", errUnsupported }
