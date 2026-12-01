package control

import (
	"bytes"
	"context"
	"encoding/json"
	"fmt"
	"net/http"
	"net/http/httptest"
	"os"
	"path/filepath"
	"sync/atomic"
	"testing"

	"github.com/coder/websocket"
	"github.com/kalpak44/workspaced-ai/apps/supervisor/internal/harnessevents"
	"github.com/kalpak44/workspaced-ai/apps/supervisor/internal/outbox"
)

func TestHarnessEventsOutboxReplayAndProfile(t *testing.T) {
	cfg := eventConfig(t)
	requests := make(chan struct{}, 10)
	harness := httptest.NewServer(http.HandlerFunc(func(w http.ResponseWriter, r *http.Request) {
		requests <- struct{}{}
		w.Header().Set("Content-Type", "text/event-stream")
		fmt.Fprint(w, "data: {\"type\":\"session.step.ended\",\"data\":{\"sessionID\":\"ses_one\",\"assistantMessageID\":\"msg_one\",\"finish\":\"stop\",\"native\":{\"text\":\"private\"}}}\n\n")
		w.(http.Flusher).Flush()
		<-r.Context().Done()
	}))
	t.Cleanup(harness.Close)
	cfg.HarnessEvents = harnessevents.New(harnessevents.Config{URL: harness.URL, Log: cfg.Log, Profile: func() (harnessevents.Profile, bool) {
		return harnessevents.Profile{Revision: 42, Provider: "openai-chatgpt", Live: true}, true
	}})
	var connections atomic.Int32
	original := make(chan envelope, 1)
	replayed := make(chan struct{}, 1)
	profileReceived := make(chan struct{}, 10)
	hub := httptest.NewServer(http.HandlerFunc(func(w http.ResponseWriter, r *http.Request) {
		attempt := connections.Add(1)
		conn, err := websocket.Accept(w, r, nil)
		if err != nil {
			return
		}
		defer conn.CloseNow()
		hello, ok := welcomeHub(t, conn, []string{"control.v1", "events.v1", "harness-events.v1"})
		if !ok {
			return
		}
		var announced struct{ Capabilities []string }
		_ = json.Unmarshal(hello.Payload, &announced)
		if len(announced.Capabilities) != 4 || announced.Capabilities[2] != "tasks.v1" || announced.Capabilities[3] != "harness-events.v1" {
			t.Error("harness events capability not announced")
		}
		for {
			event, ok := readHub(t, conn)
			if !ok {
				return
			}
			if event.Type == "event.harness.profile" {
				if string(event.Payload) != `{"live":true,"provider":"openai-chatgpt","revision":42}` {
					t.Errorf("unexpected profile payload: %s", event.Payload)
				}
				if !writeHub(t, conn, "ack", &event.ID, map[string]any{}) {
					return
				}
				profileReceived <- struct{}{}
				continue
			}
			if event.Type != "event.harness.completion" || string(event.Payload) != `{"messageId":"msg_one","sessionId":"ses_one"}` {
				t.Errorf("unexpected completion payload: %s %s", event.Type, event.Payload)
				return
			}
			if attempt == 1 {
				original <- event
				return // Accepted at the hub, but no ack reached the supervisor.
			}
			first := <-original
			a, _ := json.Marshal(first)
			b, _ := json.Marshal(event)
			if !bytes.Equal(a, b) {
				t.Error("completion replay changed its envelope")
			}
			if !writeHub(t, conn, "ack", &event.ID, map[string]any{}) {
				return
			}
			replayed <- struct{}{}
			// Profiles may follow the completion when replay order is preserved.
			for {
				_, data, err := conn.Read(context.Background())
				if err != nil {
					return
				}
				var profile envelope
				if json.Unmarshal(data[5:], &profile) != nil || profile.Type != "event.harness.profile" {
					t.Error("duplicate completion after replay ack")
					return
				}
				if !writeHub(t, conn, "ack", &profile.ID, map[string]any{}) {
					return
				}
				profileReceived <- struct{}{}
			}
		}
	}))
	t.Cleanup(hub.Close)
	cfg.BaseURL = hub.URL
	startClient(t, cfg)
	receive(t, replayed)
	receive(t, profileReceived)
	receive(t, requests)
	waitForEmptyOutbox(t, cfg.StateDir)
}

func TestHarnessEventsNotSelectedRetainsQueueAndDoesNotSubscribe(t *testing.T) {
	for _, features := range [][]string{{"control.v1", "events.v1"}, {"control.v1", "harness-events.v1"}} {
		t.Run(fmt.Sprint(features), func(t *testing.T) {
			cfg := eventConfig(t)
			var subscriptions atomic.Int32
			harness := httptest.NewServer(http.HandlerFunc(func(w http.ResponseWriter, r *http.Request) {
				subscriptions.Add(1)
				w.WriteHeader(http.StatusInternalServerError)
			}))
			t.Cleanup(harness.Close)
			cfg.HarnessEvents = harnessevents.New(harnessevents.Config{URL: harness.URL, Log: cfg.Log})
			queue, err := outbox.Open(filepath.Join(cfg.StateDir, "outbox"))
			if err != nil {
				t.Fatal(err)
			}
			completion, _ := newEnvelope("event.harness.completion", nil, harnessevents.Completion{SessionID: "s", MessageID: "m"})
			data, _ := json.Marshal(completion)
			if err := queue.Put(data); err != nil {
				t.Fatal(err)
			}
			refresh, _ := newEnvelope("event.files.changed", nil, map[string]string{"area": "tasks"})
			data, _ = json.Marshal(refresh)
			if err := queue.Put(data); err != nil {
				t.Fatal(err)
			}
			checked := make(chan struct{}, 1)
			hub := httptest.NewServer(http.HandlerFunc(func(w http.ResponseWriter, r *http.Request) {
				conn, err := websocket.Accept(w, r, nil)
				if err != nil {
					return
				}
				defer conn.CloseNow()
				if _, ok := welcomeHub(t, conn, features); !ok {
					return
				}
				event, ok := readHub(t, conn)
				if !ok {
					return
				}
				if event.Type == "heartbeat" {
					writeHub(t, conn, "heartbeat.result", &event.ID, map[string]any{"status": nil, "firewall": nil})
				} else if event.ID != refresh.ID {
					t.Error("replayed harness event without capability")
				}
				checked <- struct{}{}
				conn.Read(context.Background())
			}))
			t.Cleanup(hub.Close)
			cfg.BaseURL = hub.URL
			client := startClient(t, cfg)
			receive(t, client.Ready())
			if len(features) == 2 && features[1] == "harness-events.v1" {
				if _, err := client.Heartbeat(context.Background(), nil, Harness{}); err != nil {
					t.Fatal(err)
				}
			}
			receive(t, checked)
			if subscriptions.Load() != 0 {
				t.Fatal("unnegotiated harness subscription started")
			}
			if _, err := os.Stat(filepath.Join(cfg.StateDir, "outbox", completion.ID+".json")); err != nil {
				t.Fatal("unnegotiated completion was removed from the outbox")
			}
		})
	}
}
