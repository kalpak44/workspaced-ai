//go:build linux

package watch

import (
	"crypto/rand"
	"fmt"
	"os"
	"syscall"
)

func openDirectory(dir *os.File, name string) (*os.File, error) {
	return openAt(dir, name, syscall.O_RDONLY|syscall.O_DIRECTORY|syscall.O_NOFOLLOW, 0)
}

func openAt(dir *os.File, name string, flags int, mode uint32) (*os.File, error) {
	// Lstat makes refusal explicit; O_NOFOLLOW also closes the replacement race.
	path := fmt.Sprintf("/proc/self/fd/%d/%s", dir.Fd(), name)
	info, err := os.Lstat(path)
	if err == nil && info.Mode()&os.ModeSymlink != 0 {
		return nil, fmt.Errorf("symlink refused")
	}
	fd, err := syscall.Openat(int(dir.Fd()), name, flags|syscall.O_CLOEXEC, mode)
	if err != nil {
		return nil, fmt.Errorf("file open: %w", err)
	}
	return os.NewFile(uintptr(fd), name), nil
}

func openLeaf(dir *os.File, name string) (*os.File, error) {
	return openAt(dir, name, syscall.O_RDONLY|syscall.O_NOFOLLOW|syscall.O_NONBLOCK, 0)
}

func replaceFile(dir *os.File, name string, data []byte, mode os.FileMode, uid, gid int) error {
	var nonce [16]byte
	if _, err := rand.Read(nonce[:]); err != nil {
		return fmt.Errorf("file nonce: %w", err)
	}
	temp := fmt.Sprintf(".supervisor-%x", nonce)
	f, err := openAt(dir, temp, syscall.O_WRONLY|syscall.O_CREAT|syscall.O_EXCL|syscall.O_NOFOLLOW, 0600)
	if err != nil {
		return err
	}
	defer f.Close()
	defer syscall.Unlinkat(int(dir.Fd()), temp)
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
	// Refuse existing symlinks even though rename itself never follows the destination.
	if info, e := os.Lstat(fmt.Sprintf("/proc/self/fd/%d/%s", dir.Fd(), name)); e == nil && info.Mode()&os.ModeSymlink != 0 {
		return fmt.Errorf("symlink refused")
	}
	if err == nil {
		err = syscall.Renameat(int(dir.Fd()), temp, int(dir.Fd()), name)
	}
	if err == nil {
		err = dir.Sync()
	}
	if err != nil {
		return fmt.Errorf("atomic file write: %w", err)
	}
	return nil
}

func fileIdentity(info os.FileInfo) uint64 {
	if stat, ok := info.Sys().(*syscall.Stat_t); ok {
		return stat.Ino
	}
	return 0
}
