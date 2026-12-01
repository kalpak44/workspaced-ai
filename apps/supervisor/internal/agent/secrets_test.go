package agent

import (
	"context"
	"crypto/ed25519"
	"encoding/hex"
	"encoding/json"
	"net/http"
	"net/http/httptest"
	"os"
	"path/filepath"
	"slices"
	"strings"
	"testing"
	"time"

	"github.com/coder/websocket"
	"github.com/kalpak44/workspaced-ai/apps/supervisor/internal/control"
	"github.com/kalpak44/workspaced-ai/apps/supervisor/internal/secrets"
)

func connectSecrets(t *testing.T, s *Supervisor, features []string) {
	t.Helper()
	srv := httptest.NewServer(http.HandlerFunc(func(w http.ResponseWriter, r *http.Request) {
		conn, err := websocket.Accept(w, r, nil)
		if err != nil {
			return
		}
		defer conn.CloseNow()
		hello, ok := readControl(t, conn)
		if !ok || !replyControl(t, conn, hello, "welcome", map[string]any{
			"serverTime": time.Now().UTC().Format(time.RFC3339Nano), "heartbeatSeconds": 30, "features": features,
		}) {
			return
		}
		conn.Read(context.Background())
	}))
	t.Cleanup(srv.Close)
	c, err := control.New(control.Config{BaseURL: srv.URL, Sign: func(string, string) http.Header { return http.Header{} },
		Log: discardLog(), ApplyDesired: func(context.Context, control.DesiredState) error { return nil }, Secrets: s.secrets, LegacyPassword: s.initialPassword(), Timeout: time.Second})
	if err != nil {
		t.Fatal(err)
	}
	s.control = c
	ctx, cancel := context.WithCancel(context.Background())
	done := make(chan error, 1)
	go func() { done <- c.Run(ctx) }()
	t.Cleanup(func() { cancel(); awaitControl(t, done) })
	c.WaitInitial(ctx)
	if !c.Connected() {
		t.Fatal("fake control did not connect")
	}
}

func TestSecretsHarnessRestartAndPasswordAdoption(t *testing.T) {
	ctx := context.Background()
	hub, srv := newHub(t, http.StatusNoContent)
	key := ed25519.NewKeyFromSeed(make([]byte, 32))
	hub.pub = key.Public().(ed25519.PublicKey)
	c := &Client{BaseURL: srv.URL + "/api/v1", VMID: testVM, Key: key, HTTP: &http.Client{Timeout: time.Second}, UserAgent: testUA, Now: time.Now}
	d := newFakeDocker(t)
	s := &Supervisor{StateDir: t.TempDir(), Docker: d, HTTP: c.HTTP, HealthURL: d.healthURL,
		BackoffMin: time.Millisecond, BackoffMax: time.Millisecond, HealthTimeout: time.Second, HealthPoll: time.Millisecond}
	s.secrets = secrets.New(s.StateDir)
	s.initialHarness = &hub.harness
	connectSecrets(t, s, []string{"control.v1", "state.v1", "secrets.v1"})
	if err := s.secrets.Put(ctx, "LOCAL_TOKEN", "first-local-value"); err != nil {
		t.Fatal(err)
	}
	if err := s.secrets.Put(ctx, testSecretName, "local-clash"); err != nil {
		t.Fatal(err)
	}
	s.bringUp(ctx, c, discardLog(), false)
	first := d.spec(0)
	if !slices.Contains(first.Env, "LOCAL_TOKEN=first-local-value") || !slices.Contains(first.Env, testSecretName+"="+testSecret) || !slices.Contains(first.Env, "OPENCODE_PASSWORD=pw-0") {
		t.Fatal("local secrets, backend precedence or legacy password adoption failed")
	}
	if s.harnessPassword() != "pw-0" {
		t.Fatal("tunnel authentication did not use adopted password")
	}
	if err := s.secrets.Put(ctx, "LOCAL_TOKEN", "second-local-value"); err != nil {
		t.Fatal(err)
	}
	if pending, err := s.secrets.RestartRequired(ctx); err != nil || !pending || d.count("create") != 1 {
		t.Fatal("secret write did not remain pending without recreating harness", err)
	}
	if !slices.Contains(d.spec(0).Env, "LOCAL_TOKEN=first-local-value") {
		t.Fatal("secret write changed running environment")
	}
	// Simulate completed migration: /agent/harness no longer supplies the password.
	hub.mu.Lock()
	delete(hub.harness.Environment, "OPENCODE_SERVER_PASSWORD")
	hub.mu.Unlock()
	s.bringUp(ctx, c, discardLog(), true)
	if !slices.Contains(d.spec(1).Env, "LOCAL_TOKEN=second-local-value") || !slices.Contains(d.spec(1).Env, "OPENCODE_PASSWORD=pw-0") {
		t.Fatal("restart did not merge secrets and reuse persisted password")
	}
	if pending, err := s.secrets.RestartRequired(ctx); err != nil || pending {
		t.Fatal("successful restart did not apply snapshot", err)
	}
	if first.Labels[configLabel] == d.spec(1).Labels[configLabel] {
		t.Fatal("local secret change did not change ConfigHash")
	}
	hub.check()
}

func TestSecretsUnnegotiatedHarnessUnchanged(t *testing.T) {
	s := &Supervisor{StateDir: t.TempDir()}
	s.secrets = secrets.New(s.StateDir)
	connectSecrets(t, s, []string{"control.v1"})
	h := defaultHarness()
	before := ConfigHash(h)
	version, err := s.prepareSecrets(context.Background(), &h)
	files, readErr := os.ReadDir(s.StateDir)
	if err != nil || readErr != nil || version != "" || before != ConfigHash(h) || len(files) != 0 {
		t.Fatal("unnegotiated secrets changed legacy harness or local state", err, readErr)
	}
}

func TestSecretsNegotiatedBeforeFirstHarnessStart(t *testing.T) {
	for _, mode := range []string{"generate", "reuse", "adopt"} {
		t.Run(mode, func(t *testing.T) {
			hub, _ := newHub(t, http.StatusNoContent)
			if mode != "adopt" {
				delete(hub.harness.Environment, "OPENCODE_SERVER_PASSWORD")
			}
			ready := make(chan struct{}, 1)
			srv := httptest.NewServer(http.HandlerFunc(func(w http.ResponseWriter, r *http.Request) {
				if r.URL.Path != "/api/v1/agent/connect" {
					hub.ServeHTTP(w, r)
					if r.URL.Path == "/api/v1/agent/ready" {
						ready <- struct{}{}
					}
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
				var p struct{ Capabilities []string }
				_ = json.Unmarshal(hello.Payload, &p)
				if !slices.Contains(p.Capabilities, "secrets.v1") {
					t.Error("supervisor did not announce secrets")
				}
				// Simulate a backend removing its password immediately after hello.
				hub.mu.Lock()
				delete(hub.harness.Environment, "OPENCODE_SERVER_PASSWORD")
				hub.mu.Unlock()
				if !replyControl(t, conn, hello, "welcome", map[string]any{
					"serverTime": time.Now().UTC().Format(time.RFC3339Nano), "heartbeatSeconds": 30,
					"features": []string{"control.v1", "state.v1", "secrets.v1"},
				}) {
					return
				}
				state := controlMessage{V: 1, ID: "01KBDYKGM00000000000000005", Type: "state.desired", TS: time.Now().UTC().Format(time.RFC3339Nano)}
				state.Payload, _ = json.Marshal(control.DesiredState{Revision: 1, Harness: control.DesiredHarness{Image: testImage, Environment: map[string]string{}}, Tasks: control.TaskPolicy{Enabled: true}})
				data, _ := json.Marshal(state)
				if err := conn.Write(context.Background(), websocket.MessageBinary, append(make([]byte, 5), data...)); err != nil {
					t.Error(err)
					return
				}
				for {
					message, ok := readControl(t, conn)
					if !ok {
						return
					}
					if message.Type == "state.applied" {
						var result struct{ Result string }
						_ = json.Unmarshal(message.Payload, &result)
						if result.Result != "ok" {
							t.Error("initial desired state failed")
						}
						ready <- struct{}{}
						conn.Read(context.Background())
						return
					}
				}
			}))
			t.Cleanup(srv.Close)
			f := newFixture(t, srv.URL, true)
			if mode == "reuse" {
				if _, err := secrets.New(f.stateDir).Password(context.Background(), "already-local-password"); err != nil {
					t.Fatal(err)
				}
			}
			d := newFakeDocker(t)
			stop := f.startWith(t, d, func(s *Supervisor) { s.ControlOff = false; s.Heartbeat = time.Hour })
			awaitControl(t, ready)
			stop()
			password, err := os.ReadFile(filepath.Join(f.stateDir, "harness-password"))
			if err != nil || !slices.Contains(d.spec(0).Env, "OPENCODE_PASSWORD="+string(password)) {
				t.Fatal("first harness did not receive a persisted password", err)
			}
			if mode == "reuse" && string(password) != "already-local-password" {
				t.Fatal("stored password was changed on boot")
			}
			if mode == "adopt" && string(password) != "pw-0" {
				t.Fatal("password was not retained before announcing migration support")
			}
			if mode == "generate" {
				bytes, err := hex.DecodeString(string(password))
				if err != nil || len(bytes) != 32 {
					t.Fatal("generated password is not 32 bytes")
				}
			}
			if strings.Contains(f.logs.String(), string(password)) {
				t.Fatal("password reached supervisor logs")
			}
			hub.check()
		})
	}
}

func TestDesiredRestartAppliesLocalSecretsAndRetainsPendingChanges(t *testing.T) {
	ctx := context.Background()
	s, c, d, document := desiredFixture(t)
	s.secrets = secrets.New(s.StateDir)
	initial := defaultHarness()
	s.initialHarness = &initial
	connectSecrets(t, s, []string{"control.v1", "state.v1", "secrets.v1"})
	if err := s.secrets.Put(ctx, "LOCAL_TOKEN", "first"); err != nil {
		t.Fatal(err)
	}
	if err := s.applyDesired(ctx, c, document, discardLog()); err != nil {
		t.Fatal(err)
	}
	if !slices.Contains(d.spec(0).Env, "LOCAL_TOKEN=first") || !slices.Contains(d.spec(0).Env, "OPENCODE_PASSWORD=pw-0") {
		t.Fatal("desired harness did not receive local secrets and password")
	}
	if pending, err := s.secrets.RestartRequired(ctx); err != nil || pending {
		t.Fatal("applied desired snapshot still pending", err)
	}
	if err := s.secrets.Put(ctx, "LOCAL_TOKEN", "second"); err != nil {
		t.Fatal(err)
	}
	if err := s.applyDesired(ctx, c, document, discardLog()); err != nil {
		t.Fatal(err)
	}
	if pending, err := s.secrets.RestartRequired(ctx); err != nil || !pending || d.count("create") != 1 {
		t.Fatal("secret write did not wait for restart", err)
	}
	document.Revision++
	document.Harness.RestartGeneration++
	if err := s.applyDesired(ctx, c, document, discardLog()); err != nil {
		t.Fatal(err)
	}
	if !slices.Contains(d.spec(1).Env, "LOCAL_TOKEN=second") || s.harnessPassword() != "pw-0" {
		t.Fatal("desired restart lost local credentials")
	}
	if pending, err := s.secrets.RestartRequired(ctx); err != nil || pending {
		t.Fatal("desired restart did not apply pending secrets", err)
	}
}
