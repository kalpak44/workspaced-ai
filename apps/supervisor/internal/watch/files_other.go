//go:build !linux

package watch

import (
	"fmt"
	"os"
	"path/filepath"
)

// The portable test fallback uses os.Root to confine operations during replacement races.
func checkedRoot(dir *os.File, name string) (*os.Root, error) {
	root, err := os.OpenRoot(dir.Name())
	if err != nil {
		return nil, fmt.Errorf("directory open: %w", err)
	}
	info, err := root.Lstat(name)
	if err == nil && info.Mode()&os.ModeSymlink != 0 {
		root.Close()
		return nil, fmt.Errorf("symlink refused")
	}
	return root, nil
}

func openDirectory(dir *os.File, name string) (*os.File, error) {
	root, err := checkedRoot(dir, name)
	if err != nil {
		return nil, err
	}
	defer root.Close()
	f, err := root.Open(name)
	if err != nil {
		return nil, fmt.Errorf("directory open: %w", err)
	}
	info, err := f.Stat()
	if err != nil || !info.IsDir() {
		f.Close()
		return nil, fmt.Errorf("directory refused")
	}
	return f, nil
}

func openLeaf(dir *os.File, name string) (*os.File, error) {
	root, err := checkedRoot(dir, name)
	if err != nil {
		return nil, err
	}
	defer root.Close()
	info, err := root.Lstat(name)
	if err != nil {
		return nil, fmt.Errorf("file stat: %w", err)
	}
	if !info.Mode().IsRegular() {
		return nil, fmt.Errorf("nonregular file refused")
	}
	f, err := root.Open(name)
	if err != nil {
		return nil, fmt.Errorf("file open: %w", err)
	}
	return f, nil
}

func replaceFile(dir *os.File, name string, data []byte, mode os.FileMode, uid, gid int) error {
	root, err := checkedRoot(dir, name)
	if err != nil {
		return err
	}
	defer root.Close()
	f, err := os.CreateTemp(dir.Name(), ".supervisor-")
	if err != nil {
		return fmt.Errorf("temporary file: %w", err)
	}
	defer f.Close()
	defer os.Remove(f.Name())
	if _, err = f.Write(data); err == nil && (uid != -1 || gid != -1) {
		err = f.Chown(uid, gid)
	}
	if err == nil {
		err = f.Chmod(mode)
	}
	if err == nil {
		err = f.Sync()
	}
	if err == nil {
		err = f.Close()
	}
	if err == nil {
		err = root.Rename(filepath.Base(f.Name()), name)
	}
	if err == nil {
		err = dir.Sync()
	}
	if err != nil {
		return fmt.Errorf("atomic file write: %w", err)
	}
	return nil
}

func fileIdentity(os.FileInfo) uint64 { return 0 }
