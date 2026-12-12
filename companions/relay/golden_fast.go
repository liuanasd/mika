package main

import (
	"context"
	"database/sql"
	"strconv"
	"strings"
)

const settingGoldenFast = "golden_fast_stack_enabled"
const settingDriftThreshold = "drift_failure_threshold"
const settingDispatchPaused = "dispatch_paused"

// Knowledge never manufactures a model tool call. Neither old settings nor
// an environment override may re-enable an unaudited execution channel.
func goldenFastEnabled(context.Context, *sql.DB) bool { return false }

func driftFailureThreshold(ctx context.Context, db *sql.DB) int {
	var raw string
	err := db.QueryRowContext(ctx, `SELECT value FROM control_settings WHERE key=?`, settingDriftThreshold).Scan(&raw)
	if err != nil {
		return 3
	}
	n, err := strconv.Atoi(strings.TrimSpace(raw))
	if err != nil || n < 1 {
		return 3
	}
	return n
}

func dispatchPaused(ctx context.Context, db *sql.DB) bool {
	var raw string
	err := db.QueryRowContext(ctx, `SELECT value FROM control_settings WHERE key=?`, settingDispatchPaused).Scan(&raw)
	if err != nil {
		return false
	}
	return raw == "1" || strings.EqualFold(raw, "true")
}

func setControlSetting(ctx context.Context, db *sql.DB, key, value string) error {
	_, err := db.ExecContext(ctx, `INSERT INTO control_settings(key,value) VALUES(?,?)
 ON CONFLICT(key) DO UPDATE SET value=excluded.value`, key, value)
	return err
}

// Retain the v1 call signature while dormant callers are removed.
func tryGoldenFastStack(context.Context, *sql.DB, string, string, string, int, map[string]bool, string) (modelResponse, bool) {
	return modelResponse{}, false
}

func stepIndexFromID(stepID string) int {
	// Prefer trailing digits: step-0, step_12, s3
	n := 0
	found := false
	for _, r := range stepID {
		if r >= '0' && r <= '9' {
			found = true
			n = n*10 + int(r-'0')
			if n > 10_000 {
				return -1
			}
		} else if found {
			// digits must be a suffix; reset if more non-digits follow
			n = 0
			found = false
		}
	}
	if !found {
		return -1
	}
	return n
}
