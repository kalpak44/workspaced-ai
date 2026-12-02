package control

import (
	"context"
	"encoding/json"
	"errors"
	"fmt"
	"math/rand/v2"
	"path/filepath"
	"strings"
	"sync"
	"time"

	"github.com/kalpak44/workspaced-ai/apps/supervisor/internal/outbox"
	"github.com/kalpak44/workspaced-ai/apps/supervisor/internal/tasks"
	"github.com/kalpak44/workspaced-ai/apps/supervisor/internal/watch"
)

type requestRecord struct {
	Fingerprint string   `json:"fingerprint"`
	Event       envelope `json:"event"`
	Admitted    bool     `json:"admitted"`
}

type events struct {
	client       *Client
	queue        *outbox.Queue
	watcher      *watch.Watcher
	tasksMu      sync.Mutex
	schedules    []tasks.Task
	tasksEnabled bool
	clock        taskClock
}

func (c *Client) openEvents() (*events, error) {
	dir := c.cfg.StateDir
	if dir == "" {
		dir = "/var/lib/workspaced"
	}
	q, err := outbox.Open(filepath.Join(dir, "outbox"))
	if err != nil {
		return nil, err
	}
	return &events{client: c, queue: q, watcher: watch.New(watch.Config{Root: c.cfg.HomeRoot, Log: c.cfg.Log}), clock: hostClock{}}, nil
}

func (e *events) requestPath(name string) string {
	return filepath.Join(e.watcher.Base(), "firewall", name)
}

func (e *events) record(change watch.Change) (requestRecord, error) {
	var record requestRecord
	data, _, err := watch.ReadFile(e.requestPath("request.id"), 16384)
	if err == nil && json.Unmarshal(data, &record) == nil && record.Fingerprint == change.Fingerprint {
		body, _ := json.Marshal(record.Event)
		decoded, err := decodeEnvelope(body)
		var p struct {
			RequestID string `json:"requestId"`
			Text      string `json:"text"`
		}
		_ = json.Unmarshal(decoded.Payload, &p)
		if err == nil && decoded.Type == "event.firewall.request" && p.Text == change.Text && validID(p.RequestID) {
			return record, nil
		}
	}
	id, err := newID()
	if err != nil {
		return record, err
	}
	event, err := newEnvelope("event.firewall.request", nil, map[string]string{"requestId": id, "text": change.Text})
	if err != nil {
		return record, err
	}
	record = requestRecord{Fingerprint: change.Fingerprint, Event: event}
	return record, e.saveRecord(record)
}

func (e *events) saveRecord(record requestRecord) error {
	data, err := json.Marshal(record)
	if err != nil {
		return fmt.Errorf("firewall request record: %w", err)
	}
	return watch.WriteFile(e.requestPath("request.id"), data, 0600, -1, -1)
}

func (e *events) changed(ctx context.Context, change watch.Change) error {
	if err := ctx.Err(); err != nil {
		return err
	}
	if change.Area == "tasks" && e.tasksEnabled {
		if err := e.reloadTasks(ctx); err != nil {
			return err
		}
	}
	var event envelope
	if change.Area == "firewall" {
		record, err := e.record(change)
		if err != nil {
			return err
		}
		if record.Admitted {
			return nil
		}
		data, err := json.Marshal(record.Event)
		if err != nil {
			return fmt.Errorf("firewall envelope: %w", err)
		}
		if err = e.queue.Put(data); err != nil {
			e.client.cfg.Log.Warn("outbox admission refused", "type", record.Event.Type)
			return err
		}
		record.Admitted = true
		return e.saveRecord(record)
	}
	var err error
	event, err = newEnvelope("event.files.changed", nil, map[string]string{"area": change.Area})
	if err != nil {
		return err
	}
	data, err := json.Marshal(event)
	if err != nil {
		return fmt.Errorf("file change envelope: %w", err)
	}
	if err = e.queue.Put(data); err != nil {
		e.client.cfg.Log.Warn("outbox admission refused", "type", event.Type)
	}
	return err
}

// result rechecks the current request, so delayed replies cannot overwrite a newer tool call.
func (e *events) result(message envelope) error {
	var p struct {
		RequestID string `json:"requestId"`
		Text      string `json:"text"`
	}
	if json.Unmarshal(message.Payload, &p) != nil || !validID(p.RequestID) {
		return errors.New("invalid firewall result")
	}
	request, info, err := watch.ReadFile(e.requestPath("request"), 1024)
	if err != nil {
		return err
	}
	data, _, err := watch.ReadFile(e.requestPath("request.id"), 16384)
	if err != nil {
		return err
	}
	var record requestRecord
	var original struct {
		RequestID string `json:"requestId"`
	}
	if json.Unmarshal(data, &record) != nil || json.Unmarshal(record.Event.Payload, &original) != nil || original.RequestID != p.RequestID || record.Fingerprint != watch.Fingerprint(request, info) {
		return errors.New("stale firewall result")
	}
	// Matching duplicate deliveries leave a consumed result absent, rather than recreating it
	// for a later invocation. The completion receipt survives a supervisor restart.
	donePath := e.requestPath("result.id")
	done, _, err := watch.ReadFile(donePath, 26)
	if err == nil && string(done) == p.RequestID {
		return nil
	}
	uid, gid := 1000, 1000
	if e.client.cfg.ResultOwner != nil {
		uid, gid = e.client.cfg.ResultOwner()
	}
	if err := watch.WriteFile(e.requestPath("result"), []byte(p.Text), 0644, uid, gid); err != nil {
		return err
	}
	return watch.WriteFile(donePath, []byte(p.RequestID), 0600, -1, -1)
}

func (e *events) run(ctx context.Context, s *session) {
	ctx, cancel := context.WithCancel(ctx)
	defer cancel()
	e.tasksEnabled = s.tasks
	tasksDone := make(chan struct{})
	if s.tasks {
		if err := e.reloadTasks(ctx); err != nil {
			e.client.cfg.Log.Warn("task schedules unavailable")
		}
		go func() { defer close(tasksDone); e.runTasks(ctx, s) }()
	} else {
		close(tasksDone)
	}
	defer func() { cancel(); <-tasksDone }()
	watchDone := make(chan struct{})
	go func() { defer close(watchDone); _ = e.watcher.Run(ctx, e.changed) }()
	defer func() { cancel(); <-watchDone }()
	harnessDone := e.startHarnessEvents(ctx, s)
	defer func() { cancel(); <-harnessDone }()
	blocked := map[string]bool{}
	for ctx.Err() == nil {
		var entry *outbox.Entry
		entries := e.queue.Entries()
		present := map[string]bool{}
		for _, candidate := range entries {
			present[candidate.ID] = true
		}
		for id := range blocked {
			if !present[id] {
				delete(blocked, id)
			}
		}
		for _, candidate := range entries {
			if !blocked[candidate.ID] && (candidate.Type != "event.task.due" || s.tasks) && (s.harnessEvents || !isHarnessEvent(candidate.Type)) {
				entry = &candidate
				break
			}
		}
		if entry == nil {
			if !waitEvents(ctx, 100*time.Millisecond) {
				return
			}
			continue
		}
		e.client.mu.Lock()
		until := e.client.eventRetry
		e.client.mu.Unlock()
		if !waitEvents(ctx, time.Until(until)) {
			return
		}
		delay := time.Second
		retryAfter := time.Duration(0)
		for ctx.Err() == nil {
			var message envelope
			if err := json.Unmarshal(entry.Data, &message); err != nil {
				blocked[entry.ID] = true
				break
			}
			if err := e.client.write(ctx, s.conn, message); err != nil {
				s.conn.CloseNow()
				return
			}
			timer := time.NewTimer(e.client.cfg.Timeout)
			retry := false
			for !retry {
				select {
				case <-ctx.Done():
					timer.Stop()
					return
				case <-timer.C:
					retry = true
				case reply := <-s.eventReplies:
					if reply.Re == nil || *reply.Re != entry.ID {
						continue
					}
					timer.Stop()
					if reply.Type == "ack" {
						if err := e.queue.Ack(entry.ID); err != nil {
							e.client.cfg.Log.Error("outbox acknowledgement failed")
							retry = true
							continue
						}
						entry = nil
					} else {
						var failure struct {
							Code         string `json:"code"`
							RetryAfterMs int64  `json:"retryAfterMs"`
						}
						_ = json.Unmarshal(reply.Payload, &failure)
						if failure.Code == "rate_limited" || failure.Code == "unavailable" {
							retryAfter = time.Duration(failure.RetryAfterMs) * time.Millisecond
							e.client.mu.Lock()
							e.client.eventRetry = maxTime(e.client.eventRetry, time.Now().Add(max(delay, retryAfter)))
							e.client.mu.Unlock()
							retry = true
						} else {
							// Retain a visible terminal failure on disk, but stop retrying this connection.
							e.client.cfg.Log.Error("outbox event refused", "type", entry.Type, "code", sanitizeCode(failure.Code))
							// A refused task minute never becomes valid, and one fires every minute: keeping
							// them would resend them on every connection until the outbox is full.
							if entry.Type != "event.task.due" || e.queue.Ack(entry.ID) != nil {
								blocked[entry.ID] = true
							}
							entry = nil
						}
					}
					if !retry {
						break
					}
				}
				if entry == nil {
					break
				}
			}
			if entry == nil {
				break
			}
			if !waitEvents(ctx, max(retryAfter, min(time.Duration(float64(delay)*(0.8+rand.Float64()*0.4)), 60*time.Second))) {
				return
			}
			delay = min(delay*2, 60*time.Second)
		}
	}
}

func sanitizeCode(code string) string {
	switch code {
	case "unknown_type", "invalid_payload", "capability_required", "id_conflict", "apply_failed", "unsupported_version":
		return code
	}
	return "other"
}

func waitEvents(ctx context.Context, d time.Duration) bool {
	if d <= 0 {
		return ctx.Err() == nil
	}
	timer := time.NewTimer(d)
	defer timer.Stop()
	select {
	case <-ctx.Done():
		return false
	case <-timer.C:
		return true
	}
}

// Keep result files as UTF-8 text with a bounded payload; no local policy is inferred.
func validFirewallResult(p map[string]any) bool {
	text, ok := p["text"].(string)
	return validID(stringValue(p["requestId"])) && ok && len(text) <= 65536 && !strings.ContainsRune(text, 0)
}

func maxTime(a, b time.Time) time.Time {
	if a.After(b) {
		return a
	}
	return b
}
