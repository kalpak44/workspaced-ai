// Package secrets keeps user secrets and the harness password outside the workspace home.
package secrets

import (
	"context"
	"crypto/rand"
	"crypto/sha256"
	"encoding/hex"
	"encoding/json"
	"errors"
	"fmt"
	"io"
	"os"
	"path/filepath"
	"regexp"
	"sort"
	"strings"
	"sync"
	"syscall"
	"unicode/utf8"
)

const MaxSecrets = 50
const MaxValue = 65536
const maxFile = 20 << 20 // JSON escaping can expand each value by a factor of six.

type validationError string

func (e validationError) Error() string { return string(e) }

const ErrInvalid validationError = "invalid or reserved secret"
const ErrFull validationError = "user secret limit reached"

type Name struct {
	Name   string `json:"name"`
	SHA256 string `json:"sha256"`
}

// Store serializes reads and durable replacements. Values are never returned by List.
// The supervisor runs as root; files are created with its uid and mode 0600.
type Store struct {
	mu      sync.Mutex
	dir     string
	applied string
	syncDir func(context.Context, string) error
}

// New does no IO, so an unnegotiated feature never touches local secret files.
func New(dir string) *Store {
	if dir == "" {
		dir = "/var/lib/workspaced"
	}
	return &Store{dir: dir, applied: fingerprint(map[string]string{}), syncDir: syncDirectory}
}

func ValidName(name string) bool {
	if !regexp.MustCompile(`^[A-Za-z_][A-Za-z0-9_]{0,99}$`).MatchString(name) || strings.HasPrefix(name, "OPENCODE_") {
		return false
	}
	switch name {
	case "USER_TIMEZONE", "TZ", "DOCKER_HOST", "WORKSPACE_HOSTNAME", "WORKSPACE_IP", "WORKSPACED_AI_PROVIDER", "OPENROUTER_API_KEY", "OPENROUTER_BASE_URL",
		"DEEPSEEK_API_KEY", "DEEPSEEK_BASE_URL", "OPENAI_API_KEY", "OPENAI_BASE_URL":
		return false
	}
	return true
}

func ValidValue(value string) bool {
	return len(value) <= MaxValue && utf8.ValidString(value) && !strings.ContainsRune(value, 0)
}

func (s *Store) Put(ctx context.Context, name, value string) error {
	if !ValidName(name) || !ValidValue(value) {
		return ErrInvalid
	}
	s.mu.Lock()
	defer s.mu.Unlock()
	values, err := s.load(ctx)
	if err != nil {
		return err
	}
	if _, exists := values[name]; !exists && len(values) >= MaxSecrets {
		return ErrFull
	}
	values[name] = value
	// Rewrite even identical retries: an earlier rename may have succeeded but its
	// directory sync failed, so reading the value alone cannot prove durability.
	return s.save(ctx, values)
}

func (s *Store) Delete(ctx context.Context, name string) error {
	if !ValidName(name) {
		return ErrInvalid
	}
	s.mu.Lock()
	defer s.mu.Unlock()
	values, err := s.load(ctx)
	if err != nil {
		return err
	}
	delete(values, name)
	return s.save(ctx, values)
}

func (s *Store) List(ctx context.Context) ([]Name, error) {
	s.mu.Lock()
	defer s.mu.Unlock()
	values, err := s.load(ctx)
	if err != nil {
		return nil, err
	}
	names := make([]Name, 0, len(values))
	for name, value := range values {
		sum := sha256.Sum256([]byte(value))
		names = append(names, Name{name, hex.EncodeToString(sum[:])})
	}
	sort.Slice(names, func(i, j int) bool { return names[i].Name < names[j].Name })
	return names, nil
}

// Environment returns a new snapshot; backend variables always win collisions.
// The fingerprint lets a completed restart acknowledge only the snapshot it used.
func (s *Store) Environment(ctx context.Context, backend map[string]string) (map[string]string, string, error) {
	s.mu.Lock()
	defer s.mu.Unlock()
	values, err := s.load(ctx)
	if err != nil {
		return nil, "", err
	}
	version := fingerprint(values)
	for name, value := range backend {
		values[name] = value
	}
	return values, version, nil
}

func (s *Store) Applied(version string) {
	s.mu.Lock()
	defer s.mu.Unlock()
	s.applied = version
}

func (s *Store) RestartRequired(ctx context.Context) (bool, error) {
	s.mu.Lock()
	defer s.mu.Unlock()
	values, err := s.load(ctx)
	if err != nil {
		return false, err
	}
	return fingerprint(values) != s.applied, nil
}

func fingerprint(values map[string]string) string {
	data, _ := json.Marshal(values)
	sum := sha256.Sum256(data)
	return hex.EncodeToString(sum[:])
}

func (s *Store) load(ctx context.Context) (map[string]string, error) {
	data, err := readPrivate(ctx, filepath.Join(s.dir, "secrets.json"), maxFile)
	if errors.Is(err, os.ErrNotExist) {
		return map[string]string{}, nil
	}
	if err != nil {
		return nil, fmt.Errorf("read secrets: %w", err)
	}
	var values map[string]string
	if json.Unmarshal(data, &values) != nil || values == nil || len(values) > MaxSecrets {
		return nil, errors.New("invalid secrets file")
	}
	for name, value := range values {
		if !ValidName(name) || !ValidValue(value) {
			return nil, ErrInvalid
		}
	}
	return values, nil
}

func (s *Store) save(ctx context.Context, values map[string]string) error {
	data, err := json.Marshal(values)
	if err != nil {
		return fmt.Errorf("encode secrets: %w", err)
	}
	return writePrivate(ctx, s.dir, "secrets.json", data, s.syncDir)
}

// Password adopts legacy credentials before generating 32 random bytes, encoded
// as hex so the password can be passed through an environment variable unchanged.
func (s *Store) Password(ctx context.Context, legacy string) (string, error) {
	s.mu.Lock()
	defer s.mu.Unlock()
	data, err := readPrivate(ctx, filepath.Join(s.dir, "harness-password"), MaxValue)
	if err == nil {
		if len(data) == 0 || !ValidValue(string(data)) {
			return "", errors.New("invalid harness password file")
		}
		// A previous attempt may have renamed the file but failed directory sync.
		if err := s.syncDir(ctx, s.dir); err != nil {
			return "", err
		}
		return string(data), nil
	}
	if !errors.Is(err, os.ErrNotExist) {
		return "", fmt.Errorf("read harness password: %w", err)
	}
	password := legacy
	if !ValidValue(password) {
		return "", errors.New("invalid harness password")
	}
	if password == "" {
		var data [32]byte
		if _, err := rand.Read(data[:]); err != nil {
			return "", fmt.Errorf("generate harness password: %w", err)
		}
		password = hex.EncodeToString(data[:])
	}
	if err := writePrivate(ctx, s.dir, "harness-password", []byte(password), s.syncDir); err != nil {
		return "", err
	}
	return password, nil
}

func readPrivate(ctx context.Context, path string, limit int64) ([]byte, error) {
	if err := ctx.Err(); err != nil {
		return nil, err
	}
	info, err := os.Lstat(path)
	if err != nil {
		return nil, err
	}
	if !info.Mode().IsRegular() || info.Mode().Perm() != 0600 || info.Size() > limit {
		return nil, errors.New("unsafe private state file")
	}
	f, err := os.Open(path)
	if err != nil {
		return nil, err
	}
	defer f.Close()
	opened, err := f.Stat()
	if err != nil {
		return nil, err
	}
	if !os.SameFile(info, opened) || !ownedBySupervisor(opened) {
		return nil, errors.New("unsafe private state owner")
	}
	data, err := io.ReadAll(io.LimitReader(f, limit+1))
	if err != nil {
		return nil, err
	}
	if int64(len(data)) > limit {
		return nil, errors.New("private state file too large")
	}
	return data, nil
}

func writePrivate(ctx context.Context, dir, name string, data []byte, syncDir func(context.Context, string) error) error {
	if err := ctx.Err(); err != nil {
		return err
	}
	if err := os.MkdirAll(dir, 0700); err != nil {
		return fmt.Errorf("private state directory: %w", err)
	}
	info, err := os.Stat(dir)
	if err != nil {
		return fmt.Errorf("private state directory: %w", err)
	}
	if !info.IsDir() || !ownedBySupervisor(info) {
		return errors.New("unsafe private state directory")
	}
	if err := os.Chmod(dir, 0700); err != nil {
		return fmt.Errorf("private state directory permissions: %w", err)
	}
	f, err := os.CreateTemp(dir, "."+name+".tmp-*")
	if err != nil {
		return fmt.Errorf("private state temporary file: %w", err)
	}
	defer os.Remove(f.Name())
	if err := persist(ctx, f, data); err != nil {
		f.Close()
		return fmt.Errorf("persist private state: %w", err)
	}
	if err := f.Close(); err != nil {
		return fmt.Errorf("close private state: %w", err)
	}
	if err := os.Rename(f.Name(), filepath.Join(dir, name)); err != nil {
		return fmt.Errorf("replace private state: %w", err)
	}
	return syncDir(ctx, dir)
}

func syncDirectory(ctx context.Context, dir string) error {
	if err := ctx.Err(); err != nil {
		return err
	}
	d, err := os.Open(dir)
	if err != nil {
		return fmt.Errorf("open private state directory: %w", err)
	}
	defer d.Close()
	if err := d.Sync(); err != nil {
		return fmt.Errorf("sync private state directory: %w", err)
	}
	return nil
}

func ownedBySupervisor(info os.FileInfo) bool {
	stat, ok := info.Sys().(*syscall.Stat_t)
	return ok && stat.Uid == uint32(os.Geteuid())
}

func persist(ctx context.Context, f *os.File, data []byte) error {
	if err := f.Chmod(0600); err != nil {
		return err
	}
	if _, err := f.Write(data); err != nil {
		return err
	}
	if err := f.Sync(); err != nil {
		return err
	}
	return ctx.Err()
}
