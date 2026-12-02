package control

import (
	"context"
	"encoding/json"
	"net/http"
	"net/http/httptest"
	"os"
	"path/filepath"
	"strings"
	"sync"
	"testing"
	"time"

	"github.com/coder/websocket"
	"github.com/kalpak44/workspaced-ai/apps/supervisor/internal/outbox"
	"github.com/kalpak44/workspaced-ai/apps/supervisor/internal/tasks"
	"github.com/kalpak44/workspaced-ai/apps/supervisor/internal/watch"
)

type fakeTaskClock struct {
	mu    sync.Mutex
	now   time.Time
	waits chan time.Duration
	wake  chan struct{}
}

func (c *fakeTaskClock) Now() time.Time {
	c.mu.Lock()
	defer c.mu.Unlock()
	return c.now
}

func (c *fakeTaskClock) set(now time.Time) {
	c.mu.Lock()
	c.now = now
	c.mu.Unlock()
}

func (c *fakeTaskClock) Wait(ctx context.Context, delay time.Duration) bool {
	select {
	case c.waits <- delay:
	case <-ctx.Done():
		return false
	}
	select {
	case <-c.wake:
		return true
	case <-ctx.Done():
		return false
	}
}

func taskFixture(t *testing.T) (*events, *session, *fakeTaskClock) {
	t.Helper()
	c, err := New(eventConfig(t))
	if err != nil {
		t.Fatal(err)
	}
	e, err := c.openEvents()
	if err != nil {
		t.Fatal(err)
	}
	clock := &fakeTaskClock{now: time.Date(2026, 12, 1, 9, 0, 29, 0, time.UTC), waits: make(chan time.Duration), wake: make(chan struct{})}
	e.clock, e.tasksEnabled = clock, true
	s := &session{serverTime: clock.Now(), received: clock.Now(), tasks: true}
	task, err := tasks.Parse("daily-summary", []byte("---\ncron: * * * * *\ntimezone: UTC\n---\nSummarize yesterday.\n"))
	if err != nil {
		t.Fatal(err)
	}
	e.schedules = []tasks.Task{task}
	return e, s, clock
}

func duePayload(t *testing.T, data []byte) map[string]string {
	t.Helper()
	message, err := decodeEnvelope(data)
	if err != nil || message.Type != "event.task.due" {
		t.Fatalf("task envelope: %v", err)
	}
	var payload map[string]string
	if err := json.Unmarshal(message.Payload, &payload); err != nil {
		t.Fatal(err)
	}
	return payload
}

func TestTaskClockAlignsFiresOnceAndNeverMakesUpGaps(t *testing.T) {
	e, s, clock := taskFixture(t)
	ctx, cancel := context.WithCancel(context.Background())
	done := make(chan struct{})
	go func() { defer close(done); e.runTasks(ctx, s) }()
	t.Cleanup(func() { cancel(); receive(t, done) })
	if delay := receive(t, clock.waits); delay != 31*time.Second {
		t.Fatalf("unaligned delay %s", delay)
	}
	entries := e.queue.Entries()
	if len(entries) != 1 {
		t.Fatalf("events=%d", len(entries))
	}
	payload := duePayload(t, entries[0].Data)
	if payload["task"] != "daily-summary" || payload["minute"] != "2026-12-01T09:00:00Z" ||
		payload["prompt"] != e.schedules[0].Prompt || payload["sha256"] != e.schedules[0].SHA256 {
		t.Fatalf("payload=%v", payload)
	}
	clock.set(clock.Now().Add(11 * time.Second))
	clock.wake <- struct{}{}
	if delay := receive(t, clock.waits); delay != 20*time.Second || len(e.queue.Entries()) != 1 {
		t.Fatal("same minute fired twice or alignment lost")
	}
	clock.set(time.Date(2026, 12, 1, 9, 5, 0, 0, time.UTC))
	clock.wake <- struct{}{}
	if delay := receive(t, clock.waits); delay != time.Minute {
		t.Fatal("minute alignment lost after gap")
	}
	entries = e.queue.Entries()
	if len(entries) != 2 || duePayload(t, entries[1].Data)["minute"] != "2026-12-01T09:05:00Z" {
		t.Fatal("missed minutes made up or current minute missing")
	}
}

func TestTaskRestartDeduplicatesPendingAndAcknowledgedMinutes(t *testing.T) {
	for _, ack := range []bool{false, true} {
		t.Run(map[bool]string{false: "pending", true: "acknowledged"}[ack], func(t *testing.T) {
			e, s, clock := taskFixture(t)
			if err := e.fireTasks(context.Background(), s); err != nil {
				t.Fatal(err)
			}
			original := e.queue.Entries()[0]
			if ack {
				if err := e.queue.Ack(original.ID); err != nil {
					t.Fatal(err)
				}
			}
			restarted, err := e.client.openEvents()
			if err != nil {
				t.Fatal(err)
			}
			restarted.clock, restarted.schedules = clock, e.schedules
			if err := restarted.fireTasks(context.Background(), s); err != nil {
				t.Fatal(err)
			}
			want := 1
			if ack {
				want = 0
			}
			if entries := restarted.queue.Entries(); len(entries) != want || !ack && string(entries[0].Data) != string(original.Data) {
				t.Fatal("restart refired an admitted minute")
			}
			clock.set(clock.Now().Add(time.Minute))
			if err := restarted.fireTasks(context.Background(), s); err != nil || len(restarted.queue.Entries()) != want+1 {
				t.Fatal("next due minute did not fire")
			}
		})
	}
}

func TestTaskFeatureAndSkewGate(t *testing.T) {
	for _, tc := range []struct {
		name    string
		enabled bool
		offset  time.Duration
		want    int
	}{
		{"disabled", false, 0, 0}, {"positive-skew", true, 31 * time.Second, 0},
		{"negative-skew", true, -31 * time.Second, 0}, {"positive-boundary", true, 30 * time.Second, 1},
		{"negative-boundary", true, -30 * time.Second, 1}, {"fractional-over-limit", true, 30*time.Second + time.Nanosecond, 0},
	} {
		t.Run(tc.name, func(t *testing.T) {
			e, s, clock := taskFixture(t)
			s.tasks, s.serverTime = tc.enabled, s.received.Add(tc.offset)
			if got := s.clockOffset(clock.Now()); got != tc.offset {
				t.Fatalf("offset=%s", got)
			}
			if err := e.fireTasks(context.Background(), s); err != nil || len(e.queue.Entries()) != tc.want {
				t.Fatalf("gate: events=%d err=%v", len(e.queue.Entries()), err)
			}
			// A later welcome with a corrected clock resumes only the current minute.
			clock.set(clock.Now().Add(5 * time.Minute))
			s.tasks, s.serverTime, s.received = true, clock.Now(), clock.Now()
			if err := e.fireTasks(context.Background(), s); err != nil || len(e.queue.Entries()) != tc.want+1 {
				t.Fatal("clock correction made up minutes or did not resume")
			}
		})
	}
}

func TestTaskWatcherReloadsEditsInvalidationAndDeletion(t *testing.T) {
	e, s, clock := taskFixture(t)
	dir := filepath.Join(e.watcher.Base(), "tasks")
	if err := os.MkdirAll(dir, 0755); err != nil {
		t.Fatal(err)
	}
	path := filepath.Join(dir, "daily-summary.md")
	for i, raw := range []string{"---\ncron: * * * * *\n---\nUpdated prompt", "invalid", "---\ncron: * * * * *\n---\nRestored", ""} {
		if raw == "" {
			if err := os.Remove(path); err != nil {
				t.Fatal(err)
			}
		} else if err := os.WriteFile(path, []byte(raw), 0600); err != nil {
			t.Fatal(err)
		}
		clock.set(clock.Now().Add(time.Minute))
		if err := e.changed(context.Background(), watch.Change{Area: "tasks"}); err != nil {
			t.Fatal(err)
		}
		if err := e.fireTasks(context.Background(), s); err != nil {
			t.Fatal(err)
		}
		var due []outbox.Entry
		for _, entry := range e.queue.Entries() {
			if entry.Type == "event.task.due" {
				due = append(due, entry)
			}
		}
		want := i/2 + 1
		if len(due) != want {
			t.Fatalf("step %d: due=%d want=%d", i, len(due), want)
		}
		if i == 0 && duePayload(t, due[0].Data)["prompt"] != "Updated prompt" {
			t.Fatal("watch change kept old prompt")
		}
	}
}

func TestNegotiatedTasksFireAndUnselectedTasksStayQueued(t *testing.T) {
	for _, enabled := range []bool{false, true} {
		t.Run(map[bool]string{false: "disabled", true: "enabled"}[enabled], func(t *testing.T) {
			cfg := eventConfig(t)
			cfg.Ping = time.Hour
			c, err := New(cfg)
			if err != nil {
				t.Fatal(err)
			}
			e, err := c.openEvents()
			if err != nil {
				t.Fatal(err)
			}
			task, err := tasks.Parse("sample", []byte("---\ncron: * * * * *\n---\nRun me"))
			if err != nil {
				t.Fatal(err)
			}
			if enabled {
				dir := filepath.Join(e.watcher.Base(), "tasks")
				if err := os.MkdirAll(dir, 0755); err != nil {
					t.Fatal(err)
				}
				if err := os.WriteFile(filepath.Join(dir, "sample.md"), []byte("---\ncron: * * * * *\n---\nRun me"), 0600); err != nil {
					t.Fatal(err)
				}
			} else {
				if err := e.enqueueTask(task, time.Now().UTC().Truncate(time.Minute)); err != nil {
					t.Fatal(err)
				}
				if err := e.changed(context.Background(), watch.Change{Area: "instructions"}); err != nil {
					t.Fatal(err)
				}
			}
			checked := make(chan struct{}, 1)
			srv := httptest.NewServer(http.HandlerFunc(func(w http.ResponseWriter, r *http.Request) {
				conn, err := websocket.Accept(w, r, nil)
				if err != nil {
					return
				}
				defer conn.CloseNow()
				features := []string{"control.v1", "events.v1"}
				if enabled {
					features = append(features, "tasks.v1")
				}
				if _, ok := welcomeHub(t, conn, features); !ok {
					return
				}
				got, ok := readHub(t, conn)
				if !ok {
					return
				}
				want := "event.files.changed"
				if enabled {
					want = "event.task.due"
				}
				if got.Type != want {
					t.Errorf("event=%s want=%s", got.Type, want)
				}
				if !writeHub(t, conn, "ack", &got.ID, map[string]any{}) {
					return
				}
				checked <- struct{}{}
				conn.Read(context.Background())
			}))
			t.Cleanup(srv.Close)
			cfg.BaseURL = srv.URL
			startClient(t, cfg)
			receive(t, checked)
		})
	}
}

func TestWelcomeSkewIsReportedInHeartbeat(t *testing.T) {
	for _, offset := range []time.Duration{-45 * time.Second, 45 * time.Second} {
		t.Run(offset.String(), func(t *testing.T) {
			cfg := eventConfig(t)
			cfg.Ping = time.Hour
			reports := make(chan int64, 1)
			srv := httptest.NewServer(http.HandlerFunc(func(w http.ResponseWriter, r *http.Request) {
				conn, err := websocket.Accept(w, r, nil)
				if err != nil {
					return
				}
				defer conn.CloseNow()
				hello, ok := readHub(t, conn)
				if !ok || !writeHub(t, conn, "welcome", &hello.ID, map[string]any{
					"serverTime":       time.Now().Add(offset).UTC().Format(time.RFC3339Nano),
					"heartbeatSeconds": 30, "features": []string{"control.v1", "events.v1", "tasks.v1"},
				}) {
					return
				}
				beat, ok := readHub(t, conn)
				if !ok || beat.Type != "heartbeat" {
					t.Error("expected heartbeat with skew")
					return
				}
				var payload struct{ ClockOffsetMs int64 }
				if err := json.Unmarshal(beat.Payload, &payload); err != nil {
					t.Error(err)
				}
				reports <- payload.ClockOffsetMs
				if !writeHub(t, conn, "heartbeat.result", &beat.ID, map[string]any{"status": nil, "firewall": nil}) {
					return
				}
				conn.Read(context.Background())
			}))
			t.Cleanup(srv.Close)
			cfg.BaseURL = srv.URL
			c := startClient(t, cfg)
			receive(t, c.Ready())
			if _, err := c.Heartbeat(context.Background(), nil, Harness{}); err != nil {
				t.Fatal(err)
			}
			if got := receive(t, reports); got < offset.Milliseconds()-1000 || got > offset.Milliseconds()+1000 {
				t.Fatalf("reported offset=%d want about %d", got, offset.Milliseconds())
			}
		})
	}
}

func TestRefusedTaskEventLeavesTheOutbox(t *testing.T) {
	cfg := eventConfig(t)
	cfg.Ping = time.Hour
	c, err := New(cfg)
	if err != nil {
		t.Fatal(err)
	}
	e, err := c.openEvents()
	if err != nil {
		t.Fatal(err)
	}
	task, err := tasks.Parse("sample", []byte("---\ncron: * * * * *\n---\nRun me"))
	if err != nil {
		t.Fatal(err)
	}
	// A supervisor before 6fe248c hashed the whole file, which the hub refuses.
	task.SHA256 = strings.Repeat("0", 64)
	if err := e.enqueueTask(task, time.Now().UTC().Truncate(time.Minute)); err != nil {
		t.Fatal(err)
	}
	refused := make(chan struct{}, 1)
	srv := httptest.NewServer(http.HandlerFunc(func(w http.ResponseWriter, r *http.Request) {
		conn, err := websocket.Accept(w, r, nil)
		if err != nil {
			return
		}
		defer conn.CloseNow()
		if _, ok := welcomeHub(t, conn, []string{"control.v1", "events.v1", "tasks.v1"}); !ok {
			return
		}
		got, ok := readHub(t, conn)
		if !ok || got.Type != "event.task.due" {
			t.Errorf("event=%s", got.Type)
			return
		}
		if !writeHub(t, conn, "error", &got.ID, map[string]any{"code": "invalid_payload", "message": "Control message refused"}) {
			return
		}
		refused <- struct{}{}
		conn.Read(context.Background())
	}))
	t.Cleanup(srv.Close)
	cfg.BaseURL = srv.URL
	startClient(t, cfg)
	receive(t, refused)
	deadline := time.Now().Add(5 * time.Second)
	for {
		left, err := filepath.Glob(filepath.Join(cfg.StateDir, "outbox", "*.json"))
		if err != nil {
			t.Fatal(err)
		}
		if len(left) == 0 {
			return
		}
		if time.Now().After(deadline) {
			t.Fatal("refused task event stayed in the outbox")
		}
		time.Sleep(20 * time.Millisecond)
	}
}
