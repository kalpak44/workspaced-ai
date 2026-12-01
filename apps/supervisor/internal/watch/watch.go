// Package watch observes the workspace's fixed file interface without interpreting content.
package watch

import (
	"context"
	"crypto/sha256"
	"errors"
	"fmt"
	"io"
	"io/fs"
	"log/slog"
	"os"
	"path/filepath"
	"strings"
	"time"
	"unicode/utf8"
)

type Change struct {
	Area        string
	Text        string
	Fingerprint string
}

type Config struct {
	Root     string
	Log      *slog.Logger
	Debounce time.Duration
	Rescan   time.Duration
	Poll     time.Duration
}

type notificationSource interface {
	Poll() (bool, bool)
	Close()
}
type Watcher struct {
	cfg    Config
	notify func(string, string) (notificationSource, error)
}

func New(cfg Config) *Watcher {
	if cfg.Root == "" {
		cfg.Root = "/home/workspace"
	}
	if cfg.Log == nil {
		cfg.Log = slog.Default()
	}
	if cfg.Debounce <= 0 {
		cfg.Debounce = time.Second
	}
	if cfg.Rescan <= 0 {
		cfg.Rescan = 60 * time.Second
	}
	if cfg.Poll <= 0 {
		cfg.Poll = 100 * time.Millisecond
	}
	return &Watcher{cfg: cfg, notify: func(home, base string) (notificationSource, error) {
		n, err := newNotifier(home, base)
		if err != nil {
			return nil, err
		}
		return n, nil
	}}
}

func (w *Watcher) Base() string { return filepath.Join(w.cfg.Root, ".config", "workspaced") }

// Fingerprint distinguishes a new write of identical text from a retry of the same file.
func Fingerprint(data []byte, info os.FileInfo) string {
	return fmt.Sprintf("%d:%d:%d:%x", info.ModTime().UnixNano(), info.Size(), fileIdentity(info), sha256.Sum256(data))
}

func (w *Watcher) scan() map[string]Change {
	result := map[string]Change{}
	for _, area := range []string{"tasks", "instructions", "services"} {
		path := filepath.Join(w.Base(), area)
		parent, name, err := openParent(path)
		if err != nil {
			continue
		}
		dir, err := openDirectory(parent, name)
		parent.Close()
		if err != nil {
			if !errors.Is(err, fs.ErrNotExist) {
				w.cfg.Log.Warn("watch directory refused", "area", area)
			}
			continue
		}
		entries, err := dir.ReadDir(4097)
		dir.Close()
		if err != nil && err != io.EOF || len(entries) > 4096 {
			w.cfg.Log.Warn("watch directory limit or read failure", "area", area)
			continue
		}
		for _, e := range entries {
			suffix := ".md"
			if area == "services" {
				suffix = ".sh"
			}
			if !strings.HasSuffix(e.Name(), suffix) {
				continue
			}
			path = filepath.Join(w.Base(), area, e.Name())
			if e.Type()&os.ModeSymlink != 0 {
				w.cfg.Log.Warn("watch symlink refused", "area", area)
				continue
			}
			var fingerprint string
			if area == "tasks" {
				data, info, err := ReadFile(path, 65536)
				if err != nil {
					w.cfg.Log.Warn("watch file refused", "area", area)
					continue
				}
				fingerprint = Fingerprint(data, info)
			} else {
				info, err := StatFile(path)
				if err != nil || !info.Mode().IsRegular() {
					continue
				}
				fingerprint = fmt.Sprintf("%d:%d:%d", info.ModTime().UnixNano(), info.Size(), fileIdentity(info))
			}
			result[path] = Change{Area: area, Fingerprint: fingerprint}
		}
	}
	if info, err := StatFile(filepath.Join(w.Base(), ".env")); err == nil {
		result[filepath.Join(w.Base(), ".env")] = Change{Area: "variables", Fingerprint: fmt.Sprintf("%d:%d:%d", info.ModTime().UnixNano(), info.Size(), fileIdentity(info))}
	} else if !errors.Is(err, fs.ErrNotExist) {
		w.cfg.Log.Warn("watch file refused", "area", "variables")
	}
	for _, file := range []struct {
		name, area string
		limit      int64
	}{{"firewall/request", "firewall", 1024}} {
		path := filepath.Join(w.Base(), file.name)
		data, info, err := ReadFile(path, file.limit)
		if err != nil {
			if !errors.Is(err, fs.ErrNotExist) {
				w.cfg.Log.Warn("watch file refused", "area", file.area)
			}
			continue
		}
		if file.area == "firewall" && (!utf8.Valid(data) || strings.ContainsRune(string(data), 0)) {
			w.cfg.Log.Warn("watch invalid text refused", "area", file.area)
			continue
		}
		change := Change{Area: file.area, Fingerprint: Fingerprint(data, info)}
		if file.area == "firewall" {
			change.Text = string(data)
		}
		result[path] = change
	}
	return result
}

// Run debounces whole snapshots, retries failed admission, and repairs lost watches by rescan.
func (w *Watcher) Run(ctx context.Context, handle func(context.Context, Change) error) error {
	n, err := w.notify(w.cfg.Root, w.Base())
	if err != nil {
		w.cfg.Log.Warn("inotify unavailable, using rescan")
	}
	defer func() {
		if n != nil {
			n.Close()
		}
	}()
	tick := time.NewTicker(w.cfg.Poll)
	defer tick.Stop()
	rescan := time.NewTicker(w.cfg.Rescan)
	defer rescan.Stop()
	previous := map[string]Change{}
	pending := w.scan()
	due := time.Now().Add(w.cfg.Debounce)
	for {
		select {
		case <-ctx.Done():
			return nil
		case <-rescan.C:
			pending = w.scan()
			if due.IsZero() {
				due = time.Now().Add(w.cfg.Debounce)
			}
			if n != nil {
				n.Close()
			}
			n, err = w.notify(w.cfg.Root, w.Base())
			if err != nil {
				w.cfg.Log.Warn("inotify unavailable, using rescan")
			}
		case <-tick.C:
			changed, lost := false, false
			if n != nil {
				changed, lost = n.Poll()
			}
			if lost {
				w.cfg.Log.Warn("inotify watch lost, using rescan")
				n.Close()
				n, err = w.notify(w.cfg.Root, w.Base())
				if err != nil {
					n = nil
				}
				changed = true
			}
			if changed {
				next := w.scan()
				if !sameSnapshot(pending, next) {
					pending = next
					due = time.Now().Add(w.cfg.Debounce)
				}
			}
		}
		if due.IsZero() || time.Now().Before(due) {
			continue
		}
		areas := map[string]Change{}
		for path, next := range pending {
			if previous[path] != next {
				areas[next.Area] = next
			}
		}
		for path, old := range previous {
			if _, ok := pending[path]; !ok && old.Area != "firewall" {
				areas[old.Area] = Change{Area: old.Area}
			}
		}
		failed := false
		for _, change := range areas {
			if err := handle(ctx, change); err != nil {
				w.cfg.Log.Warn("watch event admission failed", "area", change.Area)
				failed = true
			}
		}
		if failed {
			due = time.Now().Add(w.cfg.Debounce)
		} else {
			previous = pending
			due = time.Time{}
		}
	}
}

func sameSnapshot(a, b map[string]Change) bool {
	if len(a) != len(b) {
		return false
	}
	for k, v := range a {
		if b[k] != v {
			return false
		}
	}
	return true
}
