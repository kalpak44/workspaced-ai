// Package outbox stores bounded, acknowledged events outside the workspace home.
package outbox

import (
	"bytes"
	"encoding/json"
	"errors"
	"fmt"
	"os"
	"path/filepath"
	"sort"
	"sync"
	"time"
)

const MaxEvents = 1000
const MaxBytes = 1048576

type capacityError string

func (e capacityError) Error() string { return string(e) }

const ErrFull capacityError = "outbox capacity exceeded"

type Entry struct {
	ID      string          `json:"id"`
	Type    string          `json:"type"`
	Data    json.RawMessage `json:"-"`
	created time.Time
}

type Queue struct {
	mu      sync.Mutex
	dir     string
	entries []Entry
	bytes   int
	tasks   taskReceipts
}

func Open(dir string) (*Queue, error) {
	if err := os.MkdirAll(dir, 0700); err != nil {
		return nil, fmt.Errorf("outbox directory: %w", err)
	}
	if err := os.Chmod(dir, 0700); err != nil {
		return nil, fmt.Errorf("outbox permissions: %w", err)
	}
	q := &Queue{dir: dir}
	if err := q.loadTaskReceipts(); err != nil {
		return nil, err
	}
	files, err := os.ReadDir(dir)
	if err != nil {
		return nil, fmt.Errorf("outbox listing: %w", err)
	}
	for _, f := range files {
		if filepath.Ext(f.Name()) != ".json" {
			continue
		}
		if f.Type()&os.ModeSymlink != 0 || !f.Type().IsRegular() {
			return nil, errors.New("outbox contains unsafe entry")
		}
		info, err := f.Info()
		if err != nil {
			return nil, fmt.Errorf("outbox stat: %w", err)
		}
		if info.Size() > MaxBytes || len(q.entries) >= MaxEvents || int64(q.bytes)+info.Size() > MaxBytes {
			return nil, ErrFull
		}
		data, err := os.ReadFile(filepath.Join(dir, f.Name()))
		if err != nil {
			return nil, fmt.Errorf("outbox read: %w", err)
		}
		var e Entry
		if json.Unmarshal(data, &e) != nil || !validID(e.ID) || e.ID+".json" != f.Name() || e.Type == "" {
			return nil, errors.New("invalid outbox entry")
		}
		e.Data = data
		e.created = info.ModTime()
		q.entries = append(q.entries, e)
		q.bytes += len(data)
	}
	sort.Slice(q.entries, func(i, j int) bool {
		if q.entries[i].created.Equal(q.entries[j].created) {
			return q.entries[i].ID < q.entries[j].ID
		}
		return q.entries[i].created.Before(q.entries[j].created)
	})
	return q, nil
}

func validID(id string) bool {
	if len(id) != 26 || id[0] < '0' || id[0] > '7' {
		return false
	}
	for _, c := range id {
		if !bytes.ContainsRune([]byte("0123456789ABCDEFGHJKMNPQRSTVWXYZ"), c) {
			return false
		}
	}
	return true
}

// Put is idempotent only for byte-identical envelopes. Protected events are never evicted.
func (q *Queue) Put(data []byte) error {
	var e Entry
	if json.Unmarshal(data, &e) != nil || !validID(e.ID) || e.Type == "" {
		return errors.New("invalid outbox envelope")
	}
	q.mu.Lock()
	defer q.mu.Unlock()
	return q.put(e, data)
}

func (q *Queue) put(e Entry, data []byte) error {
	for _, old := range q.entries {
		if old.ID == e.ID {
			if bytes.Equal(old.Data, data) {
				return nil
			}
			return errors.New("outbox id conflict")
		}
	}
	if len(data) > MaxBytes {
		return ErrFull
	}
	for len(q.entries) >= MaxEvents || q.bytes+len(data) > MaxBytes {
		victim := -1
		for _, tier := range [][]string{{"event.files.changed"}, {"event.services.status", "event.harness.profile"}} {
			for i, old := range q.entries {
				for _, typ := range tier {
					if old.Type == typ {
						victim = i
						break
					}
				}
				if victim >= 0 {
					break
				}
			}
			if victim >= 0 {
				break
			}
		}
		if victim < 0 {
			return ErrFull
		}
		if err := q.remove(victim); err != nil {
			return err
		}
	}
	if err := atomicWrite(q.dir, e.ID+".json", data); err != nil {
		return err
	}
	e.Data = append([]byte(nil), data...)
	q.entries = append(q.entries, e)
	q.bytes += len(data)
	return nil
}

func (q *Queue) remove(i int) error {
	if err := os.Remove(filepath.Join(q.dir, q.entries[i].ID+".json")); err != nil {
		return fmt.Errorf("outbox remove: %w", err)
	}
	q.bytes -= len(q.entries[i].Data)
	q.entries = append(q.entries[:i], q.entries[i+1:]...)
	return syncDir(q.dir)
}

func (q *Queue) Ack(id string) error {
	q.mu.Lock()
	defer q.mu.Unlock()
	for i, e := range q.entries {
		if e.ID == id {
			// Close the crash window between persisting an event and its receipt.
			if e.Type == "event.task.due" {
				key, err := taskKey(e.Data)
				if err != nil {
					return err
				}
				if err := q.rememberTask(key); err != nil {
					return err
				}
			}
			return q.remove(i)
		}
	}
	return nil
}

func (q *Queue) Entries() []Entry {
	q.mu.Lock()
	defer q.mu.Unlock()
	result := make([]Entry, len(q.entries))
	for i, e := range q.entries {
		result[i] = e
		result[i].Data = append([]byte(nil), e.Data...)
	}
	return result
}

func atomicWrite(dir, name string, data []byte) error {
	f, err := os.CreateTemp(dir, ".event-")
	if err != nil {
		return fmt.Errorf("outbox temporary file: %w", err)
	}
	defer os.Remove(f.Name())
	defer f.Close()
	if _, err = f.Write(data); err == nil {
		err = f.Sync()
	}
	if err == nil {
		err = f.Close()
	}
	if err == nil {
		err = os.Rename(f.Name(), filepath.Join(dir, name))
	}
	if err != nil {
		return fmt.Errorf("outbox persist: %w", err)
	}
	return syncDir(dir)
}

func syncDir(dir string) error {
	f, err := os.Open(dir)
	if err != nil {
		return fmt.Errorf("outbox directory open: %w", err)
	}
	defer f.Close()
	if err := f.Sync(); err != nil {
		return fmt.Errorf("outbox directory sync: %w", err)
	}
	return nil
}
