package agent

import (
	"context"
	"crypto/ed25519"
	"crypto/sha256"
	"encoding/hex"
	"encoding/json"
	"errors"
	"net/http"
	"net/http/httptest"
	"os"
	"path/filepath"
	"reflect"
	"runtime"
	"slices"
	"strings"
	"testing"
	"time"

	"github.com/coder/websocket"
	"github.com/kalpak44/workspaced-ai/apps/supervisor/internal/control"
	"github.com/kalpak44/workspaced-ai/apps/supervisor/internal/update"
)

func desiredFixture(t *testing.T) (*Supervisor, *Client, *fakeDocker, control.DesiredState) {
	t.Helper()
	hub, srv := newHub(t, http.StatusNoContent)
	d := newFakeDocker(t)
	s := &Supervisor{StateDir: t.TempDir(), Docker: d, HTTP: srv.Client(), HealthURL: d.healthURL,
		HealthPoll: time.Millisecond, HealthTimeout: 200 * time.Millisecond,
		FirewallFile: filepath.Join(t.TempDir(), "rules.nft"), FirewallConfig: testFirewallConfig(t),
		FirewallCommand: func(...string) ([]byte, error) { return []byte("confirmed table"), nil }}
	key := ed25519.NewKeyFromSeed(make([]byte, 32))
	hub.pub = key.Public().(ed25519.PublicKey)
	c := &Client{BaseURL: srv.URL + "/api/v1", VMID: testVM, Key: key, UserAgent: testUA, HTTP: srv.Client(), Now: time.Now}
	doc := control.DesiredState{Revision: 1, Harness: control.DesiredHarness{Image: testImage, Environment: map[string]string{"USER_TIMEZONE": "Europe/Sofia"}},
		Firewall: &control.DesiredFirewall{Rules: []control.StateFirewallRule{}}, Tasks: control.TaskPolicy{Enabled: true}}
	return s, c, d, doc
}

func TestDesiredOrderingNoopAndHarnessChanges(t *testing.T) {
	s, c, d, doc := desiredFixture(t)
	log := discardLog()
	if err := s.ensure(context.Background(), defaultHarness(), false, log); err != nil {
		t.Fatal(err)
	}
	d.mu.Lock()
	d.calls = nil
	d.mu.Unlock()
	s.FirewallCommand = func(args ...string) ([]byte, error) {
		d.mu.Lock()
		d.record("firewall")
		d.mu.Unlock()
		return []byte("confirmed table"), nil
	}
	if err := s.applyDesired(context.Background(), c, doc, log); err != nil {
		t.Fatal(err)
	}
	d.mu.Lock()
	calls := slices.Clone(d.calls)
	d.mu.Unlock()
	if !reflect.DeepEqual(calls[:7], []string{"inspect", "pull", "image", "stop", "remove", "create", "start"}) || slices.Index(calls, "firewall") < 7 {
		t.Fatalf("ordering=%v", calls)
	}
	if !slices.Contains(d.spec(1).Env, testSecretName+"="+testSecret) || !slices.Contains(d.spec(1).Env, "USER_TIMEZONE=Europe/Sofia") {
		t.Fatal("desired environment lost credentials or overlay")
	}
	pulls, creates, firewalls := d.count("pull"), d.count("create"), d.count("firewall")
	if err := s.applyDesired(context.Background(), c, doc, log); err != nil {
		t.Fatal(err)
	}
	if d.count("pull") != pulls || d.count("create") != creates || d.count("firewall") != firewalls {
		t.Fatal("repeated successful document was not a no-op")
	}
	doc.Revision++
	doc.Tasks.Enabled = false
	if err := s.applyDesired(context.Background(), c, doc, log); err != nil {
		t.Fatal(err)
	}
	if d.count("create") != creates || s.DesiredTasksEnabled() {
		t.Fatal("policy-only change recreated harness or lost policy")
	}
	for _, change := range []string{"generation", "environment", "image"} {
		doc.Revision++
		switch change {
		case "generation":
			doc.Harness.RestartGeneration++
		case "environment":
			doc.Harness.Environment = map[string]string{"USER_TIMEZONE": "UTC"}
		case "image":
			doc.Harness.Image = "registry.example/harness:new"
		}
		if err := s.applyDesired(context.Background(), c, doc, log); err != nil {
			t.Fatal(err)
		}
		creates++
		if d.count("create") != creates {
			t.Fatalf("%s did not recreate harness", change)
		}
	}
}

func TestDesiredFailedPullPreservesOldHarnessAndRetries(t *testing.T) {
	s, c, d, doc := desiredFixture(t)
	log := discardLog()
	if err := s.applyDesired(context.Background(), c, doc, log); err != nil {
		t.Fatal(err)
	}
	old, _ := d.Inspect(context.Background(), harnessName)
	d.mu.Lock()
	d.pullError = errors.New("unavailable")
	d.mu.Unlock()
	doc.Revision++
	doc.Harness.RestartGeneration++
	if err := s.applyDesired(context.Background(), c, doc, log); err == nil {
		t.Fatal("failed pull accepted")
	}
	cur, _ := d.Inspect(context.Background(), harnessName)
	if cur.ID != old.ID || !cur.Running || s.observedRevision.Load() != 1 || d.count("stop") != 0 {
		t.Fatal("failed pull affected old harness or observed revision")
	}
	d.mu.Lock()
	d.pullError = nil
	d.mu.Unlock()
	if err := s.applyDesired(context.Background(), c, doc, log); err != nil {
		t.Fatal(err)
	}
	if s.observedRevision.Load() != 2 || d.count("create") != 2 {
		t.Fatal("same revision did not converge")
	}
}

func TestDesiredFirewallFailureRetriesWithoutSecondRestart(t *testing.T) {
	s, c, d, doc := desiredFixture(t)
	s.FirewallCommand = func(...string) ([]byte, error) { return nil, errors.New("nft failed") }
	if err := s.applyDesired(context.Background(), c, doc, discardLog()); err == nil {
		t.Fatal("failed firewall accepted")
	}
	if s.observedRevision.Load() != 0 || s.DesiredTasksEnabled() {
		t.Fatal("partial application advanced revision or task policy")
	}
	if _, err := os.Stat(filepath.Join(s.StateDir, "state-v1.json")); !os.IsNotExist(err) {
		t.Fatal("partial application persisted as successful")
	}
	s.FirewallCommand = func(...string) ([]byte, error) { return []byte("confirmed table"), nil }
	if err := s.applyDesired(context.Background(), c, doc, discardLog()); err != nil {
		t.Fatal(err)
	}
	if d.count("create") != 1 || s.observedRevision.Load() != 1 {
		t.Fatal("firewall retry restarted already-installed harness")
	}
}

func TestDesiredHealthFailureNeverAdvancesRevision(t *testing.T) {
	s, c, d, doc := desiredFixture(t)
	d.unhealthy = 1
	for range 2 {
		if err := s.applyDesired(context.Background(), c, doc, discardLog()); err == nil {
			t.Fatal("unhealthy harness accepted")
		}
		if s.observedRevision.Load() != 0 {
			t.Fatal("unhealthy harness advanced revision")
		}
	}
	d.mutate(func(cur *fakeContainer) { cur.answers = true })
	if err := s.applyDesired(context.Background(), c, doc, discardLog()); err != nil {
		t.Fatal(err)
	}
}

func TestDesiredPersistenceAndRevisionGuards(t *testing.T) {
	s, c, d, doc := desiredFixture(t)
	if err := s.applyDesired(context.Background(), c, doc, discardLog()); err != nil {
		t.Fatal(err)
	}
	path := filepath.Join(s.StateDir, "state-v1.json")
	info, err := os.Stat(path)
	if err != nil || info.Mode().Perm() != 0600 {
		t.Fatal("applied state not private", err)
	}
	data, _ := os.ReadFile(path)
	if strings.Contains(string(data), testSecret) {
		t.Fatal("credentials persisted in desired state")
	}
	restarted := &Supervisor{StateDir: s.StateDir, Docker: d, HTTP: s.HTTP, HealthURL: s.HealthURL, HealthTimeout: s.HealthTimeout, HealthPoll: s.HealthPoll,
		FirewallFile: s.FirewallFile, FirewallConfig: s.FirewallConfig, FirewallCommand: s.FirewallCommand}
	if err := restarted.loadDesired(); err != nil {
		t.Fatal(err)
	}
	if restarted.observedRevision.Load() != 1 || !restarted.DesiredTasksEnabled() {
		t.Fatal("restart lost applied state")
	}
	creates := d.count("create")
	if err := restarted.applyDesired(context.Background(), c, doc, discardLog()); err != nil {
		t.Fatal(err)
	}
	if d.count("create") != creates || restarted.harnessPassword() != "pw-0" {
		t.Fatal("restart recreated unchanged harness or lost tunnel password")
	}
	var report struct{ ObservedRevision int64 }
	if err := json.Unmarshal(restarted.report(discardLog()), &report); err != nil || report.ObservedRevision != 1 {
		t.Fatal("heartbeat lost persisted revision")
	}
	conflict := doc
	conflict.Tasks.Enabled = false
	if err := restarted.applyDesired(context.Background(), c, conflict, discardLog()); err == nil {
		t.Fatal("same revision accepted a different document")
	}
	older := doc
	older.Revision = 0
	if err := restarted.applyDesired(context.Background(), c, older, discardLog()); err != nil {
		t.Fatal(err)
	}
	if d.count("create") != creates || restarted.observedRevision.Load() != 1 {
		t.Fatal("older revision rolled state back")
	}
}

func TestStateNegotiationSuppressesHeartbeatCommands(t *testing.T) {
	s, c, d, doc := desiredFixture(t)
	if err := s.applyDesired(context.Background(), c, doc, discardLog()); err != nil {
		t.Fatal(err)
	}
	beatRead := make(chan controlMessage, 1)
	srv := httptest.NewServer(http.HandlerFunc(func(w http.ResponseWriter, r *http.Request) {
		conn, err := websocket.Accept(w, r, nil)
		if err != nil {
			return
		}
		defer conn.CloseNow()
		hello, ok := readControl(t, conn)
		if !ok {
			return
		}
		if !replyControl(t, conn, hello, "welcome", map[string]any{"serverTime": time.Now().UTC().Format(time.RFC3339Nano), "heartbeatSeconds": 30, "features": []string{"control.v1", "state.v1"}}) {
			return
		}
		beat, ok := readControl(t, conn)
		if !ok {
			return
		}
		if !replyControl(t, conn, beat, "heartbeat.result", map[string]any{"status": "RESTARTING", "firewall": []FirewallRule{{Protocol: "tcp", Port: "8080", SourceIPs: []string{"0.0.0.0/0"}}}}) {
			return
		}
		beatRead <- beat
		conn.Read(context.Background())
	}))
	t.Cleanup(srv.Close)
	connection, err := control.New(control.Config{BaseURL: srv.URL, Sign: c.SignHeaders, Log: discardLog(), ObservedRevision: s.observedRevision.Load,
		ApplyDesired: func(ctx context.Context, doc control.DesiredState) error {
			return s.applyDesired(ctx, c, doc, discardLog())
		}})
	if err != nil {
		t.Fatal(err)
	}
	ctx, cancel := context.WithCancel(context.Background())
	done := make(chan error, 1)
	go func() { done <- connection.Run(ctx) }()
	t.Cleanup(func() {
		cancel()
		if err := awaitControl(t, done); err != nil {
			t.Error(err)
		}
	})
	awaitControl(t, connection.Ready())
	s.heartbeatOnce(ctx, c, connection, discardLog())
	beat := awaitControl(t, beatRead)
	var report struct{ ObservedRevision int64 }
	_ = json.Unmarshal(beat.Payload, &report)
	if report.ObservedRevision != 1 || d.count("create") != 1 {
		t.Fatal("state heartbeat lost revision or obeyed legacy restart")
	}
	data, err := os.ReadFile(s.FirewallFile)
	if err != nil || strings.Contains(string(data), "8080") {
		t.Fatal("state heartbeat obeyed legacy firewall")
	}
}

func TestRunRestoresDesiredRevisionWithoutLegacyBootstrap(t *testing.T) {
	s, c, d, doc := desiredFixture(t)
	if err := s.applyDesired(context.Background(), c, doc, discardLog()); err != nil {
		t.Fatal(err)
	}
	helloRead := make(chan controlMessage, 1)
	applied := make(chan struct{})
	srv := httptest.NewServer(http.HandlerFunc(func(w http.ResponseWriter, r *http.Request) {
		if r.URL.Path == "/api/v1/agent/progress" {
			w.WriteHeader(http.StatusNoContent)
			return
		}
		if r.URL.Path != "/api/v1/agent/connect" {
			if r.URL.Path != "/api/v1/agent/harness" {
				t.Errorf("unexpected legacy request %s", r.URL.Path)
			}
			_ = json.NewEncoder(w).Encode(defaultHarness())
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
		helloRead <- hello
		if !replyControl(t, conn, hello, "welcome", map[string]any{"serverTime": time.Now().UTC().Format(time.RFC3339Nano), "heartbeatSeconds": 30, "features": []string{"control.v1", "state.v1"}}) {
			return
		}
		state := controlMessage{V: 1, ID: "01KBDYKGM00000000000000005", Type: "state.desired", TS: time.Now().UTC().Format(time.RFC3339Nano)}
		state.Payload, _ = json.Marshal(doc)
		data, _ := json.Marshal(state)
		if err := conn.Write(context.Background(), websocket.MessageBinary, append(make([]byte, 5), data...)); err != nil {
			t.Error(err)
			return
		}
		seenHeartbeat, seenApplied := false, false
		for !seenHeartbeat || !seenApplied {
			e, ok := readControl(t, conn)
			if !ok {
				return
			}
			switch e.Type {
			case "heartbeat":
				seenHeartbeat = true
				var report struct{ ObservedRevision int64 }
				_ = json.Unmarshal(e.Payload, &report)
				if report.ObservedRevision != 1 {
					t.Error("first heartbeat lost persisted revision")
				}
			case "state.applied":
				seenApplied = true
				var result struct{ Result string }
				_ = json.Unmarshal(e.Payload, &result)
				if result.Result != "ok" {
					t.Error("restored state did not apply")
				}
				if !replyControl(t, conn, e, "ack", map[string]any{}) {
					return
				}
			}
		}
		close(applied)
		conn.Read(context.Background())
	}))
	t.Cleanup(srv.Close)
	f := newFixture(t, srv.URL, false)
	f.stateDir = s.StateDir
	if err := os.WriteFile(filepath.Join(f.stateDir, "enrolled"), nil, 0600); err != nil {
		t.Fatal(err)
	}
	if err := os.WriteFile(filepath.Join(f.stateDir, "agent.key"), c.Key.Seed(), 0600); err != nil {
		t.Fatal(err)
	}
	readyFile := filepath.Join(t.TempDir(), "ready")
	stop := f.startWith(t, d, func(resumed *Supervisor) {
		resumed.ControlOff = false
		resumed.ReadyFile = readyFile
		resumed.Heartbeat = time.Hour
		resumed.FirewallFile, resumed.FirewallConfig, resumed.FirewallCommand = s.FirewallFile, s.FirewallConfig, s.FirewallCommand
	})
	hello := awaitControl(t, helloRead)
	var greeting struct{ ObservedRevision int64 }
	_ = json.Unmarshal(hello.Payload, &greeting)
	if greeting.ObservedRevision != 1 {
		t.Fatal("hello lost persisted revision")
	}
	awaitControl(t, applied)
	stop()
	if d.count("create") != 1 {
		t.Fatal("supervisor restart recreated unchanged harness")
	}
	if _, err := os.Stat(readyFile); err != nil {
		t.Fatal("resumed state did not report local readiness")
	}
}

func TestDesiredPersistenceFailureDoesNotAdvanceRevision(t *testing.T) {
	s, c, d, doc := desiredFixture(t)
	stateDir := s.StateDir
	s.StateDir = filepath.Join(stateDir, "missing")
	if err := s.applyDesired(context.Background(), c, doc, discardLog()); err == nil {
		t.Fatal("persistence failure accepted")
	}
	if s.observedRevision.Load() != 0 || s.DesiredTasksEnabled() {
		t.Fatal("persistence failure advanced revision or task policy")
	}
	s.StateDir = stateDir
	if err := s.applyDesired(context.Background(), c, doc, discardLog()); err != nil {
		t.Fatal(err)
	}
	if d.count("create") != 1 || s.observedRevision.Load() != 1 {
		t.Fatal("persistence retry recreated harness or failed to converge")
	}
}

func TestDesiredRejectsCorruptPersistedState(t *testing.T) {
	for _, data := range []string{`{`, `{"revision":1,"harness":{"image":"image"}}`} {
		s := &Supervisor{StateDir: t.TempDir()}
		if err := os.WriteFile(filepath.Join(s.StateDir, "state-v1.json"), []byte(data), 0600); err != nil {
			t.Fatal(err)
		}
		if err := s.loadDesired(); err == nil {
			t.Fatal("corrupt persisted state accepted")
		}
	}
}

func TestDesiredResumeVerifiesFirewallAndHealthBeforeSuccess(t *testing.T) {
	s, c, d, doc := desiredFixture(t)
	if err := s.applyDesired(context.Background(), c, doc, discardLog()); err != nil {
		t.Fatal(err)
	}
	restarted := &Supervisor{StateDir: s.StateDir, Docker: d, HTTP: s.HTTP, HealthURL: s.HealthURL, HealthTimeout: s.HealthTimeout, HealthPoll: s.HealthPoll,
		FirewallFile: s.FirewallFile, FirewallConfig: s.FirewallConfig,
		FirewallCommand: func(...string) ([]byte, error) { return nil, errors.New("nft failed") }}
	if err := restarted.loadDesired(); err != nil {
		t.Fatal(err)
	}
	if err := restarted.applyDesired(context.Background(), c, doc, discardLog()); err == nil {
		t.Fatal("resumed state succeeded without confirming firewall")
	}
	restarted.FirewallCommand = s.FirewallCommand
	d.mutate(func(cur *fakeContainer) { cur.answers = false })
	if err := restarted.applyDesired(context.Background(), c, doc, discardLog()); err == nil {
		t.Fatal("resumed state succeeded without confirming health")
	}
	d.mutate(func(cur *fakeContainer) { cur.answers = true })
	if err := restarted.applyDesired(context.Background(), c, doc, discardLog()); err != nil {
		t.Fatal(err)
	}
	if d.count("create") != 1 || d.count("pull") != 1 || restarted.firewallReport.State != "applied" {
		t.Fatal("resume recreated harness or failed to repair firewall")
	}
}

func TestDesiredStartRetryRestoresInstalledPassword(t *testing.T) {
	s, c, d, doc := desiredFixture(t)
	if err := s.applyDesired(context.Background(), c, doc, discardLog()); err != nil {
		t.Fatal(err)
	}
	hub, srv := newHub(t, http.StatusNoContent)
	hub.pub = c.Key.Public().(ed25519.PublicKey)
	hub.harness.Environment["OPENCODE_SERVER_PASSWORD"] = "rotated-password"
	c.BaseURL = srv.URL + "/api/v1"
	d.failStart = 1
	doc.Revision++
	doc.Harness.RestartGeneration++
	if err := s.applyDesired(context.Background(), c, doc, discardLog()); err == nil {
		t.Fatal("start failure accepted")
	}
	if s.observedRevision.Load() != 1 {
		t.Fatal("start failure advanced revision")
	}
	hub.mu.Lock()
	hub.harnessStatus = []int{http.StatusServiceUnavailable}
	hub.mu.Unlock()
	if err := s.applyDesired(context.Background(), c, doc, discardLog()); err != nil {
		t.Fatal(err)
	}
	if s.harnessPassword() != "rotated-password" || d.count("create") != 2 || s.observedRevision.Load() != 2 || hub.count("harness") != 1 {
		t.Fatal("retry lost installed tunnel credentials or recreated harness")
	}
}

func TestDesiredHealthResponseCannotConfirmExitedHarness(t *testing.T) {
	s, c, d, doc := desiredFixture(t)
	health := httptest.NewServer(http.HandlerFunc(func(w http.ResponseWriter, _ *http.Request) {
		d.mutate(func(cur *fakeContainer) { cur.running = false })
		w.WriteHeader(http.StatusOK)
	}))
	t.Cleanup(health.Close)
	s.HealthURL = health.URL
	if err := s.applyDesired(context.Background(), c, doc, discardLog()); err == nil {
		t.Fatal("exited harness was accepted after health response")
	}
	if s.observedRevision.Load() != 0 || s.firewallReport != nil {
		t.Fatal("exited harness advanced revision or applied firewall")
	}
}

// stagedRestartFixture serves an approved newer supervisor over TLS, as the control plane does.
func stagedRestartFixture(t *testing.T) (*Supervisor, *Client, *fakeDocker, control.DesiredState) {
	t.Helper()
	s, c, d, doc := desiredFixture(t)
	h, _ := newHub(t, http.StatusNoContent)
	h.pub = c.Key.Public().(ed25519.PublicKey)
	srv := httptest.NewTLSServer(h)
	t.Cleanup(srv.Close)
	c.BaseURL, c.HTTP = srv.URL+"/api/v1", srv.Client()
	if err := s.applyDesired(context.Background(), c, doc, discardLog()); err != nil {
		t.Fatal(err)
	}
	binary := []byte("new supervisor")
	sum := sha256.Sum256(binary)
	req := update.Request{Version: "new", SHA256: hex.EncodeToString(sum[:])}
	s.UpdateDir, s.Version = t.TempDir(), "old"
	if err := update.Save(filepath.Join(s.UpdateDir, "journal.json"), update.Journal{}); err != nil {
		t.Fatal(err)
	}
	if err := os.WriteFile(update.Binary(s.UpdateDir, req), binary, 0700); err != nil {
		t.Fatal(err)
	}
	h.mu.Lock()
	h.harness.Supervisor = &update.Release{Version: "new", Artifacts: map[string]update.Artifact{
		runtime.GOARCH: {URL: "https://releases.example/supervisor", SHA256: req.SHA256}}}
	h.mu.Unlock()
	doc.Revision++
	doc.Harness.RestartGeneration++
	return s, c, d, doc
}

func TestDesiredRestartStagesSupervisorAndLeavesHarnessToSuccessor(t *testing.T) {
	s, c, d, doc := stagedRestartFixture(t)
	ctx, cancel := context.WithCancel(context.Background())
	done := make(chan error, 1)
	go func() { done <- s.applyDesired(ctx, c, doc, discardLog()) }()
	request := filepath.Join(s.UpdateDir, "request.json")
	for deadline := time.Now().Add(5 * time.Second); ; time.Sleep(5 * time.Millisecond) {
		if _, err := os.Stat(request); err == nil {
			break
		}
		if time.Now().After(deadline) {
			t.Fatal("restart did not stage the approved supervisor")
		}
	}
	var staged update.Request
	if err := update.Load(request, &staged); err != nil || staged.Version != "new" || !staged.Restart {
		t.Fatalf("staged %+v: %v", staged, err)
	}
	// The launcher stops this process once it takes the request.
	cancel()
	if err := <-done; err == nil {
		t.Fatal("handed-over restart reported success")
	}
	cur, _ := d.Inspect(context.Background(), harnessName)
	if d.count("create") != 1 || d.count("stop") != 0 || !cur.Running || s.observedRevision.Load() != 1 {
		t.Fatal("old supervisor replaced the harness its successor should recreate")
	}
}

func TestDesiredRestartProceedsWhenNoLauncherTakesSupervisor(t *testing.T) {
	s, c, d, doc := stagedRestartFixture(t)
	defer func(previous time.Duration) { supervisorHandover = previous }(supervisorHandover)
	supervisorHandover = 10 * time.Millisecond
	if err := s.applyDesired(context.Background(), c, doc, discardLog()); err != nil {
		t.Fatal(err)
	}
	if d.count("create") != 2 || s.observedRevision.Load() != 2 {
		t.Fatal("an untaken supervisor update blocked the restart")
	}
}

func TestRunStagesApprovedSupervisorBeforeTouchingHarness(t *testing.T) {
	h, _ := newHub(t, http.StatusNoContent)
	// The hub negotiates desired state, so no legacy bring-up would ever stage the update.
	srv := httptest.NewTLSServer(http.HandlerFunc(func(w http.ResponseWriter, r *http.Request) {
		if r.URL.Path != "/api/v1/agent/connect" {
			h.ServeHTTP(w, r)
			return
		}
		conn, err := websocket.Accept(w, r, nil)
		if err != nil {
			return
		}
		defer conn.CloseNow()
		if hello, ok := readControl(t, conn); ok && replyControl(t, conn, hello, "welcome", map[string]any{"serverTime": time.Now().UTC().Format(time.RFC3339Nano), "heartbeatSeconds": 30, "features": []string{"control.v1", "state.v1"}}) {
			conn.Read(r.Context())
		}
	}))
	t.Cleanup(srv.Close)
	binary := []byte("new supervisor")
	sum := sha256.Sum256(binary)
	req := update.Request{Version: "new", SHA256: hex.EncodeToString(sum[:])}
	updateDir := t.TempDir()
	if err := update.Save(filepath.Join(updateDir, "journal.json"), update.Journal{}); err != nil {
		t.Fatal(err)
	}
	if err := os.WriteFile(update.Binary(updateDir, req), binary, 0700); err != nil {
		t.Fatal(err)
	}
	h.harness.Supervisor = &update.Release{Version: "new", Artifacts: map[string]update.Artifact{
		runtime.GOARCH: {URL: "https://releases.example/supervisor", SHA256: req.SHA256}}}
	d := newFakeDocker(t)
	stop := newFixture(t, srv.URL, true).startWith(t, d, func(s *Supervisor) {
		s.ControlOff, s.Heartbeat = false, time.Hour
		s.HTTP, s.UpdateDir, s.Version = srv.Client(), updateDir, "old"
	})
	defer stop()
	for deadline := time.Now().Add(5 * time.Second); ; time.Sleep(5 * time.Millisecond) {
		if _, err := os.Stat(filepath.Join(updateDir, "request.json")); err == nil {
			break
		}
		if time.Now().After(deadline) {
			t.Fatal("VM start did not stage the approved supervisor")
		}
	}
	time.Sleep(50 * time.Millisecond)
	if d.count("create") != 0 || d.count("start") != 0 {
		t.Fatal("old supervisor brought up the harness its successor should start")
	}
}

func TestRunningSupervisorHandsOverNewlyApprovedReleaseWithoutRestart(t *testing.T) {
	s, c, d, _ := stagedRestartFixture(t)
	ctx, cancel := context.WithCancel(context.Background())
	done := make(chan bool, 1)
	go func() { done <- s.offerUpdate(ctx, c, discardLog()) }()
	request := filepath.Join(s.UpdateDir, "request.json")
	for deadline := time.Now().Add(5 * time.Second); ; time.Sleep(5 * time.Millisecond) {
		if _, err := os.Stat(request); err == nil {
			break
		}
		if time.Now().After(deadline) {
			t.Fatal("a newly approved release was not staged")
		}
	}
	var staged update.Request
	if err := update.Load(request, &staged); err != nil || staged.Version != "new" || staged.Restart {
		t.Fatalf("staged %+v: %v", staged, err)
	}
	// The launcher stops this process once it takes the request.
	cancel()
	if !<-done {
		t.Fatal("handover not reported")
	}
	cur, _ := d.Inspect(context.Background(), harnessName)
	if d.count("create") != 1 || d.count("stop") != 0 || !cur.Running {
		t.Fatal("a live update touched the running harness")
	}
}

func TestRunningSupervisorIgnoresItsOwnRelease(t *testing.T) {
	s, c, _, _ := stagedRestartFixture(t)
	s.Version = "new"
	if s.offerUpdate(context.Background(), c, discardLog()) {
		t.Fatal("the installed release was handed over again")
	}
	if _, err := os.Stat(filepath.Join(s.UpdateDir, "request.json")); err == nil {
		t.Fatal("the installed release was staged")
	}
}
