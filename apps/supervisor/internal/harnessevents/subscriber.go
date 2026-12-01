// Package harnessevents reduces the local harness stream to content-free notifications.
package harnessevents

import (
	"bufio"
	"context"
	"encoding/json"
	"errors"
	"fmt"
	"io"
	"log/slog"
	"net/http"
	"strings"
	"time"
	"unicode/utf8"
)

const maxEvent = 1 << 20
const maxSeen = 4096

type Completion struct {
	SessionID string `json:"sessionId"`
	MessageID string `json:"messageId"`
}

type Profile struct {
	Revision int64  `json:"revision"`
	Provider string `json:"provider"`
	Live     bool   `json:"live"`
}

// Event holds exactly one notification. Neither payload can carry message content.
type Event struct {
	Completion *Completion
	Profile    *Profile
}

type Config struct {
	URL        string
	HTTP       *http.Client
	Password   func() string
	Profile    func() (Profile, bool)
	Log        *slog.Logger
	BackoffMin time.Duration
	BackoffMax time.Duration
}

// Subscriber retains a bounded completion deduplication window across control reconnects.
// Run calls must be serial; the control session joins its workers before reconnecting.
type Subscriber struct {
	cfg   Config
	seen  map[Completion]bool
	order []Completion
	next  int
}

func New(cfg Config) *Subscriber {
	if cfg.Log == nil {
		cfg.Log = slog.Default()
	}
	if cfg.BackoffMin <= 0 {
		cfg.BackoffMin = time.Second
	}
	if cfg.BackoffMax <= 0 {
		cfg.BackoffMax = time.Minute
	}
	cfg.BackoffMax = min(cfg.BackoffMax, time.Minute)
	cfg.BackoffMin = min(cfg.BackoffMin, cfg.BackoffMax)
	return &Subscriber{cfg: cfg, seen: make(map[Completion]bool)}
}

// Run retries a dropped stream and rereads local credentials for every subscription.
func (s *Subscriber) Run(ctx context.Context, emit func(context.Context, Event) error) {
	ctx, cancel := context.WithCancel(ctx)
	defer cancel()
	profileDone := make(chan struct{})
	go func() { defer close(profileDone); s.profiles(ctx, emit) }()
	defer func() { cancel(); <-profileDone }()
	backoff := s.cfg.BackoffMin
	for ctx.Err() == nil {
		admitted := false
		err := s.subscribe(ctx, func(ctx context.Context, event Event) error {
			if err := emit(ctx, event); err != nil {
				return err
			}
			admitted = true
			return nil
		})
		if ctx.Err() != nil {
			return
		}
		if admitted {
			backoff = s.cfg.BackoffMin
		}
		// Stream errors may quote URLs or harness data; keep diagnostics content-free.
		s.cfg.Log.Warn("harness event stream ended, resubscribing", "failed", err != nil, "retryIn", backoff.String())
		if !wait(ctx, backoff) {
			return
		}
		backoff = min(backoff*2, s.cfg.BackoffMax)
	}
}

func (s *Subscriber) subscribe(ctx context.Context, emit func(context.Context, Event) error) error {
	// Rotate even a silent stream, bounding a stuck read while allowing normal SSE traffic.
	ctx, cancel := context.WithTimeout(ctx, 5*time.Minute)
	defer cancel()
	req, err := http.NewRequestWithContext(ctx, http.MethodGet, strings.TrimRight(s.cfg.URL, "/")+"/api/event", nil)
	if err != nil {
		return fmt.Errorf("harness event request: %w", err)
	}
	if s.cfg.Password != nil {
		req.SetBasicAuth("opencode", s.cfg.Password())
	}
	req.Header.Set("Accept", "text/event-stream")
	client := &http.Client{}
	if s.cfg.HTTP != nil {
		*client = *s.cfg.HTTP
	}
	client.Timeout = 0 // The stream context owns the deadline, rather than the ordinary RPC timeout.
	client.CheckRedirect = func(*http.Request, []*http.Request) error { return http.ErrUseLastResponse }
	resp, err := client.Do(req)
	if err != nil {
		return fmt.Errorf("harness event subscribe: %w", err)
	}
	defer resp.Body.Close()
	if resp.StatusCode != http.StatusOK {
		return errors.New("harness event subscription refused")
	}
	return readSSE(ctx, resp.Body, func(ctx context.Context, data []byte) error {
		completion, ok := decodeCompletion(data)
		if !ok || s.seen[completion] {
			return nil
		}
		if err := s.admitCompletion(ctx, completion, emit); err != nil {
			return err
		}
		s.remember(completion)
		return nil
	})
}

func (s *Subscriber) admitCompletion(ctx context.Context, completion Completion, emit func(context.Context, Event) error) error {
	backoff := s.cfg.BackoffMin
	for ctx.Err() == nil {
		if err := emit(ctx, Event{Completion: &completion}); err == nil {
			return nil
		}
		// Retain the identifiers while admission is blocked; the volatile stream cannot replay them.
		s.cfg.Log.Warn("harness completion admission refused", "retryIn", backoff.String())
		if !wait(ctx, backoff) {
			break
		}
		backoff = min(backoff*2, s.cfg.BackoffMax)
	}
	return fmt.Errorf("harness completion admission: %w", ctx.Err())
}

func (s *Subscriber) remember(completion Completion) {
	if len(s.order) == maxSeen {
		delete(s.seen, s.order[s.next])
		s.order[s.next] = completion
		s.next = (s.next + 1) % maxSeen
	} else {
		s.order = append(s.order, completion)
	}
	s.seen[completion] = true
}

func decodeCompletion(data []byte) (Completion, bool) {
	// V2EventEncoded is JSON text; accept both direct SSE JSON and a JSON string encoding it.
	if len(data) > 0 && data[0] == '"' {
		var encoded string
		if json.Unmarshal(data, &encoded) != nil {
			return Completion{}, false
		}
		data = []byte(encoded)
	}
	var event struct {
		Type string
		Data struct {
			SessionID          string
			AssistantMessageID string
			Finish             string
		}
	}
	if json.Unmarshal(data, &event) != nil || event.Type != "session.step.ended" {
		return Completion{}, false
	}
	completion := Completion{event.Data.SessionID, event.Data.AssistantMessageID}
	switch event.Data.Finish {
	case "stop", "length", "tool-calls", "content-filter", "error", "unknown":
		return completion, validIdentifier(completion.SessionID) && validIdentifier(completion.MessageID)
	}
	return Completion{}, false
}

func validIdentifier(id string) bool {
	return utf8.ValidString(id) && utf8.RuneCountInString(id) >= 1 && utf8.RuneCountInString(id) <= 100 && !strings.ContainsRune(id, 0)
}

func readSSE(ctx context.Context, body io.Reader, dispatch func(context.Context, []byte) error) error {
	scanner := bufio.NewScanner(body)
	scanner.Buffer(make([]byte, 4096), maxEvent)
	var data []byte
	for scanner.Scan() {
		if err := ctx.Err(); err != nil {
			return err
		}
		line := scanner.Text()
		if line == "" {
			if err := dispatchSSE(ctx, data, dispatch); err != nil {
				return err
			}
			data = data[:0]
			continue
		}
		if !strings.HasPrefix(line, "data:") {
			continue
		}
		value := strings.TrimPrefix(strings.TrimPrefix(line, "data:"), " ")
		if len(data)+len(value)+1 > maxEvent {
			return errors.New("harness event too large")
		}
		data = append(data, value...)
		data = append(data, '\n')
	}
	if err := scanner.Err(); err != nil {
		return fmt.Errorf("harness event read: %w", err)
	}
	return io.EOF
}

func dispatchSSE(ctx context.Context, data []byte, dispatch func(context.Context, []byte) error) error {
	if len(data) == 0 {
		return nil
	}
	return dispatch(ctx, data[:len(data)-1])
}

func (s *Subscriber) profiles(ctx context.Context, emit func(context.Context, Event) error) {
	if s.cfg.Profile == nil {
		return
	}
	var last *Profile
	for ctx.Err() == nil {
		profile, ok := s.cfg.Profile()
		if !ok {
			last = nil
		}
		if ok && validProfile(profile) && (last == nil || *last != profile) {
			if err := emit(ctx, Event{Profile: &profile}); err == nil {
				last = &profile
			} else {
				s.cfg.Log.Warn("harness profile admission refused")
			}
		}
		if !wait(ctx, time.Second) {
			return
		}
	}
}

func validProfile(profile Profile) bool {
	if profile.Revision <= 0 || profile.Revision > 9007199254740991 || !profile.Live {
		return false
	}
	switch profile.Provider {
	case "openrouter", "deepseek", "openai", "openai-chatgpt":
		return true
	}
	return false
}

func wait(ctx context.Context, duration time.Duration) bool {
	timer := time.NewTimer(duration)
	defer timer.Stop()
	select {
	case <-ctx.Done():
		return false
	case <-timer.C:
		return true
	}
}
