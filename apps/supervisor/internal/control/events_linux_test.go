//go:build linux

package control

import (
	"context"
	"encoding/json"
	"os"
	"syscall"
	"testing"

	"github.com/kalpak44/workspaced-ai/apps/supervisor/internal/watch"
)

func TestFirewallResultUsesWorkspaceOwnership(t *testing.T) {
	if os.Geteuid() != 0 {
		t.Skip("requires root to set workspace ownership")
	}
	cfg := eventConfig(t)
	cfg.ResultOwner = nil
	if err := os.WriteFile(requestFile(cfg, "request"), []byte("list\n"), 0644); err != nil {
		t.Fatal(err)
	}
	c, err := New(cfg)
	if err != nil {
		t.Fatal(err)
	}
	e, err := c.openEvents()
	if err != nil {
		t.Fatal(err)
	}
	data, info, err := watch.ReadFile(requestFile(cfg, "request"), 1024)
	if err != nil {
		t.Fatal(err)
	}
	if err := e.changed(context.Background(), watch.Change{Area: "firewall", Text: string(data), Fingerprint: watch.Fingerprint(data, info)}); err != nil {
		t.Fatal(err)
	}
	var event envelope
	_ = json.Unmarshal(e.queue.Entries()[0].Data, &event)
	var p struct {
		RequestID string `json:"requestId"`
	}
	_ = json.Unmarshal(event.Payload, &p)
	result, err := newEnvelope("firewall.result", nil, map[string]string{"requestId": p.RequestID, "text": "ok\n"})
	if err != nil {
		t.Fatal(err)
	}
	if err := e.result(result); err != nil {
		t.Fatal(err)
	}
	info, err = os.Stat(requestFile(cfg, "result"))
	if err != nil {
		t.Fatal(err)
	}
	stat := info.Sys().(*syscall.Stat_t)
	if stat.Uid != 1000 || stat.Gid != 1000 || info.Mode().Perm() != 0644 {
		t.Fatalf("result ownership/mode = %d:%d %o", stat.Uid, stat.Gid, info.Mode().Perm())
	}
}
