package agent

import (
	"log/slog"

	"github.com/kalpak44/workspaced-ai/apps/supervisor/internal/harnessevents"
)

type managedHarnessProfile = harnessevents.Profile

// keepHarnessProfile is called only after container identity and profileHealthy agree.
// The binding revision comes from /agent/harness, never from untrusted stream data.
func (s *Supervisor) keepHarnessProfile(h Harness) {
	profile := managedHarnessProfile{Revision: h.Revision, Provider: h.Environment["WORKSPACED_AI_PROVIDER"], Live: true}
	s.profile.Store(&profile)
}

func (s *Supervisor) harnessEvents(log *slog.Logger) *harnessevents.Subscriber {
	if s.HarnessURL == "" {
		return nil
	}
	return harnessevents.New(harnessevents.Config{
		URL: s.HarnessURL, HTTP: s.HTTP, Password: s.harnessPassword, Log: log,
		BackoffMin: s.BackoffMin, BackoffMax: s.BackoffMax,
		Profile: func() (harnessevents.Profile, bool) {
			if profile := s.profile.Load(); profile != nil {
				return *profile, true
			}
			return harnessevents.Profile{}, false
		},
	})
}
