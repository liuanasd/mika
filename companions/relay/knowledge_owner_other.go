//go:build !linux

package main

import "os"

// Only a separately provisioned Linux VPS can ever act as issuer.
func knowledgeHeadOwner(os.FileInfo) bool        { return false }
func openKnowledgeHead(string) (*os.File, error) { return nil, os.ErrPermission }
