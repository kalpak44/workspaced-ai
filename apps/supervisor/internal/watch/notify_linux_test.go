//go:build linux

package watch

import (
	"context"
	"os"
	"path/filepath"
	"testing"
	"time"
)

func TestInotifyDetectsWritesAndReattachesWithoutRescan(t *testing.T) {
	root := testRoot(t)
	w := New(Config{Root: root, Debounce: 10 * time.Millisecond, Poll: time.Millisecond, Rescan: time.Hour})
	ready := make(chan struct{}, 10)
	w.notify = func(home, base string) (notificationSource, error) {
		n, err := newNotifier(home, base)
		if err != nil {
			return nil, err
		}
		ready <- struct{}{}
		return n, nil
	}
	ctx, cancel := context.WithCancel(context.Background())
	defer cancel()
	changes := make(chan Change, 20)
	done := make(chan error, 1)
	go func() { done <- w.Run(ctx, func(_ context.Context, c Change) error { changes <- c; return nil }) }()
	<-ready
	putFile(t, filepath.Join(w.Base(), "tasks/a.md"), "one")
	awaitArea(t, changes, "tasks")
	// The parent watch must detect a new tasks directory and attach to it immediately.
	if err := os.Rename(filepath.Join(w.Base(), "tasks"), filepath.Join(w.Base(), "old-tasks")); err != nil {
		t.Fatal(err)
	}
	if err := os.Mkdir(filepath.Join(w.Base(), "tasks"), 0755); err != nil {
		t.Fatal(err)
	}
	putFile(t, filepath.Join(w.Base(), "tasks/b.md"), "two")
	awaitArea(t, changes, "tasks")
	putFile(t, filepath.Join(w.Base(), "tasks/b.md"), "three")
	awaitArea(t, changes, "tasks")
	cancel()
	<-done
}
