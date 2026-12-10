package upgrade

import (
	"errors"
	"fmt"
	"os"
	"os/exec"
	"path/filepath"
	"strconv"
	"strings"
	"time"
)

// Start launches the copied runner as an independent updater. The caller must
// send its upgrade_ack before exiting; the helper waits for this process PID.
func (u *Update) Start() error {
	if u == nil || u.logFile == nil {
		return errors.New("upgrade has not been staged")
	}
	args := []string{
		"-apply-upgrade", u.staged,
		"-upgrade-target", u.target,
		"-upgrade-pid", strconv.Itoa(os.Getpid()),
		"-upgrade-mode", u.client.ServiceMode,
		"-upgrade-service", u.client.ServiceName,
		"-upgrade-log", filepath.Join(u.dir, "upgrade.log"),
		"--",
	}
	args = append(args, u.client.Args...)
	command := exec.Command(u.helper, args...)
	// The running runner unsets DEVMIND_RUNNER_TOKEN after loading its config so
	// Claude children cannot inherit it. Restore it only for the private helper;
	// the replacement runner reads and unsets it again during startup.
	command.Env = append(os.Environ(), "DEVMIND_RUNNER_TOKEN="+u.client.Token)
	command.Stdout, command.Stderr = u.logFile, u.logFile
	detachProcess(command)
	start := u.client.StartProcess
	if start == nil {
		start = func(command *exec.Cmd) error {
			if err := command.Start(); err != nil {
				return err
			}
			return command.Process.Release()
		}
	}
	if err := start(command); err != nil {
		_ = u.logFile.Close()
		u.logFile = nil
		_ = os.RemoveAll(u.dir)
		return fmt.Errorf("start upgrade helper: %w", err)
	}
	// The helper owns the upgrade from here. A parent-side close error must not
	// turn an already-running helper into a rejected upgrade or remove its files.
	_ = u.logFile.Close()
	u.logFile = nil
	return nil
}

type ApplyOptions struct {
	Staged      string
	Target      string
	PID         int
	Mode        string
	ServiceName string
	LogPath     string
	Args        []string
}

// Apply runs only in the copied helper process. It never follows service unit
// configuration or archive paths and only swaps the two explicit binaries.
func Apply(options ApplyOptions) error {
	logFile, err := os.OpenFile(options.LogPath, os.O_CREATE|os.O_APPEND|os.O_WRONLY, 0600)
	if err != nil {
		return err
	}
	defer logFile.Close()
	logger := newUpgradeLogger(logFile)
	logger.Printf("upgrade helper started for target %s", options.Target)
	if err := validateApply(options); err != nil {
		logger.Printf("upgrade rejected: %v", err)
		return err
	}
	if err := waitForExit(options.PID, 2*time.Minute); err != nil {
		logger.Printf("old runner did not exit: %v", err)
		return err
	}
	backup := options.Target + ".previous"
	_ = os.Remove(backup)
	if err := os.Rename(options.Target, backup); err != nil {
		logger.Printf("backup old runner failed: %v", err)
		return restartAfterFailure(options, logger)
	}
	if err := os.Rename(options.Staged, options.Target); err != nil {
		logger.Printf("install new runner failed: %v", err)
		_ = os.Rename(backup, options.Target)
		return restartAfterFailure(options, logger)
	}
	logger.Print("new runner binary installed")
	if err := startAndVerify(options, logger); err == nil {
		logger.Print("upgrade completed; previous binary retained as .previous")
		return nil
	} else {
		logger.Printf("new runner startup failed: %v; restoring previous binary", err)
	}
	_ = stopService(options.Mode, options.ServiceName)
	failed := options.Target + ".failed"
	_ = os.Remove(failed)
	if err := os.Rename(options.Target, failed); err != nil {
		logger.Printf("could not set aside failed binary: %v", err)
	}
	if err := os.Rename(backup, options.Target); err != nil {
		logger.Printf("CRITICAL: restore previous binary failed: %v", err)
		return err
	}
	logger.Print("previous binary restored")
	return restartAfterFailure(options, logger)
}

func validateApply(options ApplyOptions) error {
	if options.PID <= 0 || options.Staged == "" || options.Target == "" {
		return errors.New("invalid upgrade helper arguments")
	}
	staged, err := filepath.Abs(options.Staged)
	if err != nil {
		return err
	}
	target, err := filepath.Abs(options.Target)
	if err != nil {
		return err
	}
	if filepath.Dir(filepath.Dir(staged)) != filepath.Dir(target) || !strings.HasPrefix(filepath.Base(filepath.Dir(staged)), ".upgrade-") {
		return errors.New("staged binary is not in a private directory beside the target")
	}
	if options.Mode != "process" && options.ServiceName == "" {
		return errors.New("managed service upgrade requires a service name")
	}
	return nil
}

func startAndVerify(options ApplyOptions, logger *upgradeLogger) error {
	if options.Mode == "process" {
		command := exec.Command(options.Target, options.Args...)
		command.Stdout, command.Stderr = logger.file, logger.file
		detachProcess(command)
		if err := command.Start(); err != nil {
			return err
		}
		done := make(chan error, 1)
		go func() { done <- command.Wait() }()
		select {
		case err := <-done:
			if err == nil {
				return errors.New("new runner exited immediately")
			}
			return err
		case <-time.After(3 * time.Second):
			logger.Printf("new runner process started pid=%d", command.Process.Pid)
			_ = command.Process.Release()
			return nil
		}
	}
	if options.Mode != "launchd" {
		if err := startService(options.Mode, options.ServiceName); err != nil {
			return err
		}
	}
	// launchd KeepAlive restarts the service itself after the old runner exits.
	time.Sleep(8 * time.Second)
	return serviceRunning(options.Mode, options.ServiceName)
}

func restartAfterFailure(options ApplyOptions, logger *upgradeLogger) error {
	if options.Mode == "launchd" {
		logger.Print("launchd will restart the restored runner through KeepAlive")
		return errors.New("new runner failed; previous binary restored")
	}
	if options.Mode == "process" {
		command := exec.Command(options.Target, options.Args...)
		command.Stdout, command.Stderr = logger.file, logger.file
		detachProcess(command)
		if err := command.Start(); err != nil {
			logger.Printf("CRITICAL: previous runner restart failed: %v", err)
			return err
		}
		if err := command.Process.Release(); err != nil {
			logger.Printf("previous runner started but could not be released: %v", err)
		}
		logger.Printf("previous runner process restarted pid=%d", command.Process.Pid)
		return errors.New("new runner failed; previous runner restarted")
	}
	if err := startService(options.Mode, options.ServiceName); err != nil {
		logger.Printf("CRITICAL: previous service restart failed: %v", err)
		return err
	}
	logger.Print("previous runner service restarted")
	return errors.New("new runner failed; previous runner restarted")
}
