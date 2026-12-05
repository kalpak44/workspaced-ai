package agent

import (
	"context"
	"crypto/sha256"
	"encoding/hex"
	"encoding/json"
	"errors"
	"fmt"
	"io"
	"log/slog"
	"net/http"
	"sort"
	"strings"

	"github.com/kalpak44/workspaced-ai/apps/supervisor/internal/docker"
	"github.com/kalpak44/workspaced-ai/apps/supervisor/internal/update"
)

const (
	harnessName  = "workspaced-harness"
	configLabel  = "io.workspaced.config"
	harnessPort  = "4096/tcp"
	workspaceDir = "/home/workspace"
)

// Docker is the part of the Engine API the harness lifecycle uses; tests swap in a fake.
type Docker interface {
	Inspect(ctx context.Context, name string) (*docker.Container, error)
	ImageID(ctx context.Context, ref string) (string, error)
	Pull(ctx context.Context, ref string) error
	Stop(ctx context.Context, name string) error
	Remove(ctx context.Context, name string) error
	Create(ctx context.Context, name string, spec docker.ContainerSpec) (string, error)
	Start(ctx context.Context, id string) error
	Images(ctx context.Context, repository string) ([]docker.Image, error)
	RemoveImage(ctx context.Context, id string) error
}

// Harness is the agent-hub's answer to /agent/harness. Environment holds secret values.
type Harness struct {
	secretVersion string
	Supervisor    *update.Release   `json:"supervisor,omitempty"`
	Image         string            `json:"image"`
	Revision      int64             `json:"revision"`
	Environment   map[string]string `json:"environment"`
}

// ConfigHash changes whenever the image or any variable does, so a container carrying the
// same label already runs with exactly these values. JSON sorts the map keys and quotes
// every string, so no value can pass for a name.
func ConfigHash(h Harness) string {
	values := []any{h.Image, h.Environment}
	if h.Revision != 0 {
		values = append(values, h.Revision)
	}
	data, _ := json.Marshal(values)
	sum := sha256.Sum256(data)
	return hex.EncodeToString(sum[:])
}

// harnessSpec builds the create body. The home has the same path on both sides, so a bind
// mount the agent asks its own Docker for resolves to the same files.
func harnessSpec(h Harness) docker.ContainerSpec {
	env := make([]string, 0, len(h.Environment)+1)
	for k, v := range h.Environment {
		env = append(env, k+"="+v)
	}
	sort.Strings(env)
	env = append(env, "DOCKER_HOST=unix:///var/run/docker.sock")
	return docker.ContainerSpec{
		Image:        h.Image,
		Env:          env,
		User:         "1000:1000",
		Labels:       map[string]string{configLabel: ConfigHash(h)},
		ExposedPorts: map[string]struct{}{harnessPort: {}},
		HostConfig: docker.HostConfig{
			// Mounts, not Binds: Binds would create a missing socket path as a directory
			// while the rootless Docker is still starting; Mounts fails and is retried.
			Mounts: []docker.Mount{
				{Type: "bind", Source: workspaceDir, Target: workspaceDir},
				// The VM's rootless Docker; the harness never sees the system socket.
				{Type: "bind", Source: "/run/workspace-docker/docker.sock", Target: "/var/run/docker.sock"},
			},
			PortBindings: map[string][]docker.PortBinding{harnessPort: {{HostIp: "127.0.0.1", HostPort: "4096"}}},
			// Not unless-stopped: the daemon would start it at boot before the rootless
			// Docker exists. The supervisor starts it instead.
			RestartPolicy:  docker.RestartPolicy{Name: "on-failure"},
			CapDrop:        []string{"ALL"},
			SecurityOpt:    []string{"no-new-privileges"},
			Init:           true,
			ReadonlyRootfs: true,
			// exec, which Docker's tmpfs default leaves out: OpenCode loads its terminals'
			// native library from here, and without it every terminal fails to start.
			Tmpfs: map[string]string{"/tmp": "rw,exec,nosuid,nodev"},
		},
	}
}

// bringUp fetches the harness config, ensures the container, waits until it answers and
// reports ready. It returns only once ready is posted or ctx ends.
func (s *Supervisor) bringUp(ctx context.Context, c *Client, log *slog.Logger, force bool) {
	s.lifecycle.Lock()
	defer s.lifecycle.Unlock()
	backoff := s.BackoffMin
	for ctx.Err() == nil {
		s.step(stepSupervisorCheck)
		h, ok := s.nextHarness(ctx, c, log)
		if !ok {
			return
		}
		secretVersion, err := s.prepareSecrets(ctx, &h)
		if err != nil {
			log.Warn("local harness secrets unavailable, backing off", "retryIn", backoff.String())
			sleep(ctx, backoff)
			backoff = s.next(backoff)
			continue
		}
		if s.stageSupervisor(ctx, c, h.Supervisor, force, log) {
			<-ctx.Done()
			return
		}
		s.profile.Store(nil)
		if err := s.ensure(ctx, h, force, log); err != nil {
			if ctx.Err() != nil {
				return
			}
			log.Warn("harness ensure failed, backing off",
				"error", redact(err.Error(), h.Environment), "retryIn", backoff.String())
			sleep(ctx, backoff)
			backoff = s.next(backoff)
			continue
		}
		s.keepPassword(h.Environment)
		s.step(stepHarnessPrepare)
		if s.waitHealthy(ctx) {
			cur, err := s.Docker.Inspect(ctx, harnessName)
			if err != nil || cur == nil || !cur.Running || cur.Labels[configLabel] != ConfigHash(h) {
				continue
			}
			s.step(stepProfileCheck)
			if h.Revision > 0 && !s.profileHealthy(ctx, h) {
				log.Warn("managed provider profile is not ready")
				force = true
				sleep(ctx, backoff)
				continue
			}
			s.revision.Store(h.Revision)
			s.keepHarnessProfile(h)
			if secretVersion != "" {
				s.secrets.Applied(secretVersion)
			}
			log.Info("harness answers")
			s.ready(ctx, c, log)
			s.pruneImages(ctx, h.Image, log)
			return
		}
		if ctx.Err() != nil {
			return
		}
		log.Error("harness did not answer in time, recreating it", "timeout", s.HealthTimeout.String())
		force = true
	}
}

// stageSupervisor hands the launcher a newer approved supervisor. True means it is staged:
// the launcher will stop this process, so the caller must leave the harness to its successor.
func (s *Supervisor) stageSupervisor(ctx context.Context, c *Client, release *update.Release, restart bool, log *slog.Logger) bool {
	if s.UpdateDir == "" {
		return false
	}
	// The expected checksum must come from our authenticated TLS control plane.
	if !strings.HasPrefix(c.BaseURL, "https://") {
		log.Error("supervisor update refused: control plane must use HTTPS")
		return false
	}
	if release != nil && release.Version != "" && release.Version != s.Version {
		s.step(stepSupervisorUpdate)
	}
	status, staged := update.Stage(ctx, s.UpdateDir, s.Version, release, restart)
	s.updateMu.Lock()
	s.updateStatus = status
	s.updateMu.Unlock()
	log.Info("supervisor status", "supervisor", status)
	return staged
}

// checkUpdates installs a newly approved supervisor while the workspace keeps running, so
// approving a release pin is the whole rollout. The successor starts without a restart,
// adopts the running harness and reports ready; the launcher still rolls back one that does not.
func (s *Supervisor) checkUpdates(ctx context.Context, c *Client, log *slog.Logger) {
	if s.UpdateCheck <= 0 || s.UpdateDir == "" {
		return
	}
	for ctx.Err() == nil {
		sleep(ctx, s.UpdateCheck)
		if ctx.Err() == nil && s.offerUpdate(ctx, c, log) {
			return
		}
	}
}

// offerUpdate reads only the release pin from the harness config; true means it is handed over.
func (s *Supervisor) offerUpdate(ctx context.Context, c *Client, log *slog.Logger) bool {
	status, body, err := c.Call(ctx, "/agent/harness")
	if err != nil || status != http.StatusOK {
		return false
	}
	var config struct {
		Supervisor *update.Release `json:"supervisor"`
	}
	if json.Unmarshal(body, &config) != nil || config.Supervisor == nil ||
		config.Supervisor.Version == "" || config.Supervisor.Version == s.Version {
		return false
	}
	// Never hand over in the middle of a harness change; its successor finds it settled.
	s.lifecycle.Lock()
	defer s.lifecycle.Unlock()
	return s.stageSupervisor(ctx, c, config.Supervisor, false, log) && s.awaitHandover(ctx, log)
}

// fetchHarness retries until the hub answers 200 with an image; ok is false only when ctx ends.
func (s *Supervisor) fetchHarness(ctx context.Context, c *Client, log *slog.Logger) (Harness, bool) {
	backoff := s.BackoffMin
	for ctx.Err() == nil {
		status, body, err := c.Call(ctx, "/agent/harness")
		if ctx.Err() != nil {
			break
		}
		var h Harness
		if err == nil && status == http.StatusOK {
			if err = json.Unmarshal(body, &h); err == nil && h.Image == "" {
				err = errors.New("no image in harness config")
			}
			if err == nil {
				log.Info("fetched harness config", "image", h.Image, "variables", len(h.Environment))
				return h, true
			}
			// A decode error never quotes the body, so no value reaches the log.
			err = fmt.Errorf("harness config: %w", err)
		}
		log.Warn("harness config fetch failed, backing off", "status", status, "error", errString(err), "retryIn", backoff.String())
		sleep(ctx, backoff)
		backoff = s.next(backoff)
	}
	return Harness{}, false
}

// ensure keeps a container built from the same config, starting it if it stopped, and
// otherwise replaces it. The pull happens before the stop, so the old one serves meanwhile.
func (s *Supervisor) ensure(ctx context.Context, h Harness, force bool, log *slog.Logger) error {
	want := ConfigHash(h)
	cur, err := s.Docker.Inspect(ctx, harnessName)
	if err != nil {
		return err
	}
	// Refresh even cached tags before touching the current container. A failed pull leaves
	// a running workspace available while bringUp retries.
	s.step(stepHarnessInstall)
	log.Info("pulling harness image", "image", h.Image)
	if err := s.Docker.Pull(ctx, h.Image); err != nil {
		return err
	}
	imageID, err := s.Docker.ImageID(ctx, h.Image)
	if err != nil {
		return err
	}
	if imageID == "" {
		return errors.New("pulled harness image is unavailable locally")
	}
	if !force && cur != nil && cur.Labels[configLabel] == want && cur.ImageID == imageID {
		if cur.Running {
			log.Info("harness already runs with this config")
			return nil
		}
		log.Info("starting stopped harness")
		return s.Docker.Start(ctx, cur.ID)
	}
	if cur != nil {
		log.Info("replacing harness container", "forced", force)
		if err := s.Docker.Stop(ctx, harnessName); err != nil {
			return err
		}
		if err := s.Docker.Remove(ctx, harnessName); err != nil {
			return err
		}
	}
	spec := harnessSpec(h)
	// Create exactly the version checked above, even if another pull moves the tag.
	spec.Image = imageID
	id, err := s.Docker.Create(ctx, harnessName, spec)
	if err != nil {
		return err
	}
	if err := s.Docker.Start(ctx, id); err != nil {
		return err
	}
	log.Info("harness container started", "image", h.Image, "variables", len(h.Environment))
	return nil
}

// keepRunning restarts a harness that exited, since its restart policy does not cover a
// clean exit or a daemon restart. A missing container is recreated from a fresh config.
func (s *Supervisor) keepRunning(ctx context.Context, c *Client, log *slog.Logger) {
	cur, err := s.Docker.Inspect(ctx, harnessName)
	switch {
	case err != nil:
		log.Warn("harness inspect failed", "error", err.Error())
	case cur == nil || !cur.Running:
		log.Warn("harness is not running, fetching current config before starting it")
		s.bringUp(ctx, c, log, false)
	}
}

// waitHealthy polls until the harness answers with any status; a 401 still means it is up.
func (s *Supervisor) waitHealthy(ctx context.Context) bool {
	ctx, cancel := context.WithTimeout(ctx, s.HealthTimeout)
	defer cancel()
	for {
		if s.healthy(ctx) {
			return true
		}
		sleep(ctx, s.HealthPoll)
		if ctx.Err() != nil {
			return false
		}
	}
}

func (s *Supervisor) healthy(ctx context.Context) bool {
	req, err := http.NewRequestWithContext(ctx, http.MethodGet, s.HealthURL, nil)
	if err != nil {
		return false
	}
	resp, err := s.HTTP.Do(req)
	if err != nil {
		return false
	}
	resp.Body.Close()
	return resp.StatusCode == http.StatusOK || resp.StatusCode == http.StatusUnauthorized
}

// redact keeps a Docker error that echoes the create body from leaking a value into the log.
func redact(msg string, env map[string]string) string {
	for _, v := range env {
		if v != "" {
			msg = strings.ReplaceAll(msg, v, "[redacted]")
		}
	}
	return msg
}

// Versioned readiness also proves the managed profile is loaded; an older image
// that ignores WORKSPACED_AI_PROVIDER must never acknowledge an OpenAI switch.
func (s *Supervisor) profileHealthy(ctx context.Context, h Harness) bool {
	provider := h.Environment["WORKSPACED_AI_PROVIDER"]
	if provider == "openai-chatgpt" {
		provider = "openai"
	}
	if provider != "openrouter" && provider != "openai" && provider != "deepseek" {
		return false
	}
	req, err := http.NewRequestWithContext(ctx, http.MethodGet, strings.TrimRight(s.HarnessURL, "/")+"/api/config?location%5Bdirectory%5D=%2Fhome%2Fworkspace%2Fproject", nil)
	if err != nil {
		return false
	}
	req.SetBasicAuth("opencode", s.harnessPassword())
	resp, err := s.HTTP.Do(req)
	if err != nil {
		return false
	}
	defer resp.Body.Close()
	if resp.StatusCode != http.StatusOK {
		return false
	}
	var docs []struct {
		Type string
		Path string
		Info struct {
			Model  struct{ ProviderID string }
			Agents struct {
				Title struct{ Model struct{ ProviderID string } }
			}
			Policies []struct{ Action, Resource, Effect string }
		}
	}
	if json.NewDecoder(io.LimitReader(resp.Body, 1<<20)).Decode(&docs) != nil {
		return false
	}
	policyOK, modelOK := false, false
	for _, doc := range docs {
		if doc.Type != "document" || doc.Path != "/etc/opencode/opencode.json" {
			continue
		}
		p := doc.Info.Policies
		if len(p) == 2 && p[0].Action == "provider.use" && p[0].Resource == "*" && p[0].Effect == "deny" && p[1].Action == "provider.use" && p[1].Resource == provider && p[1].Effect == "allow" {
			policyOK = true
		}
		if doc.Info.Model.ProviderID == provider && doc.Info.Agents.Title.Model.ProviderID == provider {
			modelOK = true
		}
	}
	return policyOK && modelOK
}

// keptImages is how many harness images stay on the VM, the one in use among them.
const keptImages = 3

// pruneImages deletes all but the newest harness images. Each update pulls a new one and
// nothing else removes the old, so they fill the disk until nothing on the VM can write. It
// runs once the harness answers, so the image in use is known and always kept.
func (s *Supervisor) pruneImages(ctx context.Context, image string, log *slog.Logger) {
	if !s.pruning.CompareAndSwap(false, true) {
		return
	}
	go func() {
		defer s.pruning.Store(false)
		repository, _, _ := strings.Cut(image, "@")
		repository, _ = docker.SplitRef(repository)
		images, err := s.Docker.Images(ctx, repository)
		if err != nil {
			log.Warn("old harness images not listed", "error", err.Error())
			return
		}
		inUse := ""
		if cur, err := s.Docker.Inspect(ctx, harnessName); err == nil && cur != nil {
			inUse = cur.ImageID
		}
		sort.Slice(images, func(i, j int) bool {
			if (images[i].ID == inUse) != (images[j].ID == inUse) {
				return images[i].ID == inUse
			}
			return images[i].Created > images[j].Created
		})
		for _, old := range images[min(keptImages, len(images)):] {
			if old.ID == inUse {
				continue
			}
			if err := s.Docker.RemoveImage(ctx, old.ID); err != nil {
				log.Warn("old harness image not removed", "image", old.ID, "error", err.Error())
				continue
			}
			log.Info("removed old harness image", "image", old.ID)
		}
	}()
}
