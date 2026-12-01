package agent

import (
	"context"
	"crypto/ed25519"
	"fmt"
	"net/http"
	"net/http/httptest"
	"testing"
	"time"
)

func TestHarnessProfilePublishedOnlyAfterReadinessProof(t *testing.T) {
	hub, server := newHub(t, http.StatusNoContent)
	key := ed25519.NewKeyFromSeed(make([]byte, 32))
	hub.pub = key.Public().(ed25519.PublicKey)
	hub.harness.Revision = 42
	hub.harness.Environment["WORKSPACED_AI_PROVIDER"] = "openai-chatgpt"
	checking := make(chan struct{}, 1)
	release := make(chan struct{})
	harness := httptest.NewServer(http.HandlerFunc(func(w http.ResponseWriter, r *http.Request) {
		user, pass, ok := r.BasicAuth()
		if !ok || user != "opencode" || pass != "pw-0" || r.URL.Path != "/api/config" {
			t.Error("invalid managed profile readiness request")
		}
		checking <- struct{}{}
		select {
		case <-r.Context().Done():
			return
		case <-release:
		}
		fmt.Fprint(w, `[{"type":"document","path":"/etc/opencode/opencode.json","info":{"policies":[{"action":"provider.use","resource":"*","effect":"deny"},{"action":"provider.use","resource":"openai","effect":"allow"}],"model":{"providerID":"openai"},"agents":{"title":{"model":{"providerID":"openai"}}}}}]`)
	}))
	t.Cleanup(harness.Close)
	docker := newFakeDocker(t)
	s := &Supervisor{HTTP: harness.Client(), Docker: docker, HarnessURL: harness.URL, HealthURL: docker.healthURL,
		HealthTimeout: time.Second, HealthPoll: time.Millisecond, BackoffMin: time.Millisecond, BackoffMax: time.Millisecond}
	c := &Client{BaseURL: server.URL + "/api/v1", VMID: testVM, Key: key, HTTP: server.Client(), UserAgent: testUA, Now: time.Now}
	ctx, cancel := context.WithCancel(context.Background())
	done := make(chan struct{})
	go func() { defer close(done); s.bringUp(ctx, c, discardLog(), false) }()
	defer func() { cancel(); awaitControl(t, done) }()
	awaitControl(t, checking)
	if s.profile.Load() != nil {
		t.Fatal("profile published before the harness proved readiness")
	}
	close(release)
	awaitControl(t, done)
	profile := s.profile.Load()
	if profile == nil || profile.Revision != 42 || profile.Provider != "openai-chatgpt" || !profile.Live {
		t.Fatalf("verified profile=%+v", profile)
	}
	if hub.count("ready") != 1 {
		t.Fatal("legacy ready report changed")
	}
	hub.check()
}
