package process

import (
	"errors"
	"os"
	"time"
	"unsafe"

	"golang.org/x/sys/windows"
)

func openTrackedProcess(pid int, image bool) (trackedProcess, error) {
	var proc trackedProcess
	handle, err := windows.OpenProcess(windows.PROCESS_QUERY_LIMITED_INFORMATION|windows.SYNCHRONIZE|windows.PROCESS_TERMINATE, false, uint32(pid))
	if errors.Is(err, windows.ERROR_INVALID_PARAMETER) {
		return proc, os.ErrProcessDone
	}
	if err != nil {
		return proc, err
	}
	proc.close = func() { windows.CloseHandle(handle) }
	keep := false
	defer func() {
		if !keep {
			proc.close()
		}
	}()
	check := func() error {
		state, err := windows.WaitForSingleObject(handle, 0)
		if err != nil {
			return err
		}
		if state == windows.WAIT_OBJECT_0 {
			return os.ErrProcessDone
		}
		return nil
	}
	if err := check(); err != nil {
		return proc, err
	}
	proc.alive = check
	var creation, exit, kernel, user windows.Filetime
	if err := windows.GetProcessTimes(handle, &creation, &exit, &kernel, &user); err != nil {
		return proc, err
	}
	proc.start = time.Unix(0, creation.Nanoseconds())
	if image {
		path := make([]uint16, 32768)
		length := uint32(len(path))
		if err := windows.QueryFullProcessImageName(handle, 0, &path[0], &length); err != nil {
			return proc, err
		}
		proc.image = windows.UTF16ToString(path[:length])
	}
	proc.kill = func() error {
		if err := check(); err != nil {
			return err
		}
		return windows.TerminateProcess(handle, 1)
	}
	keep = true
	return proc, nil
}

func processParents() (map[int]int, error) {
	snapshot, err := windows.CreateToolhelp32Snapshot(windows.TH32CS_SNAPPROCESS, 0)
	if err != nil {
		return nil, err
	}
	defer windows.CloseHandle(snapshot)
	var entry windows.ProcessEntry32
	entry.Size = uint32(unsafe.Sizeof(entry))
	if err := windows.Process32First(snapshot, &entry); err != nil {
		return nil, err
	}
	parents := make(map[int]int)
	for {
		parents[int(entry.ProcessID)] = int(entry.ParentProcessID)
		err := windows.Process32Next(snapshot, &entry)
		if errors.Is(err, windows.ERROR_NO_MORE_FILES) {
			return parents, nil
		}
		if err != nil {
			return nil, err
		}
	}
}
