package tasks

import (
	"context"
	"crypto/sha256"
	"fmt"
	"io"
	"log/slog"
	"os"
	"path/filepath"
	"strings"
	"testing"
	"time"
)

func taskDir(t *testing.T) string {
	t.Helper()
	dir, err := filepath.EvalSymlinks(t.TempDir())
	if err != nil {
		t.Fatal(err)
	}
	return dir
}

func TestParse(t *testing.T) {
	for _, tc := range []struct {
		name, raw, zone, prompt string
	}{
		{"daily-summary", "---\ncron: 0 9 * * MON-FRI\ntimezone: Europe/Sofia\n---\n  Summarize.\n\n", "Europe/Sofia", "Summarize."},
		{"A_1-2", "---\ncron: @daily\n---\nPrompt\n", "UTC", "Prompt"},
		{"a", "---\ncron: invalid\ncron: @hourly\ntimezone: utc\nunknown: literal\n---\nLine one\r\nLine two\r\n", "UTC", "Line one\nLine two"},
	} {
		t.Run(tc.name, func(t *testing.T) {
			task, err := Parse(tc.name, []byte(tc.raw))
			if err != nil {
				t.Fatal(err)
			}
			if task.Name != tc.name || task.Zone.String() != tc.zone || task.Prompt != tc.prompt || task.SHA256 != fmt.Sprintf("%x", sha256.Sum256([]byte(tc.prompt))) {
				t.Fatalf("parsed=%+v", task)
			}
		})
	}
}

func TestInvalidAndBoundedFiles(t *testing.T) {
	valid := "---\ncron: * * * * *\n---\nPrompt"
	for _, tc := range []struct{ name, raw string }{
		{"../bad", valid}, {"_bad", valid}, {strings.Repeat("a", 64), valid}, {"", valid},
		{"bad.name", valid}, {"é", valid}, {"ok", "Prompt only"}, {"ok", "---\ncron: @daily"},
		{"ok", "---\ntimezone: UTC\n---\nPrompt"}, {"ok", "---\ncron: 60 * * * *\n---\nPrompt"},
		{"ok", "---\ncron: @daily\ntimezone: Invalid/Zone\n---\nPrompt"},
		{"ok", "---\ncron: @daily\ntimezone: Local\n---\nPrompt"},
		{"ok", "---\ncron: '@daily'\n---\nPrompt"}, {"ok", "---\ncron: @daily\n---\n \n"},
		{"ok", valid + "\xff"}, {"ok", valid + strings.Repeat("x", MaxFileBytes)},
	} {
		if _, err := Parse(tc.name, []byte(tc.raw)); err == nil {
			t.Errorf("invalid task accepted: name=%q, size=%d", tc.name, len(tc.raw))
		}
	}
	dir := taskDir(t)
	path := filepath.Join(dir, "task.md")
	for _, size := range []int{MaxFileBytes, MaxFileBytes + 1} {
		if err := os.WriteFile(path, []byte(valid+strings.Repeat("x", size-len(valid))), 0600); err != nil {
			t.Fatal(err)
		}
		_, err := Read(context.Background(), path)
		if (err == nil) != (size == MaxFileBytes) {
			t.Errorf("size=%d err=%v", size, err)
		}
	}
	link := filepath.Join(dir, "link.md")
	if err := os.Symlink(path, link); err != nil {
		t.Fatal(err)
	}
	if _, err := Read(context.Background(), link); err == nil {
		t.Fatal("symlink accepted")
	}
	ctx, cancel := context.WithCancel(context.Background())
	cancel()
	if _, err := Read(ctx, path); err != context.Canceled {
		t.Fatalf("cancellation: %v", err)
	}
}

func TestLoadReplacesDeletedInvalidAndLinkedTasks(t *testing.T) {
	dir := taskDir(t)
	log := slog.New(slog.NewTextHandler(io.Discard, nil))
	path := filepath.Join(dir, "daily.md")
	if err := os.WriteFile(path, []byte("---\ncron: @daily\n---\nPrompt"), 0600); err != nil {
		t.Fatal(err)
	}
	if err := os.WriteFile(filepath.Join(dir, "invalid.md"), []byte("bad"), 0600); err != nil {
		t.Fatal(err)
	}
	if err := os.Symlink(path, filepath.Join(dir, "link.md")); err != nil {
		t.Fatal(err)
	}
	items, err := Load(context.Background(), dir, log)
	if err != nil || len(items) != 1 || !items[0].Schedule.Matches(time.Date(2026, 1, 1, 0, 0, 0, 0, time.UTC), items[0].Zone) {
		t.Fatalf("load=%+v err=%v", items, err)
	}
	if err := os.Remove(path); err != nil {
		t.Fatal(err)
	}
	if items, err = Load(context.Background(), dir, log); err != nil || len(items) != 0 {
		t.Fatal("deleted task survived reload")
	}
	linkedDir := filepath.Join(taskDir(t), "tasks")
	if err := os.Symlink(dir, linkedDir); err != nil {
		t.Fatal(err)
	}
	if _, err := Load(context.Background(), linkedDir, log); err == nil {
		t.Fatal("linked task directory accepted")
	}
}
