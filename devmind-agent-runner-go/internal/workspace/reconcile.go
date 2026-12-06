package workspace

import (
	"bytes"
	"context"
	"crypto/rand"
	"errors"
	"fmt"
	"io"
	"os"
	"strconv"
	"strings"
	"time"

	"devmind-agent-runner-go/internal/process"
)

const sessionPIDFile = ".runner-pid"

type sessionPID struct {
	pid    int
	start  time.Time
	legacy bool
}

type ReconcileReport struct {
	Reaped, Stale, Unresolved int
}

func CheckSessionRecord(dir *os.Root) error {
	if _, err := dir.Lstat(sessionPIDFile); !errors.Is(err, os.ErrNotExist) {
		return errors.New("workspace contains an unresolved session process record")
	}
	return nil
}

// TrackSession records a process birth time in the Java-compatible PID file.
// The extra line distinguishes Go records, which can be compared exactly.
func TrackSession(dir *os.Root, pid int) (func(), error) {
	started, err := process.StartTime(pid)
	if err != nil {
		return nil, err
	}
	record := []byte(fmt.Sprintf("%d\n%d\ngo\n", pid, started.UnixMilli()))
	tmp := ".runner-pid-" + rand.Text()
	file, err := dir.OpenFile(tmp, os.O_CREATE|os.O_EXCL|os.O_WRONLY, 0600)
	if err != nil {
		return nil, err
	}
	defer dir.Remove(tmp)
	_, err = file.Write(record)
	if err := errors.Join(err, file.Close()); err != nil {
		return nil, err
	}
	if err := dir.Link(tmp, sessionPIDFile); err != nil {
		return nil, err
	}
	return func() { clearSessionRecord(dir, record) }, nil
}

func (m *Manager) ReconcileSessions(ctx context.Context, executable string) (report ReconcileReport) {
	visit := func(dir *os.Root, shared string) {
		if ctx.Err() != nil {
			return
		}
		data, err := readSessionRecord(dir)
		if errors.Is(err, os.ErrNotExist) {
			return
		}
		record, ok := parseSessionRecord(data)
		if err != nil || !ok {
			report.Unresolved++
			return
		}
		reaped, stale, err := process.ReapSession(ctx, record.pid, record.start, record.legacy, executable, dir.Name(), shared)
		if err != nil || (!reaped && !stale) {
			report.Unresolved++
			return
		}
		if reaped {
			report.Reaped++
		} else {
			report.Stale++
		}
		clearSessionRecord(dir, data)
	}
	for _, name := range []string{"_chat", "_session"} {
		withReconcileDir(m.root, name, func(bucket *os.Root) {
			reconcileChildren(ctx, bucket, ValidSessionID, func(dir *os.Root) { visit(dir, dir.Name()) })
		})
	}
	reconcileChildren(ctx, m.root, validComponent, func(project *os.Root) {
		withReconcileDir(project, "sessions", func(bucket *os.Root) {
			reconcileChildren(ctx, bucket, validComponent, func(dir *os.Root) { visit(dir, dir.Name()) })
		})
		reconcileChildren(ctx, project, validComponent, func(owner *os.Root) {
			withReconcileDir(owner, "work", func(dir *os.Root) { visit(dir, owner.Name()) })
			withReconcileDir(owner, "worktrees", func(bucket *os.Root) {
				reconcileChildren(ctx, bucket, validComponent, func(dir *os.Root) { visit(dir, owner.Name()) })
			})
		})
	})
	return report
}

func reconcileChildren(ctx context.Context, root *os.Root, valid func(string) bool, visit func(*os.Root)) {
	workspaceChildren(ctx, root, valid, func(name string) { withReconcileDir(root, name, visit) })
}

func workspaceChildren(ctx context.Context, root *os.Root, valid func(string) bool, visit func(string)) {
	dir, err := root.Open(".")
	if err != nil {
		return
	}
	defer dir.Close()
	for ctx.Err() == nil {
		entries, err := dir.ReadDir(128)
		for _, entry := range entries {
			if ctx.Err() != nil {
				return
			}
			if entry.IsDir() && valid(entry.Name()) {
				visit(entry.Name())
			}
		}
		if err != nil {
			return
		}
	}
}

func withReconcileDir(root *os.Root, name string, visit func(*os.Root)) {
	dir, err := OpenChildDirectory(root, name)
	if err == nil {
		defer dir.Close()
		visit(dir)
	}
}

func readSessionRecord(dir *os.Root) ([]byte, error) {
	const maxRecord = 128
	info, err := dir.Lstat(sessionPIDFile)
	if err != nil {
		return nil, err
	}
	if !info.Mode().IsRegular() || info.Size() > maxRecord {
		return nil, errors.New("invalid workspace process record")
	}
	file, err := dir.Open(sessionPIDFile)
	if err != nil {
		return nil, err
	}
	defer file.Close()
	actual, err := file.Stat()
	if err != nil || !os.SameFile(info, actual) {
		return nil, errors.New("workspace process record changed during lookup")
	}
	data, err := io.ReadAll(io.LimitReader(file, maxRecord+1))
	if len(data) > maxRecord {
		return nil, errors.New("workspace process record is too large")
	}
	return data, err
}

func clearSessionRecord(dir *os.Root, expected []byte) {
	if current, err := readSessionRecord(dir); err == nil && bytes.Equal(expected, current) {
		_ = dir.Remove(sessionPIDFile)
	}
}

func parseSessionRecord(data []byte) (sessionPID, bool) {
	lines := strings.Fields(string(data))
	if len(lines) < 2 || len(lines) > 3 || (len(lines) == 3 && lines[2] != "go") {
		return sessionPID{}, false
	}
	pid, pidErr := strconv.ParseInt(lines[0], 10, 32)
	epoch, epochErr := strconv.ParseInt(lines[1], 10, 64)
	if pidErr != nil || epochErr != nil || pid <= 1 || epoch <= 0 || epoch > time.Now().Add(5*time.Second).UnixMilli() {
		return sessionPID{}, false
	}
	return sessionPID{int(pid), time.UnixMilli(epoch), len(lines) == 2}, true
}
