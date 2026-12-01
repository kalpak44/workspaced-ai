package harnessevents

import (
	"context"
	"encoding/json"
	"errors"
	"fmt"
	"io"
	"log/slog"
	"net/http"
	"net/http/httptest"
	"strings"
	"sync/atomic"
	"testing"
	"time"
)

const completed = `{"type":"session.step.ended","data":{"sessionID":"ses_one","assistantMessageID":"msg_one","finish":"stop","cost":1,"tokens":{"input":123},"native":{"content":"private content"}}}`

func receive[T any](t *testing.T, ch <-chan T) T {
	t.Helper()
	select {
	case value := <-ch:
		return value
	case <-time.After(5 * time.Second):
		t.Fatal("timed out waiting for harness")
	}
	var zero T
	return zero
}

func TestSSECompletionOnceAndResubscribeWithFreshCredentials(t *testing.T) {
	var attempts atomic.Int32
	var password atomic.Pointer[string]
	oldPassword, newPassword := "local-old", "local-new"
	password.Store(&oldPassword)
	srv := httptest.NewServer(http.HandlerFunc(func(w http.ResponseWriter, r *http.Request) {
		attempt := attempts.Add(1)
		user, pass, ok := r.BasicAuth()
		want := oldPassword
		if attempt > 1 {
			want = newPassword
		}
		if !ok || user != "opencode" || pass != want || r.URL.Path != "/api/event" || r.Header.Get("Accept") != "text/event-stream" {
			t.Error("invalid local event subscription")
			w.WriteHeader(http.StatusUnauthorized)
			return
		}
		w.Header().Set("Content-Type", "text/event-stream")
		fmt.Fprint(w, ": keepalive\r\n\r\nevent: native\r\n")
		fmt.Fprint(w, "data: {\"type\":\"session.text.delta\",\"data\":{\"text\":\"private content\"}}\r\n\r\n")
		fmt.Fprintf(w, "data: %s\r\n\r\ndata: %s\r\n\r\n", completed, completed)
		if attempt == 1 {
			password.Store(&newPassword)
			return // A harness restart drops the active stream.
		}
		encoded, _ := json.Marshal(strings.ReplaceAll(completed, "msg_one", "msg_two"))
		fmt.Fprintf(w, "data: %s\n\n", encoded)
		w.(http.Flusher).Flush()
		<-r.Context().Done()
	}))
	defer srv.Close()
	subscriber := New(Config{URL: srv.URL, HTTP: srv.Client(), Password: func() string { return *password.Load() },
		Log: slog.New(slog.NewTextHandler(io.Discard, nil)), BackoffMin: time.Millisecond, BackoffMax: time.Millisecond})
	ctx, cancel := context.WithCancel(context.Background())
	done := make(chan struct{})
	events := make(chan Event, 10)
	go func() {
		defer close(done)
		subscriber.Run(ctx, func(_ context.Context, event Event) error { events <- event; return nil })
	}()
	defer func() { cancel(); receive(t, done) }()
	for _, want := range []string{"msg_one", "msg_two"} {
		event := receive(t, events)
		if event.Completion == nil || event.Completion.SessionID != "ses_one" || event.Completion.MessageID != want || event.Profile != nil {
			t.Fatalf("unexpected notification: %+v", event)
		}
		data, _ := json.Marshal(event)
		if strings.Contains(string(data), "private") || strings.Contains(string(data), "tokens") {
			t.Fatal("forwarded harness content")
		}
	}
	cancel()
	receive(t, done)
	if len(events) != 0 || attempts.Load() != 2 {
		t.Fatal("duplicate completion or unexpected subscription")
	}
}

func TestCompletionValidationAndSSEFraming(t *testing.T) {
	for _, data := range []string{
		`{"type":"session.step.started","data":{"sessionID":"ses_one","assistantMessageID":"msg_one"}}`,
		`{"type":"session.step.failed","data":{"sessionID":"ses_one","assistantMessageID":"msg_one"}}`,
		`{"type":"session.execution.succeeded","data":{"sessionID":"ses_one"}}`,
		`{"type":"session.step.ended","data":{"sessionID":"ses_one","assistantMessageID":"msg_one"}}`,
		strings.ReplaceAll(completed, "msg_one", ""),
		strings.ReplaceAll(completed, "ses_one", strings.Repeat("x", 101)),
		`{"type":`,
	} {
		if _, ok := decodeCompletion([]byte(data)); ok {
			t.Errorf("accepted unrelated, incomplete or malformed event: %s", data)
		}
	}
	body := "id: evt_1\nevent: native\ndata: {\"type\":\"session.step.ended\",\ndata: \"data\":{\"sessionID\":\"s\",\"assistantMessageID\":\"m\",\"finish\":\"tool-calls\"}}\n\n"
	count := 0
	err := readSSE(context.Background(), strings.NewReader(body), func(_ context.Context, data []byte) error {
		count++
		if completion, ok := decodeCompletion(data); !ok || completion != (Completion{"s", "m"}) {
			t.Error("multiline event not decoded")
		}
		return nil
	})
	if !errors.Is(err, io.EOF) || count != 1 {
		t.Fatalf("SSE dispatch count=%d error=%v", count, err)
	}
	oversized := "data: " + strings.Repeat("x", maxEvent/2) + "\ndata: " + strings.Repeat("x", maxEvent/2) + "\n\n"
	if err := readSSE(context.Background(), strings.NewReader(oversized), func(context.Context, []byte) error {
		t.Fatal("oversized SSE event dispatched")
		return nil
	}); err == nil {
		t.Fatal("oversized event accepted")
	}
}

func TestProfileChangesUseVerifiedSnapshotAndRetryAdmission(t *testing.T) {
	var profile atomic.Pointer[Profile]
	initial := Profile{Revision: 7, Provider: "openai-chatgpt", Live: true}
	profile.Store(&initial)
	subscriber := New(Config{Profile: func() (Profile, bool) { return *profile.Load(), true }, Log: slog.New(slog.NewTextHandler(io.Discard, nil))})
	ctx, cancel := context.WithCancel(context.Background())
	done := make(chan struct{})
	events := make(chan Profile, 5)
	attempts := 0
	go func() {
		defer close(done)
		subscriber.profiles(ctx, func(_ context.Context, event Event) error {
			attempts++
			if attempts == 1 {
				return errors.New("outbox unavailable")
			}
			events <- *event.Profile
			return nil
		})
	}()
	defer func() { cancel(); receive(t, done) }()
	if got := receive(t, events); got != initial {
		t.Fatalf("profile=%+v", got)
	}
	next := Profile{Revision: 8, Provider: "deepseek", Live: true}
	profile.Store(&next)
	if got := receive(t, events); got != next {
		t.Fatalf("profile switch=%+v", got)
	}
}

func TestSubscriptionRefusalBacksOffAndCancellationStopsRequest(t *testing.T) {
	requests := make(chan time.Time, 3)
	srv := httptest.NewServer(http.HandlerFunc(func(w http.ResponseWriter, r *http.Request) {
		requests <- time.Now()
		w.WriteHeader(http.StatusUnauthorized)
	}))
	defer srv.Close()
	subscriber := New(Config{URL: srv.URL, BackoffMin: 30 * time.Millisecond, BackoffMax: 30 * time.Millisecond,
		Log: slog.New(slog.NewTextHandler(io.Discard, nil))})
	ctx, cancel := context.WithCancel(context.Background())
	done := make(chan struct{})
	go func() {
		defer close(done)
		subscriber.Run(ctx, func(context.Context, Event) error { t.Error("refused stream emitted event"); return nil })
	}()
	defer func() { cancel(); receive(t, done) }()
	first, second := receive(t, requests), receive(t, requests)
	if second.Sub(first) < 30*time.Millisecond {
		t.Fatal("subscription refusal skipped backoff")
	}
}

func TestCompletionRetriedUntilOutboxAdmission(t *testing.T) {
	subscriber := New(Config{BackoffMin: time.Millisecond, BackoffMax: time.Millisecond,
		Log: slog.New(slog.NewTextHandler(io.Discard, nil))})
	completion := Completion{SessionID: "s", MessageID: "m"}
	attempts := 0
	err := subscriber.admitCompletion(context.Background(), completion, func(_ context.Context, event Event) error {
		attempts++
		if *event.Completion != completion {
			t.Fatal("retry changed identifiers")
		}
		if attempts < 3 {
			return errors.New("outbox full")
		}
		return nil
	})
	if err != nil || attempts != 3 {
		t.Fatalf("admission attempts=%d error=%v", attempts, err)
	}
	ctx, cancel := context.WithCancel(context.Background())
	err = subscriber.admitCompletion(ctx, completion, func(context.Context, Event) error {
		cancel()
		return errors.New("outbox full")
	})
	if !errors.Is(err, context.Canceled) {
		t.Fatalf("cancellation error=%v", err)
	}
}
