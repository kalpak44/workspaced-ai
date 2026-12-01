package outbox

import (
	"bytes"
	"encoding/json"
	"errors"
	"fmt"
	"os"
	"path/filepath"
	"testing"
	"time"
)

func event(i int, typ string, size int) []byte {
	data, _ := json.Marshal(map[string]any{"v": 1, "id": fmt.Sprintf("01KBDYKGM0%016d", i), "type": typ, "ts": "2026-12-01T09:00:00Z", "re": nil, "payload": map[string]string{"text": string(bytes.Repeat([]byte("x"), size))}})
	return data
}

func TestPersistenceAckAndIdempotentAdmission(t *testing.T) {
	dir := filepath.Join(t.TempDir(), "outbox")
	q, err := Open(dir)
	if err != nil {
		t.Fatal(err)
	}
	data := event(1, "event.firewall.request", 1024)
	if err := q.Put(data); err != nil {
		t.Fatal(err)
	}
	if err := q.Put(data); err != nil {
		t.Fatal(err)
	}
	q, err = Open(dir)
	if err != nil {
		t.Fatal(err)
	}
	entries := q.Entries()
	if len(entries) != 1 || !bytes.Equal(entries[0].Data, data) {
		t.Fatal("restart lost or changed event")
	}
	if err := q.Put(event(1, "event.firewall.request", 5)); err == nil {
		t.Fatal("id conflict accepted")
	}
	if err := q.Ack(entries[0].ID); err != nil {
		t.Fatal(err)
	}
	q, err = Open(dir)
	if err != nil || len(q.Entries()) != 0 {
		t.Fatal("ack not persisted")
	}
	info, err := os.Stat(dir)
	if err != nil || info.Mode().Perm() != 0700 {
		t.Fatal("outbox is not private")
	}
}

func TestEvictionOrderAndProtectedEvents(t *testing.T) {
	q, err := Open(t.TempDir())
	if err != nil {
		t.Fatal(err)
	}
	for i, typ := range []string{"event.firewall.request", "event.services.status", "event.files.changed", "event.task.due"} {
		if err := q.Put(event(i+1, typ, 240000)); err != nil {
			t.Fatal(err)
		}
	}
	if err := q.Put(event(5, "event.firewall.request", 240000)); err != nil {
		t.Fatal(err)
	}
	for _, e := range q.Entries() {
		if e.Type == "event.files.changed" {
			t.Fatal("refresh not evicted first")
		}
	}
	if err := q.Put(event(6, "event.firewall.request", 240000)); err != nil {
		t.Fatal(err)
	}
	for _, e := range q.Entries() {
		if e.Type == "event.services.status" {
			t.Fatal("status not evicted next")
		}
	}
	if err := q.Put(event(7, "event.firewall.request", 240000)); !errors.Is(err, ErrFull) {
		t.Fatalf("protected overflow: %v", err)
	}
	if len(q.Entries()) != 4 {
		t.Fatal("protected event evicted")
	}
}

func TestCountLimitAndOldestRefreshEviction(t *testing.T) {
	q, err := Open(t.TempDir())
	if err != nil {
		t.Fatal(err)
	}
	for i := range MaxEvents {
		if err := q.Put(event(i, "event.files.changed", 0)); err != nil {
			t.Fatal(err)
		}
	}
	oldest := q.Entries()[0].ID
	if err := q.Put(event(MaxEvents, "event.firewall.request", 0)); err != nil {
		t.Fatal(err)
	}
	if len(q.Entries()) != MaxEvents {
		t.Fatal("count limit exceeded")
	}
	for _, e := range q.Entries() {
		if e.ID == oldest {
			t.Fatal("oldest refresh survived overflow")
		}
	}
}

func TestRestartPreservesAdmissionOrderWithinOneULIDMillisecond(t *testing.T) {
	dir := t.TempDir()
	q, err := Open(dir)
	if err != nil {
		t.Fatal(err)
	}
	first, second := event(2, "event.files.changed", 0), event(1, "event.files.changed", 0)
	if err := q.Put(first); err != nil {
		t.Fatal(err)
	}
	if err := q.Put(second); err != nil {
		t.Fatal(err)
	}
	entries := q.Entries()
	// Random ULID suffix order need not match admission order in the same millisecond.
	for i, e := range entries {
		stamp := time.Unix(int64(i), 0)
		if err := os.Chtimes(filepath.Join(dir, e.ID+".json"), stamp, stamp); err != nil {
			t.Fatal(err)
		}
	}
	q, err = Open(dir)
	if err != nil {
		t.Fatal(err)
	}
	if !bytes.Equal(q.Entries()[0].Data, first) {
		t.Fatal("restart reordered oldest event by random ULID suffix")
	}
}
