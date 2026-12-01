// Package control implements the supervisor's negotiated control.v1 connection.
package control

import (
	"bytes"
	"crypto/rand"
	"encoding/binary"
	"encoding/json"
	"errors"
	"io"
	"net/netip"
	"regexp"
	"strconv"
	"strings"
	"time"
	"unicode/utf8"

	"github.com/kalpak44/workspaced-ai/apps/supervisor/internal/tasks"
)

const maxControl = 524288

type protocolError struct {
	closeCode int
	code      string
	id        string
	silent    bool
}

func (e *protocolError) Error() string { return e.code }

type frame struct {
	typ     byte
	stream  uint32
	payload []byte
}

func decodeFrame(data []byte) (frame, error) {
	fail := func(code int) (frame, error) {
		return frame{}, &protocolError{closeCode: code, code: "invalid frame", silent: true}
	}
	if len(data) < 5 {
		return fail(1002)
	}
	f := frame{data[0], binary.BigEndian.Uint32(data[1:5]), data[5:]}
	if f.typ > 4 || (f.typ == 0) != (f.stream == 0) {
		return fail(1002)
	}
	limits := [...]int{maxControl, 65536, 32768, 1024, 4}
	if len(f.payload) > limits[f.typ] {
		return fail(1009)
	}
	if f.typ == 4 && len(f.payload) != 4 {
		return fail(1002)
	}
	return f, nil
}

func encodeFrame(f frame) ([]byte, error) {
	data := make([]byte, 5+len(f.payload))
	data[0] = f.typ
	binary.BigEndian.PutUint32(data[1:5], f.stream)
	copy(data[5:], f.payload)
	_, err := decodeFrame(data)
	return data, err
}

type envelope struct {
	V       int             `json:"v"`
	ID      string          `json:"id"`
	Type    string          `json:"type"`
	TS      string          `json:"ts"`
	Re      *string         `json:"re"`
	Payload json.RawMessage `json:"payload"`
}

func newEnvelope(typ string, re *string, payload any) (envelope, error) {
	id, err := newID()
	if err != nil {
		return envelope{}, err
	}
	body, err := json.Marshal(payload)
	if err != nil {
		return envelope{}, err
	}
	return envelope{1, id, typ, time.Now().UTC().Format(time.RFC3339Nano), re, body}, nil
}

// newID encodes 48 timestamp bits and 80 random bits as uppercase Crockford base32.
func newID() (string, error) {
	var data [16]byte
	binary.BigEndian.PutUint64(data[:8], uint64(time.Now().UnixMilli())<<16)
	if _, err := rand.Read(data[6:]); err != nil {
		return "", err
	}
	const alphabet = "0123456789ABCDEFGHJKMNPQRSTVWXYZ"
	var out [26]byte
	for i := range out {
		var value byte
		for j := range 5 {
			bit := i*5 + j - 2
			value <<= 1
			if bit >= 0 {
				value |= (data[bit/8] >> (7 - bit%8)) & 1
			}
		}
		out[i] = alphabet[value]
	}
	return string(out[:]), nil
}

func validID(s string) bool {
	if len(s) != 26 || s[0] < '0' || s[0] > '7' {
		return false
	}
	for _, c := range s {
		if !strings.ContainsRune("0123456789ABCDEFGHJKMNPQRSTVWXYZ", c) {
			return false
		}
	}
	return true
}

// readJSON rejects duplicate keys at every depth, including unknown additive fields.
func readJSON(d *json.Decoder, depth int) (any, error) {
	if depth > 64 {
		return nil, errors.New("JSON nesting limit")
	}
	t, err := d.Token()
	if err != nil {
		return nil, err
	}
	if delim, ok := t.(json.Delim); ok {
		switch delim {
		case '{':
			m := map[string]any{}
			for d.More() {
				key, err := d.Token()
				if err != nil {
					return nil, err
				}
				k, ok := key.(string)
				if !ok {
					return nil, errors.New("invalid object key")
				}
				if _, exists := m[k]; exists {
					return nil, errors.New("duplicate object key")
				}
				m[k], err = readJSON(d, depth+1)
				if err != nil {
					return nil, err
				}
			}
			_, err = d.Token()
			return m, err
		case '[':
			a := []any{}
			for d.More() {
				v, err := readJSON(d, depth+1)
				if err != nil {
					return nil, err
				}
				a = append(a, v)
			}
			_, err = d.Token()
			return a, err
		}
		return nil, errors.New("unexpected JSON delimiter")
	}
	return t, nil
}

func decodeEnvelope(data []byte) (envelope, error) {
	e := envelope{}
	failure := &protocolError{code: "invalid_payload", closeCode: 1007, silent: true}
	if !utf8.Valid(data) {
		return e, failure
	}
	d := json.NewDecoder(bytes.NewReader(data))
	d.UseNumber()
	v, err := readJSON(d, 0)
	if err != nil {
		return e, failure
	}
	if _, err := d.Token(); err != io.EOF {
		return e, failure
	}
	m, ok := v.(map[string]any)
	if !ok || !validID(stringValue(m["id"])) {
		return e, failure
	}
	e.ID = stringValue(m["id"])
	e.Type = stringValue(m["type"])
	failure.id = e.ID
	failure.closeCode = 0
	failure.silent = e.Type == "ack" || e.Type == "error"
	version, ok := integer(m["v"], -9007199254740991, 9007199254740991)
	if !ok {
		return e, failure
	}
	if version != 1 {
		failure.code, failure.closeCode = "unsupported_version", 1002
		return e, failure
	}
	e.V = 1
	e.TS = stringValue(m["ts"])
	payload, payloadOK := m["payload"].(map[string]any)
	re, hasRe := m["re"]
	if re != nil {
		s, ok := re.(string)
		if !ok || !validID(s) {
			return e, failure
		}
		e.Re = &s
	}
	if e.Type == "" || !instant(e.TS) || !payloadOK || !hasRe || !validPayload(e.Type, payload) {
		return e, failure
	}
	switch e.Type {
	case "welcome", "heartbeat.result", "secrets.list.result", "ack", "error":
		if e.Re == nil {
			return e, failure
		}
	case "state.desired", "hello", "heartbeat", "reconnect", "firewall.result", "event.firewall.request", "event.files.changed", "event.task.due":
		if e.Re != nil {
			return e, failure
		}
	case "secrets.put", "secrets.delete", "secrets.list":
		if e.Re != nil {
			return e, failure
		}
	}
	e.Payload, _ = json.Marshal(payload)
	return e, nil
}

func stringValue(v any) string { s, _ := v.(string); return s }
func isString(v any) bool      { _, ok := v.(string); return ok }
func isBool(v any) bool        { _, ok := v.(bool); return ok }

func integer(v any, low, high int64) (int64, bool) {
	n, ok := v.(json.Number)
	if !ok {
		return 0, false
	}
	i, err := strconv.ParseInt(string(n), 10, 64)
	return i, err == nil && i >= low && i <= high
}

func instant(s string) bool {
	if !regexp.MustCompile(`^\d{4}-\d{2}-\d{2}T\d{2}:\d{2}:\d{2}(\.\d{1,9})?Z$`).MatchString(s) {
		return false
	}
	_, err := time.Parse(time.RFC3339Nano, s)
	return err == nil
}

func stringsArray(v any) bool {
	a, ok := v.([]any)
	if !ok {
		return false
	}
	for _, s := range a {
		if !isString(s) {
			return false
		}
	}
	return true
}

func validPayload(typ string, p map[string]any) bool {
	number := func(key string, low, high int64) bool { _, ok := integer(p[key], low, high); return ok }
	switch typ {
	case "hello":
		return isString(p["supervisorVersion"]) && stringsArray(p["capabilities"]) &&
			number("observedRevision", 0, 9007199254740991) && isString(p["bootId"])
	case "welcome":
		return instant(stringValue(p["serverTime"])) && number("heartbeatSeconds", 1, 9007199254740991) && stringsArray(p["features"])
	case "heartbeat":
		h, ok := p["harness"].(map[string]any)
		image, hasImage := h["imageId"]
		if !number("observedRevision", 0, 9007199254740991) || !number("clockOffsetMs", -9007199254740991, 9007199254740991) ||
			!ok || !isBool(h["running"]) || !isBool(h["healthy"]) || !hasImage || (image != nil && !isString(image)) ||
			(h["running"] == false && h["healthy"] == true) {
			return false
		}
		if m, exists := p["memory"]; exists && m != nil {
			o, ok := m.(map[string]any)
			total, tok := integer(o["totalBytes"], 1, 9007199254740991)
			_, aok := integer(o["availableBytes"], 0, total)
			if !ok || !tok || !aok {
				return false
			}
		}
		if r, exists := p["firewallReport"]; exists && r != nil {
			o, ok := r.(map[string]any)
			if !ok || (o["state"] != "applied" && o["state"] != "failed") || !validRules(o["rules"]) {
				return false
			}
		}
		if s, exists := p["supervisor"]; exists && s != nil {
			o, ok := s.(map[string]any)
			if !ok || !isString(o["installed"]) || !isString(o["desired"]) || !isString(o["state"]) || !instant(stringValue(o["time"])) {
				return false
			}
			if failure, exists := o["failure"]; exists && !isString(failure) {
				return false
			}
		}
	case "heartbeat.result":
		status, hasStatus := p["status"]
		rules, hasRules := p["firewall"]
		return hasStatus && (status == nil || isString(status)) && hasRules && (rules == nil || validRules(rules))
	case "state.desired":
		return validDesired(p)
	case "state.applied":
		return number("revision", 1, 9007199254740991) && (p["result"] == "ok" || p["result"] == "failed") && validStateDetail(p)
	case "firewall.result":
		return validFirewallResult(p)
	case "secrets.put", "secrets.delete", "secrets.list", "secrets.list.result":
		return validSecretPayload(typ, p)
	case "event.firewall.request":
		text, ok := p["text"].(string)
		return validID(stringValue(p["requestId"])) && ok && len(text) <= 1024 && !strings.ContainsRune(text, 0)
	case "event.task.due":
		return validTaskDue(p)
	case "event.files.changed":
		switch p["area"] {
		case "tasks", "instructions", "services", "variables":
			return true
		}
		return false
	case "reconnect":
		return number("afterMs", 0, 60000)
	case "error":
		if !isString(p["code"]) || !isString(p["message"]) || len(stringValue(p["message"])) > 1024 {
			return false
		}
		if _, exists := p["retryAfterMs"]; exists {
			return number("retryAfterMs", 0, 60000)
		}
	}
	return true
}

func validTaskDue(p map[string]any) bool {
	minute := stringValue(p["minute"])
	stamp, err := time.Parse(time.RFC3339Nano, minute)
	prompt, ok := p["prompt"].(string)
	hash := stringValue(p["sha256"])
	return tasks.ValidName(stringValue(p["task"])) && instant(minute) && err == nil &&
		stamp.Second() == 0 && stamp.Nanosecond() == 0 && ok && len(prompt) <= 65536 &&
		len(hash) == 64 && strings.Trim(hash, "0123456789abcdef") == ""
}

func validRules(v any) bool {
	rules, ok := v.([]any)
	if !ok || len(rules) > 50 {
		return false
	}
	for _, value := range rules {
		r, ok := value.(map[string]any)
		if !ok {
			return false
		}
		switch r["protocol"] {
		case "tcp", "udp":
			port, ok := r["port"].(string)
			if !ok {
				return false
			}
			parts := strings.Split(port, "-")
			if len(parts) > 2 {
				return false
			}
			previous := 0
			for _, part := range parts {
				if part == "" || strings.Trim(part, "0123456789") != "" {
					return false
				}
				n, err := strconv.Atoi(part)
				if err != nil || n < max(1, previous) || n > 65535 {
					return false
				}
				previous = n
			}
		case "icmp":
			if r["port"] != nil {
				return false
			}
		default:
			return false
		}
		sources, ok := r["sourceIps"].([]any)
		if !ok || len(sources) > 20 {
			return false
		}
		for _, source := range sources {
			s, ok := source.(string)
			if !ok {
				return false
			}
			if strings.Contains(s, "/") {
				p, err := netip.ParsePrefix(s)
				if err != nil || p != p.Masked() || p.Addr().Zone() != "" {
					return false
				}
			} else if addr, err := netip.ParseAddr(s); err != nil || addr.Zone() != "" {
				return false
			}
		}
	}
	return true
}
