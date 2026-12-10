package main

import (
	"net/http"
	"strings"
	"testing"
)

func TestDeviceDispatchReservesSingleSlotAcrossLegacyEntrypoints(t *testing.T) {
	f := newFixture(t)
	f.pair(t)
	c := f.connect(t)
	type outcome struct {
		status int
		err    error
	}
	first := make(chan outcome, 1)
	request, err := http.NewRequest(http.MethodPost, f.server.URL+"/api/v1/control/tasks", strings.NewReader(`{"goal":"Inspect a device"}`))
	if err != nil {
		t.Fatal(err)
	}
	request.Header.Set("Authorization", "Bearer "+f.token)
	request.Header.Set("Content-Type", "application/json")
	go func() {
		response, err := f.client.Do(request)
		if err != nil {
			first <- outcome{err: err}
			return
		}
		response.Body.Close()
		first <- outcome{status: response.StatusCode}
	}()

	probe := readFrame(t, c)
	if probe.Path != "/api/v1/control/overview" || probe.Headers["authorization"] != "Bearer "+f.token {
		t.Fatalf("missing authenticated phone occupancy check: %+v", probe)
	}
	status, _, body := f.request(t, http.MethodPost, "/api/v1/tasks", f.token, `{"goal":"Other task"}`, "application/json")
	if status != 409 || !strings.Contains(string(body), "DEVICE_BUSY") {
		t.Fatalf("new request while dispatch was in flight: %d %s", status, body)
	}
	sendFrame(t, c, frame{Type: "response", ID: probe.ID, Status: 200, Body: []byte(`{"running":[]}`)})
	launch := readFrame(t, c)
	if launch.Path != "/api/v1/control/tasks" || launch.Method != http.MethodPost {
		t.Fatalf("unexpected dispatch after empty occupancy check: %+v", launch)
	}
	sendFrame(t, c, frame{Type: "response", ID: launch.ID, Status: 201, Body: []byte(`{"task_id":"first"}`)})
	if result := <-first; result.err != nil || result.status != 201 {
		t.Fatalf("first dispatch failed: %+v", result)
	}

	done := make(chan struct{})
	go func() {
		defer close(done)
		probe := readFrame(t, c)
		if probe.Path != "/api/v1/running" {
			t.Errorf("missing phone occupancy check: %+v", probe)
		}
		sendFrame(t, c, frame{
			Type: "response", ID: probe.ID, Status: 200,
			Body: []byte(`{"running":[{"task_id":"first","status":"paused_for_human"}]}`),
		})
	}()
	status, _, body = f.request(t, http.MethodPost, "/api/v1/tasks", f.token, `{"goal":"Other task"}`, "application/json")
	<-done
	if status != 409 || !strings.Contains(string(body), "DEVICE_BUSY") {
		t.Fatalf("paused task failed to retain device slot: %d %s", status, body)
	}
}

func TestDeviceOccupancyKeepsSameTaskContinuation(t *testing.T) {
	occupied := []byte(`{"running":[{"task_id":"paused","status":"paused_for_human"}]}`)
	if busy, valid := deviceBusy(occupied, "paused"); busy || !valid {
		t.Fatal("same-task continuation was blocked")
	}
	if busy, valid := deviceBusy(occupied, "different"); !busy || !valid {
		t.Fatal("cross-task continuation was allowed")
	}
	if _, valid := deviceBusy([]byte(`{"status":"ok"}`), ""); valid {
		t.Fatal("inconclusive response was treated as a free device")
	}
}
