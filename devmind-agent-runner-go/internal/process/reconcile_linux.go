package process

import (
	"bufio"
	"errors"
	"os"
	"path/filepath"
	"strconv"
	"strings"
	"time"

	"golang.org/x/sys/unix"
)

func openTrackedProcess(pid int, image bool) (trackedProcess, error) {
	var proc trackedProcess
	fd, err := unix.PidfdOpen(pid, 0)
	if errors.Is(err, unix.ESRCH) {
		return proc, os.ErrProcessDone
	}
	if err != nil {
		return proc, err
	}
	proc.close = func() { unix.Close(fd) }
	keep := false
	defer func() {
		if !keep {
			proc.close()
		}
	}()
	path := "/proc/" + strconv.Itoa(pid)
	_, ticks, err := linuxProcStat(path)
	if err != nil {
		return proc, err
	}
	boot, err := linuxBootTime()
	if err != nil {
		return proc, err
	}
	// procfs starttime is expressed in USER_HZ units (100 on supported Linux architectures).
	proc.start = boot.Add(time.Duration(ticks) * (time.Second / 100))
	if image {
		proc.image = filepath.Join(path, "exe")
		proc.cwd, err = os.Readlink(filepath.Join(path, "cwd"))
		if err != nil {
			return proc, err
		}
	}
	if err := unix.PidfdSendSignal(fd, 0, nil, 0); err != nil {
		if errors.Is(err, unix.ESRCH) {
			return proc, os.ErrProcessDone
		}
		return proc, err
	}
	proc.kill = func() error {
		err := unix.PidfdSendSignal(fd, unix.SIGKILL, nil, 0)
		if errors.Is(err, unix.ESRCH) {
			return os.ErrProcessDone
		}
		return err
	}
	keep = true
	return proc, nil
}

func linuxProcStat(path string) (ppid int, start uint64, err error) {
	data, err := os.ReadFile(filepath.Join(path, "stat"))
	if errors.Is(err, os.ErrNotExist) {
		return 0, 0, os.ErrProcessDone
	}
	if err != nil {
		return 0, 0, err
	}
	stat := string(data)
	end := strings.LastIndexByte(stat, ')')
	if end == -1 {
		return 0, 0, errors.New("invalid procfs process status")
	}
	fields := strings.Fields(stat[end+1:])
	if len(fields) <= 19 {
		return 0, 0, errors.New("incomplete procfs process status")
	}
	if fields[0] == "Z" || fields[0] == "X" {
		return 0, 0, os.ErrProcessDone
	}
	ppid, err = strconv.Atoi(fields[1])
	if err != nil {
		return 0, 0, err
	}
	start, err = strconv.ParseUint(fields[19], 10, 64)
	return ppid, start, err
}

func linuxBootTime() (time.Time, error) {
	stat, err := os.Open("/proc/stat")
	if err != nil {
		return time.Time{}, err
	}
	defer stat.Close()
	lines := bufio.NewScanner(stat)
	for lines.Scan() {
		if value, ok := strings.CutPrefix(lines.Text(), "btime "); ok {
			seconds, err := strconv.ParseInt(strings.TrimSpace(value), 10, 64)
			return time.Unix(seconds, 0), err
		}
	}
	if err := lines.Err(); err != nil {
		return time.Time{}, err
	}
	return time.Time{}, errors.New("procfs does not report the system boot time")
}

func processParents() (map[int]int, error) {
	entries, err := os.ReadDir("/proc")
	if err != nil {
		return nil, err
	}
	parents := make(map[int]int)
	for _, entry := range entries {
		pid, err := strconv.Atoi(entry.Name())
		if err != nil || pid <= 1 || !entry.IsDir() {
			continue
		}
		parent, _, err := linuxProcStat("/proc/" + entry.Name())
		if err == nil {
			parents[pid] = parent
		}
	}
	return parents, nil
}
