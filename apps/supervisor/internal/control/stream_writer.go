package control

import (
	"context"
	"fmt"
	"time"

	"github.com/coder/websocket"
)

type queuedFrame struct {
	ctx  context.Context
	f    frame
	done chan error
}

// streamWriter prioritizes control traffic; each stream queues only one DATA at a time.
// No writer slot is held while a stream waits for WINDOW credit.
type streamWriter struct {
	ctx      context.Context
	conn     *websocket.Conn
	timeout  time.Duration
	priority chan queuedFrame
	data     chan queuedFrame
	done     chan struct{}
}

func newStreamWriter(ctx context.Context, conn *websocket.Conn, timeout time.Duration) *streamWriter {
	w := &streamWriter{ctx: ctx, conn: conn, timeout: timeout,
		priority: make(chan queuedFrame, 128), data: make(chan queuedFrame, 128), done: make(chan struct{})}
	go w.run()
	return w
}

func (w *streamWriter) send(ctx context.Context, f frame) error {
	ctx, cancel := context.WithTimeout(ctx, w.timeout)
	defer cancel()
	q := queuedFrame{ctx: ctx, f: f, done: make(chan error, 1)}
	queue := w.priority
	if f.typ == 2 {
		queue = w.data
	}
	select {
	case <-ctx.Done():
		return fmt.Errorf("stream enqueue: %w", ctx.Err())
	case <-w.done:
		return fmt.Errorf("stream writer: %w", context.Canceled)
	case queue <- q:
	}
	select {
	case err := <-q.done:
		return err
	case <-ctx.Done():
		return fmt.Errorf("stream write: %w", ctx.Err())
	case <-w.done:
		return fmt.Errorf("stream writer: %w", context.Canceled)
	}
}

func (w *streamWriter) run() {
	defer close(w.done)
	for {
		var q queuedFrame
		select {
		case q = <-w.priority:
		default:
			select {
			case <-w.ctx.Done():
				return
			case q = <-w.priority:
			case q = <-w.data:
			}
		}
		err := w.write(q)
		q.done <- err
		if err != nil && q.ctx.Err() == nil {
			w.conn.CloseNow()
			return
		}
	}
}

func (w *streamWriter) write(q queuedFrame) error {
	if err := q.ctx.Err(); err != nil {
		return fmt.Errorf("stream write cancelled: %w", err)
	}
	data, err := encodeFrame(q.f)
	if err != nil {
		return err
	}
	ctx, cancel := context.WithTimeout(w.ctx, w.timeout)
	defer cancel()
	if err := w.conn.Write(ctx, websocket.MessageBinary, data); err != nil {
		return fmt.Errorf("stream frame write: %w", err)
	}
	return nil
}
