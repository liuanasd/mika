//go:build !linux

package main

// Without Linux owner, link and no-follow checks the optional route stays off.
func readStatusBanner(string) []byte { return nil }
