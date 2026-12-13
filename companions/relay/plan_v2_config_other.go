//go:build !linux

package main

import "os"

// Only the Linux VPS supports owner-checked config hot reload.
func readPlanV2Gateway(string) ([]byte, error) { return nil, os.ErrPermission }
