package process

import (
	"bytes"
	"errors"
	"os"
	"time"

	"golang.org/x/sys/unix"
)

func openTrackedProcess(pid int, image bool) (trackedProcess, error) {
	var proc trackedProcess
	started, err := darwinStartTime(pid)
	if err != nil {
		return proc, err
	}
	proc.start = started
	if image {
		// kern.procargs2 starts with argc, followed by the NUL-terminated
		// executable path supplied by the kernel, before argv and environ.
		data, err := unix.SysctlRaw("kern.procargs2", pid)
		if err != nil {
			return proc, err
		}
		if len(data) < 5 {
			return proc, errors.New("process executable path is unavailable")
		}
		path, _, ok := bytes.Cut(data[4:], []byte{0})
		if !ok || len(path) == 0 {
			return proc, errors.New("process executable path is unavailable")
		}
		proc.image = string(path)
	}
	proc.close = func() {}
	proc.kill = func() error {
		actual, err := darwinStartTime(pid)
		if err != nil {
			return err
		}
		if !actual.Equal(started) {
			return os.ErrProcessDone
		}
		err = unix.Kill(pid, unix.SIGKILL)
		if errors.Is(err, unix.ESRCH) {
			return os.ErrProcessDone
		}
		return err
	}
	return proc, nil
}

func darwinStartTime(pid int) (time.Time, error) {
	info, err := unix.SysctlKinfoProc("kern.proc.pid", pid)
	if errors.Is(err, unix.ESRCH) {
		return time.Time{}, os.ErrProcessDone
	}
	if err != nil {
		if errors.Is(unix.Kill(pid, 0), unix.ESRCH) {
			return time.Time{}, os.ErrProcessDone
		}
		return time.Time{}, err
	}
	const zombie = 5
	if int(info.Proc.P_pid) != pid || info.Proc.P_starttime.Sec <= 0 || info.Proc.P_stat == zombie {
		return time.Time{}, os.ErrProcessDone
	}
	start := info.Proc.P_starttime
	return time.Unix(start.Sec, int64(start.Usec)*1000), nil
}

func processParents() (map[int]int, error) {
	list, err := unix.SysctlKinfoProcSlice("kern.proc.all")
	if err != nil {
		return nil, err
	}
	parents := make(map[int]int, len(list))
	for _, next := range list {
		parents[int(next.Proc.P_pid)] = int(next.Eproc.Ppid)
	}
	return parents, nil
}
