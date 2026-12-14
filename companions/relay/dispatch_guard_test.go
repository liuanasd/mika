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

// Exercise the actual HTTP -> WebSocket probe. RemoteAccess rejects a header
// by presence, even when its value is the empty string.
func TestDispatchProbePreservesOriginPresenceAndRequiresOccupancyProof(t *testing.T) {
	const runTask = `{"jsonrpc":"2.0","id":3,"method":"tools/call","params":{"name":"mika_run_task","arguments":{"goal":"test"}}}`
	for _, tt := range []struct {
		name, origin string
		present      bool
		reply        int
		body         string
		want         int
	}{
		{"absent", "", false, 200, `{"running":[]}`, 200},
		{"explicit empty", "", true, 403, "denied", 403},
		{"browser", "https://browser.invalid", true, 403, "denied", 403},
		{"old phone without companion", "", false, 404, "missing", 404},
		{"unreadable occupancy", "", false, 200, `{"running":null}`, 503},
		{"running conversation", "", false, 200, `{"running":[{"conversation":"c1","status":"starting"}]}`, 409},
	} {
		t.Run(tt.name, func(t *testing.T) {
			f := newFixture(t)
			f.pair(t)
			c := f.connect(t)
			req, err := http.NewRequest("POST", f.server.URL+"/mcp", strings.NewReader(runTask))
			if err != nil {
				t.Fatal(err)
			}
			req.Header.Set("Content-Type", "application/json")
			req.Header.Set("Authorization", "Bearer "+f.token)
			if tt.present {
				req.Header.Set("Origin", tt.origin)
			}
			done := make(chan int, 1)
			go func() {
				resp, err := f.client.Do(req)
				if err != nil {
					done <- 0
					return
				}
				resp.Body.Close()
				done <- resp.StatusCode
			}()
			probe := readFrame(t, c)
			origin, present := probe.Headers["origin"]
			if probe.Method != "GET" || probe.Path != "/api/v1/running" ||
				probe.Headers["authorization"] != "Bearer "+f.token || probe.Headers["accept"] != "application/json" ||
				present != tt.present || origin != tt.origin {
				t.Errorf("unexpected probe path=%s origin-present=%v origin=%q", probe.Path, present, origin)
			}
			sendFrame(t, c, frame{Type: "response", ID: probe.ID, Status: tt.reply, Body: []byte(tt.body)})
			if tt.want == 200 {
				launch := readFrame(t, c)
				if _, hasOrigin := launch.Headers["origin"]; hasOrigin || launch.Method != "POST" || launch.Path != "/mcp" || string(launch.Body) != runTask {
					t.Fatal("original dispatch was altered")
				}
				sendFrame(t, c, frame{Type: "response", ID: launch.ID, Status: 200, Body: []byte("{}")})
			}
			if got := <-done; got != tt.want {
				t.Fatalf("dispatch status=%d want=%d", got, tt.want)
			}
		})
	}
}
