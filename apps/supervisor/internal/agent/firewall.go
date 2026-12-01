package agent

import (
	"bytes"
	"context"
	"fmt"
	"log/slog"
	"net/netip"
	"os"
	"os/exec"
	"path/filepath"
	"regexp"
	"strconv"
	"strings"
	"time"
)

// FirewallRule is one inbound rule as the hub hands it over. Its description is never written
// out: it is free text, and the rules file is parsed by nft.
type FirewallRule struct {
	Protocol  string   `json:"protocol"`
	Port      string   `json:"port"`
	SourceIPs []string `json:"sourceIps"`
}

var portPattern = regexp.MustCompile(`^(\d{1,5})(?:-(\d{1,5}))?$`)

// RenderFirewall turns the rules into nft statements for the input chain the image defines,
// which drops whatever they do not accept. Everything is checked again here, so nothing the hub
// hands over reaches nft unless it is a protocol, a port and an address.
func RenderFirewall(rules []FirewallRule) (string, error) {
	var b strings.Builder
	b.WriteString("# Written by the supervisor from the workspace's firewall rules.\n")
	for i, r := range rules {
		v4, v6, err := sources(r.SourceIPs)
		if err != nil {
			return "", fmt.Errorf("rule %d: %w", i, err)
		}
		var match4, match6 string
		switch r.Protocol {
		case "tcp", "udp":
			port, err := ports(r.Port)
			if err != nil {
				return "", fmt.Errorf("rule %d: %w", i, err)
			}
			match4 = r.Protocol + " dport " + port
			match6 = match4
		case "icmp":
			if r.Port != "" {
				return "", fmt.Errorf("rule %d: an icmp rule has no port", i)
			}
			match4, match6 = "meta l4proto icmp", "meta l4proto ipv6-icmp"
		default:
			return "", fmt.Errorf("rule %d: protocol %q is not tcp, udp or icmp", i, r.Protocol)
		}
		if len(v4) > 0 {
			fmt.Fprintf(&b, "ip saddr { %s } %s accept\n", strings.Join(v4, ", "), match4)
		}
		if len(v6) > 0 {
			fmt.Fprintf(&b, "ip6 saddr { %s } %s accept\n", strings.Join(v6, ", "), match6)
		}
	}
	return b.String(), nil
}

func ports(port string) (string, error) {
	m := portPattern.FindStringSubmatch(port)
	if m == nil {
		return "", fmt.Errorf("port %q is not a port or a range", port)
	}
	start, _ := strconv.Atoi(m[1])
	end := start
	if m[2] != "" {
		end, _ = strconv.Atoi(m[2])
	}
	if start < 1 || end > 65535 || start > end {
		return "", fmt.Errorf("port %q is out of range", port)
	}
	if start == end {
		return strconv.Itoa(start), nil
	}
	return fmt.Sprintf("%d-%d", start, end), nil
}

// sources splits the networks by family. None at all lets in no one rather than anyone: the hub
// always names anywhere explicitly, so an empty list is not one it sent.
func sources(given []string) (v4, v6 []string, err error) {
	for _, s := range given {
		p, err := netip.ParsePrefix(s)
		if err != nil {
			a, aerr := netip.ParseAddr(s)
			if aerr != nil {
				return nil, nil, fmt.Errorf("source %q is not an address or network", s)
			}
			p = netip.PrefixFrom(a, a.BitLen())
		}
		p = p.Masked()
		if p.Addr().Is4() {
			v4 = append(v4, p.String())
		} else {
			v6 = append(v6, p.String())
		}
	}
	return v4, v6, nil
}

type FirewallReport struct {
	State string         `json:"state"`
	Rules []FirewallRule `json:"rules"`
}

func (s *Supervisor) firewallCommand(args ...string) ([]byte, error) {
	if s.FirewallCommand != nil {
		return s.FirewallCommand(args...)
	}
	ctx, cancel := context.WithTimeout(context.Background(), 5*time.Second)
	defer cancel()
	return exec.CommandContext(ctx, "/usr/sbin/nft", args...).Output()
}

func (s *Supervisor) verifyFirewall(log *slog.Logger) {
	if s.firewallReport.State != "applied" {
		return
	}
	live, err := s.firewallCommand("-s", "list", "table", "inet", "workspaced")
	if err != nil || !bytes.Equal(live, s.firewallSnapshot) {
		s.firewallReport.State = "failed"
		log.Warn("firewall no longer matches the confirmed table")
	}
}

// The saved file is not evidence of kernel application: reload it after a failure or
// supervisor restart, even when its contents have not changed.
func (s *Supervisor) applyFirewall(rules []FirewallRule, log *slog.Logger) {
	s.firewallMu.Lock()
	defer s.firewallMu.Unlock()
	if s.FirewallFile == "" {
		return
	}
	dir := filepath.Dir(s.FirewallFile)
	if _, err := os.Stat(dir); err != nil {
		return
	}
	text, err := RenderFirewall(rules)
	previous := s.firewallReport
	s.firewallReport = &FirewallReport{State: "failed", Rules: rules}
	if err != nil {
		log.Error("firewall rules refused, keeping the ones applied", "error", err.Error())
		return
	}
	if current, err := os.ReadFile(s.FirewallFile); err == nil && bytes.Equal(current, []byte(text)) {
		if previous != nil && previous.State == "applied" && s.firewallApplied == text {
			s.firewallReport.State = "applied"
			return
		}
		s.loadFirewall(text, log)
		return
	}
	tmp, err := os.CreateTemp(dir, ".rules-*")
	if err != nil {
		log.Error("firewall rules not written", "error", err.Error())
		return
	}
	defer os.Remove(tmp.Name())
	_, werr := tmp.WriteString(text)
	cerr := tmp.Close()
	if werr != nil || cerr != nil {
		log.Error("firewall rules not written", "error", errString(firstErr(werr, cerr)))
		return
	}
	// Renamed into place, so a boot-time load never reads a half-written file.
	if err := os.Rename(tmp.Name(), s.FirewallFile); err != nil {
		log.Error("firewall rules not written", "error", err.Error())
		return
	}
	log.Info("firewall rules written", "rules", len(rules))
	s.loadFirewall(text, log)
}

func (s *Supervisor) loadFirewall(text string, log *slog.Logger) {
	config := s.FirewallConfig
	if config == "" {
		config = "/etc/nftables.conf"
	}
	if err := s.upgradeFirewall(config); err != nil {
		log.Error("firewall connection policy not upgraded", "error", err.Error())
		return
	}
	if _, err := s.firewallCommand("-f", config); err != nil {
		log.Error("firewall rules not applied", "error", err.Error())
		return
	}
	live, err := s.firewallCommand("-s", "list", "table", "inet", "workspaced")
	if err != nil || len(live) == 0 {
		log.Error("firewall table could not be confirmed")
		return
	}
	s.firewallSnapshot = live
	s.firewallApplied = text
	s.firewallReport.State = "applied"
}

var legacyEstablished = regexp.MustCompile(`(?m)^([ \t]*)ct state established,related accept[ \t]*$`)
var strictEstablished = regexp.MustCompile(`(?m)^[ \t]*ct state established,related ct direction reply accept[ \t]*$`)

// Only the image's known bypass is migrated; an unfamiliar policy needs operator review.
func restrictEstablished(config []byte) ([]byte, error) {
	legacy := len(legacyEstablished.FindAll(config, -1))
	strict := len(strictEstablished.FindAll(config, -1))
	if legacy == 0 && strict == 1 {
		return config, nil
	}
	if legacy != 1 || strict != 0 {
		return nil, fmt.Errorf("unrecognized established-connection policy")
	}
	return legacyEstablished.ReplaceAll(config,
		[]byte("${1}ct state established,related ct direction reply accept")), nil
}

func (s *Supervisor) upgradeFirewall(path string) error {
	current, err := os.ReadFile(path)
	if err != nil {
		return err
	}
	next, err := restrictEstablished(current)
	if err != nil || bytes.Equal(current, next) {
		return err
	}
	info, err := os.Stat(path)
	if err != nil {
		return err
	}
	tmp, err := os.CreateTemp(filepath.Dir(path), ".workspaced-firewall-*")
	if err != nil {
		return err
	}
	defer os.Remove(tmp.Name())
	_, writeErr := tmp.Write(next)
	modeErr := tmp.Chmod(info.Mode().Perm())
	closeErr := tmp.Close()
	if err := firstErr(writeErr, modeErr, closeErr); err != nil {
		return err
	}
	// Validate the whole table before replacing the file used on the next boot.
	if _, err := s.firewallCommand("-c", "-f", tmp.Name()); err != nil {
		return fmt.Errorf("firewall connection policy refused: %w", err)
	}
	return os.Rename(tmp.Name(), path)
}

func firstErr(errs ...error) error {
	for _, err := range errs {
		if err != nil {
			return err
		}
	}
	return nil
}
