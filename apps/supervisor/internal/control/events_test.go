package control

import (
	"bytes"
	"context"
	"encoding/json"
	"net/http"
	"net/http/httptest"
	"os"
	"path/filepath"
	"sync/atomic"
	"testing"
	"time"

	"github.com/coder/websocket"
	"github.com/kalpak44/workspaced-ai/apps/supervisor/internal/outbox"
	"github.com/kalpak44/workspaced-ai/apps/supervisor/internal/watch"
)

func eventConfig(t *testing.T) Config {
	t.Helper()
	cfg := testConfig()
	cfg.BaseURL = "http://hub.invalid"
	cfg.StateDir = t.TempDir()
	root, err := filepath.EvalSymlinks(t.TempDir())
	if err != nil {
		t.Fatal(err)
	}
	cfg.HomeRoot = root
	if err := os.MkdirAll(filepath.Join(root, ".config/workspaced/firewall"), 0755); err != nil {
		t.Fatal(err)
	}
	cfg.ResultOwner = func() (int, int) { return -1, -1 }
	return cfg
}

func requestFile(cfg Config, name string) string {
	return filepath.Join(cfg.HomeRoot, ".config/workspaced/firewall", name)
}

func TestEventsFirewallRoundTripAndDuplicateResult(t *testing.T) {
	cfg := eventConfig(t)
	if err := os.WriteFile(requestFile(cfg, "request"), []byte("open 8080\n"), 0644); err != nil {
		t.Fatal(err)
	}
	completed := make(chan struct{}, 1)
	srv := httptest.NewServer(http.HandlerFunc(func(w http.ResponseWriter, r *http.Request) {
		conn, err := websocket.Accept(w, r, nil)
		if err != nil {
			return
		}
		defer conn.CloseNow()
		if _, ok := welcomeHub(t, conn, []string{"control.v1", "events.v1"}); !ok {
			return
		}
		event, ok := readHub(t, conn)
		if !ok {
			return
		}
		var p struct {
			RequestID string `json:"requestId"`
			Text      string `json:"text"`
		}
		_ = json.Unmarshal(event.Payload, &p)
		if event.Type != "event.firewall.request" || !validID(p.RequestID) || p.Text != "open 8080\n" {
			t.Error("incorrect firewall event")
			return
		}
		if !writeHub(t, conn, "ack", &event.ID, map[string]any{}) {
			return
		}
		result, _ := newEnvelope("firewall.result", nil, map[string]string{"requestId": p.RequestID, "text": "ok: open 8080\n"})
		data, _ := json.Marshal(result)
		if !writeRaw(t, conn, websocket.MessageBinary, append(make([]byte, 5), data...)) {
			return
		}
		ack, ok := readHub(t, conn)
		if !ok {
			return
		}
		if ack.Type != "ack" || ack.Re == nil || *ack.Re != result.ID {
			t.Error("result not acknowledged")
			return
		}
		text, err := os.ReadFile(requestFile(cfg, "result"))
		if err != nil || string(text) != "ok: open 8080\n" {
			t.Error("result was not persisted before ack")
			return
		}
		info, err := os.Stat(requestFile(cfg, "result"))
		if err != nil || info.Mode().Perm() != 0644 {
			t.Error("result permissions")
			return
		}
		// The tool consumes the file. A duplicate result must not recreate it.
		if err := os.Remove(requestFile(cfg, "result")); err != nil {
			t.Error(err)
			return
		}
		if !writeRaw(t, conn, websocket.MessageBinary, append(make([]byte, 5), data...)) {
			return
		}
		ack, ok = readHub(t, conn)
		if !ok {
			return
		}
		if ack.Type != "ack" {
			t.Error("duplicate result not acknowledged")
			return
		}
		if _, err := os.Stat(requestFile(cfg, "result")); !os.IsNotExist(err) {
			t.Error("duplicate result recreated consumed file")
		}
		completed <- struct{}{}
		conn.Read(context.Background())
	}))
	t.Cleanup(srv.Close)
	cfg.BaseURL = srv.URL
	startClient(t, cfg)
	receive(t, completed)
	waitForEmptyOutbox(t, cfg.StateDir)
}

func TestEventReplayAfterDisconnectAndHubDeduplication(t *testing.T) {
	cfg := eventConfig(t)
	if err := os.WriteFile(requestFile(cfg, "request"), []byte("list\n"), 0644); err != nil {
		t.Fatal(err)
	}
	replay := make(chan []envelope, 1)
	var attempts atomic.Int32
	// The fake hub durably accepts the first envelope but drops before sending ack.
	// Its event table is represented by a map owned by the serial handshake lockstep.
	first := make(chan envelope, 1)
	srv := httptest.NewServer(http.HandlerFunc(func(w http.ResponseWriter, r *http.Request) {
		attempt := attempts.Add(1)
		conn, err := websocket.Accept(w, r, nil)
		if err != nil {
			return
		}
		defer conn.CloseNow()
		if _, ok := welcomeHub(t, conn, []string{"control.v1", "events.v1"}); !ok {
			return
		}
		event, ok := readHub(t, conn)
		if !ok {
			return
		}
		if attempt == 1 {
			first <- event
			return
		}
		original := <-first
		rows := map[string]envelope{original.ID: original}
		rows[event.ID] = event
		a, _ := json.Marshal(original)
		b, _ := json.Marshal(event)
		if len(rows) != 1 || !bytes.Equal(a, b) {
			t.Error("replay changed event identity or payload")
		}
		if !writeHub(t, conn, "ack", &event.ID, map[string]any{}) {
			return
		}
		replay <- []envelope{original, event}
		conn.Read(context.Background())
	}))
	t.Cleanup(srv.Close)
	cfg.BaseURL = srv.URL
	startClient(t, cfg)
	receive(t, replay)
	waitForEmptyOutbox(t, cfg.StateDir)
}

func TestRateLimitBackoffSurvivesReconnect(t *testing.T) {
	cfg := eventConfig(t)
	q, err := outbox.Open(filepath.Join(cfg.StateDir, "outbox"))
	if err != nil {
		t.Fatal(err)
	}
	event, err := newEnvelope("event.files.changed", nil, map[string]string{"area": "tasks"})
	if err != nil {
		t.Fatal(err)
	}
	data, _ := json.Marshal(event)
	if err := q.Put(data); err != nil {
		t.Fatal(err)
	}
	var attempts atomic.Int32
	limited := make(chan time.Time, 1)
	replayed := make(chan time.Time, 1)
	srv := httptest.NewServer(http.HandlerFunc(func(w http.ResponseWriter, r *http.Request) {
		attempt := attempts.Add(1)
		conn, err := websocket.Accept(w, r, nil)
		if err != nil {
			return
		}
		defer conn.CloseNow()
		if _, ok := welcomeHub(t, conn, []string{"control.v1", "events.v1"}); !ok {
			return
		}
		got, ok := readHub(t, conn)
		if !ok {
			return
		}
		if got.ID != event.ID || got.TS != event.TS {
			t.Error("retry changed envelope")
		}
		if attempt == 1 {
			limited <- time.Now()
			if !writeHub(t, conn, "error", &got.ID, map[string]any{"code": "rate_limited", "message": "limited", "retryAfterMs": 1200}) {
				return
			}
			// An ordered reconnect ensures the error is read before disconnect.
			if !writeHub(t, conn, "reconnect", nil, map[string]int{"afterMs": 0}) {
				return
			}
			conn.Read(context.Background())
			return
		}
		replayed <- time.Now()
		if !writeHub(t, conn, "ack", &got.ID, map[string]any{}) {
			return
		}
		conn.Read(context.Background())
	}))
	t.Cleanup(srv.Close)
	cfg.BaseURL = srv.URL
	startClient(t, cfg)
	start, end := receive(t, limited), receive(t, replayed)
	if end.Sub(start) < 1200*time.Millisecond {
		t.Fatalf("rate-limit retry after %s", end.Sub(start))
	}
	waitForEmptyOutbox(t, cfg.StateDir)
}

func TestEventsAbsentDoesNotTouchHomeOrState(t *testing.T) {
	cfg := eventConfig(t)
	if err := os.WriteFile(requestFile(cfg, "request"), []byte("list"), 0644); err != nil {
		t.Fatal(err)
	}
	checked := make(chan struct{}, 1)
	srv := httptest.NewServer(http.HandlerFunc(func(w http.ResponseWriter, r *http.Request) {
		conn, err := websocket.Accept(w, r, nil)
		if err != nil {
			return
		}
		defer conn.CloseNow()
		if _, ok := welcomeHub(t, conn, []string{"control.v1"}); !ok {
			return
		}
		id, _ := newID()
		if !writeHub(t, conn, "firewall.result", nil, map[string]string{"requestId": id, "text": "ignored"}) {
			return
		}
		response, ok := readHub(t, conn)
		if !ok {
			return
		}
		var p struct{ Code string }
		_ = json.Unmarshal(response.Payload, &p)
		if response.Type != "error" || p.Code != "capability_required" {
			t.Error("unnegotiated result accepted")
		}
		checked <- struct{}{}
		conn.Read(context.Background())
	}))
	t.Cleanup(srv.Close)
	cfg.BaseURL = srv.URL
	startClient(t, cfg)
	receive(t, checked)
	for _, path := range []string{filepath.Join(cfg.StateDir, "outbox"), requestFile(cfg, "request.id"), requestFile(cfg, "result")} {
		if _, err := os.Stat(path); !os.IsNotExist(err) {
			t.Fatal("unnegotiated events changed local state")
		}
	}
}

func TestStaleFirewallResultAndRequestIdentityAcrossRestart(t *testing.T) {
	cfg := eventConfig(t)
	path := requestFile(cfg, "request")
	if err := os.WriteFile(path, []byte("list\n"), 0644); err != nil {
		t.Fatal(err)
	}
	c, err := New(cfg)
	if err != nil {
		t.Fatal(err)
	}
	e, err := c.openEvents()
	if err != nil {
		t.Fatal(err)
	}
	data, info, err := watch.ReadFile(path, 1024)
	if err != nil {
		t.Fatal(err)
	}
	change := watch.Change{Area: "firewall", Text: string(data), Fingerprint: watch.Fingerprint(data, info)}
	if err := e.changed(context.Background(), change); err != nil {
		t.Fatal(err)
	}
	original := e.queue.Entries()[0]
	e, err = c.openEvents()
	if err != nil {
		t.Fatal(err)
	}
	if err := e.changed(context.Background(), change); err != nil {
		t.Fatal(err)
	}
	if got := e.queue.Entries(); len(got) != 1 || !bytes.Equal(original.Data, got[0].Data) {
		t.Fatal("restart produced new request")
	}
	var event envelope
	_ = json.Unmarshal(original.Data, &event)
	var p struct {
		RequestID string `json:"requestId"`
	}
	_ = json.Unmarshal(event.Payload, &p)
	if err := os.WriteFile(path, []byte("open 9090\n"), 0644); err != nil {
		t.Fatal(err)
	}
	result, _ := newEnvelope("firewall.result", nil, map[string]string{"requestId": p.RequestID, "text": "old result"})
	if err := e.result(result); err == nil {
		t.Fatal("stale result accepted")
	}
	if _, err := os.Stat(requestFile(cfg, "result")); !os.IsNotExist(err) {
		t.Fatal("stale result written")
	}
}

func waitForEmptyOutbox(t *testing.T, dir string) {
	t.Helper()
	timer := time.NewTimer(3 * time.Second)
	defer timer.Stop()
	tick := time.NewTicker(time.Millisecond)
	defer tick.Stop()
	for {
		files, err := filepath.Glob(filepath.Join(dir, "outbox/*.json"))
		if err != nil {
			t.Fatal(err)
		}
		if len(files) == 0 {
			return
		}
		select {
		case <-tick.C:
		case <-timer.C:
			t.Fatal("ack did not clear outbox")
		}
	}
}

func TestUnacknowledgedEventRetriesWhileConnected(t *testing.T) {
	cfg := eventConfig(t)
	cfg.Timeout = 100 * time.Millisecond
	cfg.Ping = time.Hour
	q, err := outbox.Open(filepath.Join(cfg.StateDir, "outbox"))
	if err != nil {
		t.Fatal(err)
	}
	event, err := newEnvelope("event.files.changed", nil, map[string]string{"area": "tasks"})
	if err != nil {
		t.Fatal(err)
	}
	data, _ := json.Marshal(event)
	if err := q.Put(data); err != nil {
		t.Fatal(err)
	}
	checked := make(chan struct{}, 1)
	srv := httptest.NewServer(http.HandlerFunc(func(w http.ResponseWriter, r *http.Request) {
		conn, err := websocket.Accept(w, r, nil)
		if err != nil {
			return
		}
		defer conn.CloseNow()
		if _, ok := welcomeHub(t, conn, []string{"control.v1", "events.v1"}); !ok {
			return
		}
		first, ok := readHub(t, conn)
		if !ok {
			return
		}
		sent := time.Now()
		second, ok := readHub(t, conn)
		if !ok {
			return
		}
		a, _ := json.Marshal(first)
		b, _ := json.Marshal(second)
		if !bytes.Equal(a, b) {
			t.Error("connected retry changed envelope")
		}
		if time.Since(sent) < cfg.Timeout+800*time.Millisecond {
			t.Error("retry skipped ack timeout/backoff")
		}
		if !writeHub(t, conn, "ack", &second.ID, map[string]any{}) {
			return
		}
		checked <- struct{}{}
		conn.Read(context.Background())
	}))
	t.Cleanup(srv.Close)
	cfg.BaseURL = srv.URL
	startClient(t, cfg)
	receive(t, checked)
	waitForEmptyOutbox(t, cfg.StateDir)
}
