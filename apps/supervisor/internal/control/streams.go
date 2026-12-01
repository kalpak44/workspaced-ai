package control

import (
	"bytes"
	"context"
	"encoding/binary"
	"encoding/json"
	"errors"
	"fmt"
	"io"
	"math"
	"net/http"
	"sync"
	"time"
	"unicode/utf8"

	"github.com/coder/websocket"
	"github.com/kalpak44/workspaced-ai/apps/supervisor/internal/tunnel"
)

const (
	initialCredit    = 262144
	maxStreamMessage = 16 << 20
	maxStreams       = 128
	maxStreamIDs     = 65536
)

type streamHead struct {
	Kind    string      `json:"kind"`
	Method  string      `json:"method"`
	Path    string      `json:"path"`
	Headers http.Header `json:"headers"`
}

type streamClose struct {
	Code   *int    `json:"code"`
	Reason *string `json:"reason"`
	Status *int    `json:"status,omitempty"`
}

// streams belongs to one negotiated connection. Its reader never waits for a harness or credit.
type streams struct {
	ctx     context.Context
	proxy   *tunnel.Proxy
	writer  *streamWriter
	limit   int
	timeout time.Duration
	mu      sync.Mutex
	active  map[uint32]*stream
	seen    map[uint32]struct{}
	wg      sync.WaitGroup
}

func newStreams(ctx context.Context, proxy *tunnel.Proxy, writer *streamWriter, limit int, timeout time.Duration) *streams {
	if limit <= 0 {
		limit = maxStreams
	}
	if timeout <= 0 {
		timeout = 30 * time.Minute
	}
	return &streams{ctx: ctx, proxy: proxy, writer: writer, limit: min(limit, maxStreams), timeout: timeout,
		active: make(map[uint32]*stream), seen: make(map[uint32]struct{})}
}

func (m *streams) handle(ctx context.Context, f frame) error {
	if f.typ == 1 {
		return m.open(ctx, f)
	}
	m.mu.Lock()
	s := m.active[f.stream]
	_, seen := m.seen[f.stream]
	m.mu.Unlock()
	if s == nil {
		if seen && (f.typ == 3 || f.typ == 4) {
			return nil
		}
		return m.closeFrame(ctx, f.stream, 3, 0)
	}
	switch f.typ {
	case 2:
		s.receive(f.payload)
	case 3:
		s.receiveClose(f.payload)
	case 4:
		s.window(binary.BigEndian.Uint32(f.payload))
	}
	return nil
}

func streamObject(data []byte, out any) error {
	if !utf8.Valid(data) {
		return errors.New("invalid stream JSON")
	}
	d := json.NewDecoder(bytes.NewReader(data))
	d.UseNumber()
	v, err := readJSON(d, 0)
	if err != nil {
		return err
	}
	if _, ok := v.(map[string]any); !ok {
		return errors.New("expected stream object")
	}
	if _, err := d.Token(); err != io.EOF {
		return errors.New("trailing stream JSON")
	}
	return json.Unmarshal(data, out)
}

func decodeStreamHead(data []byte) (streamHead, error) {
	var object map[string]any
	if err := streamObject(data, &object); err != nil {
		return streamHead{}, err
	}
	headers, err := streamHeaders(object["headers"])
	return streamHead{Kind: stringValue(object["kind"]), Method: stringValue(object["method"]),
		Path: stringValue(object["path"]), Headers: headers}, err
}

func streamHeaders(value any) (http.Header, error) {
	object, ok := value.(map[string]any)
	if !ok {
		return nil, errors.New("invalid stream headers")
	}
	headers := make(http.Header, len(object))
	for name, raw := range object {
		values, ok := raw.([]any)
		if !ok {
			return nil, errors.New("invalid header values")
		}
		for _, value := range values {
			text, ok := value.(string)
			if !ok {
				return nil, errors.New("invalid header value")
			}
			headers[name] = append(headers[name], text)
		}
	}
	return headers, nil
}

func (m *streams) open(ctx context.Context, f frame) error {
	m.mu.Lock()
	previous := m.active[f.stream]
	_, seen := m.seen[f.stream]
	full := len(m.active) >= m.limit
	exhausted := len(m.seen) >= maxStreamIDs
	if !seen && !exhausted {
		m.seen[f.stream] = struct{}{}
	}
	m.mu.Unlock()
	if seen {
		if previous != nil {
			previous.fail(3)
			return nil
		}
		return m.closeFrame(ctx, f.stream, 3, 0)
	}
	if exhausted {
		m.writer.conn.Close(websocket.StatusGoingAway, "stream id tracking limit")
		return errors.New("stream id tracking limit")
	}
	head, err := decodeStreamHead(f.payload)
	if f.stream%2 != 0 || err != nil ||
		m.proxy.ValidateStreamHead(head.Kind, head.Method, head.Path, head.Headers) != nil {
		return m.closeFrame(ctx, f.stream, 3, 0)
	}
	if full {
		return m.closeFrame(ctx, f.stream, 2, http.StatusServiceUnavailable)
	}
	sctx, cancel := context.WithTimeout(m.ctx, m.timeout)
	capacity := initialCredit
	if head.Kind == "ws" {
		capacity *= 2
	}
	s := &stream{owner: m, id: f.stream, kind: head.Kind, ctx: sctx, cancel: cancel,
		buffer: make([]byte, capacity), credit: initialCredit, receiveCredit: initialCredit,
		notify: make(chan struct{}, 1), creditNotify: make(chan struct{}, 1), readDone: make(chan struct{})}
	m.mu.Lock()
	m.active[f.stream] = s
	m.mu.Unlock()
	m.wg.Add(1)
	go m.serve(s, head)
	return nil
}

func (m *streams) serve(s *stream, head streamHead) {
	defer m.wg.Done()
	m.proxy.ServeStream(s.ctx, s, head.Kind, head.Method, head.Path, head.Headers)
	s.mu.Lock()
	s.finished = true
	release := s.inClosed || s.aborted || s.kind == "ws"
	// An early harness response may leave unread request bytes. Consume them by
	// discarding, so the peer can finish its half even when its body exceeds a window.
	discarded := initialCredit - s.receiveCredit
	s.offset, s.size = 0, 0
	s.mu.Unlock()
	if s.ctx.Err() == context.DeadlineExceeded && m.ctx.Err() == nil {
		s.fail(4)
	}
	if !release {
		_ = s.grant(m.ctx, discarded)
		// Retain an HTTP half-close until the peer finishes, without an unbounded lifetime.
		<-s.ctx.Done()
		if s.ctx.Err() == context.DeadlineExceeded && m.ctx.Err() == nil {
			s.fail(4)
		}
	}
	m.remove(s)
}

func (m *streams) remove(s *stream) {
	s.cancel()
	s.CloseNow()
	m.mu.Lock()
	if m.active[s.id] == s {
		delete(m.active, s.id)
	}
	m.mu.Unlock()
}

func (m *streams) closeFrame(ctx context.Context, id uint32, code, status int) error {
	body := map[string]any{"code": code, "reason": ""}
	if status != 0 {
		body["status"] = status
	}
	data, _ := json.Marshal(body)
	return m.writer.send(ctx, frame{typ: 3, stream: id, payload: data})
}

type stream struct {
	owner         *streams
	id            uint32
	kind          string
	ctx           context.Context
	cancel        context.CancelFunc
	mu            sync.Mutex
	buffer        []byte
	offset        int
	size          int
	credit        uint32
	receiveCredit uint32
	inClosed      bool
	outClosed     bool
	aborted       bool
	finished      bool
	endDelivered  bool
	peerCode      int
	peerReason    string
	notify        chan struct{}
	creditNotify  chan struct{}
	readDone      chan struct{}
	closeOnce     sync.Once
	// Only the proxy reader uses these fields.
	pendingCredit uint32
	wsMessage     []byte
	wsOpcode      byte
}

func (s *stream) signal() {
	select {
	case s.notify <- struct{}{}:
	default:
	}
	select {
	case s.creditNotify <- struct{}{}:
	default:
	}
}

// Ring storage includes a two-byte length per WS fragment. Even minimum-size fragments
// fit inside twice the receive window; HTTP DATA needs no per-frame allocation.
func (s *stream) put(data []byte) {
	for len(data) > 0 {
		start := (s.offset + s.size) % len(s.buffer)
		n := min(len(data), len(s.buffer)-start)
		copy(s.buffer[start:start+n], data[:n])
		s.size += n
		data = data[n:]
	}
}

func (s *stream) take(n int) []byte {
	out := make([]byte, n)
	first := min(n, len(s.buffer)-s.offset)
	copy(out, s.buffer[s.offset:s.offset+first])
	copy(out[first:], s.buffer[:n-first])
	s.offset = (s.offset + n) % len(s.buffer)
	s.size -= n
	return out
}

func (s *stream) receive(data []byte) {
	s.mu.Lock()
	code := 0
	discarded := false
	switch {
	case s.aborted:
		s.mu.Unlock()
		return
	case s.inClosed:
		code = 3
	case uint32(len(data)) > s.receiveCredit:
		code = 5
	case s.kind == "ws" && (len(data) < 2 || (data[0] != 1 && data[0] != 2) || data[1]&^byte(1) != 0):
		code = 3
	default:
		s.receiveCredit -= uint32(len(data))
		if s.finished {
			discarded = true
			break
		}
		if s.kind == "ws" {
			var length [2]byte
			binary.BigEndian.PutUint16(length[:], uint16(len(data)))
			s.put(length[:])
		}
		s.put(data)
	}
	s.mu.Unlock()
	if code != 0 {
		s.fail(code)
	}
	if discarded {
		_ = s.grant(s.owner.ctx, uint32(len(data)))
	}
	s.signal()
}

func (s *stream) window(n uint32) {
	s.mu.Lock()
	bad := n == 0 || uint64(s.credit)+uint64(n) > math.MaxUint32
	if !bad {
		s.credit += n
	}
	s.mu.Unlock()
	if bad {
		s.fail(5)
	}
	s.signal()
}

func validWSClose(code int) bool {
	return code >= 1000 && code <= 1003 || code >= 1007 && code <= 1011 || code >= 3000 && code <= 4999
}

func (s *stream) receiveClose(data []byte) {
	var c streamClose
	if streamObject(data, &c) != nil || c.Code == nil || c.Reason == nil || len(*c.Reason) > 123 || c.Status != nil {
		s.fail(3)
		return
	}
	code := *c.Code
	if code == 0 && s.kind == "http" || s.kind == "ws" && validWSClose(code) {
		s.mu.Lock()
		s.inClosed = true
		s.peerCode = code
		s.peerReason = *c.Reason
		finished := s.finished
		s.mu.Unlock()
		s.signal()
		if finished {
			s.cancel()
		}
		return
	}
	if code >= 1 && code <= 5 {
		s.abort()
		return
	}
	s.fail(3)
}

func (s *stream) abort() {
	s.mu.Lock()
	s.aborted = true
	s.mu.Unlock()
	s.cancel()
	s.CloseNow()
	s.signal()
}

func (s *stream) fail(code int) {
	s.mu.Lock()
	first := !s.aborted
	s.aborted = true
	s.mu.Unlock()
	s.cancel()
	s.CloseNow()
	if first {
		_ = s.owner.closeFrame(s.owner.ctx, s.id, code, 0)
	}
	s.signal()
}

func (s *stream) wait(ctx context.Context, sending bool) error {
	notify := s.notify
	if sending {
		notify = s.creditNotify
	}
	select {
	case <-ctx.Done():
		return fmt.Errorf("stream wait: %w", ctx.Err())
	case <-s.ctx.Done():
		return fmt.Errorf("stream ended: %w", s.ctx.Err())
	case <-s.readDone:
		return io.EOF
	case <-notify:
		return nil
	}
}

func (s *stream) grant(ctx context.Context, n uint32) error {
	if n == 0 {
		return nil
	}
	s.mu.Lock()
	s.receiveCredit += n
	s.mu.Unlock()
	var payload [4]byte
	binary.BigEndian.PutUint32(payload[:], n)
	return s.owner.writer.send(ctx, frame{typ: 4, stream: s.id, payload: payload[:]})
}

func (s *stream) readChunk(ctx context.Context) ([]byte, bool, error) {
	for {
		s.mu.Lock()
		if s.size > 0 {
			n := min(s.size, 32768)
			if s.kind == "ws" {
				n = int(binary.BigEndian.Uint16(s.take(2)))
			}
			data := s.take(n)
			s.mu.Unlock()
			return data, false, nil
		}
		if s.inClosed && !s.endDelivered {
			s.endDelivered = true
			s.mu.Unlock()
			return nil, true, nil
		}
		s.mu.Unlock()
		if err := s.wait(ctx, false); err != nil {
			return nil, false, err
		}
	}
}

func (s *stream) Read(ctx context.Context) (websocket.MessageType, []byte, error) {
	if err := s.grant(ctx, s.pendingCredit); err != nil {
		return 0, nil, err
	}
	s.pendingCredit = 0
	for {
		data, end, err := s.readChunk(ctx)
		if err != nil {
			return 0, nil, err
		}
		if end {
			s.mu.Lock()
			code, reason := s.peerCode, s.peerReason
			s.mu.Unlock()
			body, _ := json.Marshal(map[string]any{"type": "end", "code": code, "reason": reason})
			return websocket.MessageText, body, nil
		}
		if s.kind == "http" {
			s.pendingCredit = uint32(len(data))
			return websocket.MessageBinary, data, nil
		}
		out, complete, err := s.readWSFragment(ctx, data)
		if err != nil {
			return 0, nil, err
		}
		if complete {
			return websocket.MessageBinary, out, nil
		}
	}
}

func (s *stream) readWSFragment(ctx context.Context, data []byte) ([]byte, bool, error) {
	if s.wsOpcode != 0 && s.wsOpcode != data[0] || len(s.wsMessage)+len(data)-2 > maxStreamMessage {
		s.fail(3)
		return nil, false, errors.New("invalid WS message")
	}
	s.wsOpcode = data[0]
	s.wsMessage = append(s.wsMessage, data[2:]...)
	// Reassembly consumes fragments into a separately bounded message buffer. Returning
	// fragment credit here permits WS messages larger than the initial window.
	if err := s.grant(ctx, uint32(len(data))); err != nil {
		return nil, false, err
	}
	if data[1] == 0 {
		return nil, false, nil
	}
	if s.wsOpcode == 1 && !utf8.Valid(s.wsMessage) {
		s.fail(3)
		return nil, false, errors.New("invalid WS text")
	}
	out := append([]byte{s.wsOpcode}, s.wsMessage...)
	s.wsMessage = nil
	s.wsOpcode = 0
	return out, true, nil
}

func (s *stream) sendData(ctx context.Context, data []byte) error {
	for {
		s.mu.Lock()
		if s.outClosed || s.aborted {
			s.mu.Unlock()
			return io.ErrClosedPipe
		}
		n := len(data)
		if s.kind == "http" {
			n = min(n, int(s.credit))
		}
		ready := s.credit >= uint32(n) && (n > 0 || len(data) == 0)
		if ready {
			s.credit -= uint32(n)
		}
		s.mu.Unlock()
		if !ready {
			if err := s.wait(ctx, true); err != nil {
				return err
			}
			continue
		}
		if err := s.owner.writer.send(ctx, frame{typ: 2, stream: s.id, payload: data[:n]}); err != nil {
			return err
		}
		data = data[n:]
		if len(data) == 0 {
			return nil
		}
	}
}

func (s *stream) Write(ctx context.Context, typ websocket.MessageType, data []byte) error {
	if typ == websocket.MessageText {
		return s.writeHead(ctx, data)
	}
	if s.kind == "http" {
		return s.sendData(ctx, data)
	}
	if len(data) == 0 {
		return errors.New("missing WS opcode")
	}
	opcode := data[0]
	data = data[1:]
	for {
		n := min(len(data), 32766)
		fragment := make([]byte, n+2)
		fragment[0] = opcode
		if n == len(data) {
			fragment[1] = 1
		}
		copy(fragment[2:], data[:n])
		if err := s.sendData(ctx, fragment); err != nil {
			return err
		}
		data = data[n:]
		if len(data) == 0 {
			return nil
		}
	}
}

func (s *stream) writeHead(ctx context.Context, data []byte) error {
	var c struct {
		Type     string      `json:"type"`
		Status   int         `json:"status"`
		Headers  http.Header `json:"headers"`
		Protocol string      `json:"protocol"`
		Code     int         `json:"code"`
	}
	if err := json.Unmarshal(data, &c); err != nil {
		return fmt.Errorf("proxy message: %w", err)
	}
	switch c.Type {
	case "response":
		if c.Status < 200 || c.Status > 599 {
			return s.end(ctx, 2, http.StatusBadGateway)
		}
		return s.openResponse(ctx, map[string]any{"kind": "http", "status": c.Status, "headers": c.Headers})
	case "open":
		return s.openResponse(ctx, map[string]any{"kind": "ws", "protocol": c.Protocol})
	case "error":
		return s.end(ctx, 2, c.Status)
	case "end":
		code := 0
		if s.kind == "ws" {
			code = c.Code
			if !validWSClose(code) {
				code = 2
			}
		}
		// Harness close reasons are untrusted and may contain request contents.
		return s.end(ctx, code, 0)
	default:
		return errors.New("invalid proxy message")
	}
}

func (s *stream) openResponse(ctx context.Context, head map[string]any) error {
	data, err := json.Marshal(head)
	if err != nil {
		return fmt.Errorf("stream response: %w", err)
	}
	// An oversized harness head fails this exchange, rather than the shared transport.
	if len(data) > 65536 {
		return s.end(ctx, 2, http.StatusBadGateway)
	}
	return s.owner.writer.send(ctx, frame{typ: 1, stream: s.id, payload: data})
}

func (s *stream) end(ctx context.Context, code, status int) error {
	if err := ctx.Err(); err != nil {
		return fmt.Errorf("stream close: %w", err)
	}
	s.mu.Lock()
	if s.outClosed || s.aborted {
		s.mu.Unlock()
		return nil
	}
	s.outClosed = true
	if code != 0 {
		s.inClosed = true
	}
	s.mu.Unlock()
	if code != 0 {
		// Stop queued DATA before a full close can overtake it in the priority queue.
		s.cancel()
		ctx = s.owner.ctx
	}
	return s.owner.closeFrame(ctx, s.id, code, status)
}

func (s *stream) Close(code websocket.StatusCode, _ string) error {
	if code == websocket.StatusNormalClosure {
		if s.kind == "http" {
			return nil
		}
		s.mu.Lock()
		peerCode := s.peerCode
		s.mu.Unlock()
		if !validWSClose(peerCode) {
			peerCode = 1000
		}
		return s.end(s.ctx, peerCode, 0)
	}
	closeCode := 2
	if code == websocket.StatusPolicyViolation {
		closeCode = 3
	}
	return s.end(s.ctx, closeCode, 0)
}

func (s *stream) CloseNow() error {
	s.closeOnce.Do(func() { close(s.readDone) })
	return nil
}
