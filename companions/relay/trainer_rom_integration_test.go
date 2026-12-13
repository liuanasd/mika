package main

import (
	"context"
	"database/sql"
	"encoding/json"
	"testing"
	"time"
)

// In-process Relay integration only. The SQLite rows below represent the
// OUTPUT of a consent check, not signed attestations or device receipts.
// No task execution, success record, promotion or live database is involved.
func TestTrainerROMIsolationSQLite(t *testing.T) {
	ctx := context.Background()
	db, err := sql.Open("sqlite", ":memory:")
	if err != nil {
		t.Fatal(err)
	}
	defer db.Close()
	db.SetMaxOpenConns(1)
	const fixture = `
 CREATE TABLE control_settings(key TEXT PRIMARY KEY, value TEXT);
 CREATE TABLE control_plan_learning_live(task_id TEXT, purpose TEXT, tenant_id TEXT,
 device_id TEXT, app_signer TEXT, app_package TEXT, app_version TEXT, learning_epoch INTEGER);
 INSERT INTO control_plan_learning_live VALUES
 ('local','private_reuse','tenant','device','signer','org.example.settings','123',1),
 ('local','distill','tenant','device','signer','org.example.settings','123',1);
 `
	if _, err = db.ExecContext(ctx, fixture+trainerSchema+experienceSchema); err != nil {
		t.Fatal(err)
	}
	c := &controlPlane{store: &controlStore{db: db}, now: time.Now}
	put := func(asset trainerAsset) {
		t.Helper()
		raw, e := json.Marshal(asset)
		if e != nil {
			t.Fatal(e)
		}
		if v, status := c.trainerMutation(ctx, "knowledge", raw); status != 201 {
			t.Fatalf("store %s: %d %v", asset.ID, status, v)
		}
	}
	origin := trainerAsset{ID: "origin_storage", Version: 1, Package: "org.example.settings", ROM: "OriginOS", AndroidAPI: 36, AppVersion: "123", Scope: "system", Intent: "storage", Hint: "row_title"}
	hyper := origin
	hyper.ID, hyper.ROM, hyper.Hint = "hyper_storage", "HyperOS", "verify_detail"
	lookup := func(rom, goal string, api int, system bool, want *trainerAsset) {
		t.Helper()
		in := planV2Input{ROMFamily: rom, AndroidAPI: api, Goal: goal, Apps: []planV2App{{Package: origin.Package, System: &system, Signer: "signer", Version: "123"}}}
		run := planV2Run{Step: 1, Trace: planV2Trace{State: stateRunning, Revision: 1, TaskID: "local", TenantID: "tenant", DeviceID: "device", EntrySigningDigest: "signer", EntryPackage: origin.Package, EntryVersion: "123", LearningEpoch: 1, LearningAllowed: true, ReuseAllowed: true}}
		got := c.trainerRecall(ctx, &in, &run)
		hits := run.Trace.TrainerHits
		if want == nil {
			if got != "" || len(hits) != 0 {
				t.Fatalf("unexpected recall for %s api=%d system=%t: %+v", rom, api, system, hits)
			}
			return
		}
		if len(hits) != 1 || hits[0].ID != want.ID || hits[0].ROM != rom || hits[0].Status != "canary" || hits[0].Burst || got == "" || got != trainerHints[want.Hint] {
			t.Fatalf("expected only %s, got %+v", want.ID, hits)
		}
		// Recheck live eligibility even if the caller supplies a stale hit.
		tx, e := db.BeginTx(ctx, nil)
		if e != nil {
			t.Fatal(e)
		}
		defer tx.Rollback()
		h := hits[0]
		if !trainerLive(ctx, tx, h) {
			t.Fatal("live card rejected")
		}
		if rom == "OriginOS" {
			h.ROM = "HyperOS"
		} else {
			h.ROM = "OriginOS"
		}
		if trainerLive(ctx, tx, h) {
			t.Fatalf("accepted stale card %s on %s", h.ID, h.ROM)
		}
		if e = tx.Rollback(); e != nil {
			t.Fatal(e)
		}
		for _, change := range []string{"unchanged", "rom", "api", "scope", "version", "signer"} {
			drift := in
			drift.Apps = append([]planV2App(nil), in.Apps...)
			next := run
			next.Step = 2
			switch change {
			case "rom":
				drift.ROMFamily = h.ROM
			case "api":
				drift.AndroidAPI--
			case "scope":
				thirdParty := false
				drift.Apps[0].System = &thirdParty
			case "version":
				drift.Apps[0].Version = "124"
			case "signer":
				drift.Apps[0].Signer = "different"
			}
			hint := c.trainerRecall(ctx, &drift, &next)
			if change == "unchanged" {
				if hint != got {
					t.Fatal("stable profile lost hint")
				}
			} else if hint != "" || len(next.Trace.TrainerHits) > 0 || next.Trace.TrainerContext != nil {
				t.Fatalf("profile drift (%s) retained previous %s card or credit", change, rom)
			}
		}
		t.Logf("SQLite %s intent=%s selected=%s opposite_rom_live=false", rom, h.Intent, h.ID)
	}
	put(origin)
	lookup("HyperOS", "free space", 36, true, nil)
	put(hyper)
	for _, phrase := range []string{"手机可用空间还有多少", "看看剩余空间", "Check FREE SPACE", "disk space"} {
		lookup("OriginOS", phrase, 36, true, &origin)
		lookup("HyperOS", phrase, 36, true, &hyper)
	}
	lookup("OneUI", "free space", 36, true, nil)
	lookup("OriginOS", "free space", 35, true, nil)
	lookup("HyperOS", "free space", 36, false, nil)
	lookup("HyperOS", "brightness", 36, true, nil)
	if _, err = db.ExecContext(ctx, "DELETE FROM control_plan_learning_live WHERE purpose='distill'"); err != nil {
		t.Fatal(err)
	}
	lookup("OriginOS", "free space", 36, true, nil)
	lookup("HyperOS", "free space", 36, true, nil)
}
