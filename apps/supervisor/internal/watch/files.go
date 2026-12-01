package watch

import (
	"context"
	"errors"
	"fmt"
	"io"
	"os"
	"path/filepath"
	"strings"
)

// ReadDir lists a bounded directory through the same symlink-free path as ReadFile.
func ReadDir(ctx context.Context, path string, limit int) ([]os.DirEntry, error) {
	if err := ctx.Err(); err != nil {
		return nil, err
	}
	parent, name, err := openParent(path)
	if err != nil {
		return nil, err
	}
	defer parent.Close()
	dir, err := openDirectory(parent, name)
	if err != nil {
		return nil, err
	}
	defer dir.Close()
	entries, err := dir.ReadDir(limit + 1)
	if err != nil && err != io.EOF {
		return nil, fmt.Errorf("directory read: %w", err)
	}
	if len(entries) > limit {
		return nil, errors.New("directory entry limit exceeded")
	}
	return entries, nil
}

// openParent pins every directory and rejects symlinks before opening the leaf.
func openParent(path string) (*os.File, string, error) {
	path, err := filepath.Abs(path)
	if err != nil {
		return nil, "", fmt.Errorf("absolute path: %w", err)
	}
	parts := strings.Split(strings.TrimPrefix(path, string(filepath.Separator)), string(filepath.Separator))
	dir, err := os.Open(string(filepath.Separator))
	if err != nil {
		return nil, "", fmt.Errorf("filesystem root: %w", err)
	}
	for _, part := range parts[:len(parts)-1] {
		next, err := openDirectory(dir, part)
		dir.Close()
		if err != nil {
			return nil, "", err
		}
		dir = next
	}
	return dir, parts[len(parts)-1], nil
}

// ReadFile refuses nonregular files, links and oversized content, including a growing file.
func ReadFile(path string, limit int64) ([]byte, os.FileInfo, error) {
	dir, name, err := openParent(path)
	if err != nil {
		return nil, nil, err
	}
	defer dir.Close()
	f, err := openLeaf(dir, name)
	if err != nil {
		return nil, nil, err
	}
	defer f.Close()
	info, err := f.Stat()
	if err != nil {
		return nil, nil, fmt.Errorf("file stat: %w", err)
	}
	if !info.Mode().IsRegular() {
		return nil, nil, errors.New("nonregular file refused")
	}
	if info.Size() > limit {
		return nil, nil, errors.New("file size limit exceeded")
	}
	data, err := io.ReadAll(io.LimitReader(f, limit+1))
	if err != nil {
		return nil, nil, fmt.Errorf("file read: %w", err)
	}
	if int64(len(data)) > limit {
		return nil, nil, errors.New("file size limit exceeded")
	}
	after, err := f.Stat()
	if err != nil {
		return nil, nil, fmt.Errorf("file stat: %w", err)
	}
	if info.Size() != after.Size() || !info.ModTime().Equal(after.ModTime()) {
		return nil, nil, errors.New("file changed while reading")
	}
	return data, info, nil
}

// WriteFile replaces a file atomically within a pinned, symlink-free directory.
// uid/gid of -1 preserve the creating user's ownership (used by portable tests).
func WriteFile(path string, data []byte, mode os.FileMode, uid, gid int) error {
	dir, name, err := openParent(path)
	if err != nil {
		return err
	}
	defer dir.Close()
	return replaceFile(dir, name, data, mode, uid, gid)
}

// StatFile checks a regular file without reading its contents (for UI refresh hints).
func StatFile(path string) (os.FileInfo, error) {
	dir, name, err := openParent(path)
	if err != nil {
		return nil, err
	}
	defer dir.Close()
	f, err := openLeaf(dir, name)
	if err != nil {
		return nil, err
	}
	defer f.Close()
	info, err := f.Stat()
	if err != nil {
		return nil, fmt.Errorf("file stat: %w", err)
	}
	if !info.Mode().IsRegular() {
		return nil, errors.New("nonregular file refused")
	}
	return info, nil
}
