//go:build !linux

package seedpublic

// The publication authority is only supported by the Linux VPS.
func readPublished(string) ([]byte, error) { return nil, refused }
