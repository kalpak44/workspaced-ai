package agent

import (
	"context"
	"crypto/sha256"
	"encoding/hex"
	"encoding/json"
	"errors"
	"fmt"
	"io"
	"io/fs"
	"log/slog"
	"net/http"
	"os"
	"path/filepath"
	"strings"
	"time"

	"github.com/kalpak44/workspaced-ai/apps/supervisor/internal/control"
	"github.com/kalpak44/workspaced-ai/apps/supervisor/internal/docker"
)

const desiredHarnessLabel = "io.workspaced.desired-harness"
const secretVersionLabel = "io.workspaced.secrets-version"

// Only the nonsecret snapshot is persisted. Credentials still come from /agent/harness.
func (s *Supervisor) loadDesired() error {
	file, err := os.Open(filepath.Join(s.StateDir, "state-v1.json"))
	if errors.Is(err, fs.ErrNotExist) {
		return nil
	}
	if err != nil {
		return fmt.Errorf("read applied desired state: %w", err)
	}
	defer file.Close()
	data, err := io.ReadAll(io.LimitReader(file, 524289))
	if err != nil {
		return fmt.Errorf("read applied desired state: %w", err)
	}
	document, err := control.DecodeDesired(data)
	if err != nil {
		return fmt.Errorf("decode applied desired state: %w", err)
	}
	s.appliedDesired = &document
	s.latestDesired = &document
	s.observedRevision.Store(document.Revision)
	s.desiredTasksEnabled.Store(document.Tasks.Enabled)
	return nil
}

func stateHash(value any) string {
	data, _ := json.Marshal(value)
	sum := sha256.Sum256(data)
	return hex.EncodeToString(sum[:])
}

// applyDesired serializes container mutations with legacy recovery during reconnects.
func (s *Supervisor) applyDesired(ctx context.Context, c *Client, document control.DesiredState, log *slog.Logger) error {
	s.lifecycle.Lock()
	defer s.lifecycle.Unlock()
	return s.applyDesiredLocked(ctx, c, document, log)
}

func (s *Supervisor) checkDesired(document control.DesiredState) (bool, error) {
	if document.Revision < s.observedRevision.Load() {
		return true, nil
	}
	if s.latestDesired != nil {
		if document.Revision < s.latestDesired.Revision {
			return false, errors.New("superseded desired state")
		}
		if document.Revision == s.latestDesired.Revision && stateHash(document) != stateHash(*s.latestDesired) {
			return false, errors.New("conflicting desired state revision")
		}
	}
	if s.appliedDesired != nil && document.Revision == s.appliedDesired.Revision && stateHash(document) != stateHash(*s.appliedDesired) {
		return false, errors.New("conflicting applied state revision")
	}
	return false, nil
}

func (s *Supervisor) applyDesiredLocked(ctx context.Context, c *Client, document control.DesiredState, log *slog.Logger) error {
	if skip, err := s.checkDesired(document); skip || err != nil {
		return err
	}
	s.latestDesired = &document
	ctx, cancel := context.WithTimeout(ctx, 10*time.Minute)
	defer cancel()
	cur, err := s.Docker.Inspect(ctx, harnessName)
	if err != nil {
		return fmt.Errorf("inspect desired harness: %w", err)
	}
	signature := stateHash(document.Harness)
	installed := cur != nil && cur.Labels[desiredHarnessLabel] == signature
	if installed {
		s.restoreDesiredCredentials(cur)
	}
	if document.Revision == s.observedRevision.Load() && installed && cur.Running {
		return s.resumeDesired(ctx, document, log)
	}
	// Pull even for a firewall-only revision, before any mutation to the old harness.
	s.step(stepHarnessInstall)
	if err := s.Docker.Pull(ctx, document.Harness.Image); err != nil {
		return fmt.Errorf("pull desired harness: %w", err)
	}
	if !installed || !cur.Running {
		if err := s.installDesiredHarness(ctx, c, document.Harness, cur, signature, log); err != nil {
			return err
		}
	}
	if err := s.verifyDesired(ctx, document, log); err != nil {
		return err
	}
	if err := s.saveDesired(document, log); err != nil {
		return err
	}
	// The apply's own context ends as it returns; the prune outlives it.
	s.pruneImages(context.WithoutCancel(ctx), document.Harness.Image, log)
	return nil
}

func (s *Supervisor) resumeDesired(ctx context.Context, document control.DesiredState, log *slog.Logger) error {
	if s.desiredVerified {
		return nil
	}
	if err := s.verifyDesired(ctx, document, log); err != nil {
		return err
	}
	s.desiredVerified = true
	s.markDesiredReady(log)
	s.pruneImages(context.WithoutCancel(ctx), document.Harness.Image, log)
	return nil
}

// Inspect recovers the credentials actually installed, even if the backend rotated them.
func (s *Supervisor) restoreDesiredCredentials(cur *docker.Container) {
	env := map[string]string{}
	for _, entry := range cur.Env {
		name, value, ok := strings.Cut(entry, "=")
		if ok && (name == "OPENCODE_PASSWORD" || name == "OPENCODE_SERVER_PASSWORD") {
			env[name] = value
		}
	}
	s.keepPassword(env)
}

func (s *Supervisor) verifyDesired(ctx context.Context, document control.DesiredState, log *slog.Logger) error {
	s.step(stepHarnessPrepare)
	if !s.waitHealthy(ctx) {
		return errors.New("desired harness health check failed")
	}
	cur, err := s.Docker.Inspect(ctx, harnessName)
	if err != nil {
		return fmt.Errorf("confirm desired harness: %w", err)
	}
	if cur == nil || !cur.Running || cur.Labels[desiredHarnessLabel] != stateHash(document.Harness) {
		return errors.New("desired harness is not running with the requested configuration")
	}
	if err := s.applyDesiredFirewall(document.Firewall, log); err != nil {
		return err
	}
	if version := cur.Labels[secretVersionLabel]; version != "" && s.secrets != nil {
		s.secrets.Applied(version)
	}
	return nil
}

func (s *Supervisor) saveDesired(document control.DesiredState, log *slog.Logger) error {
	data, err := json.Marshal(document)
	if err != nil {
		return fmt.Errorf("encode applied desired state: %w", err)
	}
	if err := writeAtomic(filepath.Join(s.StateDir, "state-v1.json"), data, 0600); err != nil {
		return fmt.Errorf("save applied desired state: %w", err)
	}
	// Sync the directory as well as the file, so a power loss cannot forget its rename.
	if err := syncStateDir(s.StateDir); err != nil {
		return err
	}
	s.appliedDesired = &document
	s.desiredVerified = true
	s.desiredTasksEnabled.Store(document.Tasks.Enabled)
	s.observedRevision.Store(document.Revision)
	s.markDesiredReady(log)
	return nil
}

func (s *Supervisor) markDesiredReady(log *slog.Logger) {
	if s.ReadyFile != "" {
		if err := writeAtomic(s.ReadyFile, []byte(s.Version), 0600); err != nil {
			log.Error("cannot report local readiness")
		}
	}
}

func syncStateDir(path string) error {
	dir, err := os.Open(path)
	if err != nil {
		return fmt.Errorf("open desired state directory: %w", err)
	}
	defer dir.Close()
	if err := dir.Sync(); err != nil {
		return fmt.Errorf("sync desired state directory: %w", err)
	}
	return nil
}

func (s *Supervisor) installDesiredHarness(ctx context.Context, c *Client, desired control.DesiredHarness, cur *docker.Container, signature string, log *slog.Logger) error {
	if cur != nil && cur.Labels[desiredHarnessLabel] == signature {
		if err := s.Docker.Start(ctx, cur.ID); err != nil {
			return fmt.Errorf("start desired harness: %w", err)
		}
	} else {
		h, err := s.desiredHarness(ctx, c, desired, log)
		if err != nil {
			return err
		}
		imageID, err := s.Docker.ImageID(ctx, desired.Image)
		if err != nil {
			return fmt.Errorf("resolve desired image: %w", err)
		}
		if imageID == "" {
			return errors.New("desired image unavailable locally")
		}
		if err := s.replaceDesiredHarness(ctx, h, cur, imageID, signature); err != nil {
			return err
		}
		s.keepPassword(h.Environment)
	}
	log.Info("desired harness started")
	return nil
}

func (s *Supervisor) desiredHarness(ctx context.Context, c *Client, desired control.DesiredHarness, log *slog.Logger) (Harness, error) {
	status, body, err := c.Call(ctx, "/agent/harness")
	if err != nil {
		return Harness{}, fmt.Errorf("fetch harness credentials: %w", err)
	}
	if status != http.StatusOK {
		return Harness{}, errors.New("harness credentials unavailable")
	}
	var h Harness
	if err := json.Unmarshal(body, &h); err != nil {
		return Harness{}, fmt.Errorf("decode harness credentials: %w", err)
	}
	// A restart is when an approved supervisor installs. Its successor recreates the harness,
	// since this revision is not yet observed; meanwhile the old harness keeps running.
	if s.stageSupervisor(ctx, c, h.Supervisor, true, log) && s.awaitHandover(ctx, log) {
		return Harness{}, ctx.Err()
	}
	h.Image, h.Revision = desired.Image, 0
	if h.Environment == nil {
		h.Environment = map[string]string{}
	}
	for name, value := range desired.Environment {
		h.Environment[name] = value
	}
	version, err := s.prepareSecrets(ctx, &h)
	if err != nil {
		return Harness{}, fmt.Errorf("prepare desired harness secrets: %w", err)
	}
	h.secretVersion = version
	s.initialHarness = nil
	return h, nil
}

// supervisorHandover bounds the wait for the launcher, which polls for a staged update every
// second, to stop this process.
var supervisorHandover = 2 * time.Minute

// awaitHandover is true once ctx ends. False means no launcher took the staged update, and the
// restart goes ahead with this supervisor rather than never happening.
func (s *Supervisor) awaitHandover(ctx context.Context, log *slog.Logger) bool {
	timer := time.NewTimer(supervisorHandover)
	defer timer.Stop()
	select {
	case <-ctx.Done():
		return true
	case <-timer.C:
		log.Warn("staged supervisor was not taken over; restarting the harness with this one")
		return false
	}
}

func (s *Supervisor) replaceDesiredHarness(ctx context.Context, h Harness, cur *docker.Container, imageID, signature string) error {
	if cur != nil {
		if err := s.Docker.Stop(ctx, harnessName); err != nil {
			return fmt.Errorf("stop desired harness: %w", err)
		}
		if err := s.Docker.Remove(ctx, harnessName); err != nil {
			return fmt.Errorf("remove desired harness: %w", err)
		}
	}
	spec := harnessSpec(h)
	spec.Image = imageID
	spec.Labels[desiredHarnessLabel] = signature
	if h.secretVersion != "" {
		spec.Labels[secretVersionLabel] = h.secretVersion
	}
	id, err := s.Docker.Create(ctx, harnessName, spec)
	if err != nil {
		return fmt.Errorf("create desired harness: %w", err)
	}
	if err := s.Docker.Start(ctx, id); err != nil {
		return fmt.Errorf("start desired harness: %w", err)
	}
	return nil
}

func (s *Supervisor) applyDesiredFirewall(firewall *control.DesiredFirewall, log *slog.Logger) error {
	if firewall == nil {
		return nil
	}
	rules := make([]FirewallRule, len(firewall.Rules))
	for i, rule := range firewall.Rules {
		rules[i] = FirewallRule{Protocol: rule.Protocol, Port: rule.Port, SourceIPs: rule.SourceIPs}
	}
	if s.FirewallFile == "" {
		return errors.New("desired firewall is not configured")
	}
	s.applyFirewall(rules, log)
	s.firewallMu.Lock()
	defer s.firewallMu.Unlock()
	if s.firewallReport == nil || s.firewallReport.State != "applied" || stateHash(s.firewallReport.Rules) != stateHash(rules) {
		return errors.New("desired firewall application failed")
	}
	s.verifyFirewall(log)
	if s.firewallReport.State != "applied" {
		return errors.New("desired firewall verification failed")
	}
	return nil
}

// DesiredTasksEnabled supplies policy to the separately negotiated local task scheduler.
func (s *Supervisor) DesiredTasksEnabled() bool { return s.desiredTasksEnabled.Load() }

func (s *Supervisor) keepDesiredRunning(ctx context.Context, c *Client, log *slog.Logger) {
	if !s.lifecycle.TryLock() {
		return
	}
	defer s.lifecycle.Unlock()
	if s.latestDesired == nil {
		return
	}
	cur, err := s.Docker.Inspect(ctx, harnessName)
	if err != nil || (cur != nil && cur.Running) {
		return
	}
	if err := s.applyDesiredLocked(ctx, c, *s.latestDesired, log); err != nil {
		log.Warn("desired harness recovery failed")
	}
}

// A previously applied state must be negotiated before legacy bootstrap can change it.
func (s *Supervisor) waitStateNegotiation(ctx context.Context, connection *control.Client) {
	if connection == nil {
		return
	}
	timer := time.NewTimer(10 * time.Second)
	defer timer.Stop()
	select {
	case <-ctx.Done():
	case <-timer.C:
	case <-connection.Ready():
	}
}
