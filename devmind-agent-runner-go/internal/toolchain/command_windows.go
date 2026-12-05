package toolchain

import (
	"context"
	"os/exec"
	"path/filepath"
	"strings"
	"syscall"

	"golang.org/x/sys/windows"
)

func versionCommand(ctx context.Context, executable, flag string) *exec.Cmd {
	switch strings.ToLower(filepath.Ext(executable)) {
	case ".cmd", ".bat":
		if strings.ContainsAny(executable, "\"%!\r\n") {
			return nil
		}
		systemDir, err := windows.GetSystemDirectory()
		if err != nil {
			return nil
		}
		shell := filepath.Join(systemDir, "cmd.exe")
		cmd := exec.CommandContext(ctx, shell)
		cmd.SysProcAttr = &syscall.SysProcAttr{
			CmdLine: `"` + shell + `" /D /V:OFF /S /C ""` + executable + `" ` + flag + `"`,
		}
		return cmd
	default:
		return exec.CommandContext(ctx, executable, flag)
	}
}
