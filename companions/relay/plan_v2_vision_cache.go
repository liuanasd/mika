package main

import (
	"sort"
	"sync"
	"time"
)

const (
	visionCacheMaxPerTask = 5
	visionCacheMaxBytes   = 8 << 20 // 8 MiB global cap to stay well under VPS 64 MiB MemoryMax
	visionCacheMaxTasks   = 64
	visionCacheTTL        = 35 * time.Minute // exceeds 30m defaultHumanHoldTimeout so resume keeps context
)

type cachedVisionFrame struct {
	Step     int
	Frame    transientJPEG
	Bytes    int
	StoredAt time.Time
}

type cachedTurnMemory struct {
	Step           int
	UserSummary    string
	ThoughtSummary string
	ActionSummary  string
	ProgressNote   string
	HadImage       bool
	Bytes          int
}

func turnMemoryBytes(t cachedTurnMemory) int {
	return len(t.UserSummary) + len(t.ThoughtSummary) + len(t.ActionSummary) + len(t.ProgressNote) + 64
}

type taskVisionRing struct {
	TaskID    string
	Frames    []cachedVisionFrame
	Turns     []cachedTurnMemory
	UpdatedAt time.Time
}

// planV2VisionCache is an in-memory-only, per-task bounded ring buffer storing up to
// the last 5 sanitized L2 JPEG screenshots for true multi-turn VLM context.
//
// Invariants:
//   - Images are NEVER written to SQLite (control.db) or logs.
//   - S1/S2 sensitive frames are NEVER cached.
//   - Immediately evicted when a task terminates/cancels or after 15 minutes idle TTL.
//   - Global memory strictly capped at <= 8 MiB with LRU eviction across tasks.
type planV2VisionCache struct {
	mu         sync.Mutex
	tasks      map[string]*taskVisionRing
	totalBytes int
	maxBytes   int
	maxPerTask int
	ttl        time.Duration
	now        func() time.Time
}

func newPlanV2VisionCache(nowFn func() time.Time) *planV2VisionCache {
	if nowFn == nil {
		nowFn = time.Now
	}
	return &planV2VisionCache{
		tasks:      make(map[string]*taskVisionRing),
		maxBytes:   visionCacheMaxBytes,
		maxPerTask: visionCacheMaxPerTask,
		ttl:        visionCacheTTL,
		now:        nowFn,
	}
}

func (c *controlPlane) visionCache() *planV2VisionCache {
	if c == nil {
		return nil
	}
	c.visionMu.Lock()
	defer c.visionMu.Unlock()
	if c.vision == nil {
		c.vision = newPlanV2VisionCache(c.now)
	}
	return c.vision
}

func (vc *planV2VisionCache) sweepExpiredLocked(now time.Time) {
	if vc == nil || len(vc.tasks) == 0 {
		return
	}
	for id, ring := range vc.tasks {
		if now.Sub(ring.UpdatedAt) > vc.ttl {
			for _, f := range ring.Frames {
				vc.totalBytes -= f.Bytes
			}
			for _, tm := range ring.Turns {
				vc.totalBytes -= tm.Bytes
			}
			delete(vc.tasks, id)
		}
	}
	if vc.totalBytes < 0 {
		vc.totalBytes = 0
	}
}

func (vc *planV2VisionCache) evictToCapLocked(keepTaskID string, keepStep int) {
	for vc.totalBytes > vc.maxBytes && len(vc.tasks) > 0 {
		// Prefer evicting from the least-recently-updated OTHER task first.
		var victim *taskVisionRing
		for id, ring := range vc.tasks {
			if id == keepTaskID || len(ring.Frames) == 0 {
				continue
			}
			if victim == nil || ring.UpdatedAt.Before(victim.UpdatedAt) {
				victim = ring
			}
		}
		if victim == nil {
			// Fall back to evicting the oldest frame in keepTaskID (never evicting keepStep).
			ring := vc.tasks[keepTaskID]
			if ring == nil || len(ring.Frames) == 0 {
				break
			}
			if len(ring.Frames) == 1 && ring.Frames[0].Step == keepStep {
				break
			}
			victim = ring
		}
		// Drop oldest frame from victim ring.
		evictIdx := 0
		if victim.TaskID == keepTaskID && victim.Frames[0].Step == keepStep {
			if len(victim.Frames) < 2 {
				break
			}
			evictIdx = 1
		}
		vc.totalBytes -= victim.Frames[evictIdx].Bytes
		victim.Frames = append(victim.Frames[:evictIdx], victim.Frames[evictIdx+1:]...)
		if len(victim.Frames) == 0 && len(victim.Turns) == 0 {
			delete(vc.tasks, victim.TaskID)
		}
	}
	// Also bound total tracked tasks so abandoned text-only rings never grow unbounded.
	for len(vc.tasks) > visionCacheMaxTasks {
		var oldest *taskVisionRing
		for id, ring := range vc.tasks {
			if id == keepTaskID {
				continue
			}
			if oldest == nil || ring.UpdatedAt.Before(oldest.UpdatedAt) {
				oldest = ring
			}
		}
		if oldest == nil {
			break
		}
		for _, f := range oldest.Frames {
			vc.totalBytes -= f.Bytes
		}
		for _, tm := range oldest.Turns {
			vc.totalBytes -= tm.Bytes
		}
		delete(vc.tasks, oldest.TaskID)
	}
	if vc.totalBytes < 0 {
		vc.totalBytes = 0
	}
}

// Put stores a sanitized L2 frame in the task's ring buffer.
// Sensitive S1/S2 pages or invalid JPEGs are strictly refused.
func (vc *planV2VisionCache) Put(taskID string, step int, frame transientJPEG, sensitive bool) bool {
	if vc == nil || taskID == "" || step <= 0 || sensitive || frame == "" {
		return false
	}
	if !validVisionJPEG(frame) {
		return false
	}
	size := len(frame)
	if size <= 0 || size > vc.maxBytes {
		return false
	}

	vc.mu.Lock()
	defer vc.mu.Unlock()
	now := vc.now()
	vc.sweepExpiredLocked(now)

	ring := vc.tasks[taskID]
	if ring == nil {
		ring = &taskVisionRing{TaskID: taskID}
		vc.tasks[taskID] = ring
	}
	ring.UpdatedAt = now

	// Upsert if step already exists (e.g. replan on same step).
	for i := range ring.Frames {
		if ring.Frames[i].Step == step {
			vc.totalBytes -= ring.Frames[i].Bytes
			ring.Frames[i] = cachedVisionFrame{Step: step, Frame: frame, Bytes: size, StoredAt: now}
			vc.totalBytes += size
			vc.evictToCapLocked(taskID, step)
			return true
		}
	}

	ring.Frames = append(ring.Frames, cachedVisionFrame{Step: step, Frame: frame, Bytes: size, StoredAt: now})
	vc.totalBytes += size
	sort.Slice(ring.Frames, func(i, j int) bool { return ring.Frames[i].Step < ring.Frames[j].Step })

	for len(ring.Frames) > vc.maxPerTask {
		vc.totalBytes -= ring.Frames[0].Bytes
		ring.Frames = ring.Frames[1:]
	}
	vc.evictToCapLocked(taskID, step)
	return true
}

// Recent returns a copy of up to maxFrames most recent cached frames for taskID
// with step <= upToStep (if upToStep > 0), ordered ascending by step.
func (vc *planV2VisionCache) Recent(taskID string, maxFrames int, upToStep int) []cachedVisionFrame {
	if vc == nil || taskID == "" || maxFrames <= 0 {
		return nil
	}
	vc.mu.Lock()
	defer vc.mu.Unlock()
	now := vc.now()
	vc.sweepExpiredLocked(now)

	ring := vc.tasks[taskID]
	if ring == nil || len(ring.Frames) == 0 {
		return nil
	}
	ring.UpdatedAt = now
	filtered := make([]cachedVisionFrame, 0, len(ring.Frames))
	for _, f := range ring.Frames {
		if upToStep > 0 && f.Step > upToStep {
			continue
		}
		filtered = append(filtered, f)
	}
	if len(filtered) > maxFrames {
		filtered = filtered[len(filtered)-maxFrames:]
	}
	return filtered
}

// PutTurn stores redacted multi-turn text history in memory (never written to SQLite trace_json
// so raw UI labels never cross the persisted privacy/trainer boundary).
func (vc *planV2VisionCache) PutTurn(taskID string, turn cachedTurnMemory) {
	if vc == nil || taskID == "" || turn.Step <= 0 {
		return
	}
	vc.mu.Lock()
	defer vc.mu.Unlock()
	now := vc.now()
	vc.sweepExpiredLocked(now)
	ring := vc.tasks[taskID]
	if ring == nil {
		ring = &taskVisionRing{TaskID: taskID}
		vc.tasks[taskID] = ring
	}
	ring.UpdatedAt = now
	turn.Bytes = turnMemoryBytes(turn)
	for i := range ring.Turns {
		if ring.Turns[i].Step == turn.Step {
			vc.totalBytes -= ring.Turns[i].Bytes
			ring.Turns[i] = turn
			vc.totalBytes += turn.Bytes
			vc.evictToCapLocked(taskID, turn.Step)
			return
		}
	}
	ring.Turns = append(ring.Turns, turn)
	vc.totalBytes += turn.Bytes
	sort.Slice(ring.Turns, func(i, j int) bool { return ring.Turns[i].Step < ring.Turns[j].Step })
	for len(ring.Turns) > 24 {
		vc.totalBytes -= ring.Turns[0].Bytes
		ring.Turns = ring.Turns[1:]
	}
	vc.evictToCapLocked(taskID, turn.Step)
}

// Turns returns a copy of in-memory multi-turn history entries for taskID.
func (vc *planV2VisionCache) Turns(taskID string) map[int]cachedTurnMemory {
	if vc == nil || taskID == "" {
		return nil
	}
	vc.mu.Lock()
	defer vc.mu.Unlock()
	now := vc.now()
	vc.sweepExpiredLocked(now)
	ring := vc.tasks[taskID]
	if ring == nil || len(ring.Turns) == 0 {
		return nil
	}
	out := make(map[int]cachedTurnMemory, len(ring.Turns))
	for _, t := range ring.Turns {
		out[t.Step] = t
	}
	return out
}

// Delete immediately releases all cached screenshots and turn memory for a completed/cancelled task.
func (vc *planV2VisionCache) Delete(taskID string) {
	if vc == nil || taskID == "" {
		return
	}
	vc.mu.Lock()
	defer vc.mu.Unlock()
	if ring, ok := vc.tasks[taskID]; ok {
		for _, f := range ring.Frames {
			vc.totalBytes -= f.Bytes
		}
		for _, tm := range ring.Turns {
			vc.totalBytes -= tm.Bytes
		}
		delete(vc.tasks, taskID)
		if vc.totalBytes < 0 {
			vc.totalBytes = 0
		}
	}
}

// Stats reports current in-memory occupancy (tasks, total frames, total bytes).
func (vc *planV2VisionCache) Stats() (tasks int, frames int, totalBytes int) {
	if vc == nil {
		return 0, 0, 0
	}
	vc.mu.Lock()
	defer vc.mu.Unlock()
	vc.sweepExpiredLocked(vc.now())
	for _, ring := range vc.tasks {
		frames += len(ring.Frames)
	}
	return len(vc.tasks), frames, vc.totalBytes
}
