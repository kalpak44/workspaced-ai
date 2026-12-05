package agent

import (
	"context"
	"encoding/json"
	"errors"
	"fmt"
	"io/fs"
	"log/slog"
	"net/http"
	"os"
	"path/filepath"
	"sync"
	"sync/atomic"
	"time"

	"github.com/kalpak44/workspaced-ai/apps/supervisor/internal/control"
	"github.com/kalpak44/workspaced-ai/apps/supervisor/internal/secrets"
	"github.com/kalpak44/workspaced-ai/apps/supervisor/internal/tunnel"
	"github.com/kalpak44/workspaced-ai/apps/supervisor/internal/update"
)

const (
	keyVMID  = "WORKSPACED_VM_ID"
	keyURL   = "WORKSPACED_AGENT_URL"
	keyToken = "WORKSPACED_ENROLLMENT_TOKEN"
)

// Supervisor enrolls the VM once, starts the harness, reports ready once it answers, then
// heartbeats and follows the status the hub reports back.
type Supervisor struct {
	// ControlOff is the emergency switch; the negotiated connection is on by default.
	ControlOff   bool
	ForceRestart bool
	Version      string
	UpdateDir    string
	ReadyFile    string
	// UpdateCheck is how often a running supervisor asks for the approved release; zero only
	// installs one at a VM start or workspace restart.
	UpdateCheck  time.Duration
	updateMu     sync.Mutex
	updateStatus update.Status
	EnvFile      string
	StateDir     string
	HomeRoot     string
	HTTP         *http.Client
	UserAgent    string
	Log          *slog.Logger
	Now          func() time.Time

	BackoffMin    time.Duration
	BackoffMax    time.Duration
	OperatorRetry time.Duration
	Heartbeat     time.Duration
	// MemInfo is read into every heartbeat; empty sends none.
	MemInfo string
	// FirewallFile receives the inbound rules each heartbeat carries; empty applies none.
	FirewallConfig   string
	FirewallFile     string
	FirewallCommand  func(...string) ([]byte, error)
	firewallReport   *FirewallReport
	firewallSnapshot []byte
	firewallApplied  string

	Docker        Docker
	HealthURL     string
	HealthPoll    time.Duration
	HealthTimeout time.Duration

	// The tunnel starts after the first ready and carries the API's calls to HarnessURL;
	// TunnelIdle zero leaves it off.
	HarnessURL string
	TunnelIdle int
	TunnelMax  int
	TunnelPing time.Duration

	// password is the harness password of the container running now.
	password atomic.Pointer[string]
	revision atomic.Int64

	observedRevision    atomic.Int64
	desiredTasksEnabled atomic.Bool
	lifecycle           sync.Mutex
	firewallMu          sync.Mutex
	appliedDesired      *control.DesiredState
	latestDesired       *control.DesiredState
	desiredVerified     bool
	profile             atomic.Pointer[managedHarnessProfile]
	secrets             *secrets.Store
	control             *control.Client

	initialHarness *Harness
	// progress carries startup steps to the hub; nil before enrollment and in tests.
	progress chan string
	pruning  atomic.Bool
}

// Run returns nil when ctx is cancelled and an error only for unusable local state.
func (s *Supervisor) Run(ctx context.Context) error {
	if err := os.MkdirAll(s.StateDir, 0o700); err != nil {
		return fmt.Errorf("state dir: %w", err)
	}
	if err := s.loadDesired(); err != nil {
		return err
	}
	env, err := ReadEnvFile(s.EnvFile)
	if err != nil {
		return fmt.Errorf("env file: %w", err)
	}
	vmID, baseURL := env[keyVMID], env[keyURL]
	if vmID == "" || baseURL == "" {
		return fmt.Errorf("env file %s: %s and %s are required", s.EnvFile, keyVMID, keyURL)
	}
	key, err := LoadOrCreateKey(filepath.Join(s.StateDir, "agent.key"))
	if err != nil {
		return fmt.Errorf("agent key: %w", err)
	}
	c := &Client{BaseURL: baseURL, VMID: vmID, Key: key, HTTP: s.HTTP, UserAgent: s.UserAgent, Now: s.Now}
	log := s.Log.With("vmId", vmID)

	if err := s.enroll(ctx, c, log); err != nil {
		return err
	}
	if ctx.Err() != nil {
		return nil
	}
	s.startProgress(ctx, c, log)
	s.step(stepSupervisorCheck)
	s.secrets = secrets.New(s.StateDir)
	// Retain the legacy password before announcing migration support. The backend
	// may remove its copy as soon as the secret hashes have been verified.
	h, ok := s.fetchHarness(ctx, c, log)
	if !ok {
		return nil
	}
	// A VM start installs an approved supervisor before anything connects, whether or not this
	// process will then negotiate desired state. The harness is untouched until its successor runs.
	if s.stageSupervisor(ctx, c, h.Supervisor, s.ForceRestart, log) && s.awaitHandover(ctx, log) {
		return nil
	}
	s.initialHarness = &h
	controlClient, controlDone := s.startControl(ctx, c, log)
	if controlClient != nil {
		controlClient.WaitInitial(ctx)
	}
	if controlClient == nil || !controlClient.StateEnabled() {
		s.bringUp(ctx, c, log, s.ForceRestart)
	}
	tunnelDone := s.startTunnel(ctx, c, log)
	updatesDone := make(chan struct{})
	go func() { defer close(updatesDone); s.checkUpdates(ctx, c, log) }()
	s.heartbeat(ctx, c, controlClient, log)
	<-updatesDone
	<-tunnelDone
	<-controlDone
	return nil
}

func (s *Supervisor) startControl(ctx context.Context, c *Client, log *slog.Logger) (*control.Client, <-chan struct{}) {
	done := make(chan struct{})
	if s.ControlOff || ctx.Err() != nil {
		close(done)
		return nil, done
	}
	var streams *control.StreamConfig
	if s.TunnelIdle > 0 {
		proxy, err := tunnel.NewProxy(s.HarnessURL, s.harnessPassword, log)
		if err != nil {
			log.Error("control streams not started", "error", err.Error())
		} else {
			streams = &control.StreamConfig{Proxy: proxy}
		}
	}
	client, err := control.New(control.Config{BaseURL: c.BaseURL, Sign: c.SignHeaders, UserAgent: s.UserAgent,
		Version: s.Version, Log: log, HTTP: s.HTTP, StateDir: s.StateDir, HomeRoot: s.HomeRoot, HarnessEvents: s.harnessEvents(log), Streams: streams, Secrets: s.secrets, LegacyPassword: s.initialPassword(), ObservedRevision: s.observedRevision.Load,
		ApplyDesired: func(ctx context.Context, document control.DesiredState) error {
			return s.applyDesired(ctx, c, document, log)
		}})
	if err != nil {
		log.Error("control not started", "error", err.Error())
		close(done)
		return nil, done
	}
	s.control = client
	go func() {
		defer close(done)
		if err := client.Run(ctx); err != nil {
			log.Error("control stopped", "error", err.Error())
		}
	}()
	return client, done
}

// startTunnel runs the worker pool until ctx ends; the returned channel closes once every
// worker and exchange has finished.
func (s *Supervisor) startTunnel(ctx context.Context, c *Client, log *slog.Logger) <-chan struct{} {
	done := make(chan struct{})
	if s.TunnelIdle <= 0 || ctx.Err() != nil {
		close(done)
		return done
	}
	proxy, err := tunnel.NewProxy(s.HarnessURL, s.harnessPassword, log)
	if err != nil {
		log.Error("tunnel not started", "error", err.Error())
		close(done)
		return done
	}
	pool := &tunnel.Pool{
		URL: c.TunnelURL(), Sign: c.SignHeaders, UserAgent: s.UserAgent, Proxy: proxy, Log: log,
		Idle: s.TunnelIdle, Max: s.TunnelMax, Ping: s.TunnelPing,
		BackoffMin: s.BackoffMin, BackoffMax: s.BackoffMax,
	}
	go func() {
		defer close(done)
		if err := pool.Run(ctx); err != nil {
			log.Error("tunnel not started", "error", err.Error())
		}
	}()
	return done
}

// harnessPassword is read per exchange, so a recreated harness's new password applies at once.
func (s *Supervisor) harnessPassword() string {
	if p := s.password.Load(); p != nil {
		return *p
	}
	return ""
}

// keepPassword records the password of the environment the harness now runs with.
func (s *Supervisor) keepPassword(env map[string]string) {
	pw := env["OPENCODE_PASSWORD"]
	if pw == "" {
		pw = env["OPENCODE_SERVER_PASSWORD"]
	}
	s.password.Store(&pw)
}

func (s *Supervisor) enroll(ctx context.Context, c *Client, log *slog.Logger) error {
	marker := filepath.Join(s.StateDir, "enrolled")
	if _, err := os.Stat(marker); err == nil {
		log.Info("already enrolled, skipping enrollment")
		return s.dropToken(log)
	} else if !errors.Is(err, fs.ErrNotExist) {
		return fmt.Errorf("enrollment marker: %w", err)
	}

	backoff := s.BackoffMin
	for ctx.Err() == nil {
		// Re-read each attempt, so an operator who writes a fresh token needs no restart.
		env, err := ReadEnvFile(s.EnvFile)
		token := env[keyToken]
		if err != nil || token == "" {
			log.Error("not enrolled and no enrollment token in env file; an operator must issue one",
				"file", s.EnvFile, "retryIn", s.OperatorRetry.String())
			sleep(ctx, s.OperatorRetry)
			continue
		}
		status, err := c.Enroll(ctx, token)
		switch {
		case err != nil || status >= 500:
			log.Warn("enroll failed, backing off", "status", status, "error", errString(err), "retryIn", backoff.String())
			sleep(ctx, backoff)
			backoff = s.next(backoff)
			continue
		case status == http.StatusNoContent:
			log.Info("enrolled")
		case status == http.StatusConflict:
			// The hub holds a key for this VM, and only this VM's previous run could have
			// sent it: that run crashed between enrolling and writing the marker.
			log.Warn("enroll answered 409; assuming an earlier run of this VM enrolled this key")
		case status == http.StatusUnauthorized || status == http.StatusBadRequest:
			log.Error("enrollment rejected; token is invalid, expired or used, an operator must issue a new one",
				"status", status, "retryIn", s.OperatorRetry.String())
			sleep(ctx, s.OperatorRetry)
			continue
		default:
			log.Error("enroll answered unexpected status", "status", status, "retryIn", s.OperatorRetry.String())
			sleep(ctx, s.OperatorRetry)
			continue
		}
		if err := writeAtomic(marker, nil, 0o600); err != nil {
			return fmt.Errorf("enrollment marker: %w", err)
		}
		return s.dropToken(log)
	}
	return nil
}

// dropToken also runs on the enrolled path, to finish a run that crashed after the marker.
func (s *Supervisor) dropToken(log *slog.Logger) error {
	env, err := ReadEnvFile(s.EnvFile)
	if err != nil {
		return fmt.Errorf("env file: %w", err)
	}
	if _, ok := env[keyToken]; !ok {
		return nil
	}
	if err := RemoveEnvKey(s.EnvFile, keyToken); err != nil {
		return fmt.Errorf("remove enrollment token: %w", err)
	}
	log.Info("removed spent enrollment token from env file", "file", s.EnvFile)
	return nil
}

func (s *Supervisor) ready(ctx context.Context, c *Client, log *slog.Logger) {
	backoff := s.BackoffMin
	for ctx.Err() == nil {
		var body []byte
		if revision := s.revision.Load(); revision > 0 {
			body, _ = json.Marshal(map[string]int64{"revision": revision})
		}
		status, _, err := c.Post(ctx, "/agent/ready", body)
		if err == nil && status == http.StatusNoContent {
			log.Info("reported ready")
			if s.ReadyFile != "" {
				if err := writeAtomic(s.ReadyFile, []byte(s.Version), 0600); err != nil {
					log.Error("cannot report local readiness")
				}
			}
			return
		}
		if ctx.Err() != nil {
			return
		}
		log.Warn("ready failed, backing off", "status", status, "error", errString(err), "retryIn", backoff.String())
		sleep(ctx, backoff)
		backoff = s.next(backoff)
	}
}

func (s *Supervisor) heartbeat(ctx context.Context, c *Client, connection *control.Client, log *slog.Logger) {
	t := time.NewTicker(s.Heartbeat)
	defer t.Stop()
	var ready <-chan struct{}
	if connection != nil {
		ready = connection.Ready()
	}
	for {
		select {
		case <-ctx.Done():
			log.Info("shutting down")
			return
		case <-t.C:
		case <-ready:
		}
		if connection != nil && connection.StateEnabled() {
			s.keepDesiredRunning(ctx, c, log)
		} else {
			s.keepRunning(ctx, c, log)
		}
		s.heartbeatOnce(ctx, c, connection, log)
		interval := s.Heartbeat
		if connection != nil {
			interval = connection.Interval(interval)
		}
		t.Reset(interval)
	}
}

func (s *Supervisor) heartbeatOnce(ctx context.Context, c *Client, connection *control.Client, log *slog.Logger) {
	report := s.report(log)
	stateEnabled := connection != nil && connection.StateEnabled()
	if connection != nil && connection.Connected() {
		harness := control.Harness{}
		cur, err := s.Docker.Inspect(ctx, harnessName)
		if err == nil && cur != nil {
			harness.Running = cur.Running
			harness.Healthy = cur.Running && s.healthy(ctx)
			if cur.ImageID != "" {
				harness.ImageID = &cur.ImageID
			}
		}
		body, err := connection.Heartbeat(ctx, report, harness)
		if err == nil {
			if ctx.Err() == nil && !stateEnabled {
				s.applyHeartbeat(ctx, c, body, log)
			}
			return
		}
	}
	if ctx.Err() != nil {
		return
	}
	status, body, err := c.Post(ctx, "/agent/heartbeat", report)
	if ctx.Err() != nil {
		return
	}
	if err != nil || (status != http.StatusOK && status != http.StatusNoContent) {
		log.Warn("heartbeat failed", "status", status, "error", errString(err))
		return
	}
	if !stateEnabled {
		s.applyHeartbeat(ctx, c, body, log)
	}
}

// applyHeartbeat preserves the legacy reply semantics for both transports.
func (s *Supervisor) applyHeartbeat(ctx context.Context, c *Client, body []byte, log *slog.Logger) {
	// An older hub answers 204 with no body; that means nothing to act on. A null or absent
	// firewall leaves the applied rules alone, while an empty list closes every port.
	var hb struct {
		Status   string
		Firewall *[]FirewallRule
	}
	err := json.Unmarshal(body, &hb)
	if err == nil && hb.Firewall != nil {
		s.applyFirewall(*hb.Firewall, log)
	}
	switch hb.Status {
	case "RESTARTING":
		log.Info("workspace restart requested, recreating the harness")
		s.bringUp(ctx, c, log, true)
	case "PROVISIONING":
		// The VM manager lost this VM's status, usually across its own restart.
		if s.healthy(ctx) {
			log.Info("hub reports provisioning and the harness answers, reporting ready again")
			s.ready(ctx, c, log)
		} else {
			log.Info("hub reports provisioning and the harness does not answer, bringing it up")
			s.bringUp(ctx, c, log, false)
		}
	}
}

// report is the heartbeat's body; nil sends none, which costs only the memory reading.
func (s *Supervisor) report(log *slog.Logger) []byte {
	s.firewallMu.Lock()
	defer s.firewallMu.Unlock()
	report := map[string]any{}
	if observed := s.observedRevision.Load(); observed > 0 {
		report["observedRevision"] = observed
	}
	if s.firewallReport != nil {
		s.verifyFirewall(log)
		report["firewallReport"] = s.firewallReport
	}
	if s.Version != "" {
		s.updateMu.Lock()
		status := s.updateStatus
		s.updateMu.Unlock()
		status.Installed = s.Version
		// Rollback/health acceptance belongs to the stable watchdog.
		var journal update.Journal
		if s.UpdateDir != "" && update.Load(filepath.Join(s.UpdateDir, "journal.json"), &journal) == nil &&
			(journal.Pending || (journal.Status.State != "" && journal.Status.Desired == status.Desired)) {
			status = journal.Status
			status.Installed = s.Version
		}
		log.Info("supervisor status", "supervisor", status)
		report["supervisor"] = status
	}
	if s.MemInfo != "" {
		m, err := ReadMemory(s.MemInfo)
		if err != nil {
			log.Warn("memory unreadable, heartbeat carries none", "error", err.Error())
		} else {
			report["memory"] = m
		}
	}
	if len(report) == 0 {
		return nil
	}
	body, _ := json.Marshal(report)
	return body
}

func (s *Supervisor) next(d time.Duration) time.Duration {
	return min(d*2, s.BackoffMax)
}

func sleep(ctx context.Context, d time.Duration) {
	t := time.NewTimer(d)
	defer t.Stop()
	select {
	case <-ctx.Done():
	case <-t.C:
	}
}

func errString(err error) string {
	if err == nil {
		return ""
	}
	return err.Error()
}
