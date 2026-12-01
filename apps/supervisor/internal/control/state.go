package control

import (
	"bytes"
	"context"
	"encoding/json"
	"errors"
	"io"
	"regexp"
	"strings"
	"time"
)

// DesiredState is a complete, nonsecret state.v1 snapshot.
type DesiredState struct {
	Revision int64            `json:"revision"`
	Harness  DesiredHarness   `json:"harness"`
	Firewall *DesiredFirewall `json:"firewall"`
	Tasks    TaskPolicy       `json:"tasks"`
}

type DesiredHarness struct {
	Image             string            `json:"image"`
	Environment       map[string]string `json:"environment"`
	RestartGeneration int64             `json:"restartGeneration"`
}

type DesiredFirewall struct {
	Rules []StateFirewallRule `json:"rules"`
}

type StateFirewallRule struct {
	Protocol  string   `json:"protocol"`
	Port      string   `json:"port,omitempty"`
	SourceIPs []string `json:"sourceIps"`
}

type TaskPolicy struct {
	Enabled bool `json:"enabled"`
}

func validDesired(p map[string]any) bool {
	if _, ok := integer(p["revision"], 1, 9007199254740991); !ok {
		return false
	}
	h, ok := p["harness"].(map[string]any)
	if !ok || strings.TrimSpace(stringValue(h["image"])) == "" {
		return false
	}
	if _, ok := integer(h["restartGeneration"], 0, 9007199254740991); !ok {
		return false
	}
	if !validDesiredEnvironment(h["environment"]) {
		return false
	}
	firewall, present := p["firewall"]
	if !present {
		return false
	}
	if firewall != nil {
		f, ok := firewall.(map[string]any)
		if !ok || !validRules(f["rules"]) {
			return false
		}
	}
	tasks, ok := p["tasks"].(map[string]any)
	return ok && isBool(tasks["enabled"])
}

func validDesiredEnvironment(value any) bool {
	env, ok := value.(map[string]any)
	if !ok {
		return false
	}
	namePattern := regexp.MustCompile(`^[A-Za-z_][A-Za-z0-9_]{0,99}$`)
	for name, value := range env {
		if !namePattern.MatchString(name) || !isString(value) || strings.ContainsRune(stringValue(value), 0) {
			return false
		}
	}
	return true
}

// StateEnabled is scoped to the current negotiated connection.
func (c *Client) StateEnabled() bool {
	c.mu.Lock()
	defer c.mu.Unlock()
	return c.active != nil && c.active.stateDesired != nil
}

func (c *Client) observedRevision() int64 {
	if c.cfg.ObservedRevision != nil {
		return c.cfg.ObservedRevision()
	}
	return 0
}

func (c *Client) capabilities() []string {
	capabilities := []string{"control.v1", "events.v1", "tasks.v1"}
	if c.cfg.ApplyDesired != nil {
		capabilities = append(capabilities, "state.v1")
		if c.cfg.Secrets != nil {
			capabilities = append(capabilities, "secrets.v1")
		}
	}
	if c.cfg.Streams != nil && c.cfg.Streams.Proxy != nil {
		capabilities = append(capabilities, "streams.v1")
	}
	if c.cfg.HarnessEvents != nil {
		capabilities = append(capabilities, "harness-events.v1")
	}
	return capabilities
}

// receiveDesired acknowledges before handing the document to the bounded worker queue.
func (c *Client) receiveDesired(ctx context.Context, s *session, e envelope) error {
	if s.stateDesired == nil {
		return c.sendError(ctx, s.conn, e.ID, "capability_required")
	}
	ack, err := newEnvelope("ack", &e.ID, map[string]any{})
	if err != nil {
		return err
	}
	if err := c.write(ctx, s.conn, ack); err != nil {
		return err
	}
	select {
	case queued := <-s.stateDesired:
		if desiredRevision(queued) > desiredRevision(e) {
			e = queued
		}
	default:
	}
	s.stateDesired <- e
	return nil
}

func desiredRevision(e envelope) int64 {
	var d DesiredState
	_ = json.Unmarshal(e.Payload, &d)
	return d.Revision
}

func (c *Client) runState(ctx context.Context, s *session) {
	var current envelope
	var highest int64
	for ctx.Err() == nil {
		if current.ID == "" {
			select {
			case <-ctx.Done():
				return
			case current = <-s.stateDesired:
			}
		}
		if desiredRevision(current) < highest {
			current = envelope{}
			continue
		}
		highest = desiredRevision(current)
		current = c.convergeState(ctx, s, current)
	}
}

func (c *Client) convergeState(ctx context.Context, s *session, current envelope) envelope {
	backoff := c.cfg.BackoffMin
	for ctx.Err() == nil {
		report, failed, err := c.applyState(ctx, current)
		if err != nil {
			s.conn.CloseNow()
			return envelope{}
		}
		next, stopped := c.reportState(ctx, s, report, desiredRevision(current))
		if stopped || next.ID != "" {
			return next
		}
		if !failed {
			return envelope{}
		}
		next, stopped = waitDesired(ctx, s, desiredRevision(current), backoff)
		if stopped || next.ID != "" {
			return next
		}
		backoff = min(backoff*2, c.cfg.BackoffMax)
	}
	return envelope{}
}

func (c *Client) applyState(ctx context.Context, current envelope) (envelope, bool, error) {
	var document DesiredState
	_ = json.Unmarshal(current.Payload, &document)
	err := c.cfg.ApplyDesired(ctx, document)
	if ctx.Err() != nil {
		return envelope{}, false, ctx.Err()
	}
	result, detail := "ok", ""
	if err != nil {
		// Application diagnostics must never expose Docker bodies or environment values.
		result, detail = "failed", "Desired state application failed; retrying convergence"
		c.cfg.Log.Warn("desired state application failed", "revision", document.Revision)
	}
	report, createErr := newEnvelope("state.applied", &current.ID, map[string]any{"revision": document.Revision, "result": result, "detail": detail})
	return report, err != nil, createErr
}

// reportState retries the identical envelope until acknowledged or superseded by newer state.
func (c *Client) reportState(ctx context.Context, s *session, report envelope, revision int64) (envelope, bool) {
	backoff := c.cfg.BackoffMin
	for ctx.Err() == nil {
		if err := c.write(ctx, s.conn, report); err != nil {
			s.conn.CloseNow()
			return envelope{}, true
		}
		next, retry, stopped := c.awaitStateAck(ctx, s, report, revision, c.cfg.Timeout+backoff)
		if stopped || !retry {
			return next, stopped
		}
		backoff = min(backoff*2, c.cfg.BackoffMax)
	}
	return envelope{}, true
}

func (c *Client) awaitStateAck(ctx context.Context, s *session, report envelope, revision int64, timeout time.Duration) (envelope, bool, bool) {
	timer := time.NewTimer(timeout)
	defer timer.Stop()
	for {
		select {
		case <-ctx.Done():
			return envelope{}, false, true
		case next := <-s.stateDesired:
			if desiredRevision(next) > revision {
				return next, false, false
			}
		case reply := <-s.stateReplies:
			action, delay := stateReportReply(reply, report.ID)
			switch action {
			case "ack":
				return envelope{}, false, false
			case "retry":
				timer.Reset(max(timeout, delay))
			case "terminal":
				c.cfg.Log.Warn("desired state report refused; waiting for a newer revision", "revision", revision)
				next, stopped := waitDesired(ctx, s, revision, 0)
				return next, false, stopped
			}
		case <-timer.C:
			return envelope{}, true, false
		}
	}
}

func stateReportReply(reply envelope, id string) (string, time.Duration) {
	if reply.Re == nil || *reply.Re != id {
		return "ignore", 0
	}
	if reply.Type == "ack" {
		return "ack", 0
	}
	var failure struct {
		Code         string
		RetryAfterMs int64
	}
	_ = json.Unmarshal(reply.Payload, &failure)
	if failure.Code == "rate_limited" || failure.Code == "unavailable" {
		return "retry", time.Duration(failure.RetryAfterMs) * time.Millisecond
	}
	return "terminal", 0
}

func waitDesired(ctx context.Context, s *session, revision int64, delay time.Duration) (envelope, bool) {
	var retry <-chan time.Time
	if delay > 0 {
		timer := time.NewTimer(delay)
		defer timer.Stop()
		retry = timer.C
	}
	for {
		select {
		case <-ctx.Done():
			return envelope{}, true
		case next := <-s.stateDesired:
			if desiredRevision(next) > revision {
				return next, false
			}
		case <-retry:
			return envelope{}, false
		}
	}
}

func validStateDetail(p map[string]any) bool {
	detail, exists := p["detail"]
	return !exists || (isString(detail) && len(stringValue(detail)) <= 1024)
}

// DecodeDesired validates persisted snapshots using the same rules as received documents.
func DecodeDesired(data []byte) (DesiredState, error) {
	if len(data) > maxControl {
		return DesiredState{}, errors.New("desired state exceeds size limit")
	}
	d := json.NewDecoder(bytes.NewReader(data))
	d.UseNumber()
	value, err := readJSON(d, 0)
	if err != nil {
		return DesiredState{}, errors.New("invalid desired state JSON")
	}
	p, ok := value.(map[string]any)
	if !ok || !validDesired(p) {
		return DesiredState{}, errors.New("invalid desired state document")
	}
	if _, err := d.Token(); err != io.EOF {
		return DesiredState{}, errors.New("trailing desired state JSON")
	}
	var document DesiredState
	if err := json.Unmarshal(data, &document); err != nil {
		return DesiredState{}, errors.New("invalid desired state values")
	}
	return document, nil
}
