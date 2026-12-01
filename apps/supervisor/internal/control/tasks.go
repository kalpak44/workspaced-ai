package control

import (
	"context"
	"encoding/json"
	"errors"
	"path/filepath"
	"time"

	"github.com/kalpak44/workspaced-ai/apps/supervisor/internal/tasks"
)

type taskClock interface {
	Now() time.Time
	Wait(context.Context, time.Duration) bool
}

type hostClock struct{}

func (hostClock) Now() time.Time                                     { return time.Now() }
func (hostClock) Wait(ctx context.Context, delay time.Duration) bool { return waitEvents(ctx, delay) }

// Sub uses monotonic elapsed time; the final subtraction uses the host's wall clock.
// NTP corrections therefore change the estimate without another welcome.
func (s *session) clockOffset(now time.Time) time.Duration {
	return s.serverTime.Add(now.Sub(s.received)).Sub(now)
}

func (e *events) reloadTasks(ctx context.Context) error {
	schedules, err := tasks.Load(ctx, filepath.Join(e.watcher.Base(), "tasks"), e.client.cfg.Log)
	e.tasksMu.Lock()
	e.schedules = schedules
	e.tasksMu.Unlock()
	return err
}

func (e *events) runTasks(ctx context.Context, s *session) {
	for ctx.Err() == nil {
		if err := e.fireTasks(ctx, s); err != nil && ctx.Err() == nil {
			e.client.cfg.Log.Warn("task outbox admission failed")
		}
		now := e.clock.Now()
		if !e.clock.Wait(ctx, now.Truncate(time.Minute).Add(time.Minute).Sub(now)) {
			return
		}
	}
}

func (e *events) fireTasks(ctx context.Context, s *session) error {
	now := e.clock.Now()
	if !s.canFireTasks(now) {
		return nil
	}
	minute := now.UTC().Truncate(time.Minute)
	e.tasksMu.Lock()
	schedules := append([]tasks.Task(nil), e.schedules...)
	e.tasksMu.Unlock()
	var failures []error
	for _, task := range schedules {
		if err := ctx.Err(); err != nil {
			return err
		}
		current := e.clock.Now()
		if !current.UTC().Truncate(time.Minute).Equal(minute) || !s.canFireTasks(current) {
			break
		}
		if !task.Schedule.Matches(minute, task.Zone) {
			continue
		}
		failures = append(failures, e.enqueueTask(task, minute))
	}
	return errors.Join(failures...)
}

func (s *session) canFireTasks(now time.Time) bool {
	offset := s.clockOffset(now)
	return s.tasks && offset >= -30*time.Second && offset <= 30*time.Second
}

func (e *events) enqueueTask(task tasks.Task, minute time.Time) error {
	message, err := newEnvelope("event.task.due", nil, map[string]string{
		"task": task.Name, "minute": minute.Format(time.RFC3339), "prompt": task.Prompt, "sha256": task.SHA256,
	})
	if err != nil {
		return err
	}
	data, err := json.Marshal(message)
	if err != nil {
		return err
	}
	return e.queue.PutTask(data)
}
