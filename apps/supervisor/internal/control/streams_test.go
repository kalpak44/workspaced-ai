package control

import (
	"bytes"
	"context"
	"encoding/binary"
	"encoding/json"
	"io"
	"log/slog"
	"math"
	"net/http"
	"net/http/httptest"
	"slices"
	"strings"
	"testing"
	"time"

	"github.com/coder/websocket"
	"github.com/kalpak44/workspaced-ai/apps/supervisor/internal/tunnel"
)

type streamHub struct {
	t      *testing.T
	conn   *websocket.Conn
	frames chan frame
	errors chan error
	done   chan struct{}
}

func startStreamHub(t *testing.T, harness http.Handler, features []string, configure func(*Config)) (*streamHub, *Client) {
	t.Helper()
	local := httptest.NewServer(harness)
	t.Cleanup(local.Close)
	cfg := testConfig()
	cfg.Ping = time.Hour
	proxy, err := tunnel.NewProxy(local.URL, func() string { return "local-password" }, cfg.Log)
	if err != nil {
		t.Fatal(err)
	}
	cfg.Streams = &StreamConfig{Proxy: proxy}
	if configure != nil {
		configure(&cfg)
	}
	connected := make(chan *streamHub, 1)
	srv := httptest.NewServer(http.HandlerFunc(func(w http.ResponseWriter, r *http.Request) {
		conn, err := websocket.Accept(w, r, nil)
		if err != nil {
			t.Error(err)
			return
		}
		defer conn.CloseNow()
		conn.SetReadLimit(maxControl + 5)
		hello, ok := readHub(t, conn)
		if !ok {
			return
		}
		var p struct {
			Capabilities []string `json:"capabilities"`
		}
		_ = json.Unmarshal(hello.Payload, &p)
		if !slices.Contains(p.Capabilities, "streams.v1") {
			t.Error("streams.v1 was not announced")
		}
		if !writeHub(t, conn, "welcome", &hello.ID, map[string]any{
			"serverTime": time.Now().UTC().Format(time.RFC3339Nano), "heartbeatSeconds": 30, "features": features,
		}) {
			return
		}
		h := &streamHub{t: t, conn: conn, frames: make(chan frame, 512), errors: make(chan error, 1), done: make(chan struct{})}
		connected <- h
		defer close(h.done)
		for {
			typ, data, err := conn.Read(context.Background())
			if err != nil {
				h.errors <- err
				return
			}
			if typ != websocket.MessageBinary {
				t.Error("nonbinary stream frame")
				return
			}
			f, err := decodeFrame(data)
			if err != nil {
				t.Error(err)
				return
			}
			select {
			case h.frames <- f:
			case <-r.Context().Done():
				return
			}
		}
	}))
	t.Cleanup(srv.Close)
	cfg.BaseURL = srv.URL + "/api/v1"
	client := startClient(t, cfg)
	h := receive(t, connected)
	t.Cleanup(func() { h.conn.CloseNow(); receive(t, h.done) })
	return h, client
}

func (h *streamHub) send(typ byte, id uint32, v any) {
	h.t.Helper()
	var payload []byte
	switch value := v.(type) {
	case []byte:
		payload = value
	case uint32:
		payload = make([]byte, 4)
		binary.BigEndian.PutUint32(payload, value)
	default:
		payload, _ = json.Marshal(value)
	}
	data, err := encodeFrame(frame{typ: typ, stream: id, payload: payload})
	if err != nil {
		h.t.Fatal(err)
	}
	writeRaw(h.t, h.conn, websocket.MessageBinary, data)
}

func (h *streamHub) open(id uint32, kind, method, path string, headers http.Header) {
	h.t.Helper()
	if headers == nil {
		headers = http.Header{}
	}
	h.send(1, id, streamHead{Kind: kind, Method: method, Path: path, Headers: headers})
}

func (h *streamHub) close(id uint32, code int) {
	h.t.Helper()
	h.send(3, id, map[string]any{"code": code, "reason": ""})
}

func (h *streamHub) next() frame {
	h.t.Helper()
	select {
	case f := <-h.frames:
		return f
	case err := <-h.errors:
		h.t.Fatalf("control closed: %v", err)
	case <-time.After(5 * time.Second):
		h.t.Fatal("timed out waiting for stream frame")
	}
	return frame{}
}

func (h *streamHub) nextType(typ byte, id uint32) frame {
	h.t.Helper()
	for {
		f := h.next()
		if f.typ == 4 && typ != 4 {
			continue
		}
		if f.typ != typ || f.stream != id {
			h.t.Fatalf("got type %d stream %d, want type %d stream %d: %s", f.typ, f.stream, typ, id, f.payload)
		}
		return f
	}
}

func (h *streamHub) response(id uint32) (map[string]any, string) {
	h.t.Helper()
	f := h.nextType(1, id)
	var head map[string]any
	if err := json.Unmarshal(f.payload, &head); err != nil {
		h.t.Fatal(err)
	}
	var body strings.Builder
	for {
		f = h.next()
		if f.typ == 4 {
			continue
		}
		if f.stream != id {
			h.t.Fatalf("unexpected stream %d", f.stream)
		}
		if f.typ == 3 {
			assertStreamClose(h.t, f, 0)
			break
		}
		if f.typ != 2 {
			h.t.Fatalf("unexpected response frame %d", f.typ)
		}
		body.Write(f.payload)
		h.send(4, id, uint32(len(f.payload)))
	}
	return head, body.String()
}

func assertStreamClose(t *testing.T, f frame, code int) {
	t.Helper()
	var close streamClose
	if f.typ != 3 || json.Unmarshal(f.payload, &close) != nil || close.Code == nil || *close.Code != code {
		t.Fatalf("got frame %d %s, want CLOSE %d", f.typ, f.payload, code)
	}
}

func TestStreamsHTTPUsesExistingProxy(t *testing.T) {
	requests := make(chan string, 2)
	h, _ := startStreamHub(t, http.HandlerFunc(func(w http.ResponseWriter, r *http.Request) {
		user, password, ok := r.BasicAuth()
		if !ok || user != "opencode" || password != "local-password" {
			t.Error("local basic auth missing")
		}
		for _, name := range []string{"X-Agent-Token", "X-Agent-Vm", "X-Agent-Signature-V2", "Proxy-Authorization", "X-Hop"} {
			if r.Header.Get(name) != "" {
				t.Errorf("forwarded private header %s", name)
			}
		}
		body, _ := io.ReadAll(r.Body)
		requests <- r.URL.RequestURI() + ":" + string(body)
		w.Header().Set("Location", "https://must-not-follow.invalid/")
		w.Header().Set("Connection", "X-Response-Hop")
		w.Header().Set("X-Response-Hop", "drop")
		w.WriteHeader(http.StatusTemporaryRedirect)
		_, _ = io.WriteString(w, "redirect")
	}), []string{"control.v1", "streams.v1"}, nil)
	h.open(2, "http", "POST", "//elsewhere.invalid/api?secret=hidden", http.Header{
		"Authorization": {"Bearer private"}, "X-Agent-Token": {"gateway-secret"}, "X-Agent-Vm": {"vm"},
		"X-Agent-Signature-V2": {"signature"}, "Proxy-Authorization": {"proxy-secret"},
		"Connection": {"X-Hop"}, "X-Hop": {"drop"},
	})
	h.send(2, 2, []byte("request body"))
	h.close(2, 0)
	head, body := h.response(2)
	if head["status"] != float64(307) || body != "redirect" {
		t.Fatalf("response %v %q", head, body)
	}
	if got := receive(t, requests); got != "//elsewhere.invalid/api?secret=hidden:request body" {
		t.Fatal(got)
	}
	headers := head["headers"].(map[string]any)
	if _, ok := headers["X-Response-Hop"]; ok {
		t.Error("forwarded response hop header")
	}
	// The completed request has released its slot and another request uses the same connection.
	h.open(4, "http", "GET", "/next", nil)
	h.close(4, 0)
	h.response(4)
}

func TestStreamsSSEDoesNotBufferAndCancelReachesHarness(t *testing.T) {
	cancelled := make(chan struct{})
	h, _ := startStreamHub(t, http.HandlerFunc(func(w http.ResponseWriter, r *http.Request) {
		w.Header().Set("Content-Type", "text/event-stream")
		_, _ = io.WriteString(w, "data: first\n\n")
		w.(http.Flusher).Flush()
		<-r.Context().Done()
		close(cancelled)
	}), []string{"control.v1", "streams.v1"}, nil)
	h.open(2, "http", "GET", "/events", nil)
	h.close(2, 0)
	h.nextType(1, 2)
	data := h.nextType(2, 2)
	if string(data.payload) != "data: first\n\n" {
		t.Fatalf("SSE data %q", data.payload)
	}
	h.close(2, 1)
	receive(t, cancelled)
}

func TestStreamsFlowControlDoesNotBlockControlOrOtherStreams(t *testing.T) {
	h, _ := startStreamHub(t, http.HandlerFunc(func(w http.ResponseWriter, r *http.Request) {
		if r.URL.Path == "/large" {
			_, _ = w.Write(bytes.Repeat([]byte("x"), initialCredit+32768))
			return
		}
		_, _ = io.WriteString(w, "small")
	}), []string{"control.v1", "streams.v1"}, nil)
	h.open(2, "http", "GET", "/large", nil)
	h.close(2, 0)
	h.nextType(1, 2)
	received := 0
	for received < initialCredit {
		f := h.nextType(2, 2)
		received += len(f.payload)
	}
	if received != initialCredit {
		t.Fatalf("exceeded initial credit: %d", received)
	}
	h.open(4, "http", "GET", "/small", nil)
	h.close(4, 0)
	head, body := h.response(4)
	if head["status"] != float64(200) || body != "small" {
		t.Fatal(head, body)
	}
	e, _ := newEnvelope("unknown.stream.test", nil, map[string]any{})
	payload, _ := json.Marshal(e)
	h.send(0, 0, payload)
	control := h.nextType(0, 0)
	reply, err := decodeEnvelope(control.payload)
	if err != nil || reply.Type != "error" || reply.Re == nil || *reply.Re != e.ID {
		t.Fatalf("control reply %v %v", reply, err)
	}
	h.send(4, 2, uint32(32768))
	remainder := 0
	for {
		f := h.next()
		if f.typ == 3 {
			assertStreamClose(t, f, 0)
			break
		}
		if f.stream != 2 || f.typ != 2 {
			t.Fatalf("unexpected frame %+v", f)
		}
		remainder += len(f.payload)
	}
	if remainder != 32768 {
		t.Fatalf("remaining body %d", remainder)
	}
}

func TestStreamsWebSocketFragmentsMessagesAndSubprotocol(t *testing.T) {
	h, _ := startStreamHub(t, http.HandlerFunc(func(w http.ResponseWriter, r *http.Request) {
		user, password, _ := r.BasicAuth()
		if user != "opencode" || password != "local-password" {
			t.Error("WS local auth missing")
		}
		conn, err := websocket.Accept(w, r, &websocket.AcceptOptions{Subprotocols: []string{"pty.v1"}})
		if err != nil {
			t.Error(err)
			return
		}
		defer conn.CloseNow()
		conn.SetReadLimit(maxStreamMessage)
		for range 3 {
			typ, data, err := conn.Read(r.Context())
			if err != nil {
				return
			}
			if err := conn.Write(r.Context(), typ, data); err != nil {
				return
			}
		}
		conn.Close(websocket.StatusNormalClosure, "finished")
	}), []string{"control.v1", "streams.v1"}, nil)
	h.open(2, "ws", "GET", "/terminal", http.Header{"Sec-WebSocket-Protocol": {"other, pty.v1"}})
	f := h.nextType(1, 2)
	var head map[string]any
	_ = json.Unmarshal(f.payload, &head)
	if head["protocol"] != "pty.v1" || head["kind"] != "ws" {
		t.Fatal(head)
	}
	// A UTF-8 rune split across fragments is validated only after reassembly.
	h.send(2, 2, []byte{1, 0, 0xe2})
	h.send(2, 2, []byte{1, 1, 0x82, 0xac})
	if data := h.nextType(2, 2).payload; !bytes.Equal(data, []byte{1, 1, 0xe2, 0x82, 0xac}) {
		t.Fatalf("text %v", data)
	}
	// Empty binary messages retain their opcode and end flag.
	h.send(2, 2, []byte{2, 1})
	if data := h.nextType(2, 2).payload; !bytes.Equal(data, []byte{2, 1}) {
		t.Fatalf("empty %v", data)
	}
	// Message size exceeds both frame size and initial credit in either direction.
	data := bytes.Repeat([]byte{7}, initialCredit+123)
	available := initialCredit - 9
	sent := 0
	for sent < len(data) {
		n := min(32766, len(data)-sent, available-2)
		if n <= 0 {
			credit := h.nextType(4, 2)
			available += int(binary.BigEndian.Uint32(credit.payload))
			continue
		}
		fragment := append([]byte{2, 0}, data[sent:sent+n]...)
		if sent+n == len(data) {
			fragment[1] = 1
		}
		h.send(2, 2, fragment)
		available -= len(fragment)
		sent += n
	}
	var echoed []byte
	for {
		f = h.next()
		if f.typ == 4 {
			continue
		}
		if f.typ != 2 || f.payload[0] != 2 {
			t.Fatalf("WS frame %+v", f)
		}
		echoed = append(echoed, f.payload[2:]...)
		h.send(4, 2, uint32(len(f.payload)))
		if f.payload[1] == 1 {
			break
		}
	}
	if !bytes.Equal(echoed, data) {
		t.Fatalf("echo length %d", len(echoed))
	}
	assertStreamClose(t, h.nextType(3, 2), 1000)
}

func TestStreamsRejectWithoutNegotiation(t *testing.T) {
	h, _ := startStreamHub(t, http.NotFoundHandler(), []string{"control.v1"}, nil)
	h.open(2, "http", "GET", "/", nil)
	err := receive(t, h.errors)
	if websocket.CloseStatus(err) != websocket.StatusProtocolError {
		t.Fatalf("close %v", err)
	}
}

func TestStreamsInvalidOperationsAreIsolated(t *testing.T) {
	tests := []struct {
		name string
		send func(*streamHub)
		code int
	}{
		{"odd id", func(h *streamHub) { h.open(3, "http", "GET", "/", nil) }, 3},
		{"unopened data", func(h *streamHub) { h.send(2, 8, []byte("x")) }, 3},
		{"zero window", func(h *streamHub) { h.open(2, "http", "GET", "/", nil); h.send(4, 2, uint32(0)) }, 5},
		{"overflow window", func(h *streamHub) { h.open(2, "http", "GET", "/", nil); h.send(4, 2, uint32(math.MaxUint32)) }, 5},
		{"duplicate open", func(h *streamHub) { h.open(2, "http", "GET", "/", nil); h.open(2, "http", "GET", "/", nil) }, 3},
		{"missing close code", func(h *streamHub) { h.open(2, "http", "GET", "/", nil); h.send(3, 2, map[string]any{"reason": ""}) }, 3},
		{"data after half close", func(h *streamHub) { h.open(2, "http", "GET", "/", nil); h.close(2, 0); h.send(2, 2, []byte("x")) }, 3},
		{"receive overflow", func(h *streamHub) {
			h.open(2, "ws", "GET", "/", nil)
			for range 9 {
				data := bytes.Repeat([]byte("x"), 32768)
				data[0] = 2
				data[1] = 0
				h.send(2, 2, data)
			}
		}, 5},
	}
	for _, tt := range tests {
		t.Run(tt.name, func(t *testing.T) {
			h, _ := startStreamHub(t, http.HandlerFunc(func(w http.ResponseWriter, r *http.Request) { <-r.Context().Done() }), []string{"control.v1", "streams.v1"}, nil)
			tt.send(h)
			for {
				f := h.next()
				if f.typ == 3 {
					assertStreamClose(t, f, tt.code)
					break
				}
			}
			e, _ := newEnvelope("still.alive", nil, map[string]any{})
			body, _ := json.Marshal(e)
			h.send(0, 0, body)
			h.nextType(0, 0)
		})
	}
}

func TestStreamsBoundConcurrentStreamsAndTimeout(t *testing.T) {
	h, _ := startStreamHub(t, http.NotFoundHandler(), []string{"control.v1", "streams.v1"}, func(cfg *Config) {
		cfg.Streams.Max = 1
		cfg.Streams.Timeout = 100 * time.Millisecond
	})
	h.open(2, "http", "GET", "/", nil)
	h.open(4, "http", "GET", "/", nil)
	f := h.nextType(3, 4)
	assertStreamClose(t, f, 2)
	var close streamClose
	_ = json.Unmarshal(f.payload, &close)
	if close.Status == nil || *close.Status != 503 {
		t.Fatalf("capacity close %s", f.payload)
	}
	assertStreamClose(t, h.nextType(3, 2), 4)
}

func TestStreamsDisconnectCancelsAllHarnessCalls(t *testing.T) {
	started := make(chan struct{}, 2)
	ended := make(chan struct{}, 2)
	h, _ := startStreamHub(t, http.HandlerFunc(func(w http.ResponseWriter, r *http.Request) {
		started <- struct{}{}
		<-r.Context().Done()
		ended <- struct{}{}
	}), []string{"control.v1", "streams.v1"}, nil)
	for _, id := range []uint32{2, 4} {
		h.open(id, "http", "GET", "/", nil)
		h.close(id, 0)
	}
	receive(t, started)
	receive(t, started)
	h.conn.CloseNow()
	receive(t, ended)
	receive(t, ended)
}

func TestStreamsOpeningFailuresAndMalformedWebSockets(t *testing.T) {
	tests := []struct {
		name      string
		payload   []byte
		closeCode int
	}{
		{"opcode", []byte{3, 1}, 3},
		{"flags", []byte{1, 2}, 3},
		{"short data", []byte{1}, 3},
		{"invalid text", []byte{1, 1, 0xff}, 3},
	}
	for _, tt := range tests {
		t.Run(tt.name, func(t *testing.T) {
			h, _ := startStreamHub(t, http.HandlerFunc(func(w http.ResponseWriter, r *http.Request) {
				conn, err := websocket.Accept(w, r, nil)
				if err != nil {
					return
				}
				defer conn.CloseNow()
				_, _, _ = conn.Read(r.Context())
			}), []string{"control.v1", "streams.v1"}, nil)
			h.open(2, "ws", "GET", "/", nil)
			h.nextType(1, 2)
			h.send(2, 2, tt.payload)
			assertStreamClose(t, h.nextType(3, 2), tt.closeCode)
		})
	}
	t.Run("handshake refusal", func(t *testing.T) {
		h, _ := startStreamHub(t, http.HandlerFunc(func(w http.ResponseWriter, r *http.Request) { w.WriteHeader(403) }), []string{"control.v1", "streams.v1"}, nil)
		h.open(2, "ws", "GET", "/", nil)
		f := h.nextType(3, 2)
		assertStreamClose(t, f, 2)
		var close streamClose
		_ = json.Unmarshal(f.payload, &close)
		if close.Status == nil || *close.Status != 403 {
			t.Fatalf("refusal %s", f.payload)
		}
	})
	t.Run("HTTP error is response", func(t *testing.T) {
		h, _ := startStreamHub(t, http.NotFoundHandler(), []string{"control.v1", "streams.v1"}, nil)
		h.open(2, "http", "GET", "/", nil)
		h.close(2, 0)
		head, _ := h.response(2)
		if head["status"] != float64(404) {
			t.Fatal(head)
		}
	})
}

func TestStreamsConcurrentDownloadAndTerminal(t *testing.T) {
	const downloadSize = 100 << 20
	smallStarted := make(chan struct{}, 98)
	releaseSmall := make(chan struct{})
	h, _ := startStreamHub(t, http.HandlerFunc(func(w http.ResponseWriter, r *http.Request) {
		switch r.URL.Path {
		case "/download":
			_, _ = io.CopyN(w, zeroReader{}, downloadSize)
		case "/terminal":
			conn, err := websocket.Accept(w, r, nil)
			if err != nil {
				return
			}
			defer conn.CloseNow()
			for {
				typ, data, err := conn.Read(r.Context())
				if err != nil {
					return
				}
				if err := conn.Write(r.Context(), typ, data); err != nil {
					return
				}
			}
		default:
			smallStarted <- struct{}{}
			select {
			case <-releaseSmall:
			case <-r.Context().Done():
				return
			}
			_, _ = io.WriteString(w, "ok")
		}
	}), []string{"control.v1", "streams.v1"}, nil)
	h.open(2, "http", "GET", "/download", nil)
	h.close(2, 0)
	h.open(4, "ws", "GET", "/terminal", nil)
	for id := uint32(6); id <= 200; id += 2 {
		h.open(id, "http", "GET", "/small", nil)
		h.close(id, 0)
	}
	for range 98 {
		receive(t, smallStarted)
	}
	downloadBytes := 0
	terminalOpen := false
	for downloadBytes < initialCredit || !terminalOpen {
		f := h.next()
		if f.stream == 4 && f.typ == 1 {
			terminalOpen = true
			continue
		}
		if f.stream == 2 && f.typ == 2 {
			downloadBytes += len(f.payload)
		}
	}
	h.send(2, 4, []byte{1, 1, 'p', 'i', 'n', 'g'})
	for {
		f := h.next()
		if f.stream == 2 && f.typ == 2 {
			t.Fatal("download exceeded receive credit")
		}
		if f.stream == 4 && f.typ == 2 {
			if !bytes.Equal(f.payload, []byte{1, 1, 'p', 'i', 'n', 'g'}) {
				t.Fatalf("terminal echo %v", f.payload)
			}
			break
		}
	}
	close(releaseSmall)
	h.send(4, 2, uint32(initialCredit))
	completed := 0
	for completed < 99 {
		f := h.next()
		switch f.typ {
		case 2:
			if f.stream == 2 {
				downloadBytes += len(f.payload)
			}
			h.send(4, f.stream, uint32(len(f.payload)))
		case 3:
			assertStreamClose(t, f, 0)
			completed++
		}
	}
	if downloadBytes != downloadSize {
		t.Fatalf("download size %d, want %d", downloadBytes, downloadSize)
	}
	h.close(4, 1000)
	assertStreamClose(t, h.nextType(3, 4), 1000)
}

type zeroReader struct{}

func (zeroReader) Read(p []byte) (int, error) { clear(p); return len(p), nil }

func TestStreamsRejectMalformedHeads(t *testing.T) {
	tests := []string{
		`{"kind":"http","method":"GET","path":"/","headers":{"X":[null]}}`,
		`{"kind":"http","method":"GET","path":"/","headers":{"X":null}}`,
		`{"kind":"http","method":"GET","path":"/","headers":null}`,
		`{"kind":"http","method":"GET","path":"/","headers":{},"kind":"ws"}`,
		`{"kind":"http","method":"GET /bad","path":"/","headers":{}}`,
		`{"kind":"ws","method":"POST","path":"/","headers":{}}`,
		`{"kind":"http","method":"GET","path":"/#fragment","headers":{}}`,
	}
	for _, head := range tests {
		t.Run(head, func(t *testing.T) {
			h, _ := startStreamHub(t, http.NotFoundHandler(), []string{"control.v1", "streams.v1"}, nil)
			h.send(1, 2, []byte(head))
			assertStreamClose(t, h.nextType(3, 2), 3)
		})
	}
}

func TestStreamsEarlyResponseKeepsRequestHalfOpen(t *testing.T) {
	h, _ := startStreamHub(t, http.HandlerFunc(func(w http.ResponseWriter, r *http.Request) {
		if err := http.NewResponseController(w).EnableFullDuplex(); err != nil {
			t.Error(err)
			return
		}
		w.WriteHeader(http.StatusAccepted)
		_, _ = io.WriteString(w, "early")
		w.(http.Flusher).Flush()
	}), []string{"control.v1", "streams.v1"}, nil)
	h.open(2, "http", "POST", "/", nil)
	h.send(2, 2, []byte("first"))
	head, body := h.response(2)
	if head["status"] != float64(202) || body != "early" {
		t.Fatal(head, body)
	}
	// The response half has ended. The hub can still send a larger request and its end.
	available := initialCredit - 5
	sent := 0
	for sent < 2*initialCredit {
		n := min(32768, 2*initialCredit-sent, available)
		if n == 0 {
			f := h.nextType(4, 2)
			available += int(binary.BigEndian.Uint32(f.payload))
			continue
		}
		h.send(2, 2, bytes.Repeat([]byte("x"), n))
		available -= n
		sent += n
	}
	h.close(2, 0)
	// A late completion WINDOW and CLOSE are ignored, and CONTROL still works.
	h.send(4, 2, uint32(1))
	h.close(2, 0)
	e, _ := newEnvelope("after.half.close", nil, map[string]any{})
	payload, _ := json.Marshal(e)
	h.send(0, 0, payload)
	h.nextType(0, 0)
}

func TestStreamsInvalidHarnessResponseIsIsolated(t *testing.T) {
	for _, scenario := range []string{"large head", "invalid status"} {
		t.Run(scenario, func(t *testing.T) {
			h, _ := startStreamHub(t, http.HandlerFunc(func(w http.ResponseWriter, r *http.Request) {
				if r.URL.Path == "/invalid" {
					if scenario == "large head" {
						w.Header().Set("X-Large", strings.Repeat("x", 65536))
					} else {
						w.WriteHeader(600)
					}
				}
				_, _ = io.WriteString(w, "ok")
			}), []string{"control.v1", "streams.v1"}, nil)
			h.open(2, "http", "GET", "/invalid", nil)
			h.close(2, 0)
			f := h.nextType(3, 2)
			assertStreamClose(t, f, 2)
			var close streamClose
			_ = json.Unmarshal(f.payload, &close)
			if close.Status == nil || *close.Status != http.StatusBadGateway {
				t.Fatalf("invalid response head close %s", f.payload)
			}
			h.open(4, "http", "GET", "/next", nil)
			h.close(4, 0)
			head, body := h.response(4)
			if head["status"] != float64(http.StatusOK) || body != "ok" {
				t.Fatal(head, body)
			}
		})
	}
}

func TestStreamsUploadReturnsCreditAsHarnessConsumes(t *testing.T) {
	body := bytes.Repeat([]byte("upload"), initialCredit)
	received := make(chan []byte, 1)
	h, _ := startStreamHub(t, http.HandlerFunc(func(w http.ResponseWriter, r *http.Request) {
		data, err := io.ReadAll(r.Body)
		if err != nil {
			t.Error(err)
		}
		received <- data
		w.WriteHeader(http.StatusNoContent)
	}), []string{"control.v1", "streams.v1"}, nil)
	h.open(2, "http", "POST", "/upload", nil)
	available := initialCredit
	for sent := 0; sent < len(body); {
		if available == 0 {
			f := h.nextType(4, 2)
			available += int(binary.BigEndian.Uint32(f.payload))
		}
		n := min(32768, available, len(body)-sent)
		h.send(2, 2, body[sent:sent+n])
		available -= n
		sent += n
	}
	h.close(2, 0)
	head, response := h.response(2)
	if head["status"] != float64(http.StatusNoContent) || response != "" {
		t.Fatal(head, response)
	}
	if got := receive(t, received); !bytes.Equal(got, body) {
		t.Fatalf("upload body length %d, want %d", len(got), len(body))
	}
}

func TestStreamsLogsOnlyProxyMetadata(t *testing.T) {
	var logs bytes.Buffer
	h, _ := startStreamHub(t, http.NotFoundHandler(), []string{"control.v1", "streams.v1"}, func(cfg *Config) {
		cfg.Streams.Proxy.Log = slog.New(slog.NewJSONHandler(&logs, nil))
	})
	h.open(2, "http", "GET", "/missing?token=private-query", http.Header{"Authorization": {"Bearer private-token"}})
	h.close(2, 0)
	h.response(2)
	var record map[string]any
	if err := json.Unmarshal(logs.Bytes(), &record); err != nil {
		t.Fatal(err)
	}
	for key := range record {
		if !slices.Contains([]string{"time", "level", "msg", "method", "path", "status", "duration"}, key) {
			t.Errorf("unexpected log field %s", key)
		}
	}
	if record["method"] != "GET" || record["path"] != "/missing" || record["status"] != float64(404) || record["duration"] == nil {
		t.Fatalf("proxy metadata %v", record)
	}
	if strings.Contains(logs.String(), "private") || strings.Contains(logs.String(), "local-password") {
		t.Fatal("private request contents reached stream logs")
	}
}

func TestStreamsWebSocketCloseWhileWaitingForCredit(t *testing.T) {
	h, _ := startStreamHub(t, http.HandlerFunc(func(w http.ResponseWriter, r *http.Request) {
		conn, err := websocket.Accept(w, r, nil)
		if err != nil {
			return
		}
		defer conn.CloseNow()
		if err := conn.Write(r.Context(), websocket.MessageBinary, bytes.Repeat([]byte("x"), 2*initialCredit)); err != nil {
			return
		}
		_, _, _ = conn.Read(r.Context())
	}), []string{"control.v1", "streams.v1"}, nil)
	h.open(2, "ws", "GET", "/terminal", nil)
	h.nextType(1, 2)
	// Each full fragment consumes 32 KiB including its opcode and flags.
	for received := 0; received < initialCredit; {
		f := h.nextType(2, 2)
		received += len(f.payload)
	}
	h.close(2, 1000)
	assertStreamClose(t, h.nextType(3, 2), 1000)
	// A control reply fences completion and detects DATA sent after the stream close.
	e, _ := newEnvelope("after.ws.close", nil, map[string]any{})
	payload, _ := json.Marshal(e)
	h.send(0, 0, payload)
	h.nextType(0, 0)
}
