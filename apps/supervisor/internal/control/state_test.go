package control

import (
	"bytes"
	"context"
	"encoding/json"
	"errors"
	"log/slog"
	"net/http"
	"net/http/httptest"
	"slices"
	"sync/atomic"
	"testing"
	"time"

	"github.com/coder/websocket"
	"github.com/kalpak44/workspaced-ai/apps/supervisor/internal/tunnel"
)

func testDesired(revision int64) DesiredState {
	return DesiredState{Revision: revision, Harness: DesiredHarness{Image: "registry.example/harness:release", Environment: map[string]string{}, RestartGeneration: 3}, Tasks: TaskPolicy{Enabled: true}}
}

func TestStateReceiptApplyRetryReportAndHeartbeat(t *testing.T) {
	ackRead := make(chan struct{})
	complete := make(chan struct{})
	attempts := make(chan struct{}, 2)
	var observed atomic.Int64
	var applied atomic.Int32
	cfg := testConfig()
	cfg.Ping = time.Hour
	cfg.StateDir = t.TempDir()
	cfg.HomeRoot = t.TempDir()
	local := httptest.NewServer(http.NotFoundHandler())
	t.Cleanup(local.Close)
	proxy, err := tunnel.NewProxy(local.URL, func() string { return "local-password" }, cfg.Log)
	if err != nil {
		t.Fatal(err)
	}
	cfg.Streams = &StreamConfig{Proxy: proxy}
	cfg.ApplyDesired = func(ctx context.Context, d DesiredState) error {
		// The fake server observes the receipt ack before allowing application to complete.
		select {
		case <-ctx.Done():
			return ctx.Err()
		case <-ackRead:
		}
		attempts <- struct{}{}
		if applied.Add(1) == 1 {
			return errors.New("secret-valued diagnostic must not escape")
		}
		observed.Store(d.Revision)
		return nil
	}
	cfg.ObservedRevision = observed.Load
	srv := httptest.NewServer(http.HandlerFunc(func(w http.ResponseWriter, r *http.Request) {
		conn, err := websocket.Accept(w, r, nil)
		if err != nil {
			return
		}
		defer conn.CloseNow()
		hello, ok := readHub(t, conn)
		if !ok {
			return
		}
		var greeting struct {
			Capabilities     []string
			ObservedRevision int64
		}
		_ = json.Unmarshal(hello.Payload, &greeting)
		if !slices.Equal(greeting.Capabilities, []string{"control.v1", "events.v1", "tasks.v1", "state.v1", "streams.v1"}) || greeting.ObservedRevision != 0 {
			t.Error("implemented capabilities or observed revision not announced")
		}
		if !writeHub(t, conn, "welcome", &hello.ID, map[string]any{"serverTime": time.Now().UTC().Format(time.RFC3339Nano), "heartbeatSeconds": 30, "features": greeting.Capabilities}) {
			return
		}
		desired, _ := newEnvelope("state.desired", nil, testDesired(7))
		data, _ := json.Marshal(desired)
		if !writeRaw(t, conn, websocket.MessageBinary, append(make([]byte, 5), data...)) {
			return
		}
		ack, ok := readHub(t, conn)
		if !ok {
			return
		}
		if ack.Type != "ack" || ack.Re == nil || *ack.Re != desired.ID {
			t.Error("receipt was not acknowledged")
		}
		close(ackRead)
		failed, ok := readHub(t, conn)
		if !ok {
			return
		}
		var result struct {
			Revision       int64
			Result, Detail string
		}
		_ = json.Unmarshal(failed.Payload, &result)
		if failed.Type != "state.applied" || failed.Re == nil || *failed.Re != desired.ID || result.Revision != 7 || result.Result != "failed" || result.Detail == "secret-valued diagnostic must not escape" {
			t.Errorf("failure report=%+v %+v", failed, result)
		}
		// Withhold the report ack: retransmission must retain the entire envelope identity.
		repeated, ok := readHub(t, conn)
		if !ok {
			return
		}
		if repeated.ID != failed.ID || repeated.TS != failed.TS || string(repeated.Payload) != string(failed.Payload) {
			t.Error("report retry changed envelope")
		}
		if !writeHub(t, conn, "ack", &failed.ID, map[string]any{}) {
			return
		}
		success, ok := readHub(t, conn)
		if !ok {
			return
		}
		_ = json.Unmarshal(success.Payload, &result)
		if success.Type != "state.applied" || result.Result != "ok" || result.Revision != 7 {
			t.Error("failed revision was not retried")
		}
		if !writeHub(t, conn, "ack", &success.ID, map[string]any{}) {
			return
		}
		close(complete)
		beat, ok := readHub(t, conn)
		if !ok {
			return
		}
		var heartbeat struct{ ObservedRevision int64 }
		_ = json.Unmarshal(beat.Payload, &heartbeat)
		if beat.Type != "heartbeat" || heartbeat.ObservedRevision != 7 {
			t.Error("heartbeat lost applied revision")
		}
		// There is no heartbeat.result in state.v1.
		conn.Read(context.Background())
	}))
	t.Cleanup(srv.Close)
	cfg.BaseURL = srv.URL
	cfg.Timeout = 20 * time.Millisecond
	c := startClient(t, cfg)
	receive(t, c.Ready())
	receive(t, complete)
	if !c.StateEnabled() {
		t.Fatal("state not negotiated")
	}
	ctx, cancel := context.WithTimeout(context.Background(), time.Second)
	defer cancel()
	if _, err := c.Heartbeat(ctx, nil, Harness{}); err != nil {
		t.Fatal(err)
	}
	if applied.Load() != 2 {
		t.Fatal("wrong application attempts")
	}
}

func TestStateCoalescesQueuedRevisions(t *testing.T) {
	entered := make(chan int64, 4)
	release := make(chan struct{})
	queued := make(chan struct{})
	complete := make(chan struct{})
	cfg := testConfig()
	cfg.Ping = time.Hour
	cfg.ApplyDesired = func(ctx context.Context, d DesiredState) error {
		entered <- d.Revision
		if d.Revision == 1 {
			select {
			case <-ctx.Done():
				return ctx.Err()
			case <-release:
			}
		}
		return nil
	}
	srv := httptest.NewServer(http.HandlerFunc(func(w http.ResponseWriter, r *http.Request) {
		conn, err := websocket.Accept(w, r, nil)
		if err != nil {
			return
		}
		defer conn.CloseNow()
		hello, ok := readHub(t, conn)
		if !ok {
			return
		}
		if !writeHub(t, conn, "welcome", &hello.ID, map[string]any{"serverTime": time.Now().UTC().Format(time.RFC3339Nano), "heartbeatSeconds": 30, "features": []string{"control.v1", "state.v1"}}) {
			return
		}
		if !writeHub(t, conn, "state.desired", nil, testDesired(1)) {
			return
		}
		ack, ok := readHub(t, conn)
		if !ok {
			return
		}
		if ack.Type != "ack" {
			t.Error("missing receipt ack")
		}
		// Ensure revision 1 is in progress before filling the one-document queue.
		if receive(t, entered) != 1 {
			t.Error("first application is not revision 1")
		}
		for _, rev := range []int64{2, 4, 3} {
			if !writeHub(t, conn, "state.desired", nil, testDesired(rev)) {
				return
			}
			ack, ok = readHub(t, conn)
			if !ok {
				return
			}
			if ack.Type != "ack" {
				t.Error("missing queued ack")
			}
		}
		close(queued)
		close(release)
		for range 2 {
			report, ok := readHub(t, conn)
			if !ok {
				return
			}
			if report.Type != "state.applied" {
				t.Error("missing application report")
			}
			if !writeHub(t, conn, "ack", &report.ID, map[string]any{}) {
				return
			}
		}
		close(complete)
		conn.Read(context.Background())
	}))
	t.Cleanup(srv.Close)
	cfg.BaseURL = srv.URL
	startClient(t, cfg)
	receive(t, queued)
	if got := receive(t, entered); got != 4 {
		t.Fatalf("coalesced revision=%d want 4", got)
	}
	receive(t, complete)
}

func TestDesiredPayloadValidation(t *testing.T) {
	base, _ := json.Marshal(testDesired(1))
	for _, test := range []struct {
		name   string
		change func(map[string]any)
	}{
		{"zero revision", func(p map[string]any) { p["revision"] = json.Number("0") }},
		{"missing firewall", func(p map[string]any) { delete(p, "firewall") }},
		{"missing task policy", func(p map[string]any) { delete(p, "tasks") }},
		{"bad environment name", func(p map[string]any) {
			p["harness"].(map[string]any)["environment"] = map[string]any{"BAD-NAME": "value"}
		}},
		{"null environment", func(p map[string]any) { p["harness"].(map[string]any)["environment"] = nil }},
		{"negative generation", func(p map[string]any) { p["harness"].(map[string]any)["restartGeneration"] = json.Number("-1") }},
		{"null rules", func(p map[string]any) { p["firewall"] = map[string]any{"rules": nil} }},
	} {
		t.Run(test.name, func(t *testing.T) {
			d := json.NewDecoder(bytes.NewReader(base))
			d.UseNumber()
			var p map[string]any
			_ = d.Decode(&p)
			if !validDesired(p) {
				t.Fatal("fixture invalid")
			}
			test.change(p)
			if validDesired(p) {
				t.Fatal("invalid snapshot accepted")
			}
		})
	}
}

func TestStateReportHonorsRetryAfter(t *testing.T) {
	cfg := testConfig()
	cfg.BaseURL = "http://control.test"
	c, err := New(cfg)
	if err != nil {
		t.Fatal(err)
	}
	report, _ := newEnvelope("state.applied", nil, map[string]any{"revision": 1, "result": "ok"})
	s := &session{stateReplies: make(chan envelope, 1), stateDesired: make(chan envelope, 1)}
	reply, _ := newEnvelope("error", &report.ID, map[string]any{"code": "rate_limited", "message": "Retry later", "retryAfterMs": 100})
	s.stateReplies <- reply
	ctx, cancel := context.WithTimeout(context.Background(), time.Second)
	defer cancel()
	start := time.Now()
	_, retry, stopped := c.awaitStateAck(ctx, s, report, 1, 10*time.Millisecond)
	if !retry || stopped || time.Since(start) < 100*time.Millisecond {
		t.Fatal("state report ignored retryAfterMs")
	}
}

func TestStateReportTerminalRefusalWaitsForNewerState(t *testing.T) {
	cfg := testConfig()
	cfg.BaseURL = "http://control.test"
	refused := make(chan struct{}, 1)
	cfg.Log = slog.New(slog.NewTextHandler(stateRefusalWriter{refused}, nil))
	c, err := New(cfg)
	if err != nil {
		t.Fatal(err)
	}
	report, _ := newEnvelope("state.applied", nil, map[string]any{"revision": 1, "result": "ok"})
	s := &session{stateReplies: make(chan envelope, 1), stateDesired: make(chan envelope, 1)}
	reply, _ := newEnvelope("error", &report.ID, map[string]any{"code": "id_conflict", "message": "Refused"})
	s.stateReplies <- reply
	ctx, cancel := context.WithTimeout(context.Background(), time.Second)
	defer cancel()
	done := make(chan envelope, 1)
	go func() {
		next, retry, stopped := c.awaitStateAck(ctx, s, report, 1, time.Millisecond)
		if retry || stopped {
			t.Error("terminal report was retried or stopped before newer state")
		}
		done <- next
	}()
	receive(t, refused)
	next, _ := newEnvelope("state.desired", nil, testDesired(2))
	s.stateDesired <- next
	if got := receive(t, done); got.ID != next.ID {
		t.Fatal("terminal report did not yield to newer state")
	}
}

type stateRefusalWriter struct{ refused chan<- struct{} }

func (w stateRefusalWriter) Write(p []byte) (int, error) {
	w.refused <- struct{}{}
	return len(p), nil
}
