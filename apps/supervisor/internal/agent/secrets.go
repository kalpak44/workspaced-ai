package agent

import (
	"context"
	"log/slog"
)

func (s *Supervisor) nextHarness(ctx context.Context, c *Client, log *slog.Logger) (Harness, bool) {
	if s.initialHarness != nil {
		h := *s.initialHarness
		s.initialHarness = nil
		return h, true
	}
	return s.fetchHarness(ctx, c, log)
}

func (s *Supervisor) initialPassword() string {
	if s.initialHarness == nil {
		return ""
	}
	return legacyPassword(s.initialHarness.Environment)
}

func legacyPassword(env map[string]string) string {
	if password := env["OPENCODE_PASSWORD"]; password != "" {
		return password
	}
	return env["OPENCODE_SERVER_PASSWORD"]
}

// prepareSecrets runs only at a harness start/restart. Secret control messages
// persist pending changes without modifying the running container or its password.
func (s *Supervisor) prepareSecrets(ctx context.Context, h *Harness) (string, error) {
	if s.control == nil || !s.control.SecretsEnabled() {
		return "", nil
	}
	legacy := legacyPassword(h.Environment)
	password, err := s.secrets.Password(ctx, legacy)
	if err != nil {
		return "", err
	}
	env, version, err := s.secrets.Environment(ctx, h.Environment)
	if err != nil {
		return "", err
	}
	if env["OPENCODE_PASSWORD"] == "" {
		if legacy != "" {
			env["OPENCODE_PASSWORD"] = legacy
		} else {
			env["OPENCODE_PASSWORD"] = password
		}
	}
	h.Environment = env
	return version, nil
}
