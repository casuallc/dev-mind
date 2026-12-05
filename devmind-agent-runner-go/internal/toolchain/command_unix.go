//go:build linux || darwin

package toolchain

import (
	"context"
	"os/exec"
)

func versionCommand(ctx context.Context, executable, flag string) *exec.Cmd {
	return exec.CommandContext(ctx, executable, flag)
}
