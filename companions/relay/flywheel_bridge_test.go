package main

import (
	"context"
	"strings"
	"testing"
)

func TestAssetTablesAndIdempotentBridge(t *testing.T) {
	s := demoStore(t)
	ctx := context.Background()
	var n int
	if e := s.db.QueryRowContext(ctx, `SELECT count(*) FROM sqlite_schema WHERE type='table' AND name IN ('completion_specs','error_taxonomy','exception_playbooks','golden_trajectories')`).Scan(&n); e != nil || n != 4 {
		t.Fatal(n, e)
	}
	for _, idx := range []string{"golden_trajectories_source", "completion_specs_source", "error_taxonomy_source", "exception_playbooks_source"} {
		if e := s.db.QueryRowContext(ctx, `SELECT count(*) FROM sqlite_schema WHERE type='index' AND name=?`, idx).Scan(&n); e != nil || n != 1 {
			t.Fatalf("missing index %s: %v %d", idx, e, n)
		}
	}

	traj := optimizationCandidate{
		ID: "cand_" + strings.Repeat("T", 24), Workflow: "device_info", Version: 1, Kind: "trajectory_fragment",
		Package: qaPkg, AppVersion: "1.0", Hint: "先观察设备信息页再确认型号。", Status: "candidate",
		Anchors: []string{qaID}, Tenant: "default", TaskKey: "device_info", PageAnchor: qaID,
	}
	fail := optimizationCandidate{
		ID: "cand_" + strings.Repeat("F", 24), Workflow: "device_info", Version: 1, Kind: "l2_rule",
		Package: qaPkg, AppVersion: "1.0", Code: "POPUP_BLOCK", Hint: "弹窗出现时先关闭再继续。", Status: "candidate",
		Tenant: "default", TaskKey: "device_info", PageAnchor: qaID,
	}
	netFail := optimizationCandidate{
		ID: "cand_" + strings.Repeat("N", 24), Workflow: "device_info", Version: 1, Kind: "l2_rule",
		Package: qaPkg, AppVersion: "1.0", Code: "HTTP_429", Hint: "上游限流时稍后重试观察。", Status: "candidate",
		Tenant: "default", TaskKey: "device_info", PageAnchor: qaID,
	}

	tx, err := s.db.BeginTx(ctx, nil)
	if err != nil {
		t.Fatal(err)
	}
	if err = bridgeCandidateAssets(ctx, tx, traj, traj.ID); err != nil {
		t.Fatal(err)
	}
	if err = bridgeCandidateAssets(ctx, tx, traj, traj.ID); err != nil {
		t.Fatal(err)
	}
	if err = bridgeCandidateAssets(ctx, tx, fail, fail.ID); err != nil {
		t.Fatal(err)
	}
	if err = bridgeCandidateAssets(ctx, tx, netFail, netFail.ID); err != nil {
		t.Fatal(err)
	}
	if err = tx.Commit(); err != nil {
		t.Fatal(err)
	}

	assertCount := func(q string, want int) {
		t.Helper()
		var got int
		if e := s.db.QueryRow(q).Scan(&got); e != nil || got != want {
			t.Fatalf("%s => %d (%v), want %d", q, got, e, want)
		}
	}
	assertCount(`SELECT count(*) FROM golden_trajectories WHERE source_cand_id='`+traj.ID+`' AND status='candidate'`, 1)
	assertCount(`SELECT count(*) FROM completion_specs WHERE source_cand_id='`+traj.ID+`' AND status='candidate'`, 1)
	assertCount(`SELECT count(*) FROM error_taxonomy WHERE source_cand_id='`+fail.ID+`' AND status='candidate'`, 1)
	assertCount(`SELECT count(*) FROM exception_playbooks WHERE source_cand_id='`+fail.ID+`' AND status='candidate'`, 1)
	assertCount(`SELECT count(*) FROM exception_playbooks WHERE source_cand_id='`+netFail.ID+`' AND exception_type='network' AND status='candidate'`, 1)
	assertCount(`SELECT count(*) FROM golden_trajectories WHERE status!='candidate'`, 0)
	assertCount(`SELECT count(*) FROM completion_specs WHERE status!='candidate'`, 0)

	var suggestion string
	if e := s.db.QueryRow(`SELECT spec_json FROM completion_specs WHERE source_cand_id=?`, traj.ID).Scan(&suggestion); e != nil {
		t.Fatal(e)
	}
	if !strings.Contains(suggestion, "suggestion_only") || !strings.Contains(suggestion, "does not alter live completion_boundary") {
		t.Fatalf("completion suggestion missing guard text: %s", suggestion)
	}

	tx, err = s.db.BeginTx(ctx, nil)
	if err != nil {
		t.Fatal(err)
	}
	if err = bridgeCandidateAssets(ctx, tx, traj, traj.ID); err != nil {
		t.Fatal(err)
	}
	if err = bridgeCandidateAssets(ctx, tx, fail, fail.ID); err != nil {
		t.Fatal(err)
	}
	if err = tx.Commit(); err != nil {
		t.Fatal(err)
	}
	assertCount(`SELECT count(*) FROM golden_trajectories`, 1)
	assertCount(`SELECT count(*) FROM completion_specs`, 1)
	assertCount(`SELECT count(*) FROM error_taxonomy`, 2)
}
