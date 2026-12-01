//go:build linux

package watch

import (
	"encoding/binary"
	"errors"
	"fmt"
	"io/fs"
	"path/filepath"
	"syscall"
)

type notifier struct{ fd int }

func newNotifier(home, base string) (*notifier, error) {
	fd, err := syscall.InotifyInit1(syscall.IN_NONBLOCK | syscall.IN_CLOEXEC)
	if err != nil {
		return nil, fmt.Errorf("inotify init: %w", err)
	}
	n := &notifier{fd}
	for _, path := range []string{home, filepath.Join(home, ".config"), base, filepath.Join(base, "tasks"), filepath.Join(base, "instructions"), filepath.Join(base, "services"), filepath.Join(base, "firewall")} {
		parent, name, err := openParent(path)
		if err != nil {
			if errors.Is(err, fs.ErrNotExist) {
				continue
			}
			n.Close()
			return nil, err
		}
		dir, err := openDirectory(parent, name)
		parent.Close()
		if err != nil {
			if errors.Is(err, fs.ErrNotExist) {
				continue
			}
			n.Close()
			return nil, err
		}
		_, err = syscall.InotifyAddWatch(fd, fmt.Sprintf("/proc/self/fd/%d/.", dir.Fd()), syscall.IN_CREATE|syscall.IN_CLOSE_WRITE|syscall.IN_MODIFY|syscall.IN_ATTRIB|syscall.IN_DELETE|syscall.IN_MOVED_FROM|syscall.IN_MOVED_TO|syscall.IN_DELETE_SELF|syscall.IN_MOVE_SELF|syscall.IN_ONLYDIR|syscall.IN_DONT_FOLLOW)
		dir.Close()
		if err != nil {
			n.Close()
			return nil, fmt.Errorf("inotify add: %w", err)
		}
	}
	return n, nil
}

func (n *notifier) Close() { syscall.Close(n.fd) }
func (n *notifier) Poll() (bool, bool) {
	var buf [16384]byte
	changed, lost := false, false
	for range 16 {
		count, err := syscall.Read(n.fd, buf[:])
		if err == syscall.EAGAIN {
			return changed, lost
		}
		if err != nil || count == 0 {
			return changed, true
		}
		for offset := 0; offset+16 <= count; {
			mask := binary.NativeEndian.Uint32(buf[offset+4 : offset+8])
			size := binary.NativeEndian.Uint32(buf[offset+12 : offset+16])
			changed = true
			// A new directory needs its own watch; rebuild before scanning the new directory.
			if mask&(syscall.IN_Q_OVERFLOW|syscall.IN_IGNORED|syscall.IN_DELETE_SELF|syscall.IN_MOVE_SELF) != 0 || mask&syscall.IN_ISDIR != 0 {
				lost = true
			}
			offset += 16 + int(size)
		}
	}
	return changed, lost
}
