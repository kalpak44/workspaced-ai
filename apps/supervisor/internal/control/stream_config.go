package control

import (
	"time"

	"github.com/coder/websocket"
	"github.com/kalpak44/workspaced-ai/apps/supervisor/internal/tunnel"
)

// StreamConfig enables implemented stream support. The hub still decides negotiation.
type StreamConfig struct {
	Proxy *tunnel.Proxy
	// Max defaults to 128 and cannot exceed 128.
	Max int
	// Timeout bounds a stream's lifetime; the default is 30 minutes.
	Timeout time.Duration
}

func (c *Client) connectionStreams(conn *websocket.Conn) *streams {
	c.mu.Lock()
	defer c.mu.Unlock()
	if c.active != nil && c.active.conn == conn {
		return c.active.streams
	}
	return nil
}
