package control

import (
	"context"
	"encoding/json"
	"errors"
	"fmt"
	"log/slog"
	"math/rand/v2"
	"net/http"
	"net/url"
	"os"
	"slices"
	"strings"
	"sync"
	"sync/atomic"
	"time"

	"github.com/coder/websocket"
	"github.com/kalpak44/workspaced-ai/apps/supervisor/internal/harnessevents"
	"github.com/kalpak44/workspaced-ai/apps/supervisor/internal/secrets"
)

// Config is fixed for the client's lifetime. Zero durations use the wire defaults.
type Config struct {
	BaseURL    string
	Sign       func(method, path string) http.Header
	UserAgent  string
	Version    string
	Log        *slog.Logger
	HTTP       *http.Client
	Ping       time.Duration
	Timeout    time.Duration
	BackoffMin time.Duration
	BackoffMax time.Duration
	StateDir   string
	HomeRoot   string

	ApplyDesired     func(context.Context, DesiredState) error
	ObservedRevision func() int64

	Secrets *secrets.Store

	// LegacyPassword is fetched before hello, so migration cannot erase it first.
	LegacyPassword string
	// ResultOwner overrides workspace ownership for unprivileged integration tests.
	ResultOwner func() (int, int)
	Streams     *StreamConfig

	HarnessEvents *harnessevents.Subscriber
}

// Client owns at most one connection and one outstanding heartbeat. It never replays a report.
type Client struct {
	cfg        Config
	url        string
	path       string
	bootID     string
	running    atomic.Bool
	mu         sync.Mutex
	active     *session
	ready      chan struct{}
	eventRetry time.Time

	initial        chan struct{}
	initialOnce    sync.Once
	secretsEnabled atomic.Bool
}

type session struct {
	conn         *websocket.Conn
	done         chan struct{}
	interval     time.Duration
	serverTime   time.Time
	received     time.Time
	pending      *pending
	eventReplies chan envelope
	tasks        bool
	stateDesired chan envelope
	stateReplies chan envelope
	streams      *streams

	harnessEvents bool
	secrets       bool
}

type pending struct {
	id     string
	result chan envelope
}

// Harness is the local container state added to the existing POST report.
type Harness struct {
	Running bool    `json:"running"`
	Healthy bool    `json:"healthy"`
	ImageID *string `json:"imageId"`
}

func New(cfg Config) (*Client, error) {
	u, err := url.Parse(strings.TrimRight(cfg.BaseURL, "/") + "/agent/connect")
	if err != nil {
		return nil, fmt.Errorf("control URL: %w", err)
	}
	if u.Host == "" || u.RawQuery != "" || u.Fragment != "" || u.User != nil {
		return nil, errors.New("invalid control URL")
	}
	switch u.Scheme {
	case "https", "wss":
		u.Scheme = "wss"
	case "http", "ws":
		u.Scheme = "ws"
	default:
		return nil, errors.New("invalid control URL scheme")
	}
	if cfg.Sign == nil {
		return nil, errors.New("control signer is required")
	}
	if cfg.Log == nil {
		cfg.Log = slog.Default()
	}
	if cfg.Ping <= 0 {
		cfg.Ping = 25 * time.Second
	}
	if cfg.Timeout <= 0 {
		cfg.Timeout = 10 * time.Second
	}
	if cfg.BackoffMin <= 0 {
		cfg.BackoffMin = time.Second
	}
	if cfg.BackoffMax <= 0 {
		cfg.BackoffMax = 60 * time.Second
	}
	cfg.BackoffMax = min(cfg.BackoffMax, 60*time.Second)
	cfg.BackoffMin = min(cfg.BackoffMin, cfg.BackoffMax)
	boot, _ := os.ReadFile("/proc/sys/kernel/random/boot_id")
	bootID := strings.TrimSpace(string(boot))
	if bootID == "" {
		bootID, err = newID()
		if err != nil {
			return nil, fmt.Errorf("control boot id: %w", err)
		}
	}
	return &Client{cfg: cfg, url: u.String(), path: u.EscapedPath(), bootID: bootID, ready: make(chan struct{}, 1), initial: make(chan struct{})}, nil
}

// Ready signals successful control.v1 negotiation, so the owner can report immediately.
func (c *Client) Ready() <-chan struct{} { return c.ready }

// Connected reports whether this connection has negotiated control.v1.
func (c *Client) Connected() bool {
	c.mu.Lock()
	defer c.mu.Unlock()
	return c.active != nil
}

func (c *Client) Interval(fallback time.Duration) time.Duration {
	c.mu.Lock()
	defer c.mu.Unlock()
	if c.active != nil {
		return c.active.interval
	}
	return fallback
}

// Run reconnects serially until cancellation, joining the ping goroutine before redialling.
func (c *Client) Run(ctx context.Context) error {
	if !c.running.CompareAndSwap(false, true) {
		return errors.New("control client already running")
	}
	defer c.running.Store(false)
	backoff := c.cfg.BackoffMin
	for ctx.Err() == nil {
		negotiated, after, err := c.connect(ctx)
		c.initialOnce.Do(func() { close(c.initial) })
		if ctx.Err() != nil {
			break
		}
		var failure *protocolError
		if errors.As(err, &failure) && failure.code == "unsupported_version" {
			return err
		}
		if negotiated {
			backoff = c.cfg.BackoffMin
		}
		delay := min(time.Duration(float64(backoff)*(0.8+rand.Float64()*0.4)), c.cfg.BackoffMax)
		// afterMs is a minimum delay in addition to the jittered backoff.
		delay += after
		c.cfg.Log.Warn("control connection ended, reconnecting", "error", err, "retryIn", delay.String())
		t := time.NewTimer(delay)
		select {
		case <-ctx.Done():
			t.Stop()
		case <-t.C:
		}
		backoff = min(backoff*2, c.cfg.BackoffMax)
	}
	return nil
}

func (c *Client) connect(ctx context.Context) (bool, time.Duration, error) {
	headers := c.cfg.Sign(http.MethodGet, c.path)
	headers.Set("User-Agent", c.cfg.UserAgent)
	dialCtx, stopDial := context.WithTimeout(ctx, 30*time.Second)
	client := &http.Client{}
	if c.cfg.HTTP != nil {
		*client = *c.cfg.HTTP
	}
	client.CheckRedirect = func(*http.Request, []*http.Request) error { return http.ErrUseLastResponse }
	conn, _, err := websocket.Dial(dialCtx, c.url, &websocket.DialOptions{
		HTTPHeader: headers, HTTPClient: client, CompressionMode: websocket.CompressionDisabled,
	})
	stopDial()
	if err != nil {
		return false, 0, fmt.Errorf("control dial: %w", err)
	}
	defer conn.CloseNow()
	conn.SetReadLimit(maxControl + 5)
	hello, err := newEnvelope("hello", nil, map[string]any{
		"supervisorVersion": c.cfg.Version, "capabilities": c.capabilities(),
		"observedRevision": c.observedRevision(), "bootId": c.bootID,
	})
	if err != nil {
		return false, 0, err
	}
	if err := c.write(ctx, conn, hello); err != nil {
		return false, 0, err
	}
	// Close explicitly on negotiation timeout: cancelling a websocket Read first would
	// tear down the transport before the peer can receive the specified 1008 status.
	negDone := make(chan struct{})
	deadline := time.AfterFunc(c.cfg.Timeout, func() {
		defer close(negDone)
		conn.Close(websocket.StatusPolicyViolation, "welcome timeout")
	})
	welcome, err := c.read(ctx, conn)
	if !deadline.Stop() {
		<-negDone
	}
	if err != nil {
		return false, 0, err
	}
	if welcome.Type != "welcome" || welcome.Re == nil || *welcome.Re != hello.ID {
		if welcome.Type != "welcome" && welcome.Type != "ack" && welcome.Type != "error" {
			if err := c.sendError(ctx, conn, welcome.ID, refusalCode(welcome.Type)); err != nil {
				return false, 0, err
			}
		}
		conn.Close(websocket.StatusPolicyViolation, "expected correlated welcome")
		return false, 0, errors.New("expected correlated welcome")
	}
	var w struct {
		ServerTime       time.Time `json:"serverTime"`
		HeartbeatSeconds int64     `json:"heartbeatSeconds"`
		Features         []string  `json:"features"`
	}
	_ = json.Unmarshal(welcome.Payload, &w)
	if !slices.Contains(w.Features, "control.v1") {
		conn.Close(websocket.StatusNormalClosure, "control.v1 unavailable")
		return false, 0, errors.New("control.v1 unavailable")
	}
	// Saturate valid JSON-safe seconds that exceed Go's duration range.
	seconds := min(w.HeartbeatSeconds, int64((1<<63-1)/time.Second))
	s := &session{conn: conn, done: make(chan struct{}), interval: time.Duration(seconds) * time.Second,
		serverTime: w.ServerTime, received: time.Now(), eventReplies: make(chan envelope, 16),
		tasks:   slices.Contains(w.Features, "tasks.v1") && slices.Contains(w.Features, "events.v1"),
		secrets: c.cfg.Secrets != nil && c.cfg.ApplyDesired != nil && slices.Contains(w.Features, "secrets.v1") && slices.Contains(w.Features, "state.v1")}
	if c.cfg.ApplyDesired != nil && slices.Contains(w.Features, "state.v1") {
		s.stateDesired = make(chan envelope, 1)
		s.stateReplies = make(chan envelope, 16)
	}
	if s.secrets {
		if _, err := c.cfg.Secrets.Password(ctx, c.cfg.LegacyPassword); err != nil {
			return false, 0, errors.New("local harness password unavailable")
		}
	}
	c.secretsEnabled.Store(s.secrets)
	streamCtx, stopStreams := context.WithCancel(ctx)
	if c.cfg.Streams != nil && c.cfg.Streams.Proxy != nil && slices.Contains(w.Features, "streams.v1") {
		s.streams = newStreams(streamCtx, c.cfg.Streams.Proxy, newStreamWriter(streamCtx, conn, c.cfg.Timeout),
			c.cfg.Streams.Max, c.cfg.Streams.Timeout)
	}
	defer func() {
		stopStreams()
		if s.streams != nil {
			s.streams.wg.Wait()
			<-s.streams.writer.done
		}
	}()
	s.harnessEvents = c.cfg.HarnessEvents != nil && slices.Contains(w.Features, "events.v1") && slices.Contains(w.Features, "harness-events.v1")
	c.mu.Lock()
	c.active = s
	c.initialOnce.Do(func() { close(c.initial) })
	select {
	case c.ready <- struct{}{}:
	default:
	}
	c.mu.Unlock()
	pingCtx, stopPing := context.WithCancel(ctx)
	pingDone := make(chan struct{})
	go c.ping(pingCtx, conn, pingDone)
	stateDone := make(chan struct{})
	if s.stateDesired != nil {
		go func() { defer close(stateDone); c.runState(pingCtx, s) }()
	} else {
		close(stateDone)
	}
	var eventHandler *events
	eventsDone := make(chan struct{})
	if slices.Contains(w.Features, "events.v1") {
		eventHandler, err = c.openEvents()
		if err != nil {
			c.cfg.Log.Error("events unavailable", "error", err)
			conn.CloseNow()
		}
	}
	if eventHandler != nil {
		go func() { defer close(eventsDone); eventHandler.run(pingCtx, s) }()
	} else {
		close(eventsDone)
	}
	defer func() {
		c.mu.Lock()
		c.active = nil
		close(s.done)
		select {
		case <-c.ready:
		default:
		}
		c.mu.Unlock()
		stopPing()
		conn.CloseNow()
		<-pingDone
		<-eventsDone
		<-stateDone
	}()
	for {
		e, err := c.read(ctx, conn)
		if err != nil {
			return true, 0, err
		}
		if s.stateReplies != nil && (e.Type == "ack" || e.Type == "error") {
			select {
			case s.stateReplies <- e:
			default:
			}
		}
		switch e.Type {
		case "state.desired":
			if err := c.receiveDesired(ctx, s, e); err != nil {
				return true, 0, err
			}
		case "secrets.put", "secrets.delete", "secrets.list":
			if err := c.secretMessage(ctx, s, e); err != nil {
				return true, 0, err
			}
		case "heartbeat.result", "error":
			if eventHandler != nil && e.Type == "error" {
				// Record throttling before dispatch: an immediately following reconnect may
				// cancel the sender before it consumes the error.
				var failure struct {
					Code         string `json:"code"`
					RetryAfterMs int64  `json:"retryAfterMs"`
				}
				_ = json.Unmarshal(e.Payload, &failure)
				if failure.Code == "rate_limited" {
					c.mu.Lock()
					c.eventRetry = maxTime(c.eventRetry, time.Now().Add(max(time.Second, time.Duration(failure.RetryAfterMs)*time.Millisecond)))
					c.mu.Unlock()
				}
				select {
				case s.eventReplies <- e:
				default:
				}
			}
			c.mu.Lock()
			if s.pending != nil && e.Re != nil && *e.Re == s.pending.id {
				select {
				case s.pending.result <- e:
				default:
				}
			}
			c.mu.Unlock()
			if e.Type == "error" {
				var failure struct {
					Code string `json:"code"`
				}
				_ = json.Unmarshal(e.Payload, &failure)
				if failure.Code == "unsupported_version" {
					conn.Close(websocket.StatusProtocolError, "unsupported control version")
					return true, 0, &protocolError{code: "unsupported_version"}
				}
			}
		case "ack": // Immediate replies never generate another reply.
			if eventHandler != nil {
				select {
				case s.eventReplies <- e:
				default:
				}
			}
		case "firewall.result":
			if eventHandler == nil {
				if err := c.sendError(ctx, conn, e.ID, "capability_required"); err != nil {
					return true, 0, err
				}
			} else if err := eventHandler.result(e); err != nil {
				c.cfg.Log.Warn("firewall result refused")
				if err := c.sendError(ctx, conn, e.ID, "apply_failed"); err != nil {
					return true, 0, err
				}
			} else {
				ack, err := newEnvelope("ack", &e.ID, map[string]any{})
				if err != nil {
					return true, 0, err
				}
				if err := c.write(ctx, conn, ack); err != nil {
					return true, 0, err
				}
			}
		case "reconnect":
			var hint struct {
				AfterMs int64 `json:"afterMs"`
			}
			_ = json.Unmarshal(e.Payload, &hint)
			conn.Close(websocket.StatusGoingAway, "reconnecting")
			return true, time.Duration(hint.AfterMs) * time.Millisecond, nil
		default:
			if err := c.sendError(ctx, conn, e.ID, refusalCode(e.Type)); err != nil {
				return true, 0, err
			}
		}
	}
}

func refusalCode(typ string) string {
	switch typ {
	case "hello", "welcome", "heartbeat", "heartbeat.result", "reconnect":
		return "invalid_payload"
	case "state.desired", "state.applied", "secrets.put", "secrets.delete", "secrets.list", "secrets.list.result", "firewall.result",
		"event.firewall.request", "event.files.changed", "event.services.status", "event.task.due", "event.harness.completion", "event.harness.profile":
		return "capability_required"
	default:
		return "unknown_type"
	}
}

// Heartbeat sends once and waits for the correlated result. The caller owns POST fallback.
func (c *Client) Heartbeat(ctx context.Context, report []byte, harness Harness) ([]byte, error) {
	payload := map[string]any{}
	if len(report) != 0 {
		if err := json.Unmarshal(report, &payload); err != nil {
			return nil, fmt.Errorf("control report: %w", err)
		}
		if payload == nil {
			return nil, errors.New("control report must be an object")
		}
	}
	c.mu.Lock()
	s := c.active
	if s == nil || s.pending != nil {
		c.mu.Unlock()
		return nil, errors.New("control heartbeat unavailable")
	}
	offset := s.clockOffset(time.Now()).Milliseconds()
	payload["observedRevision"], payload["clockOffsetMs"], payload["harness"] = c.observedRevision(), offset, harness
	e, err := newEnvelope("heartbeat", nil, payload)
	if err != nil {
		c.mu.Unlock()
		return nil, err
	}
	p := &pending{id: e.ID, result: make(chan envelope, 1)}
	s.pending = p
	// A timer may win the select just as welcome arrives. Its report also satisfies
	// that session's immediate report, so do not leave a second interval queued.
	select {
	case <-c.ready:
	default:
	}
	c.mu.Unlock()
	defer func() {
		c.mu.Lock()
		if s.pending == p {
			s.pending = nil
		}
		c.mu.Unlock()
	}()
	waitCtx, cancel := context.WithTimeout(ctx, c.cfg.Timeout)
	defer cancel()
	if err := c.write(waitCtx, s.conn, e); err != nil {
		return nil, err
	}
	if s.stateDesired != nil {
		return nil, nil
	}
	select {
	case result := <-p.result:
		if result.Type == "error" {
			return nil, errors.New("control heartbeat refused")
		}
		return result.Payload, nil
	case <-s.done:
		return nil, errors.New("control disconnected awaiting heartbeat")
	case <-waitCtx.Done():
		return nil, fmt.Errorf("control heartbeat result: %w", waitCtx.Err())
	}
}

func (c *Client) write(ctx context.Context, conn *websocket.Conn, e envelope) error {
	payload, err := json.Marshal(e)
	if err != nil {
		return fmt.Errorf("control envelope: %w", err)
	}
	if streams := c.connectionStreams(conn); streams != nil {
		return streams.writer.send(ctx, frame{payload: payload})
	}
	data, err := encodeFrame(frame{payload: payload})
	if err != nil {
		return err
	}
	ctx, cancel := context.WithTimeout(ctx, c.cfg.Timeout)
	defer cancel()
	if err := conn.Write(ctx, websocket.MessageBinary, data); err != nil {
		return fmt.Errorf("control write: %w", err)
	}
	return nil
}

func (c *Client) read(ctx context.Context, conn *websocket.Conn) (envelope, error) {
	for {
		typ, data, err := conn.Read(ctx)
		if err != nil {
			return envelope{}, fmt.Errorf("control read: %w", err)
		}
		if typ != websocket.MessageBinary {
			conn.Close(websocket.StatusProtocolError, "binary frames required")
			return envelope{}, errors.New("control text frame")
		}
		f, err := decodeFrame(data)
		if err == nil && f.typ != 0 {
			if streams := c.connectionStreams(conn); streams != nil {
				if err := streams.handle(ctx, f); err != nil {
					return envelope{}, err
				}
				continue
			}
			err = &protocolError{1002, "streams not negotiated", "", true}
		}
		var e envelope
		if err == nil {
			e, err = decodeEnvelope(f.payload)
		}
		if err == nil {
			return e, nil
		}
		var failure *protocolError
		if !errors.As(err, &failure) {
			return envelope{}, err
		}
		if !failure.silent {
			if err := c.sendError(ctx, conn, failure.id, failure.code); err != nil {
				return envelope{}, err
			}
		}
		if failure.closeCode != 0 {
			conn.Close(websocket.StatusCode(failure.closeCode), "invalid control message")
			return envelope{}, err
		}
	}
}

func (c *Client) sendError(ctx context.Context, conn *websocket.Conn, id, code string) error {
	e, err := newEnvelope("error", &id, map[string]string{"code": code, "message": "Control message refused"})
	if err != nil {
		return err
	}
	return c.write(ctx, conn, e)
}

func (c *Client) ping(ctx context.Context, conn *websocket.Conn, done chan<- struct{}) {
	defer close(done)
	t := time.NewTicker(c.cfg.Ping)
	defer t.Stop()
	for {
		select {
		case <-ctx.Done():
			return
		case <-t.C:
		}
		pingCtx, cancel := context.WithTimeout(ctx, c.cfg.Timeout)
		err := conn.Ping(pingCtx)
		cancel()
		if err != nil {
			conn.CloseNow()
			return
		}
	}
}
