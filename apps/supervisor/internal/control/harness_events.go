package control

import (
	"context"
	"encoding/json"
	"errors"
	"fmt"

	"github.com/kalpak44/workspaced-ai/apps/supervisor/internal/harnessevents"
)

func isHarnessEvent(typ string) bool {
	return typ == "event.harness.completion" || typ == "event.harness.profile"
}

func (e *events) startHarnessEvents(ctx context.Context, s *session) <-chan struct{} {
	done := make(chan struct{})
	if !s.harnessEvents {
		close(done)
		return done
	}
	go func() {
		defer close(done)
		e.client.cfg.HarnessEvents.Run(ctx, e.harnessEvent)
	}()
	return done
}

func (e *events) harnessEvent(ctx context.Context, event harnessevents.Event) error {
	if err := ctx.Err(); err != nil {
		return err
	}
	var typ string
	var payload any
	switch {
	case event.Completion != nil && event.Profile == nil:
		typ, payload = "event.harness.completion", event.Completion
	case event.Profile != nil && event.Completion == nil:
		typ, payload = "event.harness.profile", event.Profile
	default:
		return errors.New("invalid harness event")
	}
	message, err := newEnvelope(typ, nil, payload)
	if err != nil {
		return fmt.Errorf("harness event envelope: %w", err)
	}
	data, err := json.Marshal(message)
	if err != nil {
		return fmt.Errorf("harness event encoding: %w", err)
	}
	if err := e.queue.Put(data); err != nil {
		e.client.cfg.Log.Warn("outbox admission refused", "type", typ)
		return fmt.Errorf("harness event outbox: %w", err)
	}
	return nil
}
