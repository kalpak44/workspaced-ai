package control

import (
	"context"
	"encoding/json"
	"errors"
	"io"
	"log/slog"
	"net"
	"net/http"
	"net/http/httptest"
	"sync"
	"sync/atomic"
	"testing"
	"time"

	"github.com/coder/websocket"
)

func testConfig() Config {
	return Config{Sign: func(string, string) http.Header { return http.Header{} }, Version: "test-1",
		Log: slog.New(slog.NewTextHandler(io.Discard, nil)), Ping: 5 * time.Millisecond, Timeout: time.Second,
		BackoffMin: time.Millisecond, BackoffMax: 10 * time.Millisecond}
}

func startClient(t *testing.T, cfg Config) *Client {
	t.Helper()
	c, err := New(cfg)
	if err != nil {
		t.Fatal(err)
	}
	ctx, cancel := context.WithCancel(context.Background())
	done := make(chan error, 1)
	go func() { done <- c.Run(ctx) }()
	t.Cleanup(func() {
		cancel()
		select {
		case err := <-done:
			if err != nil {
				t.Error(err)
			}
		case <-time.After(5 * time.Second):
			t.Error("control did not stop")
		}
	})
	return c
}

func receive[T any](t *testing.T, ch <-chan T) T {
	t.Helper()
	select {
	case v := <-ch:
		return v
	case <-time.After(5 * time.Second):
		t.Fatal("timed out waiting for fake hub")
	}
	var zero T
	return zero
}

func readHub(t *testing.T, conn *websocket.Conn) (envelope, bool) {
	t.Helper()
	ctx, cancel := context.WithTimeout(context.Background(), 5*time.Second)
	defer cancel()
	typ, data, err := conn.Read(ctx)
	if err != nil {
		t.Error(err)
		return envelope{}, false
	}
	if typ != websocket.MessageBinary {
		t.Error("expected binary frame")
		return envelope{}, false
	}
	f, err := decodeFrame(data)
	if err != nil {
		t.Error(err)
		return envelope{}, false
	}
	e, err := decodeEnvelope(f.payload)
	if err != nil {
		t.Error(err)
		return e, false
	}
	return e, true
}

func writeHub(t *testing.T, conn *websocket.Conn, typ string, re *string, payload any) bool {
	t.Helper()
	e, err := newEnvelope(typ, re, payload)
	if err != nil {
		t.Error(err)
		return false
	}
	body, _ := json.Marshal(e)
	return writeRaw(t, conn, websocket.MessageBinary, append(make([]byte, 5), body...))
}

func writeRaw(t *testing.T, conn *websocket.Conn, typ websocket.MessageType, data []byte) bool {
	t.Helper()
	ctx, cancel := context.WithTimeout(context.Background(), time.Second)
	defer cancel()
	if err := conn.Write(ctx, typ, data); err != nil {
		t.Error(err)
		return false
	}
	return true
}

func welcomeHub(t *testing.T, conn *websocket.Conn, features []string) (envelope, bool) {
	t.Helper()
	hello, ok := readHub(t, conn)
	if !ok {
		return hello, false
	}
	if hello.Type != "hello" || hello.Re != nil {
		t.Error("expected unsolicited hello")
		return hello, false
	}
	var p struct {
		SupervisorVersion string
		Capabilities      []string
		ObservedRevision  int64
		BootID            string
	}
	_ = json.Unmarshal(hello.Payload, &p)
	validCapabilities := len(p.Capabilities) == 3 || (len(p.Capabilities) == 4 && p.Capabilities[3] == "harness-events.v1")
	if p.SupervisorVersion != "test-1" || !validCapabilities || p.Capabilities[0] != "control.v1" || p.Capabilities[1] != "events.v1" || p.Capabilities[2] != "tasks.v1" || p.ObservedRevision != 0 || p.BootID == "" {
		t.Errorf("hello payload = %+v", p)
	}
	return hello, writeHub(t, conn, "welcome", &hello.ID, map[string]any{
		"serverTime": time.Now().UTC().Format(time.RFC3339Nano), "heartbeatSeconds": 30, "features": features,
	})
}

func TestHelloHeartbeatCorrelationAndPing(t *testing.T) {
	pings := make(chan struct{}, 20)
	beating := make(chan envelope, 1)
	var connections atomic.Int32
	srv := httptest.NewServer(http.HandlerFunc(func(w http.ResponseWriter, r *http.Request) {
		connections.Add(1)
		if r.URL.Path != "/api/v1/agent/connect" || r.URL.RawQuery != "" || r.Header.Get("Sec-WebSocket-Protocol") != "" || r.Header.Get("Sec-WebSocket-Extensions") != "" {
			t.Error("invalid upgrade request")
		}
		conn, err := websocket.Accept(w, r, &websocket.AcceptOptions{OnPingReceived: func(context.Context, []byte) bool {
			select {
			case pings <- struct{}{}:
			default:
			}
			return true
		}})
		if err != nil {
			return
		}
		defer conn.CloseNow()
		if _, ok := welcomeHub(t, conn, []string{"control.v1"}); !ok {
			return
		}
		beat, ok := readHub(t, conn)
		if !ok {
			return
		}
		beating <- beat
		wrong, _ := newID()
		// A valid result for a different request cannot complete this heartbeat.
		if !writeHub(t, conn, "heartbeat.result", &wrong, map[string]any{"status": "WRONG", "firewall": nil}) {
			return
		}
		if !writeHub(t, conn, "heartbeat.result", &beat.ID, map[string]any{"status": "READY", "firewall": nil}) {
			return
		}
		conn.Read(context.Background()) // Reads service transport pings and finish on cancellation.
	}))
	t.Cleanup(srv.Close)
	cfg := testConfig()
	cfg.BaseURL = srv.URL + "/api/v1"
	c := startClient(t, cfg)
	receive(t, c.Ready())
	image := "sha256:test"
	result, err := c.Heartbeat(context.Background(), []byte(`{"memory":{"totalBytes":1024,"availableBytes":512}}`), Harness{true, true, &image})
	if err != nil {
		t.Fatal(err)
	}
	sameJSON(t, result, []byte(`{"status":"READY","firewall":null}`))
	beat := receive(t, beating)
	if beat.Type != "heartbeat" || beat.Re != nil {
		t.Fatalf("heartbeat = %+v", beat)
	}
	var payload map[string]any
	_ = json.Unmarshal(beat.Payload, &payload)
	if payload["observedRevision"] != float64(0) || payload["memory"] == nil || payload["harness"] == nil || payload["clockOffsetMs"] == nil {
		t.Fatal("incomplete report")
	}
	for range 3 {
		receive(t, pings)
	}
	if connections.Load() != 1 {
		t.Fatal("pings did not retain the connection")
	}
	if c.Interval(time.Second) != 30*time.Second {
		t.Fatal("welcome interval ignored")
	}
	if err := c.Run(context.Background()); err == nil {
		t.Fatal("second Run allowed")
	}
}

type trackedConn struct {
	net.Conn
	once   sync.Once
	active *atomic.Int32
}

func (c *trackedConn) Close() error {
	err := c.Conn.Close()
	c.once.Do(func() { c.active.Add(-1) })
	return err
}

func TestReconnectDropDrainReplacementAndSingleConnection(t *testing.T) {
	for _, mode := range []string{"drop", "reconnect", "replacement"} {
		t.Run(mode, func(t *testing.T) {
			var attempts, active, maximum atomic.Int32
			hellos := make(chan envelope, 4)
			reconnected := make(chan time.Time, 1)
			firstEnded := make(chan time.Time, 1)
			srv := httptest.NewServer(http.HandlerFunc(func(w http.ResponseWriter, r *http.Request) {
				attempt := attempts.Add(1)
				conn, err := websocket.Accept(w, r, nil)
				if err != nil {
					return
				}
				defer conn.CloseNow()
				hello, ok := welcomeHub(t, conn, []string{"control.v1"})
				if !ok {
					return
				}
				hellos <- hello
				if attempt == 1 {
					firstEnded <- time.Now()
					switch mode {
					case "drop":
						conn.CloseNow()
					case "replacement":
						conn.Close(websocket.StatusPolicyViolation, "replaced")
					case "reconnect":
						if !writeHub(t, conn, "reconnect", nil, map[string]int{"afterMs": 50}) {
							return
						}
						conn.Read(context.Background())
					}
					return
				}
				reconnected <- time.Now()
				conn.Read(context.Background())
			}))
			t.Cleanup(srv.Close)
			cfg := testConfig()
			cfg.BaseURL = srv.URL
			cfg.HTTP = &http.Client{Transport: &http.Transport{DialContext: func(ctx context.Context, network, address string) (net.Conn, error) {
				var dialer net.Dialer
				conn, err := dialer.DialContext(ctx, network, address)
				if err != nil {
					return nil, err
				}
				count := active.Add(1)
				for old := maximum.Load(); count > old && !maximum.CompareAndSwap(old, count); old = maximum.Load() {
				}
				return &trackedConn{Conn: conn, active: &active}, nil
			}}}
			startClient(t, cfg)
			first, second := receive(t, hellos), receive(t, hellos)
			var a, b struct{ BootID string }
			_ = json.Unmarshal(first.Payload, &a)
			_ = json.Unmarshal(second.Payload, &b)
			if a.BootID != b.BootID || first.ID == second.ID {
				t.Fatal("reconnect changed boot identity or reused hello")
			}
			ended, next := receive(t, firstEnded), receive(t, reconnected)
			if mode == "reconnect" && next.Sub(ended) < 50*time.Millisecond {
				t.Fatal("reconnect ignored minimum delay")
			}
			if maximum.Load() != 1 || attempts.Load() != 2 {
				t.Fatalf("connections maximum=%d attempts=%d", maximum.Load(), attempts.Load())
			}
		})
	}
}

func TestUnknownTypesAndNoReplyLoops(t *testing.T) {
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
		// The invalid immediate replies must be ignored, as must valid ack/error replies.
		for _, typ := range []string{"ack", "error"} {
			if !writeHub(t, conn, typ, &id, map[string]any{}) {
				return
			}
		}
		invalidAck, _ := newEnvelope("ack", &id, map[string]any{})
		invalidAck.TS = "invalid"
		invalidBody, _ := json.Marshal(invalidAck)
		if !writeRaw(t, conn, websocket.MessageBinary, append(make([]byte, 5), invalidBody...)) {
			return
		}
		if !writeHub(t, conn, "ack", &id, map[string]any{}) || !writeHub(t, conn, "error", &id, map[string]any{"code": "future", "message": "ignored"}) {
			return
		}
		e, _ := newEnvelope("future.message", nil, map[string]any{})
		body, _ := json.Marshal(e)
		if !writeRaw(t, conn, websocket.MessageBinary, append(make([]byte, 5), body...)) {
			return
		}
		reply, ok := readHub(t, conn)
		if !ok {
			return
		}
		if reply.Type != "error" || reply.Re == nil || *reply.Re != e.ID {
			t.Errorf("unknown reply = %+v", reply)
		}
		var p struct{ Code string }
		_ = json.Unmarshal(reply.Payload, &p)
		if p.Code != "unknown_type" {
			t.Errorf("error code = %s", p.Code)
		}
		if !writeHub(t, conn, "state.desired", nil, testDesired(1)) {
			return
		}
		reply, ok = readHub(t, conn)
		if !ok {
			return
		}
		_ = json.Unmarshal(reply.Payload, &p)
		if p.Code != "capability_required" {
			t.Errorf("capability error = %s", p.Code)
		}
		checked <- struct{}{}
		conn.Read(context.Background())
	}))
	t.Cleanup(srv.Close)
	cfg := testConfig()
	cfg.BaseURL = srv.URL
	startClient(t, cfg)
	receive(t, checked)
}

func TestProtocolTransportCloseCodes(t *testing.T) {
	for _, test := range []struct {
		name string
		typ  websocket.MessageType
		data []byte
		code websocket.StatusCode
	}{
		{"text", websocket.MessageText, []byte("hello"), 1002},
		{"short", websocket.MessageBinary, []byte{0}, 1002},
		{"json", websocket.MessageBinary, append(make([]byte, 5), '{'), 1007},
		{"oversized", websocket.MessageBinary, make([]byte, maxControl+6), 1009},
	} {
		t.Run(test.name, func(t *testing.T) {
			closed := make(chan websocket.StatusCode, 1)
			srv := httptest.NewServer(http.HandlerFunc(func(w http.ResponseWriter, r *http.Request) {
				conn, err := websocket.Accept(w, r, nil)
				if err != nil {
					return
				}
				defer conn.CloseNow()
				if _, ok := welcomeHub(t, conn, []string{"control.v1"}); !ok {
					return
				}
				ctx, cancel := context.WithTimeout(context.Background(), time.Second)
				defer cancel()
				// An early close while the oversize write is in flight is expected.
				_ = conn.Write(ctx, test.typ, test.data)
				_, _, err = conn.Read(ctx)
				closed <- websocket.CloseStatus(err)
			}))
			t.Cleanup(srv.Close)
			cfg := testConfig()
			cfg.BaseURL = srv.URL
			cfg.BackoffMin = time.Second
			startClient(t, cfg)
			if code := receive(t, closed); code != test.code {
				t.Fatalf("close = %d, want %d", code, test.code)
			}
		})
	}
}

func TestWelcomeTimeoutClosesWithPolicyViolation(t *testing.T) {
	closed := make(chan websocket.StatusCode, 1)
	srv := httptest.NewServer(http.HandlerFunc(func(w http.ResponseWriter, r *http.Request) {
		conn, err := websocket.Accept(w, r, nil)
		if err != nil {
			return
		}
		defer conn.CloseNow()
		if _, ok := readHub(t, conn); !ok {
			return
		}
		_, _, err = conn.Read(context.Background())
		closed <- websocket.CloseStatus(err)
	}))
	t.Cleanup(srv.Close)
	cfg := testConfig()
	cfg.BaseURL = srv.URL
	cfg.Timeout = 30 * time.Millisecond
	cfg.BackoffMin = time.Second
	startClient(t, cfg)
	if code := receive(t, closed); code != 1008 {
		t.Fatalf("timeout close = %d", code)
	}
}

func TestHeartbeatTimeoutAndLateResult(t *testing.T) {
	first := make(chan envelope, 1)
	second := make(chan envelope, 1)
	release := make(chan struct{})
	srv := httptest.NewServer(http.HandlerFunc(func(w http.ResponseWriter, r *http.Request) {
		conn, err := websocket.Accept(w, r, nil)
		if err != nil {
			return
		}
		defer conn.CloseNow()
		if _, ok := welcomeHub(t, conn, []string{"control.v1"}); !ok {
			return
		}
		a, ok := readHub(t, conn)
		if !ok {
			return
		}
		first <- a
		<-release
		b, ok := readHub(t, conn)
		if !ok {
			return
		}
		second <- b
		if !writeHub(t, conn, "heartbeat.result", &a.ID, map[string]any{"status": "OLD", "firewall": nil}) {
			return
		}
		if !writeHub(t, conn, "heartbeat.result", &b.ID, map[string]any{"status": "READY", "firewall": nil}) {
			return
		}
		conn.Read(context.Background())
	}))
	t.Cleanup(srv.Close)
	cfg := testConfig()
	cfg.BaseURL = srv.URL
	cfg.Timeout = 100 * time.Millisecond
	c := startClient(t, cfg)
	receive(t, c.Ready())
	if _, err := c.Heartbeat(context.Background(), nil, Harness{}); !errors.Is(err, context.DeadlineExceeded) {
		t.Fatalf("timeout error = %v", err)
	}
	a := receive(t, first)
	close(release)
	result, err := c.Heartbeat(context.Background(), nil, Harness{})
	if err != nil {
		t.Fatal(err)
	}
	b := receive(t, second)
	if a.ID == b.ID {
		t.Fatal("heartbeat replayed")
	}
	sameJSON(t, result, []byte(`{"status":"READY","firewall":null}`))
}

func TestMissingPongReconnects(t *testing.T) {
	var connections atomic.Int32
	reconnected := make(chan struct{}, 1)
	srv := httptest.NewServer(http.HandlerFunc(func(w http.ResponseWriter, r *http.Request) {
		n := connections.Add(1)
		conn, err := websocket.Accept(w, r, &websocket.AcceptOptions{OnPingReceived: func(context.Context, []byte) bool { return n != 1 }})
		if err != nil {
			return
		}
		defer conn.CloseNow()
		if _, ok := welcomeHub(t, conn, []string{"control.v1"}); !ok {
			return
		}
		if n == 2 {
			reconnected <- struct{}{}
		}
		conn.Read(context.Background())
	}))
	t.Cleanup(srv.Close)
	cfg := testConfig()
	cfg.BaseURL = srv.URL
	cfg.Timeout = 100 * time.Millisecond
	startClient(t, cfg)
	receive(t, reconnected)
}

func TestHandshakeFailureBackoff(t *testing.T) {
	attempts := make(chan time.Time, 4)
	var count atomic.Int32
	srv := httptest.NewServer(http.HandlerFunc(func(w http.ResponseWriter, r *http.Request) {
		attempts <- time.Now()
		if count.Add(1) < 4 {
			w.WriteHeader(http.StatusServiceUnavailable)
			return
		}
		conn, err := websocket.Accept(w, r, nil)
		if err != nil {
			return
		}
		defer conn.CloseNow()
		if _, ok := welcomeHub(t, conn, []string{"control.v1"}); !ok {
			return
		}
		conn.Read(context.Background())
	}))
	t.Cleanup(srv.Close)
	cfg := testConfig()
	cfg.BaseURL = srv.URL
	cfg.BackoffMin = 20 * time.Millisecond
	cfg.BackoffMax = 80 * time.Millisecond
	c := startClient(t, cfg)
	previous := receive(t, attempts)
	for _, minimum := range []time.Duration{16 * time.Millisecond, 32 * time.Millisecond, 64 * time.Millisecond} {
		next := receive(t, attempts)
		if next.Sub(previous) < minimum {
			t.Fatalf("retry delay %s < %s", next.Sub(previous), minimum)
		}
		previous = next
	}
	receive(t, c.Ready())
}

func TestTimerHeartbeatConsumesWelcomeNotification(t *testing.T) {
	wrote := make(chan struct{}, 1)
	srv := httptest.NewServer(http.HandlerFunc(func(w http.ResponseWriter, r *http.Request) {
		conn, err := websocket.Accept(w, r, nil)
		if err != nil {
			return
		}
		defer conn.CloseNow()
		if _, ok := welcomeHub(t, conn, []string{"control.v1"}); !ok {
			return
		}
		wrote <- struct{}{}
		beat, ok := readHub(t, conn)
		if !ok {
			return
		}
		if !writeHub(t, conn, "heartbeat.result", &beat.ID, map[string]any{"status": nil, "firewall": nil}) {
			return
		}
		conn.Read(context.Background())
	}))
	t.Cleanup(srv.Close)
	cfg := testConfig()
	cfg.BaseURL = srv.URL
	c := startClient(t, cfg)
	receive(t, wrote)
	// Wait on the client's state without consuming its Ready notification.
	ctx, cancel := context.WithTimeout(context.Background(), time.Second)
	defer cancel()
	tick := time.NewTicker(time.Millisecond)
	defer tick.Stop()
	for !c.Connected() {
		select {
		case <-tick.C:
		case <-ctx.Done():
			t.Fatal("welcome not processed")
		}
	}
	if _, err := c.Heartbeat(ctx, nil, Harness{}); err != nil {
		t.Fatal(err)
	}
	select {
	case <-c.Ready():
		t.Fatal("welcome would cause a duplicate heartbeat")
	default:
	}
}

func TestUnsupportedVersionStopsControl(t *testing.T) {
	closed := make(chan websocket.StatusCode, 1)
	var attempts atomic.Int32
	srv := httptest.NewServer(http.HandlerFunc(func(w http.ResponseWriter, r *http.Request) {
		attempts.Add(1)
		conn, err := websocket.Accept(w, r, nil)
		if err != nil {
			return
		}
		defer conn.CloseNow()
		hello, ok := readHub(t, conn)
		if !ok {
			return
		}
		e, _ := newEnvelope("welcome", &hello.ID, map[string]any{})
		e.V = 2
		data, _ := json.Marshal(e)
		if !writeRaw(t, conn, websocket.MessageBinary, append(make([]byte, 5), data...)) {
			return
		}
		reply, ok := readHub(t, conn)
		if !ok {
			return
		}
		var payload struct{ Code string }
		_ = json.Unmarshal(reply.Payload, &payload)
		if reply.Type != "error" || reply.Re == nil || *reply.Re != e.ID || payload.Code != "unsupported_version" {
			t.Error("missing correlated version refusal")
		}
		_, _, err = conn.Read(context.Background())
		closed <- websocket.CloseStatus(err)
	}))
	t.Cleanup(srv.Close)
	cfg := testConfig()
	cfg.BaseURL = srv.URL
	c, err := New(cfg)
	if err != nil {
		t.Fatal(err)
	}
	ctx, cancel := context.WithCancel(context.Background())
	defer cancel()
	done := make(chan error, 1)
	go func() { done <- c.Run(ctx) }()
	var failure *protocolError
	if err := receive(t, done); !errors.As(err, &failure) || failure.code != "unsupported_version" {
		t.Fatalf("version failure=%v", err)
	}
	if code := receive(t, closed); code != 1002 {
		t.Fatalf("version close=%d", code)
	}
	if c.Connected() || attempts.Load() != 1 {
		t.Fatal("incompatible control remained active")
	}
}
