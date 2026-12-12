package runtime

import (
	"bytes"
	"context"
	"crypto/rand"
	"encoding/hex"
	"encoding/json"
	"errors"
	"fmt"
	"os"
	"os/exec"
	"path/filepath"
	"strconv"
	"strings"
	"sync"
	"time"

	sbfs "github.com/liuanasd/mika/sandbox-server/internal/fs"
)

const (
	DefaultImage       = "aura-sandbox-py:3.11"
	SandboxNetworkName = "aura-sandbox-net"
	SandboxBridgeName  = "br-aura-sb"
	DefaultIdleTTL     = 15 * time.Minute
	DefaultSyncWaitMs  = 8000
	MaxSyncWaitMs      = 30000
	DefaultTimeoutSec  = 60
	MaxTimeoutSec      = 600
	MaxOutputBytes     = 512 * 1024 // 512 KiB per stream
	MaxRetainedTasks   = 500
	TaskRetentionTTL   = 30 * time.Minute
	SmallHostThreshold = 1600 // MiB: < 1.6 GiB treats VPS as 1G class
)

// PreinstalledToolsSummary advertises prebuilt tools & Python libraries to GET /health callers.
var PreinstalledToolsSummary = []string{
	"python3.11",
	"jq",
	"sqlite3",
	"zip",
	"unzip",
	"git",
	"curl",
	"procps",
	"poppler-utils",
	"tesseract-ocr",
	"tesseract-ocr-chi-sim",
	"fonts-wqy-zenhei",
	"fontconfig",
	"numpy",
	"pandas",
	"sympy",
	"pillow",
	"matplotlib",
	"qrcode",
	"openpyxl",
	"python-docx",
	"python-pptx",
	"pypdf",
	"pdfplumber",
	"reportlab",
	"requests",
	"httpx",
	"beautifulsoup4",
	"lxml",
	"pyyaml",
}

type HealthInfo struct {
	OK                bool     `json:"ok"`
	Status            string   `json:"status"`
	IsolationMode     string   `json:"isolation_mode"`
	FreeMemMB         int64    `json:"free_mem_mb"`
	TotalMemMB        int64    `json:"total_mem_mb"`
	MemLimit          string   `json:"mem_limit"`
	PidsLimit         int      `json:"pids_limit"`
	ActiveContainers  int      `json:"active_containers"`
	PreinstalledTools []string `json:"preinstalled_tools,omitempty"`
	NetIsolatedBridge string   `json:"net_isolated_bridge,omitempty"`
}

type ExecRequest struct {
	SessionID    string `json:"session_id"`
	Command      string `json:"command"`
	TimeoutSec   int    `json:"timeout_sec"`
	AllowNetwork bool   `json:"allow_network"`
	SyncWaitMs   int    `json:"sync_wait_ms"`
	Sync         bool   `json:"sync"`
}

type TaskSnapshot struct {
	OK          bool   `json:"ok"`
	TaskID      string `json:"task_id"`
	SessionID   string `json:"session_id"`
	Status      string `json:"status"`
	Termination string `json:"termination,omitempty"` // requested | unconfirmed | confirmed (never infer from docker CLI exit)
	Stdout      string `json:"stdout"`
	Stderr      string `json:"stderr"`
	ExitCode    int    `json:"exit_code"`
	TimedOut    bool   `json:"timed_out"`
	DurationMs  int64  `json:"duration_ms"`
	Error       string `json:"error,omitempty"`
}

type SandboxRuntime interface {
	Health(ctx context.Context) (HealthInfo, error)
	Exec(ctx context.Context, req ExecRequest) (TaskSnapshot, bool, error) // bool: true if still running (HTTP 202)
	GetTask(taskID string) (TaskSnapshot, bool)
	KillTask(ctx context.Context, taskID string) (TaskSnapshot, error)
	WriteFile(sessionID, relPath string, data []byte) (string, error)
	ReadFile(sessionID, relPath string) ([]byte, error)
	ListFiles(sessionID, relPath string) ([]sbfs.FileEntry, error)
	Reset(ctx context.Context, sessionID string) error
	Close()
}

var (
	ErrTaskNotFound = errors.New("task not found")
	ErrEmptyCommand = errors.New("command is required")
)

type containerEntry struct {
	name         string
	sessionID    string
	allowNetwork bool
	lastUsed     time.Time
}

type managedTask struct {
	mu          sync.RWMutex
	snapshot    TaskSnapshot
	started     time.Time
	finished    time.Time
	doneCh      chan struct{}
	cancel      context.CancelFunc
	cName       string
	containerID string // immutable generation, not the reusable container name
}

type DockerRuntime struct {
	workspaceRoot string
	image         string
	isolationMode string // "gvisor" or "docker"
	totalMemMB    int64
	memLimit      string
	pidsLimit     int
	idleTTL       time.Duration

	mu         sync.Mutex
	containers map[string]*containerEntry
	tasks      map[string]*managedTask

	stopCh   chan struct{}
	stopOnce sync.Once
}

func NewDockerRuntime(workspaceRoot, image string) (*DockerRuntime, error) {
	if strings.TrimSpace(workspaceRoot) == "" {
		workspaceRoot = "/var/lib/aura-sandbox/workspaces"
	}
	if strings.TrimSpace(image) == "" {
		image = DefaultImage
	}
	root, err := sbfs.PrepareBase(workspaceRoot)
	if err != nil {
		return nil, fmt.Errorf("verify workspace root: %w", err)
	}
	workspaceRoot = root

	totalMB, _ := readProcMemMB()
	memCap, pidsCap := quotaForMemory(totalMB)
	isoMode := detectIsolationMode()

	rt := &DockerRuntime{
		workspaceRoot: workspaceRoot,
		image:         image,
		isolationMode: isoMode,
		totalMemMB:    totalMB,
		memLimit:      memCap,
		pidsLimit:     pidsCap,
		idleTTL:       DefaultIdleTTL,
		containers:    make(map[string]*containerEntry),
		tasks:         make(map[string]*managedTask),
		stopCh:        make(chan struct{}),
	}
	go rt.reapLoop()
	return rt, nil
}

func (r *DockerRuntime) Close() {
	r.stopOnce.Do(func() {
		close(r.stopCh)
	})
}

func quotaForMemory(totalMB int64) (string, int) {
	if totalMB > 0 && totalMB < SmallHostThreshold {
		return "384m", 64
	}
	return "768m", 128
}

func detectIsolationMode() string {
	ctx, cancel := context.WithTimeout(context.Background(), 4*time.Second)
	defer cancel()
	out, err := exec.CommandContext(ctx, "docker", "info", "--format", "{{json .Runtimes}}").Output()
	if err == nil {
		var runtimes map[string]any
		if json.Unmarshal(bytes.TrimSpace(out), &runtimes) == nil {
			if _, ok := runtimes["runsc"]; ok {
				if err := exec.CommandContext(ctx, "runsc", "--version").Run(); err == nil {
					return "gvisor"
				}
			}
		}
	}
	return "docker"
}

func readProcMemMB() (totalMB int64, freeMB int64) {
	raw, err := os.ReadFile("/proc/meminfo")
	if err != nil {
		return 0, 0
	}
	var memFreeKB, memAvailKB, memTotalKB int64
	for _, line := range strings.Split(string(raw), "\n") {
		fields := strings.Fields(line)
		if len(fields) < 2 {
			continue
		}
		v, err := strconv.ParseInt(fields[1], 10, 64)
		if err != nil {
			continue
		}
		switch fields[0] {
		case "MemTotal:":
			memTotalKB = v
		case "MemAvailable:":
			memAvailKB = v
		case "MemFree:":
			memFreeKB = v
		}
	}
	if memAvailKB == 0 {
		memAvailKB = memFreeKB
	}
	return memTotalKB / 1024, memAvailKB / 1024
}

func (r *DockerRuntime) Health(ctx context.Context) (HealthInfo, error) {
	pingCtx, cancel := context.WithTimeout(ctx, 4*time.Second)
	defer cancel()
	if err := exec.CommandContext(pingCtx, "docker", "info", "--format", "{{.ServerVersion}}").Run(); err != nil {
		return HealthInfo{
			OK:            false,
			Status:        "docker_unavailable",
			IsolationMode: r.isolationMode,
			MemLimit:      r.memLimit,
			PidsLimit:     r.pidsLimit,
		}, fmt.Errorf("docker unavailable: %w", err)
	}
	totalMB, freeMB := readProcMemMB()
	if totalMB == 0 {
		totalMB = r.totalMemMB
	}
	active := r.countActiveContainers(pingCtx)
	return HealthInfo{
		OK:                true,
		Status:            "ready",
		IsolationMode:     r.isolationMode,
		FreeMemMB:         freeMB,
		TotalMemMB:        totalMB,
		MemLimit:          r.memLimit,
		PidsLimit:         r.pidsLimit,
		ActiveContainers:  active,
		PreinstalledTools: append([]string(nil), PreinstalledToolsSummary...),
		NetIsolatedBridge: SandboxNetworkName,
	}, nil
}

func (r *DockerRuntime) countActiveContainers(ctx context.Context) int {
	out, err := exec.CommandContext(ctx, "docker", "ps", "-q", "--filter", "name=^aura-sb-").Output()
	if err != nil {
		r.mu.Lock()
		defer r.mu.Unlock()
		return len(r.containers)
	}
	count := 0
	for _, line := range strings.Split(strings.TrimSpace(string(out)), "\n") {
		if strings.TrimSpace(line) != "" {
			count++
		}
	}
	return count
}

func (r *DockerRuntime) sessionWorkspaceDir(rawSessionID string) (string, string, error) {
	sid, err := sbfs.SanitizeSessionID(rawSessionID)
	if err != nil {
		return "", "", err
	}
	dir, err := sbfs.PrepareSession(r.workspaceRoot, sid)
	return sid, dir, err
}

func containerNameFor(sid string, allowNetwork bool) string {
	mode := "iso"
	if allowNetwork {
		mode = "net"
	}
	return fmt.Sprintf("aura-sb-%s-%s", sid, mode)
}

func (r *DockerRuntime) ensureContainer(ctx context.Context, rawSessionID string, allowNetwork bool) (string, string, error) {
	sid, wsDir, err := r.sessionWorkspaceDir(rawSessionID)
	if err != nil {
		return "", "", err
	}
	cName := containerNameFor(sid, allowNetwork)

	inspectOut, err := exec.CommandContext(ctx, "docker", "inspect", "-f", "{{.State.Running}}", cName).Output()
	if err == nil && strings.TrimSpace(string(inspectOut)) == "true" {
		r.touchContainer(cName, sid, allowNetwork)
		return sid, cName, nil
	}
	if err == nil {
		// Stopped leftover container with same name: remove before starting clean instance.
		_ = exec.CommandContext(ctx, "docker", "rm", "-f", cName).Run()
	}

	if allowNetwork {
		if err := r.ensureIsolatedBridgeReady(ctx); err != nil {
			return "", "", err
		}
	}

	args := buildContainerRunArgs(containerRunSpec{
		Name:          cName,
		WorkspaceDir:  wsDir,
		Image:         r.image,
		IsolationMode: r.isolationMode,
		MemLimit:      r.memLimit,
		PidsLimit:     r.pidsLimit,
		AllowNetwork:  allowNetwork,
		NetworkName:   SandboxNetworkName,
	})

	var stderr bytes.Buffer
	cmd := exec.CommandContext(ctx, "docker", args...)
	cmd.Stderr = &stderr
	if err := cmd.Run(); err != nil {
		// Handle race when concurrent requests create same container.
		recheck, rerr := exec.CommandContext(ctx, "docker", "inspect", "-f", "{{.State.Running}}", cName).Output()
		if rerr == nil && strings.TrimSpace(string(recheck)) == "true" {
			r.touchContainer(cName, sid, allowNetwork)
			return sid, cName, nil
		}
		return "", "", fmt.Errorf("start sandbox container: %w (%s)", err, strings.TrimSpace(stderr.String()))
	}

	r.touchContainer(cName, sid, allowNetwork)
	return sid, cName, nil
}

func (r *DockerRuntime) touchContainer(name, sid string, allowNet bool) {
	r.mu.Lock()
	defer r.mu.Unlock()
	r.containers[name] = &containerEntry{
		name:         name,
		sessionID:    sid,
		allowNetwork: allowNet,
		lastUsed:     time.Now(),
	}
}

func (r *DockerRuntime) Exec(ctx context.Context, req ExecRequest) (TaskSnapshot, bool, error) {
	if strings.TrimSpace(req.Command) == "" {
		return TaskSnapshot{}, false, ErrEmptyCommand
	}
	timeoutSec := req.TimeoutSec
	if timeoutSec <= 0 {
		timeoutSec = DefaultTimeoutSec
	} else if timeoutSec > MaxTimeoutSec {
		timeoutSec = MaxTimeoutSec
	}

	syncWaitMs := req.SyncWaitMs
	if req.Sync {
		syncWaitMs = timeoutSec * 1000
	} else if syncWaitMs <= 0 {
		syncWaitMs = DefaultSyncWaitMs
	} else if syncWaitMs > MaxSyncWaitMs {
		syncWaitMs = MaxSyncWaitMs
	}

	prepCtx, prepCancel := context.WithTimeout(ctx, 20*time.Second)
	defer prepCancel()
	sid, cName, err := r.ensureContainer(prepCtx, req.SessionID, req.AllowNetwork)
	if err != nil {
		return TaskSnapshot{}, false, err
	}

	// A name can be recycled by reset. Execution and cancellation must agree
	// on the exact same Docker object or fail before dispatch.
	rawID, err := exec.CommandContext(prepCtx, "docker", "inspect", "--type", "container", "-f", "{{.Id}}", cName).Output()
	if err != nil {
		return TaskSnapshot{}, false, fmt.Errorf("identify sandbox container: %w", err)
	}
	containerID := strings.TrimSpace(string(rawID))
	if _, err = hex.DecodeString(containerID); err != nil || len(containerID) != 64 {
		return TaskSnapshot{}, false, errors.New("invalid sandbox container identity")
	}
	taskID := newTaskID()
	taskCtx, taskCancel := context.WithTimeout(context.Background(), time.Duration(timeoutSec)*time.Second)
	t := &managedTask{
		snapshot: TaskSnapshot{
			OK:        false,
			TaskID:    taskID,
			SessionID: sid,
			Status:    "running",
			ExitCode:  -1,
		},
		started:     time.Now(),
		doneCh:      make(chan struct{}),
		cancel:      taskCancel,
		cName:       cName,
		containerID: containerID,
	}

	r.mu.Lock()
	r.pruneOldTasksLocked()
	r.tasks[taskID] = t
	r.mu.Unlock()

	go r.runCommandTask(taskCtx, t, req.Command)

	timer := time.NewTimer(time.Duration(syncWaitMs) * time.Millisecond)
	defer timer.Stop()

	select {
	case <-t.doneCh:
		t.mu.RLock()
		snap := t.snapshot
		t.mu.RUnlock()
		return snap, false, nil
	case <-timer.C:
		t.mu.RLock()
		snap := t.snapshot
		snap.DurationMs = time.Since(t.started).Milliseconds()
		t.mu.RUnlock()
		return snap, true, nil
	case <-ctx.Done():
		// Caller disconnected during initial HTTP request: keep task running asynchronously
		// so the client can reconnect and poll GET /tasks/{task_id}!
		t.mu.RLock()
		snap := t.snapshot
		snap.DurationMs = time.Since(t.started).Milliseconds()
		t.mu.RUnlock()
		return snap, true, nil
	}
}

func (r *DockerRuntime) runCommandTask(ctx context.Context, t *managedTask, command string) {
	defer close(t.doneCh)
	defer t.cancel()

	var stdout, stderr cappedBuffer
	stdout.max = MaxOutputBytes
	stderr.max = MaxOutputBytes

	// Tag process environment with AURA_TASK_ID so timeout/kill can clean descendants inside container.
	cmd := exec.CommandContext(
		ctx,
		"docker", "exec",
		"-i",
		"-e", "TERM=dumb",
		"-e", "AURA_TASK_ID="+t.snapshot.TaskID,
		t.containerID,
		"/bin/sh", "-lc", command,
	)
	cmd.Stdout = &stdout
	cmd.Stderr = &stderr

	runErr := cmd.Run()
	elapsed := time.Since(t.started).Milliseconds()
	r.touchContainer(t.cName, t.snapshot.SessionID, strings.HasSuffix(t.cName, "-net"))

	t.mu.Lock()
	defer t.mu.Unlock()

	wasKilled := t.snapshot.Status == "kill_requested"
	timedOut := !wasKilled && errors.Is(ctx.Err(), context.DeadlineExceeded)
	confirmed := false
	if timedOut || wasKilled {
		t.snapshot.Status = "kill_requested"
		t.snapshot.Termination = "requested"
		t.snapshot.TimedOut = timedOut
		t.mu.Unlock()
		// Best effort only. A local CLI exit or absence of the task's env tag
		// does not prove that the command and its descendants have exited.
		killInContainer(t.containerID, t.snapshot.TaskID)
		confirmed = containerExited(t.containerID)
		t.mu.Lock()
		elapsed = time.Since(t.started).Milliseconds()
	}

	exitCode := 0
	if runErr != nil {
		var exitErr *exec.ExitError
		if errors.As(runErr, &exitErr) {
			exitCode = exitErr.ExitCode()
		} else {
			exitCode = -1
		}
	}

	status := "completed"
	ok := exitCode == 0
	errMsg := ""
	switch {
	case timedOut || wasKilled:
		ok = false
		exitCode = -1 // not the guest's exit status
		status = "termination_unknown"
		t.snapshot.Termination = "unconfirmed"
		errMsg = "termination unconfirmed; do not retry"
		if confirmed {
			t.snapshot.Termination = "confirmed"
			status, errMsg = "killed", "container exit confirmed after kill request"
			if timedOut {
				status, errMsg = "timed_out", "container exit confirmed after timeout"
			}
		}
	case exitCode != 0:
		status = "failed"
		ok = false
	}

	t.finished = time.Now()
	t.snapshot.OK = ok
	t.snapshot.Status = status
	t.snapshot.Stdout = stdout.String()
	t.snapshot.Stderr = stderr.String()
	t.snapshot.ExitCode = exitCode
	t.snapshot.TimedOut = timedOut
	t.snapshot.DurationMs = elapsed
	if errMsg != "" {
		t.snapshot.Error = errMsg
	}
}

// Only an authoritative stopped state for this exact container generation
// is positive evidence. A failed inspection or a missing object is unknown.
func containerExited(id string) bool {
	ctx, cancel := context.WithTimeout(context.Background(), 2*time.Second)
	defer cancel()
	out, err := exec.CommandContext(ctx, "docker", "inspect", "--type", "container",
		"-f", "{{.Id}} {{.State.Status}} {{.State.Pid}}", id).Output()
	return err == nil && strings.TrimSpace(string(out)) == id+" exited 0"
}

func killInContainer(cName, taskID string) {
	ctx, cancel := context.WithTimeout(context.Background(), 4*time.Second)
	defer cancel()
	script := fmt.Sprintf(
		`for f in /proc/[0-9]*/environ; do pid=${f#/proc/}; pid=${pid%%/environ}; [ "$pid" = "1" ] && continue; if tr '\0' '\n' < "$f" 2>/dev/null | grep -qx "AURA_TASK_ID=%s"; then kill -9 "$pid" 2>/dev/null || true; fi; done`,
		taskID,
	)
	_ = exec.CommandContext(ctx, "docker", "exec", cName, "/bin/sh", "-c", script).Run()
}

func (r *DockerRuntime) GetTask(taskID string) (TaskSnapshot, bool) {
	r.mu.Lock()
	t, ok := r.tasks[taskID]
	r.mu.Unlock()
	if !ok {
		return TaskSnapshot{}, false
	}
	t.mu.RLock()
	defer t.mu.RUnlock()
	snap := t.snapshot
	if snap.Status == "running" || snap.Status == "kill_requested" {
		snap.DurationMs = time.Since(t.started).Milliseconds()
	}
	return snap, true
}

func (r *DockerRuntime) KillTask(ctx context.Context, taskID string) (TaskSnapshot, error) {
	r.mu.Lock()
	t, ok := r.tasks[taskID]
	r.mu.Unlock()
	if !ok {
		return TaskSnapshot{}, ErrTaskNotFound
	}
	t.mu.Lock()
	if t.snapshot.Status == "running" {
		t.snapshot.Status = "kill_requested"
		t.snapshot.Termination = "requested"
		t.cancel()
	}
	t.mu.Unlock()

	waitCtx, waitCancel := context.WithTimeout(ctx, 3*time.Second)
	defer waitCancel()
	select {
	case <-t.doneCh:
	case <-waitCtx.Done():
	}

	t.mu.RLock()
	defer t.mu.RUnlock()
	return t.snapshot, nil
}

func (r *DockerRuntime) WriteFile(sessionID, relPath string, data []byte) (string, error) {
	_, wsDir, err := r.sessionWorkspaceDir(sessionID)
	if err != nil {
		return "", err
	}
	return sbfs.WriteFile(wsDir, relPath, data)
}

// CreateFile is intentionally optional on SandboxRuntime. Runtimes without
// atomic no-replace support must never fall back to WriteFile.
func (r *DockerRuntime) CreateFile(sessionID, relPath string, data []byte) (string, error) {
	sid, err := sbfs.ResetSessionID(sessionID)
	if err != nil {
		return "", err
	}
	return sbfs.CreateFile(filepath.Join(r.workspaceRoot, sid), relPath, data)
}

func (r *DockerRuntime) ReadFile(sessionID, relPath string) ([]byte, error) {
	_, wsDir, err := r.sessionWorkspaceDir(sessionID)
	if err != nil {
		return nil, err
	}
	return sbfs.ReadFile(wsDir, relPath)
}

func (r *DockerRuntime) ListFiles(sessionID, relPath string) ([]sbfs.FileEntry, error) {
	_, wsDir, err := r.sessionWorkspaceDir(sessionID)
	if err != nil {
		return nil, err
	}
	return sbfs.ListFiles(wsDir, relPath, 200)
}

func (r *DockerRuntime) Reset(ctx context.Context, sessionID string) error {
	sid, err := sbfs.ResetSessionID(sessionID)
	if err != nil {
		return err
	}
	for _, allowNet := range []bool{false, true} {
		name := containerNameFor(sid, allowNet)
		_ = exec.CommandContext(ctx, "docker", "rm", "-f", name).Run()
		r.mu.Lock()
		delete(r.containers, name)
		r.mu.Unlock()
	}

	if err := sbfs.RemoveSession(r.workspaceRoot, sid); err != nil {
		return fmt.Errorf("remove session workspace: %w", err)
	}
	if _, _, err := r.ensureContainer(ctx, sid, false); err != nil {
		return err
	}
	return nil
}

func (r *DockerRuntime) reapLoop() {
	ticker := time.NewTicker(60 * time.Second)
	defer ticker.Stop()
	for {
		select {
		case <-r.stopCh:
			return
		case <-ticker.C:
			r.reapIdleContainers()
		}
	}
}

func (r *DockerRuntime) reapIdleContainers() {
	now := time.Now()
	var stale []string

	r.mu.Lock()
	for name, entry := range r.containers {
		if now.Sub(entry.lastUsed) >= r.idleTTL {
			stale = append(stale, name)
		}
	}
	r.pruneOldTasksLocked()
	r.mu.Unlock()

	for _, name := range stale {
		ctx, cancel := context.WithTimeout(context.Background(), 5*time.Second)
		_ = exec.CommandContext(ctx, "docker", "rm", "-f", name).Run()
		cancel()
		r.mu.Lock()
		delete(r.containers, name)
		r.mu.Unlock()
	}
}

func (r *DockerRuntime) pruneOldTasksLocked() {
	now := time.Now()
	for id, t := range r.tasks {
		t.mu.RLock()
		done := !t.finished.IsZero()
		fin := t.finished
		t.mu.RUnlock()
		if done && !fin.IsZero() && now.Sub(fin) > TaskRetentionTTL {
			delete(r.tasks, id)
		}
	}
	for len(r.tasks) > MaxRetainedTasks {
		var oldestID string
		var oldestTime time.Time
		for id, t := range r.tasks {
			t.mu.RLock()
			done := !t.finished.IsZero()
			fin := t.finished
			t.mu.RUnlock()
			if done && (oldestID == "" || fin.Before(oldestTime)) {
				oldestID = id
				oldestTime = fin
			}
		}
		if oldestID == "" {
			break
		}
		delete(r.tasks, oldestID)
	}
}

type cappedBuffer struct {
	buf       bytes.Buffer
	max       int
	truncated bool
}

func (c *cappedBuffer) Write(p []byte) (int, error) {
	if c.buf.Len() >= c.max {
		c.truncated = true
		return len(p), nil
	}
	remain := c.max - c.buf.Len()
	if len(p) > remain {
		c.buf.Write(p[:remain])
		c.truncated = true
		return len(p), nil
	}
	return c.buf.Write(p)
}

func (c *cappedBuffer) String() string {
	if !c.truncated {
		return c.buf.String()
	}
	return c.buf.String() + "\n...[output truncated at 512KB]..."
}

func newTaskID() string {
	var b [8]byte
	if _, err := rand.Read(b[:]); err != nil {
		return strconv.FormatInt(time.Now().UnixNano(), 36)
	}
	return "t-" + hex.EncodeToString(b[:])
}

type containerRunSpec struct {
	Name          string
	WorkspaceDir  string
	Image         string
	IsolationMode string
	MemLimit      string
	PidsLimit     int
	AllowNetwork  bool
	NetworkName   string
}

func buildContainerRunArgs(spec containerRunSpec) []string {
	netMode := "none"
	if spec.AllowNetwork {
		netMode = strings.TrimSpace(spec.NetworkName)
		if netMode == "" {
			netMode = SandboxNetworkName
		}
	}
	args := []string{
		"run", "-d",
		"--name", spec.Name,
		"--init",
		"--read-only",
		"--user", "1000:1000",
		"--cap-drop=ALL",
		"--security-opt=no-new-privileges",
		"--tmpfs", "/tmp:rw,nosuid,nodev,size=64m",
		"--memory", spec.MemLimit,
		"--memory-swap", spec.MemLimit,
		"--pids-limit", strconv.Itoa(spec.PidsLimit),
		"--cpus=1.0",
		"--network", netMode,
		"-v", spec.WorkspaceDir + ":/workspace:rw",
		"-w", "/workspace",
		"-e", "HOME=/workspace",
		"-e", "PIP_TARGET=/workspace/.pylib",
		"-e", "PYTHONPATH=/workspace/.pylib",
		"-e", "PATH=/workspace/.pylib/bin:/usr/local/bin:/usr/bin:/bin",
		"-e", "PIP_CACHE_DIR=/tmp/pip-cache",
		"-e", "PIP_DISABLE_PIP_VERSION_CHECK=1",
		"-e", "MPLCONFIGDIR=/tmp/matplotlib",
		"-e", "PYTHONUNBUFFERED=1",
		"-e", "LANG=C.UTF-8",
	}
	if spec.IsolationMode == "gvisor" {
		args = append(args, "--runtime=runsc")
	}
	return append(args, spec.Image, "sleep", "infinity")
}

func (r *DockerRuntime) ensureIsolatedBridgeReady(ctx context.Context) error {
	checkNet := exec.CommandContext(ctx, "docker", "network", "inspect", SandboxNetworkName, "--format", "{{.Options}}").Output
	out, err := checkNet()
	if err != nil {
		// Try invoking idempotent net setup script if present.
		if _, statErr := os.Stat("/usr/local/bin/aura-sandbox-net.sh"); statErr == nil {
			_ = exec.CommandContext(ctx, "/usr/local/bin/aura-sandbox-net.sh").Run()
			out, err = exec.CommandContext(ctx, "docker", "network", "inspect", SandboxNetworkName, "--format", "{{.Options}}").Output()
		}
	}
	if err != nil {
		return fmt.Errorf("isolated network %s unavailable: %w (re-run install.sh)", SandboxNetworkName, err)
	}
	if !strings.Contains(string(out), SandboxBridgeName) {
		return fmt.Errorf("network %s missing dedicated bridge %s", SandboxNetworkName, SandboxBridgeName)
	}
	if _, lpErr := exec.LookPath("iptables"); lpErr == nil && os.Geteuid() == 0 {
		if err := exec.CommandContext(ctx, "iptables", "-C", "DOCKER-USER", "-i", SandboxBridgeName, "-j", "AURA-SANDBOX-FWD").Run(); err != nil {
			if _, statErr := os.Stat("/usr/local/bin/aura-sandbox-net.sh"); statErr == nil {
				if runErr := exec.CommandContext(ctx, "/usr/local/bin/aura-sandbox-net.sh").Run(); runErr != nil {
					return fmt.Errorf("apply sandbox egress firewall: %w", runErr)
				}
			} else {
				return fmt.Errorf("DOCKER-USER egress isolation rule missing for %s", SandboxBridgeName)
			}
		}
	}
	return nil
}
