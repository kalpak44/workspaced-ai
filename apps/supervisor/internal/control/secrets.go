package control

import (
	"context"
	"encoding/json"
	"errors"
	"time"

	"github.com/kalpak44/workspaced-ai/apps/supervisor/internal/secrets"
)

// WaitInitial bounds startup negotiation so legacy hubs can still start a harness.
func (c *Client) WaitInitial(ctx context.Context) {
	timer := time.NewTimer(c.cfg.Timeout)
	defer timer.Stop()
	select {
	case <-c.initial:
	case <-ctx.Done():
	case <-timer.C:
	}
}

// SecretsEnabled retains the last welcome decision during reconnect, so local
// harness recovery can still use its credentials while the socket is down.
func (c *Client) SecretsEnabled() bool {
	return c.secretsEnabled.Load()
}

func (c *Client) secretMessage(ctx context.Context, s *session, e envelope) error {
	if !s.secrets {
		return c.sendError(ctx, s.conn, e.ID, "capability_required")
	}
	var p struct {
		Name  string `json:"name"`
		Value string `json:"value"`
	}
	_ = json.Unmarshal(e.Payload, &p)
	var err error
	typ := "ack"
	var payload any = map[string]any{}
	switch e.Type {
	case "secrets.put":
		err = c.cfg.Secrets.Put(ctx, p.Name, p.Value)
	case "secrets.delete":
		err = c.cfg.Secrets.Delete(ctx, p.Name)
	case "secrets.list":
		typ = "secrets.list.result"
		var names []secrets.Name
		names, err = c.cfg.Secrets.List(ctx)
		payload = map[string]any{"names": names}
	}
	if err != nil {
		code := "apply_failed"
		if errors.Is(err, secrets.ErrInvalid) || errors.Is(err, secrets.ErrFull) {
			code = "invalid_payload"
		}
		// Neither storage errors nor the envelope can enter logs or error replies.
		return c.sendError(ctx, s.conn, e.ID, code)
	}
	reply, err := newEnvelope(typ, &e.ID, payload)
	if err != nil {
		return err
	}
	return c.write(ctx, s.conn, reply)
}

func validSecretPayload(typ string, p map[string]any) bool {
	switch typ {
	case "secrets.put":
		value, ok := p["value"].(string)
		return secrets.ValidName(stringValue(p["name"])) && ok && secrets.ValidValue(value)
	case "secrets.delete":
		return secrets.ValidName(stringValue(p["name"]))
	case "secrets.list":
		return true
	case "secrets.list.result":
		names, ok := p["names"].([]any)
		if !ok || len(names) > secrets.MaxSecrets {
			return false
		}
		previous := ""
		for _, entry := range names {
			name, ok := entry.(map[string]any)
			n, hash := stringValue(name["name"]), stringValue(name["sha256"])
			if !ok || !secrets.ValidName(n) || n <= previous || len(hash) != 64 || !lowerHex(hash) {
				return false
			}
			previous = n
		}
		return true
	}
	return false
}

func lowerHex(value string) bool {
	for _, c := range value {
		if (c < '0' || c > '9') && (c < 'a' || c > 'f') {
			return false
		}
	}
	return true
}
