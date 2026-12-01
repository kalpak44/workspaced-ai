package watch

import (
	"bytes"
	"context"
	"log/slog"
	"os"
	"path/filepath"
	"testing"
	"time"
)

func testRoot(t *testing.T) string {
	t.Helper()
	root, err := filepath.EvalSymlinks(t.TempDir())
	if err != nil {
		t.Fatal(err)
	}
	for _, dir := range []string{"tasks", "instructions", "services", "firewall"} {
		if err := os.MkdirAll(filepath.Join(root, ".config/workspaced", dir), 0755); err != nil {
			t.Fatal(err)
		}
	}
	return root
}

func putFile(t *testing.T, path, text string) {
	t.Helper()
	if err := os.WriteFile(path, []byte(text), 0644); err != nil {
		t.Fatal(err)
	}
}

func TestScanRefusesSymlinksAndLimitsWithoutLoggingContent(t *testing.T) {
	root := testRoot(t)
	base := filepath.Join(root, ".config/workspaced")
	var log bytes.Buffer
	w := New(Config{Root: root, Log: slog.New(slog.NewTextHandler(&log, nil))})
	secret := filepath.Join(root, "private")
	putFile(t, secret, "private-content")
	for _, path := range []string{"firewall/request", "tasks/link.md", "instructions/link.md", "services/link.sh", ".env"} {
		if err := os.Symlink(secret, filepath.Join(base, path)); err != nil {
			t.Fatal(err)
		}
	}
	if got := w.scan(); len(got) != 0 {
		t.Fatalf("symlink scan returned %d files", len(got))
	}
	if bytes.Contains(log.Bytes(), []byte("private-content")) || !bytes.Contains(log.Bytes(), []byte("refused")) {
		t.Fatal("unsafe or missing refusal log")
	}
	os.Remove(filepath.Join(base, "firewall/request"))
	os.Remove(filepath.Join(base, "tasks/link.md"))
	putFile(t, filepath.Join(base, "firewall/request"), string(bytes.Repeat([]byte("x"), 1025)))
	putFile(t, filepath.Join(base, "tasks/large.md"), string(bytes.Repeat([]byte("x"), 65537)))
	if got := w.scan(); len(got) != 0 {
		t.Fatal("oversized file accepted")
	}
	putFile(t, filepath.Join(base, "firewall/request"), string(bytes.Repeat([]byte("x"), 1024)))
	putFile(t, filepath.Join(base, "tasks/large.md"), string(bytes.Repeat([]byte("x"), 65536)))
	if got := w.scan(); len(got) != 2 {
		t.Fatalf("boundary files = %d", len(got))
	}
	// A symlink in any ancestor must also be refused.
	os.RemoveAll(filepath.Join(base, "tasks"))
	if err := os.Symlink(root, filepath.Join(base, "tasks")); err != nil {
		t.Fatal(err)
	}
	if _, _, err := ReadFile(filepath.Join(base, "tasks/private"), 65536); err == nil {
		t.Fatal("ancestor symlink followed")
	}
	if err := WriteFile(filepath.Join(base, "tasks/new"), []byte("x"), 0644, -1, -1); err == nil {
		t.Fatal("write followed ancestor symlink")
	}
}

func TestDebounceAndAreas(t *testing.T) {
	root := testRoot(t)
	base := filepath.Join(root, ".config/workspaced")
	changes := make(chan Change, 20)
	ctx, cancel := context.WithCancel(context.Background())
	defer cancel()
	done := make(chan error, 1)
	w := New(Config{Root: root, Debounce: 80 * time.Millisecond, Poll: time.Millisecond, Rescan: 20 * time.Millisecond})
	go func() { done <- w.Run(ctx, func(_ context.Context, c Change) error { changes <- c; return nil }) }()
	// All writes precede the debounce boundary; each area yields a single refresh.
	for i := range 10 {
		putFile(t, filepath.Join(base, "tasks/a.md"), string(bytes.Repeat([]byte("x"), i+1)))
	}
	putFile(t, filepath.Join(base, "instructions/a.md"), "instruction")
	putFile(t, filepath.Join(base, "services/a.sh"), "service")
	putFile(t, filepath.Join(base, ".env"), "KEY=value")
	putFile(t, filepath.Join(base, "firewall/request"), "list\n")
	seen := map[string]bool{}
	for range 5 {
		select {
		case c := <-changes:
			if seen[c.Area] {
				t.Fatalf("duplicate area %s", c.Area)
			}
			seen[c.Area] = true
		case <-time.After(3 * time.Second):
			t.Fatalf("missing change after %v", seen)
		}
	}
	cancel()
	if err := <-done; err != nil {
		t.Fatal(err)
	}
	if len(changes) != 0 {
		t.Fatal("writes were not debounced")
	}
}

func TestRescanRepairsRemovedDirectoryAndLateCreation(t *testing.T) {
	root := testRoot(t)
	base := filepath.Join(root, ".config/workspaced")
	changes := make(chan Change, 20)
	ctx, cancel := context.WithCancel(context.Background())
	defer cancel()
	done := make(chan error, 1)
	w := New(Config{Root: root, Debounce: 10 * time.Millisecond, Poll: time.Millisecond, Rescan: 25 * time.Millisecond})
	go func() { done <- w.Run(ctx, func(_ context.Context, c Change) error { changes <- c; return nil }) }()
	putFile(t, filepath.Join(base, "tasks/a.md"), "first")
	awaitArea(t, changes, "tasks")
	if err := os.Rename(filepath.Join(base, "tasks"), filepath.Join(base, "old-tasks")); err != nil {
		t.Fatal(err)
	}
	if err := os.Mkdir(filepath.Join(base, "tasks"), 0755); err != nil {
		t.Fatal(err)
	}
	putFile(t, filepath.Join(base, "tasks/b.md"), "replacement")
	awaitArea(t, changes, "tasks")
	cancel()
	<-done
}

func awaitArea(t *testing.T, ch <-chan Change, area string) {
	t.Helper()
	timer := time.NewTimer(3 * time.Second)
	defer timer.Stop()
	for {
		select {
		case c := <-ch:
			if c.Area == area {
				return
			}
		case <-timer.C:
			t.Fatalf("missing %s event", area)
		}
	}
}

func TestAtomicWriteRefusesResultSymlink(t *testing.T) {
	root := testRoot(t)
	target := filepath.Join(root, "private")
	putFile(t, target, "original")
	path := filepath.Join(root, ".config/workspaced/firewall/result")
	if err := os.Symlink(target, path); err != nil {
		t.Fatal(err)
	}
	if err := WriteFile(path, []byte("changed"), 0644, -1, -1); err == nil {
		t.Fatal("symlink destination accepted")
	}
	data, err := os.ReadFile(target)
	if err != nil || string(data) != "original" {
		t.Fatal("target changed")
	}
}

type lostNotifier struct{}

func (*lostNotifier) Poll() (bool, bool) { return true, true }
func (*lostNotifier) Close()             {}

func TestRescanFallbackWithoutNotifications(t *testing.T) {
	for _, mode := range []string{"unavailable", "lost"} {
		t.Run(mode, func(t *testing.T) {
			root := testRoot(t)
			w := New(Config{Root: root, Debounce: 5 * time.Millisecond, Poll: time.Millisecond, Rescan: 20 * time.Millisecond})
			first := true
			w.notify = func(string, string) (notificationSource, error) {
				if first && mode == "lost" {
					first = false
					return &lostNotifier{}, nil
				}
				return nil, os.ErrNotExist
			}
			path := filepath.Join(w.Base(), "tasks/late.md")
			putFile(t, path, "baseline")
			ctx, cancel := context.WithCancel(context.Background())
			defer cancel()
			changes := make(chan Change, 5)
			done := make(chan error, 1)
			go func() { done <- w.Run(ctx, func(_ context.Context, c Change) error { changes <- c; return nil }) }()
			awaitArea(t, changes, "tasks")
			// The initial snapshot has been delivered. With no usable notifier, only the
			// rescan can discover this later edit.
			putFile(t, path, "after baseline")
			awaitArea(t, changes, "tasks")
			cancel()
			<-done
		})
	}
}
