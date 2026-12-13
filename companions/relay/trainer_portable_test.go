package main

import (
	"context"
	"database/sql"
	"encoding/json"
	"fmt"
	"testing"
	"time"
)

// Real selector/live-reread and burst proof queries over disposable SQLite;
// synthetic receipts exercise isolation, not handset acceptance.
type portableFixture struct {
	t *testing.T
	c *controlPlane
}

func newPortableFixture(t *testing.T) portableFixture {
	t.Helper()
	db, err := sql.Open("sqlite", ":memory:")
	if err != nil {
		t.Fatal(err)
	}
	t.Cleanup(func() { db.Close() })
	db.SetMaxOpenConns(1)
	f := portableFixture{t, &controlPlane{store: &controlStore{db: db}, now: time.Now}}
	f.exec(`CREATE TABLE control_settings(key TEXT PRIMARY KEY,value TEXT);
CREATE TABLE control_devices(id TEXT PRIMARY KEY, tenant_id TEXT, revoked INTEGER);
CREATE TABLE control_knowledge_head(singleton INTEGER,frozen INTEGER,generation INTEGER,marker TEXT);
CREATE TABLE control_plan_v2(task_id TEXT PRIMARY KEY,state TEXT,invalidated INTEGER,trace_json TEXT);
CREATE TABLE control_plan_learning_live(task_id TEXT,purpose TEXT,tenant_id TEXT,device_id TEXT,app_signer TEXT,app_package TEXT,app_version TEXT,learning_epoch INTEGER);` + trainerSchema + experienceSchema)
	return f
}
func (f portableFixture) exec(q string, args ...any) {
	f.t.Helper()
	if _, err := f.c.store.db.Exec(q, args...); err != nil {
		f.t.Fatal(err)
	}
}
func (f portableFixture) tx(check func(*sql.Tx)) {
	f.t.Helper()
	tx, err := f.c.store.db.Begin()
	if err != nil {
		f.t.Fatal(err)
	}
	defer tx.Rollback()
	check(tx)
}
func (f portableFixture) card(id, kind, scope, rom string, api int, appver string, ver int, status string) {
	hint, route := "search_entry", ""
	if kind == "strategies" {
		hint, route = "verify_detail", "adaptive"
	}
	f.exec(`INSERT INTO control_trainer_assets(asset_id,version,kind,package_name,rom_family,android_api,app_version,scope,intent,hint,route,status,created_at)
VALUES(?,?,?,'org.example.reader',?,?,?,?,'search',?,?,?,1)`, id, ver, kind, rom, api, appver, scope, hint, route, status)
}
func (f portableFixture) grant(id, purpose, version string) {
	f.exec(`INSERT INTO control_plan_learning_live VALUES(?,?,'tenant','device','signer','org.example.reader',?,1)`, id, purpose, version)
}
func (f portableFixture) recall(rom string, api int, version string, system bool) (planV2Input, planV2Run, string) {
	in := planV2Input{ROMFamily: rom, AndroidAPI: api, Goal: "search", Apps: []planV2App{{Package: "org.example.reader", Version: version, Signer: "signer", System: &system}}}
	run := planV2Run{Step: 1, Trace: planV2Trace{State: stateRunning, Revision: 1, TaskID: "local", TaskKey: "same-goal", TenantID: "tenant", DeviceID: "device", EntrySigningDigest: "signer", EntryPackage: "org.example.reader", EntryVersion: version, LearningEpoch: 1, LearningAllowed: true, ReuseAllowed: true}}
	hint := f.c.trainerRecall(context.Background(), &in, &run)
	return in, run, hint
}

func TestV33PortableThirdPartyRecallAndNativeEvidence(t *testing.T) {
	f := newPortableFixture(t)
	ctx := context.Background()
	for _, p := range []string{"private_reuse", "distill"} {
		f.grant("local", p, "123")
		f.grant("local", p, "124")
	}
	f.card("portable_read", "knowledge", "third_party", "OriginOS", 33, "123", 1, "active")
	f.card("portable_route", "strategies", "third_party", "OriginOS", 33, "123", 1, "active")
	// Five qualifying local edges on OriginOS/API33. Same actual tenant,
	// device, signer and app to isolate *only* the variables under test.
	edge := burstEdge{Page: "test-page", AfterMAC: "test-after", Type: "tap"}
	payload, _ := json.Marshal(map[string]any{"TaskKey": "same-goal", "Revision": 1, "Confirmed": true, "Guarded": false, "Unresolved": 0, "BurstSample": edge})
	for i := 0; i < 5; i++ {
		id := fmt.Sprintf("seed-%d", i)
		f.grant(id, "distill", "123")
		f.exec(`INSERT INTO control_plan_v2 VALUES(?,?,0,?)`, id, stateVerified, string(payload))
		f.exec(`INSERT INTO control_trainer_runs VALUES(?,'portable_read',1,'knowledge','org.example.reader','OriginOS',33,'123',1,?,0,0,0,'tenant','device','signer')`, id, stateVerified)
	}
	for _, test := range []struct {
		rom   string
		api   int
		local bool
	}{
		{"OriginOS", 33, true}, {"HyperOS", 33, false}, {"OriginOS", 36, false}, {"OneUI", 36, false}, {"", 0, false}, {"unknown", 35, false},
	} {
		in, run, hint := f.recall(test.rom, test.api, "123", false)
		if hint != trainerHints["search_entry"]+" "+trainerHints["verify_detail"] || len(run.Trace.TrainerHits) != 2 {
			t.Fatalf("%s/%d no semantic recall for both kinds: %q %+v", test.rom, test.api, hint, run.Trace.TrainerHits)
		}
		rom, api := trainerDevicePlatform(test.rom, test.api)
		kh, sh := run.Trace.TrainerHits[0], run.Trace.TrainerHits[1]
		if kh.ID != "portable_read" || sh.ID != "portable_route" || sh.Route != "adaptive" || kh.ROM != rom || kh.AndroidAPI != api || kh.Burst != test.local || sh.Burst || (run.Trace.TrainerContext == nil) != (rom == "") {
			t.Fatalf("wrong evidence/selection: %+v", run.Trace.TrainerHits)
		}
		run.Step = 2
		if got := f.c.trainerRecall(ctx, &in, &run); got != hint {
			t.Fatalf("live reread lost compatible hints: %q", got)
		}
		f.tx(func(tx *sql.Tx) {
			got, ok := f.c.burstHistory(ctx, tx, &run.Trace, kh, kh.Signer)
			if ok != test.local || ok && got != edge || f.c.trainerBurstValid(ctx, tx, kh) != test.local {
				t.Fatalf("native edge leaked/lost on %s/%d", test.rom, test.api)
			}
			for _, field := range []string{"signer", "tenant", "device"} {
				wrong := run.Trace
				if field == "signer" {
					wrong.EntrySigningDigest = "other"
				} else if field == "tenant" {
					wrong.TenantID = "other"
				} else {
					wrong.DeviceID = "other"
				}
				if f.c.trainerLiveHint(ctx, tx, &wrong) != "" {
					t.Fatalf("live hint transferred stale %s binding", field)
				}
			}
		})
	}
	if _, run, h := f.recall("OriginOS", 33, "124", false); h != "" || len(run.Trace.TrainerHits) != 0 {
		t.Fatal("unverified installed version reused the card")
	}
	if _, _, h := f.recall("OriginOS", 33, "123", true); h != "" {
		t.Fatal("system package used shared scope")
	}
	f.exec("UPDATE control_trainer_assets SET status='canary'")
	if _, _, h := f.recall("", 0, "123", false); h != "" {
		t.Fatal("unprofiled phone enrolled in canary")
	}
	if _, _, h := f.recall("HyperOS", 35, "123", false); h == "" {
		t.Fatal("profiled consented third-party canary not portable")
	}
}

func TestV33LatestActiveWithinCompatibleScope(t *testing.T) {
	f := newPortableFixture(t)
	f.grant("local", "private_reuse", "123")
	f.grant("local", "private_reuse", "124")
	f.card("versioned", "knowledge", "system", "OriginOS", 33, "123", 1, "active")
	f.card("versioned", "knowledge", "system", "HyperOS", 33, "123", 2, "active")
	f.card("versioned", "knowledge", "system", "OriginOS", 34, "123", 3, "active")
	f.card("versioned", "knowledge", "system", "OriginOS", 33, "124", 4, "active")
	for _, p := range []struct {
		rom     string
		api     int
		version string
		want    int
	}{
		{"OriginOS", 33, "123", 1}, {"HyperOS", 33, "123", 2}, {"OriginOS", 34, "123", 3}, {"OriginOS", 33, "124", 4},
		{"HyperOS", 34, "123", 0}, {"OriginOS", 35, "123", 0}, {"", 0, "123", 0},
	} {
		_, run, hint := f.recall(p.rom, p.api, p.version, true)
		if p.want == 0 {
			if hint != "" {
				t.Fatal("system accepted incompatible platform")
			}
			continue
		}
		if hint == "" || len(run.Trace.TrainerHits) != 1 || run.Trace.TrainerHits[0].Version != p.want {
			t.Fatalf("wanted %d on %s/%d/%s, got %+v", p.want, p.rom, p.api, p.version, run.Trace.TrainerHits)
		}
	}
	f.card("shared_versions", "knowledge", "third_party", "OriginOS", 33, "123", 1, "active")
	in, old, _ := f.recall("OneUI", 36, "123", false)
	f.card("shared_versions", "knowledge", "third_party", "HyperOS", 32, "123", 2, "active")
	f.card("shared_versions", "knowledge", "third_party", "OriginOS", 33, "124", 3, "active")
	old.Step = 2
	if f.c.trainerRecall(context.Background(), &in, &old) != "" {
		t.Fatal("stale shared snapshot survived newer compatible active")
	}
	_, run, hint := f.recall("OneUI", 36, "123", false)
	if hint == "" || run.Trace.TrainerHits[0].Version != 2 {
		t.Fatal("incompatible newer install shadowed compatible version")
	}
	f.exec("UPDATE control_trainer_assets SET status='degraded' WHERE asset_id='shared_versions' AND version=2")
	_, run, hint = f.recall("OneUI", 36, "123", false)
	if hint == "" || run.Trace.TrainerHits[0].Version != 1 {
		t.Fatal("compatible published fallback not restored")
	}
}
