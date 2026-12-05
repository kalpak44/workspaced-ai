package agent

import (
	"context"
	"encoding/json"
	"log/slog"
	"time"
)

// The startup steps the workspace's loading page names; the hub drops any it does not know.
const (
	stepSupervisorCheck  = "SUPERVISOR_CHECK"
	stepSupervisorUpdate = "SUPERVISOR_UPDATE"
	stepHarnessInstall   = "HARNESS_INSTALL"
	stepHarnessPrepare   = "HARNESS_PREPARE"
	stepProfileCheck     = "PROFILE_CHECK"
)

// progressTimeout keeps one slow report from delaying the next; a lost one is only a stale label.
const progressTimeout = 5 * time.Second

// startProgress sends each reported step from its own goroutine, so a slow or older hub never
// holds up the harness. Only the latest unsent step is kept.
func (s *Supervisor) startProgress(ctx context.Context, c *Client, log *slog.Logger) {
	steps := make(chan string, 1)
	s.progress = steps
	go func() {
		for {
			select {
			case <-ctx.Done():
				return
			case step := <-steps:
				body, _ := json.Marshal(map[string]string{"step": step})
				callCtx, cancel := context.WithTimeout(ctx, progressTimeout)
				status, _, err := c.Post(callCtx, "/agent/progress", body)
				cancel()
				if err != nil || status >= 300 {
					log.Debug("startup step not reported", "step", step, "status", status, "error", errString(err))
				}
			}
		}
	}()
}

// step reports how far the harness has got; the VM manager ignores it once the VM is ready.
func (s *Supervisor) step(name string) {
	if s.progress == nil {
		return
	}
	select {
	case <-s.progress:
	default:
	}
	select {
	case s.progress <- name:
	default:
	}
}
