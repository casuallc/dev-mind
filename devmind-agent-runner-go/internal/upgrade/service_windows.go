//go:build windows

package upgrade

import (
	"errors"
	"fmt"
	"os/exec"
	"syscall"
	"time"

	"golang.org/x/sys/windows"
	"golang.org/x/sys/windows/svc"
	"golang.org/x/sys/windows/svc/mgr"
)

func detachProcess(command *exec.Cmd) {
	command.SysProcAttr = &syscall.SysProcAttr{CreationFlags: windows.CREATE_NEW_PROCESS_GROUP | windows.DETACHED_PROCESS}
}

func waitForExit(pid int, timeout time.Duration) error {
	process, err := windows.OpenProcess(windows.SYNCHRONIZE, false, uint32(pid))
	if errors.Is(err, windows.ERROR_INVALID_PARAMETER) {
		return nil
	}
	if err != nil {
		return err
	}
	defer windows.CloseHandle(process)
	deadline := time.Now().Add(timeout)
	for {
		result, err := windows.WaitForSingleObject(process, 500)
		if err != nil {
			return err
		}
		if result == windows.WAIT_OBJECT_0 {
			return nil
		}
		if time.Now().After(deadline) {
			return errors.New("timed out waiting for old runner process")
		}
	}
}

func withService(name string, operation func(*mgr.Service) error) error {
	manager, err := mgr.Connect()
	if err != nil {
		return err
	}
	defer manager.Disconnect()
	service, err := manager.OpenService(name)
	if err != nil {
		return err
	}
	defer service.Close()
	return operation(service)
}

func startService(mode, name string) error {
	if mode != "windows-service" {
		return fmt.Errorf("unsupported service mode %s", mode)
	}
	return withService(name, func(service *mgr.Service) error { return service.Start() })
}

func stopService(mode, name string) error {
	if mode != "windows-service" {
		return nil
	}
	return withService(name, func(service *mgr.Service) error {
		if _, err := service.Control(svc.Stop); err != nil {
			return err
		}
		deadline := time.Now().Add(30 * time.Second)
		for {
			status, err := service.Query()
			if err != nil {
				return err
			}
			if status.State == svc.Stopped {
				return nil
			}
			if time.Now().After(deadline) {
				return errors.New("timed out stopping Windows service")
			}
			time.Sleep(250 * time.Millisecond)
		}
	})
}

func serviceRunning(mode, name string) error {
	if mode != "windows-service" {
		return fmt.Errorf("unsupported service mode %s", mode)
	}
	return withService(name, func(service *mgr.Service) error {
		status, err := service.Query()
		if err != nil {
			return err
		}
		if status.State != svc.Running {
			return fmt.Errorf("Windows service state is %d", status.State)
		}
		return nil
	})
}
