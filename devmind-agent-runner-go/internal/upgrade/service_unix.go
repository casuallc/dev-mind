//go:build linux || darwin

package upgrade

import (
	"errors"
	"fmt"
	"os"
	"os/exec"
	"path/filepath"
	"runtime"
	"strconv"
	"syscall"
	"time"
)

func detachProcess(command *exec.Cmd) {
	command.SysProcAttr = &syscall.SysProcAttr{Setsid: true}
}

func waitForExit(pid int, timeout time.Duration) error {
	deadline := time.Now().Add(timeout)
	for {
		err := syscall.Kill(pid, 0)
		if errors.Is(err, syscall.ESRCH) {
			return nil
		}
		if err != nil && !errors.Is(err, syscall.EPERM) {
			return err
		}
		if time.Now().After(deadline) {
			return errors.New("timed out waiting for old runner process")
		}
		time.Sleep(500 * time.Millisecond)
	}
}

func serviceCommand(arguments ...string) error {
	output, err := exec.Command(arguments[0], arguments[1:]...).CombinedOutput()
	if err != nil {
		if len(output) > 2048 {
			output = output[:2048]
		}
		return fmt.Errorf("%w: %s", err, output)
	}
	return nil
}

func startService(mode, name string) error {
	switch mode {
	case "systemd":
		return serviceCommand("systemctl", "start", name)
	case "launchd":
		target := launchdTarget(name)
		if exec.Command("launchctl", "print", target).Run() == nil {
			return serviceCommand("launchctl", "kickstart", "-k", target)
		}
		plist := filepath.Join(os.Getenv("HOME"), "Library", "LaunchAgents", name+".plist")
		return serviceCommand("launchctl", "bootstrap", "gui/"+strconv.Itoa(os.Getuid()), plist)
	default:
		return fmt.Errorf("unsupported service mode %s", mode)
	}
}

func stopService(mode, name string) error {
	switch mode {
	case "systemd":
		return serviceCommand("systemctl", "stop", name)
	case "launchd":
		return serviceCommand("launchctl", "bootout", launchdTarget(name))
	default:
		return nil
	}
}

func serviceRunning(mode, name string) error {
	switch mode {
	case "systemd":
		return serviceCommand("systemctl", "is-active", "--quiet", name)
	case "launchd":
		return serviceCommand("launchctl", "print", launchdTarget(name))
	default:
		return fmt.Errorf("unsupported service mode %s", mode)
	}
}

func launchdTarget(name string) string {
	if runtime.GOOS != "darwin" {
		return ""
	}
	return "gui/" + strconv.Itoa(os.Getuid()) + "/" + name
}
