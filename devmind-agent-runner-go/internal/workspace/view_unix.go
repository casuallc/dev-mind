//go:build linux || darwin

package workspace

import "syscall"

const previewOpenFlags = syscall.O_NONBLOCK
