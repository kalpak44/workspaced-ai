package tunnel

import (
	"context"
	"errors"
	"log/slog"
	"net/http"
	"strings"

	"github.com/coder/websocket"
)

// ValidateStreamHead rejects invalid heads before allocating a stream or dialing the harness.
func (p *Proxy) ValidateStreamHead(kind, method, path string, headers http.Header) error {
	if (kind != "http" && kind != "ws") || !validMethod(method) || (kind == "ws" && method != http.MethodGet) {
		return errors.New("invalid stream kind or method")
	}
	if _, err := p.target(path, ""); err != nil {
		return err
	}
	if strings.Contains(path, "#") {
		return errors.New("invalid stream path")
	}
	for k, values := range headers {
		if !validMethod(k) {
			return errors.New("invalid header name")
		}
		for _, v := range values {
			if !validHeaderValue(v) {
				return errors.New("invalid header value")
			}
		}
	}

	return nil
}

func validHeaderValue(value string) bool {
	for _, c := range value {
		if c == 127 || (c < 32 && c != '\t') {
			return false
		}
	}
	return true
}

// Exchange carries one proxy exchange, over either a worker socket or a control stream.
// CloseNow releases this exchange only, never its shared control connection.
type Exchange interface {
	Read(context.Context) (websocket.MessageType, []byte, error)
	Write(context.Context, websocket.MessageType, []byte) error
	Close(websocket.StatusCode, string) error
	CloseNow() error
}

// ServeStream reuses the worker proxy, including authentication, target pinning and relay.
func (p *Proxy) ServeStream(ctx context.Context, conn Exchange, kind, method, path string, headers http.Header) {
	proxy := *p
	proxy.Log = slog.New(streamLog{handler: p.Log.Handler()})
	headers = forward(headers, "X-Agent-Token", "X-Agent-Vm", "X-Agent-Timestamp", "X-Agent-Signature", "X-Agent-Signature-V2", "X-Agent-Hub-Forwarded")
	proxy.Serve(ctx, conn, control{Type: kind, Method: method, Path: path, Headers: headers})
}

// streamLog preserves the worker's logging behavior while restricting stream metadata.
type streamLog struct{ handler slog.Handler }

func (h streamLog) Enabled(ctx context.Context, level slog.Level) bool {
	return h.handler.Enabled(ctx, level)
}

func streamLogAttr(attr slog.Attr) bool {
	switch attr.Key {
	case "method", "path", "status", "duration":
		return true
	default:
		return false
	}
}

func (h streamLog) Handle(ctx context.Context, record slog.Record) error {
	clean := slog.NewRecord(record.Time, record.Level, record.Message, record.PC)
	record.Attrs(func(attr slog.Attr) bool {
		if streamLogAttr(attr) {
			clean.AddAttrs(attr)
		}
		return true
	})
	return h.handler.Handle(ctx, clean)
}

func (h streamLog) WithAttrs(attrs []slog.Attr) slog.Handler {
	clean := make([]slog.Attr, 0, len(attrs))
	for _, attr := range attrs {
		if streamLogAttr(attr) {
			clean = append(clean, attr)
		}
	}
	return streamLog{handler: h.handler.WithAttrs(clean)}
}

func (h streamLog) WithGroup(name string) slog.Handler {
	return streamLog{handler: h.handler.WithGroup(name)}
}
