package agent

import (
	"bytes"
	"encoding/json"
	"errors"
	"io"
	"log/slog"
	"net/http"
	"os"
	"path/filepath"
	"strings"
	"testing"
	"time"
)

func TestRenderFirewallSplitsFamiliesAndChecksEverything(t *testing.T) {
	got, err := RenderFirewall([]FirewallRule{
		{Protocol: "tcp", Port: "443", SourceIPs: []string{"0.0.0.0/0", "::/0"}},
		{Protocol: "udp", Port: "8000-8100", SourceIPs: []string{"203.0.113.7"}},
		{Protocol: "icmp", SourceIPs: []string{"10.0.0.0/8", "2001:db8::/32"}},
	})
	if err != nil {
		t.Fatal(err)
	}
	want := []string{
		"ip saddr { 0.0.0.0/0 } tcp dport 443 accept",
		"ip6 saddr { ::/0 } tcp dport 443 accept",
		"ip saddr { 203.0.113.7/32 } udp dport 8000-8100 accept",
		"ip saddr { 10.0.0.0/8 } meta l4proto icmp accept",
		"ip6 saddr { 2001:db8::/32 } meta l4proto ipv6-icmp accept",
	}
	for _, line := range want {
		if !strings.Contains(got, line+"\n") {
			t.Errorf("missing %q in\n%s", line, got)
		}
	}
}

func TestRenderFirewallRefusesAnythingButAProtocolPortAndAddress(t *testing.T) {
	for name, r := range map[string]FirewallRule{
		"protocol": {Protocol: "tcp; flush ruleset", Port: "80", SourceIPs: []string{"::/0"}},
		"port":     {Protocol: "tcp", Port: "80 accept", SourceIPs: []string{"::/0"}},
		"range":    {Protocol: "tcp", Port: "90-80", SourceIPs: []string{"::/0"}},
		"zero":     {Protocol: "udp", Port: "0", SourceIPs: []string{"::/0"}},
		"source":   {Protocol: "tcp", Port: "80", SourceIPs: []string{"1.2.3.4 } accept #"}},
		"icmpPort": {Protocol: "icmp", Port: "80", SourceIPs: []string{"::/0"}},
	} {
		if _, err := RenderFirewall([]FirewallRule{r}); err == nil {
			t.Errorf("%s: accepted %+v", name, r)
		}
	}
}

func TestApplyFirewallWritesOnlyWhereTheImageLooksAndOnlyChanges(t *testing.T) {
	dir := filepath.Join(t.TempDir(), "firewall.d")
	s := &Supervisor{FirewallFile: filepath.Join(dir, "rules.nft")}
	log := discardLog()
	rules := []FirewallRule{{Protocol: "tcp", Port: "80", SourceIPs: []string{"0.0.0.0/0"}}}

	s.applyFirewall(rules, log)
	if _, err := os.Stat(s.FirewallFile); !os.IsNotExist(err) {
		t.Fatalf("wrote rules for an image without the directory: %v", err)
	}

	if err := os.Mkdir(dir, 0o700); err != nil {
		t.Fatal(err)
	}
	s.applyFirewall(rules, log)
	first, err := os.Stat(s.FirewallFile)
	if err != nil {
		t.Fatal(err)
	}
	time.Sleep(10 * time.Millisecond)
	s.applyFirewall(rules, log)
	if again, _ := os.Stat(s.FirewallFile); !again.ModTime().Equal(first.ModTime()) {
		t.Error("rewrote an unchanged file")
	}

	s.applyFirewall([]FirewallRule{{Protocol: "bogus"}}, log)
	if text, _ := os.ReadFile(s.FirewallFile); !strings.Contains(string(text), "tcp dport 80") {
		t.Errorf("a refused set replaced the applied one:\n%s", text)
	}
	if entries, _ := os.ReadDir(dir); len(entries) != 1 {
		t.Errorf("left %d files behind", len(entries))
	}
}

func TestHeartbeatAppliesTheRulesItCarriesAndKeepsThemOnNull(t *testing.T) {
	h, srv := newHub(t, http.StatusNoContent)
	h.firewall = `[{"protocol":"tcp","port":"8080","sourceIps":["0.0.0.0/0"],"description":"x"}]`
	f := newFixture(t, srv.URL, true)
	dir := filepath.Join(t.TempDir(), "firewall.d")
	if err := os.Mkdir(dir, 0o700); err != nil {
		t.Fatal(err)
	}
	file := filepath.Join(dir, "rules.nft")
	stop := f.startWith(t, newFakeDocker(t), func(s *Supervisor) { s.FirewallFile = file })
	waitFor(t, "rules written", func() bool {
		text, _ := os.ReadFile(file)
		return strings.Contains(string(text), "tcp dport 8080 accept")
	})
	h.mu.Lock()
	h.firewall = "null"
	h.mu.Unlock()
	beats := h.count("heartbeat")
	waitFor(t, "a heartbeat without rules", func() bool { return h.count("heartbeat") >= beats+2 })
	stop()
	h.check()
	if text, _ := os.ReadFile(file); !strings.Contains(string(text), "tcp dport 8080 accept") {
		t.Errorf("a null firewall dropped the applied rules:\n%s", text)
	}
}

func discardLog() *slog.Logger {
	return slog.New(slog.NewTextHandler(io.Discard, nil))
}

func TestFirewallConfirmsKernelApplicationAndRetriesUnchangedFiles(t *testing.T) {
	file := filepath.Join(t.TempDir(), "rules.nft")
	fail := true
	live := "table inet workspaced { chain input { policy drop; tcp dport 80 accept; } }"
	loads := 0
	s := &Supervisor{FirewallFile: file, FirewallConfig: testFirewallConfig(t), FirewallCommand: func(args ...string) ([]byte, error) {
		if args[0] == "-f" {
			loads++
			if fail {
				return nil, errors.New("nft rejected the transaction")
			}
			return nil, nil
		}
		return []byte(live), nil
	}}
	rules := []FirewallRule{{Protocol: "tcp", Port: "80", SourceIPs: []string{"0.0.0.0/0"}}}
	s.applyFirewall(rules, discardLog())
	if s.firewallReport.State != "failed" {
		t.Fatal("reported success before nft accepted the rules")
	}
	fail = false
	s.applyFirewall(rules, discardLog())
	if loads != 2 || s.firewallReport.State != "applied" {
		t.Fatal("did not retry an unchanged saved file")
	}
	s.applyFirewall(rules, discardLog())
	if loads != 2 {
		t.Fatal("reloaded confirmed unchanged rules")
	}
	var body struct{ FirewallReport FirewallReport }
	if err := json.Unmarshal(s.report(discardLog()), &body); err != nil {
		t.Fatal(err)
	}
	if body.FirewallReport.State != "applied" {
		t.Fatal("confirmation missing from heartbeat")
	}
	live = "table inet workspaced { chain input { policy accept; } }"
	_ = s.report(discardLog())
	if s.firewallReport.State != "failed" {
		t.Fatal("kernel drift was reported as applied")
	}
	s.applyFirewall(rules, discardLog())
	if loads != 3 {
		t.Fatal("did not reapply rules after drift")
	}
}

func TestFirewallDoesNotTrustSavedFileAfterSupervisorRestart(t *testing.T) {
	file := filepath.Join(t.TempDir(), "rules.nft")
	rules := []FirewallRule{}
	rendered, _ := RenderFirewall(rules)
	if err := os.WriteFile(file, []byte(rendered), 0600); err != nil {
		t.Fatal(err)
	}
	loads := 0
	s := &Supervisor{FirewallFile: file, FirewallConfig: testFirewallConfig(t), FirewallCommand: func(args ...string) ([]byte, error) {
		if args[0] == "-f" {
			loads++
			return nil, nil
		}
		return []byte("table inet workspaced { chain input { policy drop; } }"), nil
	}}
	s.applyFirewall(rules, discardLog())
	if loads != 1 || s.firewallReport.State != "applied" {
		t.Fatal("trusted an unconfirmed file")
	}
}

func testFirewallConfig(t *testing.T) string {
	t.Helper()
	path := filepath.Join(t.TempDir(), "nftables.conf")
	if err := os.WriteFile(path, []byte("ct state established,related ct direction reply accept\n"), 0644); err != nil {
		t.Fatal(err)
	}
	return path
}

func TestFirewallUpgradesExistingConnectionPolicyOnlyAfterValidation(t *testing.T) {
	path := filepath.Join(t.TempDir(), "nftables.conf")
	legacy := []byte("table inet workspaced {\n  chain input {\n    ct state established,related accept\n    iif lo accept\n  }\n}\n")
	if err := os.WriteFile(path, legacy, 0640); err != nil {
		t.Fatal(err)
	}
	refuse := true
	checks := 0
	s := &Supervisor{FirewallCommand: func(args ...string) ([]byte, error) {
		if args[0] != "-c" || args[1] != "-f" {
			t.Fatalf("unexpected command: %v", args)
		}
		candidate, err := os.ReadFile(args[2])
		if err != nil {
			t.Fatal(err)
		}
		if !strings.Contains(string(candidate), "ct direction reply accept") {
			t.Fatal("candidate still permits established inbound traffic")
		}
		checks++
		if refuse {
			return nil, errors.New("invalid table")
		}
		return nil, nil
	}}
	if err := s.upgradeFirewall(path); err == nil {
		t.Fatal("accepted failed validation")
	}
	current, _ := os.ReadFile(path)
	if !bytes.Equal(current, legacy) {
		t.Fatal("changed the boot policy after validation failed")
	}
	refuse = false
	if err := s.upgradeFirewall(path); err != nil {
		t.Fatal(err)
	}
	current, _ = os.ReadFile(path)
	if strings.Contains(string(current), "ct state established,related accept") {
		t.Fatal("kept inbound bypass")
	}
	info, _ := os.Stat(path)
	if info.Mode().Perm() != 0640 {
		t.Fatal("changed config permissions")
	}
	if err := s.upgradeFirewall(path); err != nil {
		t.Fatal(err)
	}
	if checks != 2 {
		t.Fatal("revalidated an unchanged policy")
	}
}

func TestFirewallRefusesUnrecognizedOrAmbiguousConnectionPolicy(t *testing.T) {
	for _, config := range []string{
		"ct state established accept\n",
		"ct state established,related accept\nct state established,related accept\n",
		"ct state established,related accept\nct state established,related ct direction reply accept\n",
	} {
		if _, err := restrictEstablished([]byte(config)); err == nil {
			t.Fatalf("accepted ambiguous policy: %s", config)
		}
	}
}
