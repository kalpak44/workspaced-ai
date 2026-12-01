package control

import (
	"context"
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
	"github.com/kalpak44/workspaced-ai/apps/supervisor/internal/secrets"
)

func secretWelcome(t *testing.T, conn *websocket.Conn, features []string) bool {
	t.Helper()
	hello, ok := readHub(t, conn)
	if !ok {
		return false
	}
	var p struct{ Capabilities []string }
	_ = json.Unmarshal(hello.Payload, &p)
	if !slices.Contains(p.Capabilities, "secrets.v1") {
		t.Error("secrets.v1 not announced")
	}
	return writeHub(t, conn, "welcome", &hello.ID, map[string]any{
		"serverTime": time.Now().UTC().Format(time.RFC3339Nano), "heartbeatSeconds": 30, "features": features,
	})
}

func secretCommand(t *testing.T, conn *websocket.Conn, typ string, payload any) envelope {
	t.Helper()
	e, err := newEnvelope(typ, nil, payload)
	if err != nil {
		t.Fatal(err)
	}
	data, _ := json.Marshal(e)
	if !writeRaw(t, conn, websocket.MessageBinary, append(make([]byte, 5), data...)) {
		return envelope{}
	}
	reply, ok := readHub(t, conn)
	if !ok {
		return envelope{}
	}
	if reply.Re == nil || *reply.Re != e.ID {
		t.Error("uncorrelated secret reply")
	}
	return reply
}

func TestSecretsDurableControlRoundTrip(t *testing.T) {
	ctx := context.Background()
	dir := t.TempDir()
	store := secrets.New(dir)
	done := make(chan struct{}, 1)
	srv := httptest.NewServer(http.HandlerFunc(func(w http.ResponseWriter, r *http.Request) {
		conn, err := websocket.Accept(w, r, nil)
		if err != nil {
			return
		}
		defer conn.CloseNow()
		if !secretWelcome(t, conn, []string{"control.v1", "state.v1", "secrets.v1"}) {
			return
		}
		// Even an empty migration can release the backend password after this reply.
		first := secretCommand(t, conn, "secrets.list", map[string]any{})
		password, err := os.ReadFile(filepath.Join(dir, "harness-password"))
		if first.Type != "secrets.list.result" || string(first.Payload) != `{"names":[]}` || err != nil || string(password) != "private-harness-password" {
			t.Error("migration verified before the legacy password was saved", err)
			return
		}
		for range 2 {
			reply := secretCommand(t, conn, "secrets.put", map[string]string{"name": "TOKEN", "value": "secret-utf8-é"})
			if reply.Type != "ack" {
				t.Error("put not acknowledged")
				return
			}
			names, err := secrets.New(dir).List(ctx)
			if err != nil || len(names) != 1 || names[0].Name != "TOKEN" {
				t.Error("ack sent before persistence", err)
				return
			}
		}
		reply := secretCommand(t, conn, "secrets.list", map[string]any{})
		if reply.Type != "secrets.list.result" || strings.Contains(string(reply.Payload), "secret-utf8") || strings.Contains(string(reply.Payload), "private-harness-password") {
			t.Error("list reply is incorrect or contains a value")
			return
		}
		var result struct{ Names []secrets.Name }
		_ = json.Unmarshal(reply.Payload, &result)
		if len(result.Names) != 1 || len(result.Names[0].SHA256) != 64 {
			t.Error("list did not contain hashes")
			return
		}
		for range 2 {
			if reply := secretCommand(t, conn, "secrets.delete", map[string]string{"name": "TOKEN"}); reply.Type != "ack" {
				t.Error("delete not acknowledged")
				return
			}
		}
		reply = secretCommand(t, conn, "secrets.list", map[string]any{})
		if reply.Type != "secrets.list.result" || string(reply.Payload) != `{"names":[]}` {
			t.Error("empty list must be an array")
			return
		}
		done <- struct{}{}
		conn.Read(ctx)
	}))
	t.Cleanup(srv.Close)
	cfg := testConfig()
	cfg.ApplyDesired = func(context.Context, DesiredState) error { return nil }
	cfg.BaseURL, cfg.Secrets = srv.URL, store
	cfg.LegacyPassword = "private-harness-password"
	client := startClient(t, cfg)
	receive(t, done)
	if !client.SecretsEnabled() {
		t.Fatal("negotiated feature unavailable")
	}
}

func TestSecretsRequireNegotiatedDependency(t *testing.T) {
	for _, features := range [][]string{{"control.v1"}, {"control.v1", "secrets.v1"}, {"control.v1", "state.v1"}} {
		t.Run(strings.Join(features, "+"), func(t *testing.T) {
			dir := t.TempDir()
			done := make(chan struct{}, 1)
			srv := httptest.NewServer(http.HandlerFunc(func(w http.ResponseWriter, r *http.Request) {
				conn, err := websocket.Accept(w, r, nil)
				if err != nil {
					return
				}
				defer conn.CloseNow()
				if !secretWelcome(t, conn, features) {
					return
				}
				for _, typ := range []string{"secrets.put", "secrets.delete", "secrets.list"} {
					reply := secretCommand(t, conn, typ, map[string]string{"name": "KEY", "value": "never-stored"})
					if reply.Type != "error" || !strings.Contains(string(reply.Payload), "capability_required") {
						t.Error("unnegotiated secret operation accepted")
						return
					}
				}
				done <- struct{}{}
				conn.Read(context.Background())
			}))
			t.Cleanup(srv.Close)
			cfg := testConfig()
			cfg.ApplyDesired = func(context.Context, DesiredState) error { return nil }
			cfg.BaseURL, cfg.Secrets = srv.URL, secrets.New(dir)
			client := startClient(t, cfg)
			receive(t, done)
			files, err := os.ReadDir(dir)
			if err != nil || len(files) != 0 || client.SecretsEnabled() {
				t.Fatal("unnegotiated feature touched local state", err)
			}
		})
	}
}

func TestSecretsRefuseStorageFailureAndInvalidPayload(t *testing.T) {
	dir := t.TempDir()
	if err := os.Mkdir(filepath.Join(dir, "secrets.json"), 0700); err != nil {
		t.Fatal(err)
	}
	done := make(chan struct{}, 1)
	srv := httptest.NewServer(http.HandlerFunc(func(w http.ResponseWriter, r *http.Request) {
		conn, err := websocket.Accept(w, r, nil)
		if err != nil {
			return
		}
		defer conn.CloseNow()
		if !secretWelcome(t, conn, []string{"control.v1", "state.v1", "secrets.v1"}) {
			return
		}
		for _, name := range []string{"KEY", "OPENCODE_PASSWORD"} {
			reply := secretCommand(t, conn, "secrets.put", map[string]string{"name": name, "value": "never-echo-this-value"})
			code := "apply_failed"
			if name != "KEY" {
				code = "invalid_payload"
			}
			if reply.Type != "error" || !strings.Contains(string(reply.Payload), code) || strings.Contains(string(reply.Payload), "never-echo") {
				t.Error("failed write incorrectly acknowledged or leaked a value")
				return
			}
		}
		done <- struct{}{}
		conn.Read(context.Background())
	}))
	t.Cleanup(srv.Close)
	cfg := testConfig()
	cfg.ApplyDesired = func(context.Context, DesiredState) error { return nil }
	cfg.BaseURL, cfg.Secrets = srv.URL, secrets.New(dir)
	startClient(t, cfg)
	receive(t, done)
}

func TestSecretsPayloadValidation(t *testing.T) {
	for _, payload := range []map[string]any{
		{"name": "KEY"}, {"name": "KEY", "value": nil}, {"name": "KEY", "value": 3},
		{"name": "KEY", "value": "nul\x00value"}, {"name": "OPENCODE_FUTURE", "value": "x"},
		{"name": "KEY", "value": strings.Repeat("é", 32769)},
	} {
		e, _ := newEnvelope("secrets.put", nil, payload)
		data, _ := json.Marshal(e)
		if _, err := decodeEnvelope(data); err == nil {
			t.Error("invalid secrets.put accepted")
		}
	}
	id, _ := newID()
	for _, typ := range []string{"secrets.put", "secrets.delete", "secrets.list"} {
		e, _ := newEnvelope(typ, &id, map[string]string{"name": "KEY", "value": "x"})
		data, _ := json.Marshal(e)
		if _, err := decodeEnvelope(data); err == nil {
			t.Errorf("correlated command accepted: %s", typ)
		}
	}
}

func TestSecretsPasswordFailurePreventsMigrationReply(t *testing.T) {
	dir := t.TempDir()
	if err := os.Mkdir(filepath.Join(dir, "harness-password"), 0700); err != nil {
		t.Fatal(err)
	}
	done := make(chan struct{}, 1)
	srv := httptest.NewServer(http.HandlerFunc(func(w http.ResponseWriter, r *http.Request) {
		conn, err := websocket.Accept(w, r, nil)
		if err != nil {
			return
		}
		defer conn.CloseNow()
		if !secretWelcome(t, conn, []string{"control.v1", "state.v1", "secrets.v1"}) {
			return
		}
		request, err := newEnvelope("secrets.list", nil, map[string]any{})
		if err != nil {
			t.Error(err)
			return
		}
		data, _ := json.Marshal(request)
		ctx, cancel := context.WithTimeout(context.Background(), time.Second)
		defer cancel()
		// The client may close before the queued migration request reaches it.
		_ = conn.Write(ctx, websocket.MessageBinary, append(make([]byte, 5), data...))
		if _, _, err := conn.Read(ctx); err == nil {
			t.Error("password persistence failure produced a migration reply")
		}
		done <- struct{}{}
	}))
	defer srv.Close()
	cfg := testConfig()
	cfg.ApplyDesired = func(context.Context, DesiredState) error { return nil }
	cfg.BaseURL, cfg.Secrets, cfg.LegacyPassword = srv.URL, secrets.New(dir), "legacy-password"
	c, err := New(cfg)
	if err != nil {
		t.Fatal(err)
	}
	ctx, cancel := context.WithTimeout(context.Background(), 5*time.Second)
	defer cancel()
	negotiated, _, err := c.connect(ctx)
	if err == nil || negotiated || c.Connected() || c.SecretsEnabled() {
		t.Fatal("password persistence failure enabled secret migration")
	}
	receive(t, done)
}
