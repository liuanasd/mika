package main

import (
	"strings"
	"testing"
)

// v4.4 (C02-1): invite redemption and invite top-up are retired; registration is
// closed. Legacy lifecycle fixtures therefore provision devices out-of-band the
// same way the owner tooling does, instead of redeeming an invite code.
func seedDeviceV44(t *testing.T, s *controlStore, deviceID, userID, tenant, fingerprint, token string, quota int) {
	t.Helper()
	if len(token) != 43 {
		t.Fatalf("fixture token must be 43 chars, got %d", len(token))
	}
	if _, err := s.db.Exec(`INSERT OR IGNORE INTO control_users(id,tier,daily_quota,tenant_id) VALUES(?,?,?,?)`,
		userID, "free", quota, tenant); err != nil {
		t.Fatal(err)
	}
	if _, err := s.db.Exec(`INSERT OR IGNORE INTO control_devices(id,user_id,fingerprint_hash,token_hash,tenant_id) VALUES(?,?,?,?,?)`,
		deviceID, userID, digest(fingerprint), digest(token), tenant); err != nil {
		t.Fatal(err)
	}
}

func fixtureTokenV44(ch string) string { return strings.Repeat(ch, 43) }