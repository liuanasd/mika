package main

import (
	"context"
	"database/sql"
	"encoding/json"
	"fmt"
	"testing"
)

// SQLite selector unit test only. No device receipts are generated or submitted.
func TestV33PortableNeutralSupplierSuffix(t *testing.T) {
	f := newPortableFixture(t)
	h := trainerHit{ID: "portable_read", Version: 1, Kind: "knowledge", Tenant: "tenant", Device: "device", Signer: "signer", ROM: "OriginOS", AndroidAPI: 33, Package: "org.example.reader", AppVersion: "123"}
	edge := burstEdge{Type: "tap", Page: "page", BeforeMAC: "start", AfterMAC: "end", ExactText: true}
	current := planV2Trace{TaskID: "current", TaskKey: "goal", TenantID: h.Tenant, DeviceID: h.Device}
	add := func(n int, outcome string, modify func(*planV2Trace)) {
		id := fmt.Sprint(n)
		s := current
		e := edge
		s.TaskID = id
		s.Revision = 1
		s.State = outcome
		s.Confirmed = outcome == stateVerified
		s.BurstSample = &e
		s.AppPackage = h.Package
		s.AppVersion = h.AppVersion
		s.SigningDigest = h.Signer
		if !s.Confirmed {
			s.FailureCode = "MODEL_EMPTY_OUTPUT"
			s.BurstAdmission = "confirmed"
			s.Steps = []planV2TraceStep{{Number: 1, EvidenceID: "a", Result: "APPLIED", ActionType: "open_app", AppPackage: h.Package}, {Number: 2, EvidenceID: "b", Result: "APPLIED", ActionType: "tap", AppPackage: h.Package}}
			s.Metrics = &planV2Metrics{Version: 1, Calls: []planV2Call{{Step: 3, Cap: 1024, Route: "primary", Status: 200, Output: "blank_content", DecisionAdmission: "blank_at_length"}}}
		}
		if modify != nil {
			modify(&s)
		}
		raw, _ := json.Marshal(s)
		f.grant(id, "distill", "123")
		f.exec("INSERT INTO control_plan_v2 VALUES(?,?,0,?)", id, outcome, string(raw))
		f.exec("INSERT INTO control_trainer_runs VALUES(?,'portable_read',1,'knowledge','org.example.reader','OriginOS',33,'123',1,?,0,0,0,'tenant','device','signer')", id, outcome)
	}
	check := func(n int, burst bool) {
		t.Helper()
		f.tx(func(tx *sql.Tx) {
			ctx := context.Background()
			got := trainerStreak(ctx, tx, h)
			_, ok := f.c.burstHistory(ctx, tx, &current, h, h.Signer)
			if got != n || ok != burst {
				t.Fatalf("got streak=%d burst=%t; want %d/%t", got, ok, n, burst)
			}
		})
	}
	for i := 0; i < 4; i++ {
		add(i, stateVerified, nil)
	}
	add(4, stateFailed, nil)
	check(4, false)
	add(5, stateVerified, nil)
	check(5, true)
	add(6, stateFailed, func(s *planV2Trace) {
		s.FailureCode = "MODEL_UPSTREAM_TIMEOUT"
		s.Metrics.Calls = []planV2Call{{Step: 3, Cap: 1024, Route: "primary", Status: 0}}
	})
	check(5, true)
	add(7, stateFailed, func(s *planV2Trace) { s.BurstSample.AfterMAC = "drift" })
	check(0, false)
	add(8, stateFailed, func(s *planV2Trace) { s.Steps[1].Result = "NO_CHANGE" })
	check(0, false)
	add(9, stateVerified, nil)
	add(10, stateFailed, func(s *planV2Trace) { s.Metrics.Calls = nil })
	check(0, false)
	add(11, stateVerified, nil)
	add(12, stateFailed, func(s *planV2Trace) { s.Guarded = true })
	check(0, false)
	add(13, stateVerified, nil)
	for i := 14; i < 26; i++ {
		add(i, stateFailed, nil)
	}
	check(0, false)
	for i, invalidate := range []func(*planV2Trace){
		func(s *planV2Trace) { s.Confirmed = false },
		func(s *planV2Trace) { s.Guarded = true },
		func(s *planV2Trace) { s.HadHold = true },
		func(s *planV2Trace) { s.Unresolved = 1 },
		func(s *planV2Trace) { s.Revision = 2 },
	} {
		add(26+2*i, stateVerified, invalidate)
		add(27+2*i, stateVerified, nil)
		check(1, false)
	}
	add(36, stateVerified, func(s *planV2Trace) { s.BurstSample = nil })
	check(2, false)
}
