// Package tasks parses the workspace's bounded task file interface.
package tasks

import (
	"context"
	"crypto/sha256"
	"errors"
	"fmt"
	"log/slog"
	"os"
	"path/filepath"
	"regexp"
	"sort"
	"strings"
	"time"
	"unicode/utf8"

	"github.com/kalpak44/workspaced-ai/apps/supervisor/internal/cron"
	"github.com/kalpak44/workspaced-ai/apps/supervisor/internal/watch"
)

const MaxTasks = 4096
const MaxFileBytes = 65536

type Task struct {
	Name     string
	Prompt   string
	SHA256   string
	Schedule *cron.Schedule
	Zone     *time.Location
}

func ValidName(name string) bool {
	return regexp.MustCompile(`^[A-Za-z0-9][A-Za-z0-9_-]{0,62}$`).MatchString(name)
}

func Parse(name string, data []byte) (Task, error) {
	task := Task{Name: name}
	if !ValidName(name) || len(data) > MaxFileBytes || !utf8.Valid(data) {
		return task, errors.New("invalid task name, size or UTF-8")
	}
	// task.py uses plain key/value frontmatter rather than YAML; quotes are literal.
	raw := strings.ReplaceAll(string(data), "\r\n", "\n")
	raw = strings.ReplaceAll(raw, "\r", "\n")
	parts := strings.SplitN(raw, "---", 3)
	if !strings.HasPrefix(raw, "---") || len(parts) != 3 {
		return task, errors.New("task requires cron frontmatter")
	}
	meta := map[string]string{}
	for _, line := range strings.Split(strings.TrimSpace(parts[1]), "\n") {
		if key, value, ok := strings.Cut(line, ":"); ok {
			meta[strings.TrimSpace(key)] = strings.TrimSpace(value)
		}
	}
	var err error
	task.Schedule, err = cron.Parse(meta["cron"])
	if err != nil {
		return task, fmt.Errorf("task cron: %w", err)
	}
	zone := meta["timezone"]
	if zone == "" || strings.EqualFold(zone, "UTC") {
		zone = "UTC"
	}
	// Go's Local is host-dependent and is not an IANA zone accepted by task.py.
	if zone == "Local" {
		return task, errors.New("task timezone must be an IANA name")
	}
	task.Zone, err = time.LoadLocation(zone)
	if err != nil {
		return task, fmt.Errorf("task timezone: %w", err)
	}
	task.Prompt = strings.TrimSpace(parts[2])
	if task.Prompt == "" {
		return task, errors.New("task requires a prompt")
	}
	// The hub refuses task.due unless sha256 is the digest of the prompt it carries.
	task.SHA256 = fmt.Sprintf("%x", sha256.Sum256([]byte(task.Prompt)))
	return task, nil
}

func Read(ctx context.Context, path string) (Task, error) {
	if err := ctx.Err(); err != nil {
		return Task{}, err
	}
	if filepath.Ext(path) != ".md" {
		return Task{}, errors.New("task file must end in .md")
	}
	data, _, err := watch.ReadFile(path, MaxFileBytes)
	if err != nil {
		return Task{}, fmt.Errorf("task file: %w", err)
	}
	return Parse(strings.TrimSuffix(filepath.Base(path), ".md"), data)
}

// Load replaces a whole snapshot, so deleted or newly invalid files stop firing.
func Load(ctx context.Context, dir string, log *slog.Logger) ([]Task, error) {
	entries, err := watch.ReadDir(ctx, dir, MaxTasks)
	if errors.Is(err, os.ErrNotExist) {
		return nil, nil
	}
	if err != nil {
		return nil, fmt.Errorf("task directory: %w", err)
	}
	var result []Task
	for _, entry := range entries {
		if err := ctx.Err(); err != nil {
			return nil, err
		}
		if filepath.Ext(entry.Name()) != ".md" {
			continue
		}
		task, err := Read(ctx, filepath.Join(dir, entry.Name()))
		if err != nil {
			log.Warn("task file refused")
			continue
		}
		result = append(result, task)
	}
	sort.Slice(result, func(i, j int) bool { return result[i].Name < result[j].Name })
	return result, nil
}
