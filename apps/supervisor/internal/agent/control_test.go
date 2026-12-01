package agent

import (
	"context"
	"crypto/ed25519"
	"encoding/base64"
	"encoding/hex"
	"encoding/json"
	"net/http"
	"net/http/httptest"
	"os"
	"path/filepath"
	"strconv"
	"strings"
	"sync/atomic"
	"testing"
	"time"

	"github.com/coder/websocket"
	"github.com/kalpak44/workspaced-ai/apps/supervisor/internal/control"
)

func TestGoldenSignedControlHandshake(t *testing.T) {
	data, err := os.ReadFile("../../../../docs/agent-protocol-vectors.json")
	if err != nil {
		t.Fatal(err)
	}
	var vectors struct {
		Handshake struct {
			PrivateSeedHex, PublicKeyHex, PublicKeyBase64, VMID, Timestamp, Nonce, Method, Path, BodyHex, BodySha256,
			Canonical, SignatureBase64, SignatureHeader string
			Headers map[string]string
		}
	}
	if err := json.Unmarshal(data, &vectors); err != nil {
		t.Fatal(err)
	}
	v := vectors.Handshake
	seed, err := hex.DecodeString(v.PrivateSeedHex)
	if err != nil {
		t.Fatal(err)
	}
	key := ed25519.NewKeyFromSeed(seed)
	pub := key.Public().(ed25519.PublicKey)
	if hex.EncodeToString(pub) != v.PublicKeyHex || base64.StdEncoding.EncodeToString(pub) != v.PublicKeyBase64 {
		t.Fatal("golden public key differs")
	}
	ts, err := strconv.ParseInt(v.Timestamp, 10, 64)
	if err != nil {
		t.Fatal(err)
	}
	body, err := hex.DecodeString(v.BodyHex)
	if err != nil {
		t.Fatal(err)
	}
	canonical := SignMessage(v.Method, v.Path, ts, body) + "\n" + v.Nonce
	sig := base64.StdEncoding.EncodeToString(ed25519.Sign(key, []byte(canonical)))
	if canonical != v.Canonical || sig != v.SignatureBase64 || v.Nonce+":"+sig != v.SignatureHeader {
		t.Fatal("golden signature differs")
	}
	if !strings.Contains(canonical, "\n"+v.BodySha256+"\n") {
		t.Fatal("golden body hash differs")
	}
	c := &Client{VMID: v.VMID, Key: key, Now: func() time.Time { return time.Unix(ts, 0) }}
	seen := map[string]bool{}
	for range 3 {
		h := c.SignHeaders(v.Method, v.Path)
		nonce, encoded, ok := strings.Cut(h.Get("X-Agent-Signature-V2"), ":")
		if !ok || len(nonce) < 26 || len(nonce) > 64 || strings.Trim(nonce, "ABCDEFGHIJKLMNOPQRSTUVWXYZabcdefghijklmnopqrstuvwxyz0123456789_-") != "" || seen[nonce] {
			t.Fatal("invalid or reused nonce")
		}
		seen[nonce] = true
		actual, err := base64.StdEncoding.DecodeString(encoded)
		if err != nil || !ed25519.Verify(pub, []byte(SignMessage(v.Method, v.Path, ts, nil)+"\n"+nonce), actual) {
			t.Fatal("SignHeaders signature differs")
		}
		for name, want := range v.Headers {
			if name != "X-Agent-Signature-V2" && h.Get(name) != want {
				t.Errorf("%s differs", name)
			}
		}
	}
}

type controlMessage struct {
	V       int             `json:"v"`
	ID      string          `json:"id"`
	Type    string          `json:"type"`
	TS      string          `json:"ts"`
	Re      *string         `json:"re"`
	Payload json.RawMessage `json:"payload"`
}

func readControl(t *testing.T, conn *websocket.Conn) (controlMessage, bool) {
	t.Helper()
	ctx, cancel := context.WithTimeout(context.Background(), 5*time.Second)
	defer cancel()
	typ, data, err := conn.Read(ctx)
	if err != nil {
		t.Error(err)
		return controlMessage{}, false
	}
	if typ != websocket.MessageBinary || len(data) < 5 || string(data[:5]) != "\x00\x00\x00\x00\x00" {
		t.Error("invalid control frame")
		return controlMessage{}, false
	}
	var e controlMessage
	if err := json.Unmarshal(data[5:], &e); err != nil {
		t.Error(err)
		return e, false
	}
	return e, true
}

func replyControl(t *testing.T, conn *websocket.Conn, request controlMessage, typ string, payload any) bool {
	t.Helper()
	body, err := json.Marshal(payload)
	if err != nil {
		t.Error(err)
		return false
	}
	e := controlMessage{1, "01KBDYKGM00000000000000004", typ, time.Now().UTC().Format(time.RFC3339Nano), &request.ID, body}
	if typ == "welcome" {
		e.ID = "01KBDYKGM00000000000000003"
	}
	data, _ := json.Marshal(e)
	ctx, cancel := context.WithTimeout(context.Background(), time.Second)
	defer cancel()
	if err := conn.Write(ctx, websocket.MessageBinary, append(make([]byte, 5), data...)); err != nil {
		t.Error(err)
		return false
	}
	return true
}

func awaitControl[T any](t *testing.T, ch <-chan T) T {
	t.Helper()
	select {
	case v := <-ch:
		return v
	case <-time.After(5 * time.Second):
		t.Fatal("timed out waiting for control hub")
	}
	var zero T
	return zero
}

func TestControlHeartbeatUsesReportAndAppliesReplyOrFallsBack(t *testing.T) {
	for _, mode := range []string{"RESTARTING", "PROVISIONING", "absent", "timeout", "down"} {
		t.Run(mode, func(t *testing.T) {
			h, _ := newHub(t, http.StatusNoContent)
			key := ed25519.NewKeyFromSeed(make([]byte, 32))
			h.pub = key.Public().(ed25519.PublicKey)
			var beats atomic.Int32
			closed := make(chan struct{}, 1)
			reports := make(chan []byte, 2)
			srv := httptest.NewServer(http.HandlerFunc(func(w http.ResponseWriter, r *http.Request) {
				if r.URL.Path != "/api/v1/agent/connect" {
					h.ServeHTTP(w, r)
					return
				}
				h.mu.Lock()
				valid := h.verify(r, nil)
				h.mu.Unlock()
				if !valid {
					w.WriteHeader(401)
					return
				}
				if r.Method != http.MethodGet || r.Header.Get("User-Agent") != testUA {
					t.Error("invalid handshake method or user agent")
				}
				conn, err := websocket.Accept(w, r, nil)
				if err != nil {
					return
				}
				defer conn.CloseNow()
				hello, ok := readControl(t, conn)
				if !ok {
					return
				}
				features := []string{"control.v1"}
				if mode == "absent" {
					features = []string{}
				}
				if !replyControl(t, conn, hello, "welcome", map[string]any{"serverTime": time.Now().UTC().Format(time.RFC3339Nano), "heartbeatSeconds": 30, "features": features}) {
					return
				}
				if mode == "absent" {
					conn.Read(context.Background())
					closed <- struct{}{}
					return
				}
				beat, ok := readControl(t, conn)
				if !ok {
					return
				}
				beats.Add(1)
				reports <- beat.Payload
				if mode != "timeout" {
					if !replyControl(t, conn, beat, "heartbeat.result", map[string]any{"status": mode, "firewall": []FirewallRule{{Protocol: "tcp", Port: "8080", SourceIPs: []string{"0.0.0.0/0"}}}}) {
						return
					}
				}
				// No second heartbeat or ack is expected for this interval.
				_, data, err := conn.Read(context.Background())
				if err == nil {
					t.Errorf("extra application message: %x", data)
				}
			}))
			t.Cleanup(srv.Close)
			d := newFakeDocker(t)
			c := &Client{BaseURL: srv.URL + "/api/v1", VMID: testVM, Key: key, HTTP: &http.Client{Timeout: time.Second}, UserAgent: testUA, Now: time.Now}
			s := &Supervisor{Docker: d, HealthURL: d.healthURL, HTTP: c.HTTP, Version: "test-1", StateDir: t.TempDir(),
				BackoffMin: time.Millisecond, BackoffMax: time.Millisecond, HealthTimeout: time.Second, HealthPoll: time.Millisecond,
				FirewallFile: filepath.Join(t.TempDir(), "rules.nft"), FirewallConfig: testFirewallConfig(t),
				FirewallCommand: func(...string) ([]byte, error) { return []byte("confirmed table"), nil }}
			s.MemInfo = filepath.Join(t.TempDir(), "meminfo")
			if err := os.WriteFile(s.MemInfo, []byte("MemTotal: 4096 kB\nMemAvailable: 1024 kB\n"), 0600); err != nil {
				t.Fatal(err)
			}
			log := discardLog()
			s.bringUp(context.Background(), c, log, false)
			connection, err := control.New(control.Config{BaseURL: c.BaseURL, Sign: c.SignHeaders, UserAgent: testUA, Version: s.Version,
				Log: log, Timeout: 100 * time.Millisecond, BackoffMin: time.Second,
				ApplyDesired: func(ctx context.Context, document control.DesiredState) error {
					return s.applyDesired(ctx, c, document, log)
				}})
			if err != nil {
				t.Fatal(err)
			}
			if mode != "down" {
				ctx, cancel := context.WithCancel(context.Background())
				done := make(chan error, 1)
				go func() { done <- connection.Run(ctx) }()
				t.Cleanup(func() {
					cancel()
					if err := awaitControl(t, done); err != nil {
						t.Error(err)
					}
				})
				if mode == "absent" {
					awaitControl(t, closed)
				} else {
					awaitControl(t, connection.Ready())
				}
			}
			s.heartbeatOnce(context.Background(), c, connection, log)
			wantPost, wantControl := 1, int32(0)
			if mode == "RESTARTING" || mode == "PROVISIONING" {
				wantPost, wantControl = 0, 1
			}
			if mode == "timeout" {
				wantControl = 1
			}
			if n := h.count("heartbeat"); n != wantPost {
				t.Errorf("POST beats=%d want %d", n, wantPost)
			}
			if n := beats.Load(); n != wantControl {
				t.Errorf("control beats=%d want %d", n, wantControl)
			}
			if wantControl != 0 {
				var p struct {
					ObservedRevision int64
					ClockOffsetMs    int64
					Harness          struct {
						Running, Healthy bool
						ImageID          *string
					}
					Memory     Memory
					Supervisor struct{ Installed string }
				}
				if err := json.Unmarshal(awaitControl(t, reports), &p); err != nil {
					t.Fatal(err)
				}
				if p.ObservedRevision != 0 || !p.Harness.Running || !p.Harness.Healthy || p.Harness.ImageID == nil || p.Memory.TotalBytes != 4096*1024 || p.Supervisor.Installed != "test-1" {
					t.Fatalf("report=%+v", p)
				}
			}
			if wantPost == 0 {
				if h.count("ready") != 2 {
					t.Error("result status not applied")
				}
				if mode == "RESTARTING" && d.count("create") != 2 {
					t.Error("result did not recreate harness")
				}
				text, err := os.ReadFile(s.FirewallFile)
				if err != nil || !strings.Contains(string(text), "tcp dport 8080 accept") || s.firewallReport.State != "applied" {
					t.Fatal("result firewall not applied")
				}
			} else {
				h.mu.Lock()
				var p struct{ Memory Memory }
				err := json.Unmarshal(h.heartbeatBody, &p)
				h.mu.Unlock()
				if err != nil || p.Memory.TotalBytes != 4096*1024 {
					t.Fatal("POST fallback lost report")
				}
			}
			h.check()
		})
	}
}

func TestRunNegotiatesAndReportsImmediately(t *testing.T) {
	h, _ := newHub(t, http.StatusNoContent)
	applied := make(chan struct{}, 1)
	srv := httptest.NewServer(http.HandlerFunc(func(w http.ResponseWriter, r *http.Request) {
		if r.URL.Path != "/api/v1/agent/connect" {
			h.ServeHTTP(w, r)
			if r.URL.Path == "/api/v1/agent/ready" && h.count("ready") == 2 {
				applied <- struct{}{}
			}
			return
		}
		h.mu.Lock()
		valid := h.verify(r, nil)
		h.mu.Unlock()
		if !valid {
			w.WriteHeader(401)
			return
		}
		conn, err := websocket.Accept(w, r, nil)
		if err != nil {
			return
		}
		defer conn.CloseNow()
		hello, ok := readControl(t, conn)
		if !ok {
			return
		}
		if !replyControl(t, conn, hello, "welcome", map[string]any{"serverTime": time.Now().UTC().Format(time.RFC3339Nano), "heartbeatSeconds": 30, "features": []string{"control.v1"}}) {
			return
		}
		beat, ok := readControl(t, conn)
		if !ok {
			return
		}
		if !replyControl(t, conn, beat, "heartbeat.result", map[string]any{"status": "PROVISIONING", "firewall": nil}) {
			return
		}
		conn.Read(context.Background())
	}))
	t.Cleanup(srv.Close)
	f := newFixture(t, srv.URL, true)
	stop := f.startWith(t, newFakeDocker(t), func(s *Supervisor) { s.ControlOff = false; s.Version = "test-1"; s.Heartbeat = time.Hour })
	awaitControl(t, applied)
	stop()
	if h.count("heartbeat") != 0 {
		t.Fatal("POST sent despite negotiated control")
	}
	h.check()
}

func TestControlOffNeverDials(t *testing.T) {
	var dials atomic.Int32
	srv := httptest.NewServer(http.HandlerFunc(func(w http.ResponseWriter, r *http.Request) { dials.Add(1); w.WriteHeader(500) }))
	defer srv.Close()
	s := &Supervisor{ControlOff: true}
	client, done := s.startControl(context.Background(), &Client{BaseURL: srv.URL}, discardLog())
	awaitControl(t, done)
	if client != nil || dials.Load() != 0 {
		t.Fatal("disabled control dialled hub")
	}
}
