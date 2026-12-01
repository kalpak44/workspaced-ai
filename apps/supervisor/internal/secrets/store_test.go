package secrets

import (
	"context"
	"crypto/sha256"
	"encoding/hex"
	"encoding/json"
	"errors"
	"fmt"
	"os"
	"path/filepath"
	"strings"
	"sync"
	"testing"
)

func TestDurableWritesDeletesAndList(t *testing.T) {
	ctx := context.Background()
	dir := t.TempDir()
	s := New(dir)
	for name, value := range map[string]string{"Z_KEY": "é\nexact bytes", "A_KEY": ""} {
		if err := s.Put(ctx, name, value); err != nil {
			t.Fatal(err)
		}
	}
	// Reopen before inspecting; successful writes must survive process replacement.
	s = New(dir)
	names, err := s.List(ctx)
	if err != nil || len(names) != 2 || names[0].Name != "A_KEY" || names[1].Name != "Z_KEY" {
		t.Fatal("list is not a sorted, persisted snapshot", err)
	}
	sum := sha256.Sum256([]byte("é\nexact bytes"))
	if names[1].SHA256 != hex.EncodeToString(sum[:]) {
		t.Fatal("hash did not cover exact UTF-8 bytes")
	}
	encoded, _ := json.Marshal(names)
	if strings.Contains(string(encoded), "exact bytes") {
		t.Fatal("list disclosed value")
	}
	info, err := os.Stat(filepath.Join(dir, "secrets.json"))
	if err != nil || info.Mode().Perm() != 0600 || !ownedBySupervisor(info) {
		t.Fatal("wrong file mode or owner", err)
	}
	for range 2 {
		if err := s.Delete(ctx, "Z_KEY"); err != nil {
			t.Fatal(err)
		}
	}
	names, err = New(dir).List(ctx)
	if err != nil || len(names) != 1 || names[0].Name != "A_KEY" {
		t.Fatal("deletion did not survive reopen", err)
	}
	files, err := os.ReadDir(dir)
	if err != nil || len(files) != 1 {
		t.Fatal("temporary files remain", err)
	}
}

func TestPrecedenceAndPendingSnapshot(t *testing.T) {
	ctx := context.Background()
	s := New(t.TempDir())
	if err := s.Put(ctx, "KEY", "local"); err != nil {
		t.Fatal(err)
	}
	backend := map[string]string{"KEY": "backend", "OTHER": "system"}
	env, version, err := s.Environment(ctx, backend)
	if err != nil || env["KEY"] != "backend" || env["OTHER"] != "system" || len(backend) != 2 {
		t.Fatal("backend did not win precedence", err)
	}
	s.Applied(version)
	if pending, err := s.RestartRequired(ctx); err != nil || pending {
		t.Fatal("applied snapshot remains pending", err)
	}
	if err := s.Put(ctx, "KEY", "next"); err != nil {
		t.Fatal(err)
	}
	// A write during a restart must not be cleared by its older snapshot.
	s.Applied(version)
	if pending, err := s.RestartRequired(ctx); err != nil || !pending || env["KEY"] != "backend" {
		t.Fatal("change was not left pending", err)
	}
	if err := s.Delete(ctx, "KEY"); err != nil {
		t.Fatal(err)
	}
	if env["KEY"] != "backend" {
		t.Fatal("deletion changed an already running environment")
	}
}

func TestValidationAndLimit(t *testing.T) {
	ctx := context.Background()
	s := New(t.TempDir())
	for _, name := range []string{"", "1KEY", "A-B", strings.Repeat("A", 101), "OPENCODE_PASSWORD", "OPENCODE_ANYTHING",
		"USER_TIMEZONE", "TZ", "DOCKER_HOST", "WORKSPACE_HOSTNAME", "WORKSPACE_IP", "WORKSPACED_AI_PROVIDER", "OPENROUTER_API_KEY", "OPENROUTER_BASE_URL",
		"DEEPSEEK_API_KEY", "DEEPSEEK_BASE_URL", "OPENAI_API_KEY", "OPENAI_BASE_URL"} {
		if !errors.Is(s.Put(ctx, name, "value"), ErrInvalid) || !errors.Is(s.Delete(ctx, name), ErrInvalid) {
			t.Errorf("reserved/invalid name accepted: %s", name)
		}
	}
	for _, value := range []string{"has\x00nul", strings.Repeat("é", MaxValue/2+1), string([]byte{0xff})} {
		if !errors.Is(s.Put(ctx, "KEY", value), ErrInvalid) {
			t.Error("invalid value accepted")
		}
	}
	for i := range MaxSecrets {
		if err := s.Put(ctx, fmt.Sprintf("KEY_%d", i), "value"); err != nil {
			t.Fatal(err)
		}
	}
	if !errors.Is(s.Put(ctx, "EXTRA", "value"), ErrFull) {
		t.Fatal("capacity exceeded")
	}
	if err := s.Put(ctx, "KEY_0", strings.Repeat("é", MaxValue/2)); err != nil {
		t.Fatal("update at capacity refused", err)
	}
}

func TestPasswordAdoptionAndGeneration(t *testing.T) {
	ctx := context.Background()
	for _, legacy := range []string{"", "existing-server-password"} {
		t.Run(fmt.Sprintf("adopt=%t", legacy != ""), func(t *testing.T) {
			dir := t.TempDir()
			pw, err := New(dir).Password(ctx, legacy)
			if err != nil {
				t.Fatal(err)
			}
			if legacy != "" && pw != legacy {
				t.Fatal("legacy password changed")
			}
			if legacy == "" {
				bytes, err := hex.DecodeString(pw)
				if err != nil || len(bytes) != 32 {
					t.Fatal("password does not encode 32 random bytes")
				}
				other, err := New(t.TempDir()).Password(ctx, "")
				if err != nil || pw == other {
					t.Fatal("different VMs share a generated password", err)
				}
			}
			reopened, err := New(dir).Password(ctx, "")
			if err != nil || reopened != pw {
				t.Fatal("password did not survive reopen", err)
			}
			info, err := os.Stat(filepath.Join(dir, "harness-password"))
			if err != nil || info.Mode().Perm() != 0600 || !ownedBySupervisor(info) {
				t.Fatal("wrong password file protection", err)
			}
			names, err := New(dir).List(ctx)
			if err != nil || len(names) != 0 {
				t.Fatal("password entered user secret listing", err)
			}
		})
	}
}

func TestStorageFailuresAndCancellation(t *testing.T) {
	ctx := context.Background()
	dir := t.TempDir()
	s := New(dir)
	if err := s.Put(ctx, "KEY", "before"); err != nil {
		t.Fatal(err)
	}
	cancelled, cancel := context.WithCancel(ctx)
	cancel()
	if err := s.Put(cancelled, "KEY", "after"); !errors.Is(err, context.Canceled) {
		t.Fatal("cancelled write succeeded", err)
	}
	env, _, err := s.Environment(ctx, nil)
	if err != nil || env["KEY"] != "before" {
		t.Fatal("failed write damaged committed value", err)
	}
	path := filepath.Join(dir, "secrets.json")
	if err := os.Chmod(path, 0644); err != nil {
		t.Fatal(err)
	}
	if _, err := s.List(ctx); err == nil {
		t.Fatal("world readable file accepted")
	}
	if err := os.Remove(path); err != nil {
		t.Fatal(err)
	}
	if err := os.Symlink(filepath.Join(t.TempDir(), "other"), path); err != nil {
		t.Fatal(err)
	}
	if err := s.Put(ctx, "KEY", "value"); err == nil {
		t.Fatal("symlink accepted")
	}
	if err := os.Remove(path); err != nil {
		t.Fatal(err)
	}
	if err := os.Mkdir(path, 0700); err != nil {
		t.Fatal(err)
	}
	if err := s.Delete(ctx, "KEY"); err == nil {
		t.Fatal("directory accepted as secrets file")
	}
}

func TestConcurrentWritesDoNotLoseValues(t *testing.T) {
	ctx := context.Background()
	s := New(t.TempDir())
	var wg sync.WaitGroup
	for i := range 12 {
		wg.Add(1)
		go func() {
			defer wg.Done()
			if err := s.Put(ctx, fmt.Sprintf("KEY_%d", i), "value"); err != nil {
				t.Error(err)
			}
		}()
	}
	wg.Wait()
	names, err := s.List(ctx)
	if err != nil || len(names) != 12 {
		t.Fatal("concurrent writes lost values", err)
	}
}

func TestUncertainWriteRetryRequiresDirectorySync(t *testing.T) {
	ctx := context.Background()
	for _, operation := range []string{"put", "delete", "password"} {
		t.Run(operation, func(t *testing.T) {
			s := New(t.TempDir())
			if operation == "delete" {
				if err := s.Put(ctx, "KEY", "value"); err != nil {
					t.Fatal(err)
				}
			}
			calls := 0
			failure := errors.New("directory sync failed")
			s.syncDir = func(ctx context.Context, dir string) error {
				calls++
				if calls == 1 {
					return failure
				}
				return syncDirectory(ctx, dir)
			}
			apply := func() error {
				switch operation {
				case "put":
					return s.Put(ctx, "KEY", "value")
				case "delete":
					return s.Delete(ctx, "KEY")
				default:
					_, err := s.Password(ctx, "legacy-password")
					return err
				}
			}
			if err := apply(); !errors.Is(err, failure) {
				t.Fatal("write reported success without durable directory sync", err)
			}
			if err := apply(); err != nil || calls != 2 {
				t.Fatal("retry trusted visible data without establishing durability", err)
			}
		})
	}
}
