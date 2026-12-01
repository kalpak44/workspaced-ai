package outbox

import (
	"encoding/json"
	"errors"
	"os"
	"path/filepath"
	"strings"
	"testing"
	"time"
)

func taskEvent(i int, minute string, size int) []byte {
	var message map[string]any
	_ = json.Unmarshal(event(i, "event.task.due", 0), &message)
	message["payload"] = map[string]string{"task": "daily", "minute": minute, "prompt": strings.Repeat("x", size), "sha256": strings.Repeat("a", 64)}
	data, _ := json.Marshal(message)
	return data
}

func TestTaskCrashBetweenEnvelopeAndReceipt(t *testing.T) {
	for _, ackFirst := range []bool{false, true} {
		t.Run(map[bool]string{false: "recover-on-admission", true: "recover-on-ack"}[ackFirst], func(t *testing.T) {
			dir := t.TempDir()
			q, err := Open(dir)
			if err != nil {
				t.Fatal(err)
			}
			original := taskEvent(1, "2026-12-01T09:00:00Z", 20)
			// Model a crash just after the event rename, before its receipt is written.
			if err := q.Put(original); err != nil {
				t.Fatal(err)
			}
			q, err = Open(dir)
			if err != nil {
				t.Fatal(err)
			}
			if !ackFirst {
				if err := q.PutTask(taskEvent(2, "2026-12-01T09:00:00Z", 30)); err != nil {
					t.Fatal(err)
				}
				if entries := q.Entries(); len(entries) != 1 || string(entries[0].Data) != string(original) {
					t.Fatal("crash recovery changed the original event")
				}
			}
			if err := q.Ack(q.Entries()[0].ID); err != nil {
				t.Fatal(err)
			}
			q, err = Open(dir)
			if err != nil {
				t.Fatal(err)
			}
			if err := q.PutTask(taskEvent(3, "2026-12-01T09:00:00Z", 40)); err != nil || len(q.Entries()) != 0 {
				t.Fatal("acknowledged task refired after crash recovery")
			}
			if err := q.PutTask(taskEvent(4, "2026-12-01T08:59:00Z", 40)); err != nil || len(q.Entries()) != 0 {
				t.Fatal("clock reversal replayed a missed minute")
			}
			if err := q.PutTask(taskEvent(5, "2026-12-01T09:01:00Z", 40)); err != nil || len(q.Entries()) != 1 {
				t.Fatal("next minute did not fire")
			}
		})
	}
}

func TestRejectedTaskAdmissionDoesNotConsumeMinute(t *testing.T) {
	q, err := Open(t.TempDir())
	if err != nil {
		t.Fatal(err)
	}
	for i := range 4 {
		if err := q.Put(event(i+1, "event.firewall.request", 260000)); err != nil {
			t.Fatal(err)
		}
	}
	data := taskEvent(5, "2026-12-01T09:00:00Z", 16000)
	if err := q.PutTask(data); !errors.Is(err, ErrFull) {
		t.Fatalf("full task admission: %v", err)
	}
	if err := q.Ack(q.Entries()[0].ID); err != nil {
		t.Fatal(err)
	}
	if err := q.PutTask(data); err != nil || len(q.Entries()) != 4 {
		t.Fatalf("retry after capacity freed: %v", err)
	}
}

func TestTaskReceiptsStayBoundedAcrossMinutes(t *testing.T) {
	dir := t.TempDir()
	q, err := Open(dir)
	if err != nil {
		t.Fatal(err)
	}
	for i := range 10 {
		minute := time.Date(2026, 12, 1, 9, i, 0, 0, time.UTC).Format(time.RFC3339)
		if err := q.PutTask(taskEvent(i+1, minute, 0)); err != nil {
			t.Fatal(err)
		}
		if err := q.Ack(q.Entries()[0].ID); err != nil {
			t.Fatal(err)
		}
	}
	info, err := os.Stat(filepath.Join(dir, "task-receipts"))
	if err != nil || info.Size() > 200 || info.Mode().Perm() != 0600 {
		t.Fatal("receipt history grew or is not private")
	}
}

func TestInvalidTaskReceiptFailsClosed(t *testing.T) {
	dir := t.TempDir()
	if err := os.WriteFile(filepath.Join(dir, "task-receipts"), []byte("invalid"), 0600); err != nil {
		t.Fatal(err)
	}
	if _, err := Open(dir); err == nil {
		t.Fatal("corrupt receipts discarded")
	}
}
