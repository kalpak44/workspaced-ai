package outbox

import (
	"encoding/json"
	"errors"
	"fmt"
	"io"
	"os"
	"path/filepath"
	"strings"
	"time"
)

const maxTaskReceipts = 4096

type taskMinute struct {
	Task   string    `json:"task"`
	Minute time.Time `json:"minute"`
}

type taskReceipts struct {
	Minute time.Time       `json:"minute"`
	Tasks  map[string]bool `json:"tasks"`
}

func (r taskReceipts) contains(key taskMinute) bool {
	return key.Minute.Before(r.Minute) || key.Minute.Equal(r.Minute) && r.Tasks[key.Task]
}

func taskKey(data []byte) (taskMinute, error) {
	var event struct {
		Type    string
		Payload taskMinute
	}
	if json.Unmarshal(data, &event) != nil || event.Type != "event.task.due" ||
		!validTaskName(event.Payload.Task) || event.Payload.Minute.IsZero() ||
		!event.Payload.Minute.Equal(event.Payload.Minute.Truncate(time.Minute)) {
		return taskMinute{}, errors.New("invalid task outbox envelope")
	}
	return event.Payload, nil
}

func validTaskName(name string) bool {
	if len(name) == 0 || len(name) > 63 || strings.Trim(name[:1], "ABCDEFGHIJKLMNOPQRSTUVWXYZabcdefghijklmnopqrstuvwxyz0123456789") != "" {
		return false
	}
	return strings.Trim(name, "ABCDEFGHIJKLMNOPQRSTUVWXYZabcdefghijklmnopqrstuvwxyz0123456789_-") == ""
}

func (q *Queue) loadTaskReceipts() error {
	path := filepath.Join(q.dir, "task-receipts")
	info, err := os.Lstat(path)
	if errors.Is(err, os.ErrNotExist) {
		return nil
	}
	if err != nil {
		return fmt.Errorf("task receipts read: %w", err)
	}
	if !info.Mode().IsRegular() || info.Size() > 300000 {
		return errors.New("unsafe task receipts")
	}
	f, err := os.Open(path)
	if err != nil {
		return fmt.Errorf("task receipts open: %w", err)
	}
	defer f.Close()
	data, err := io.ReadAll(io.LimitReader(f, 300001))
	if err != nil {
		return fmt.Errorf("task receipts read: %w", err)
	}
	if len(data) > 300000 {
		return errors.New("task receipts size limit exceeded")
	}
	if json.Unmarshal(data, &q.tasks) != nil || q.tasks.Minute.IsZero() ||
		!q.tasks.Minute.Equal(q.tasks.Minute.Truncate(time.Minute)) || len(q.tasks.Tasks) > maxTaskReceipts {
		return errors.New("invalid task receipts")
	}
	for name := range q.tasks.Tasks {
		if !validTaskName(name) || !q.tasks.Tasks[name] {
			return errors.New("invalid task receipt name")
		}
	}
	return nil
}

// PutTask deduplicates task+minute even after acknowledgement and restart.
// The minute watermark also prevents replay when the host clock moves backwards.
func (q *Queue) PutTask(data []byte) error {
	key, err := taskKey(data)
	if err != nil {
		return err
	}
	var entry Entry
	if json.Unmarshal(data, &entry) != nil || !validID(entry.ID) {
		return errors.New("invalid task outbox envelope")
	}
	q.mu.Lock()
	defer q.mu.Unlock()
	if q.tasks.contains(key) {
		return nil
	}
	found, err := q.pendingTask(key)
	if err != nil {
		return err
	}
	if found {
		return q.rememberTask(key)
	}
	if key.Minute.Equal(q.tasks.Minute) && len(q.tasks.Tasks) >= maxTaskReceipts {
		return errors.New("task receipt limit exceeded")
	}
	if err := q.put(entry, data); err != nil {
		return err
	}
	return q.rememberTask(key)
}

func (q *Queue) pendingTask(key taskMinute) (bool, error) {
	for _, old := range q.entries {
		if old.Type != "event.task.due" {
			continue
		}
		previous, err := taskKey(old.Data)
		if err != nil {
			return false, err
		}
		if previous.Task == key.Task && previous.Minute.Equal(key.Minute) {
			return true, nil
		}
	}
	return false, nil
}

func (q *Queue) rememberTask(key taskMinute) error {
	if q.tasks.contains(key) {
		return nil
	}
	next := taskReceipts{Minute: key.Minute.UTC(), Tasks: map[string]bool{key.Task: true}}
	if key.Minute.Equal(q.tasks.Minute) {
		if len(q.tasks.Tasks) >= maxTaskReceipts {
			return errors.New("task receipt limit exceeded")
		}
		for task := range q.tasks.Tasks {
			next.Tasks[task] = true
		}
	}
	data, err := json.Marshal(next)
	if err != nil {
		return fmt.Errorf("task receipt encoding: %w", err)
	}
	if err := atomicWrite(q.dir, "task-receipts", data); err != nil {
		return err
	}
	q.tasks = next
	return nil
}
